package skaka.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import skaka.shared.*

import java.time.Instant
import java.util.UUID

/** avatarUrl は表示するアイコン（保存したものがあればその URL、なければ IdP の画像）. */
final case class User(id: UUID,
                      sub: String,
                      name: String,
                      email: Option[String],
                      avatarUrl: Option[String],
                      timezone: String,
                      disabled: Boolean,
                      avatarUploaded: Boolean) {
  def me: MeDto = MeDto(id, name, email, avatarUrl, timezone, avatarUploaded, avatarSynced = IdpAvatar.synced)
  def brief: UserBrief = me.brief
}

/** app_user の列. */
object UserCols {

  /**
   * 表示するアイコンの URL. 保存したアイコンがあれば /api/users/{id}/avatar?v={版}（版を変えるとブラウザのキャッシュが切り替わる）.
   * アイコンを sruru と連携しているあいだは、保存したアイコンを使わず IdP のアイコンを出す（呼ぶたびに今の連携の有無で組む）.
   */
  def avatar(a: String): Fragment = fr"(case when" ++ IdpAvatar.useLocal ++ Fragment.const(
    s" and $a.avatar_version is not null then '/api/users/' || $a.id || '/avatar?v=' || $a.avatar_version else $a.avatar_url end)"
  )

  /** 自分のアイコンを保存して、それを表示しているか（連携中は false）. */
  def uploaded(a: String): Fragment =
    fr0"(" ++ IdpAvatar.useLocal ++ Fragment.const(s" and $a.avatar_version is not null)")

  /** 使える利用者（管理者が無効にしていない. IdP（sruru）で止めていない）. 選ぶ候補・共有の相手の絞り込みに使う. */
  def usable(a: String): Fragment = Fragment.const(s"(not $a.disabled and $a.idp_revoked_at is null)")
}

/** ユーザー・セッション・ログイン途中の状態. */
final class UserStore(xa: Transactor[IO]) extends SessionTxStore(xa) {

  // アイコンの連携の有無で変わるので、使うたびに組む
  private def cols = fr"app_user.id, app_user.sub, app_user.name, app_user.email," ++ UserCols.avatar("app_user") ++
    fr", app_user.timezone, app_user.disabled," ++ UserCols.uploaded("app_user")

  /**
   * ログインのたびに作成・更新する（名前・メール・アイコンは IdP の値に合わせる）.
   * IdP で止めた印は外す（IdP がログインを許した＝使ってよいと判断したため. 管理者の disabled は変えない）.
   */
  def upsert(sub: String, name: String, email: Option[String], avatar: Option[String]): IO[User] = tx(
    (fr"""insert into app_user (id, sub, name, email, avatar_url, last_login_at) values (${UUID.randomUUID()}, $sub, $name, $email, $avatar, now())
          on conflict (sub) do update set name = excluded.name, email = excluded.email,
            avatar_url = excluded.avatar_url, last_login_at = now(), idp_revoked_at = null, idp_revoked_reason = null
          returning""" ++ cols).query[User].unique
  )

  /**
   * まだログインしたことのない IdP の利用者を、会議の予定に招待する人の候補に出せるよう先に登録する（すでにあれば何もしない）.
   * ログインしたときに upsert が名前・アイコン・最後のログインを入れる.
   */
  def preRegister(sub: String, name: String, email: Option[String]): IO[Unit] = tx(
    sql"""insert into app_user (id, sub, name, email) values (${UUID.randomUUID()}, $sub, $name, $email)
          on conflict (sub) do nothing""".update.run
  ).void

  def find(id: UUID): IO[Option[User]] = tx(findC(id))

  /** IdP の sub の、使える利用者（無効・IdP で停止中は除く）。MCP の OAuth のトークンの持ち主を引く。 */
  def usableBySub(sub: String): IO[Option[User]] =
    tx((fr"select" ++ cols ++ fr"from app_user where app_user.sub = $sub and" ++ UserCols.usable("app_user")).query[
      User
    ].option)

  def findC(id: UUID)
    : ConnectionIO[Option[User]] = (fr"select" ++ cols ++ fr"from app_user where id = $id").query[User].option

  def briefs(ids: List[UUID]): ConnectionIO[Map[UUID, UserBrief]] =
    if ids.isEmpty then Map.empty[UUID, UserBrief].pure[ConnectionIO]
    else
      (fr"select" ++ cols ++ fr"from app_user where id = any(${ids.distinct.toArray})").query[User].to[List].map(_.map(
        u => u.id -> u.brief
      ).toMap)

  /** 名前・メールで探す（会議の予定に招待する人の候補）. */
  def search(q: String, limit: Int): IO[List[UserBrief]] = tx {
    val like = Sql.like(q)
    (fr"select" ++ cols ++
      fr"from app_user where" ++ UserCols.usable("app_user") ++
      fr"and (name ilike $like or email ilike $like) order by name limit $limit")
      .query[User].to[List].map(_.map(_.brief))
  }

  /** メールアドレスが一致する有効なユーザー（大文字小文字は区別しない. skuaka の予定に招待された人を探す）. */
  def idsByEmail(emails: List[String]): IO[List[UUID]] = {
    val ms = emails.map(_.trim.toLowerCase).filter(_.nonEmpty).distinct
    if ms.isEmpty then IO.pure(Nil)
    else
      tx((fr"select id from app_user where" ++ UserCols.usable("app_user") ++ fr"and lower(email) = any(${ms.toArray})")
        .query[UUID].to[List])
  }

  def updateMe(id: UUID, name: Option[String], timezone: Option[String]): IO[Unit] = tx {
    val sets =
      List(name.map(_.trim).filter(_.nonEmpty).map(v => fr"name = $v"), timezone.map(v => fr"timezone = $v")).flatten
    if sets.isEmpty then ().pure[ConnectionIO]
    else (fr"update app_user" ++ Sql.set(sets) ++ fr"where id = $id").update.run.void
  }

  // ---------------------------------------------------------------- アイコン

  /** アイコンを保存する（版を1つ進める）. */
  def saveAvatar(id: UUID, contentType: String, data: Array[Byte]): IO[Unit] = tx(
    sql"""insert into user_avatar (user_id, content_type, data) values ($id, $contentType, $data)
          on conflict (user_id) do update set content_type = excluded.content_type, data = excluded.data, updated_at = now()""".update.run *>
      sql"update app_user set avatar_version = coalesce(avatar_version, 0) + 1 where id = $id".update.run.void
  )

  /** 保存したアイコンを消す（IdP の画像に戻る）. */
  def deleteAvatar(id: UUID): IO[Unit] = tx(sql"delete from user_avatar where user_id = $id".update.run *>
    sql"update app_user set avatar_version = null where id = $id".update.run.void)

  /**
   * アイコンを sruru に送ったあと、IdP のアイコンの URL に版を付け直す（sruru のアイコンは決まった URL でブラウザに控えられるので、
   * ほかの人の画面でもすぐ新しい画像になるように）. IdP のアイコンがまだ無いときはそのまま（次のログインで入る）.
   */
  def bustIdpAvatar(id: UUID, at: Instant): IO[Unit] = tx(IdpAvatar.bustUrl(id, at)).void

  def avatar(id: UUID): IO[Option[(String, Array[Byte])]] =
    tx(sql"select content_type, data from user_avatar where user_id = $id".query[(String, Array[Byte])].option)

  // ---------------------------------------------------------------- セッション

  /** claims: ログインしたときの LoginResult.sessionClaims（アプリの一覧・アカウントの確かめに要る項目だけ. 開発用のログインでは None）. */
  def createSession(hash: Array[Byte], userId: UUID, claims: Option[String], expires: Instant): IO[Unit] = tx(
    sessions.create(hash, userId, expires, claims)
  )

  /** 有効なセッションの持ち主（無効にされた・IdP で止めた人は None. 1回の問い合わせで引く）. */
  def findSession(hash: Array[Byte], now: Instant): IO[Option[User]] = tx(
    sessions.owner[User](
      hash,
      now,
      cols,
      Some(fr"not app_user.disabled and app_user.idp_revoked_at is null"),
      alias = "app_user"
    )
  )

  /** ids のうち、有効な（無効にされていない・IdP で止めていない）利用者. */
  def activeIds(ids: Set[UUID]): IO[Set[UUID]] =
    if ids.isEmpty then IO.pure(Set.empty)
    else
      tx(sql"select id from app_user where id = any(${ids.toArray}) and not disabled and idp_revoked_at is null".query[
        UUID
      ].to[Set])

  // ---------------------------------------------------------------- IdP（sruru）で止める・戻す

  /** IdP で止める・戻す SQL（sbirds-lib の IdpRevokeSql）. */
  private val idp = IdpRevokeSql()

  /**
   * IdP で止める: 印を付け（付いていれば時刻はそのまま）、画面のセッションを消す. 利用者の ID を返す（会議の接続を切るため）.
   * API トークンは消さず、使うたびに印を見て断る.
   */
  def idpRevoke(sub: String, reason: String): IO[List[UUID]] = tx(idp.revoke(sub, reason)).map(_.map(_.id).toList)

  /** IdP で戻す: IdP で止めた印だけを外す（管理者が付けた disabled は変えない）. */
  def idpRestore(sub: String): IO[Unit] = tx(idp.restore(sub)).void

  /** IdP と照らし合わせる利用者の sub（開発用のログインは除く. 止めた人も含める）. */
  def oidcSubs: IO[List[String]] = tx(idp.subs())

  /** 期限の切れたセッション・ログイン途中の状態と、失効・期限切れから 30 日たった API トークンを消す. */
  def purgeExpired(now: Instant): IO[Unit] = tx(sessions.purge(now) *>
    sql"delete from oauth_state where expires_at < $now".update.run *>
    sql"""delete from api_token where revoked_at < $now - interval '30 days'
            or expires_at < $now - interval '30 days'""".update.run.void)

  // ---------------------------------------------------------------- API トークン

  private val tokenCols = fr"id, name, prefix, scope, created_at, expires_at, last_used_at"

  private def tokenDto(t: (UUID, String, String, String, Instant, Option[Instant], Option[Instant])): ApiTokenDto =
    ApiTokenDto(t._1, t._2, t._3, t._4, t._5.toString, t._6.map(_.toString), t._7.map(_.toString))

  def createToken(userId: UUID,
                  name: String,
                  prefix: String,
                  hash: Array[Byte],
                  scope: String,
                  expires: Option[Instant]): IO[ApiTokenDto] = tx(
    (fr"insert into api_token (id, user_id, name, prefix, token_hash, scope, expires_at) values (${UUID.randomUUID()}, $userId, $name, $prefix, $hash, $scope, $expires) returning" ++
      tokenCols)
      .query[(UUID, String, String, String, Instant, Option[Instant], Option[Instant])].unique.map(tokenDto)
  )

  /** 失効していないもの（期限切れも含む. 画面で期限切れと分かるように）. */
  def tokens(userId: UUID): IO[List[ApiTokenDto]] = tx((fr"select" ++ tokenCols ++
    fr"from api_token where user_id = $userId and revoked_at is null order by created_at desc").query[(
    UUID,
    String,
    String,
    String,
    Instant,
    Option[Instant],
    Option[Instant]
  )].to[List].map(_.map(tokenDto)))

  def revokeToken(userId: UUID, id: UUID): IO[Boolean] = tx(
    sql"update api_token set revoked_at = now() where id = $id and user_id = $userId and revoked_at is null".update.run.map(
      _ > 0
    )
  )

  /** 有効なトークンの持ち主・トークンの ID・スコープ・OAuth で発行した相手（OAUTH_CLIENTS の id）. 最後に使った日時は1分に1回だけ書く. */
  def findToken(hash: Array[Byte], now: Instant): IO[Option[(User, UUID, String, Option[String])]] = tx(
    (fr"select" ++ cols ++
      fr""", t.id, t.scope, t.oauth_client from api_token t join app_user on app_user.id = t.user_id
          where t.token_hash = $hash and t.revoked_at is null and (t.expires_at is null or t.expires_at > $now)
            and not app_user.disabled and app_user.idp_revoked_at is null""")
      .query[(User, UUID, String, Option[String])].option.flatTap(_.traverse_((_, id, _, _) =>
        sql"update api_token set last_used_at = $now where id = $id and (last_used_at is null or last_used_at < $now - interval '1 minute')".update.run
      ))
  )
}
