package skaka.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*

import java.time.Instant
import java.util.UUID

/** skawau（ファイル共有）との連携: 暗号化したトークンと、許可の画面から戻るまでの状態. */
final class SkawauStore(xa: Transactor[IO]) extends TxStore(xa) {

  /** トークンの表（暗号化の文脈に使う）. */
  val table: String = "skawau_link"

  def token(userId: UUID): IO[Option[(Array[Byte], Instant)]] =
    tx(sql"select token_enc, created_at from skawau_link where user_id = $userId".query[(Array[Byte], Instant)].option)

  def saveToken(userId: UUID, enc: Array[Byte]): IO[Unit] = tx(
    sql"""insert into skawau_link (user_id, token_enc) values ($userId, $enc)
          on conflict (user_id) do update set token_enc = excluded.token_enc, created_at = now()""".update.run.void
  )

  def deleteToken(userId: UUID): IO[Unit] = tx(sql"delete from skawau_link where user_id = $userId".update.run.void)

  /** 保存しているトークン（利用者, 暗号文）の一覧（持ち主の確認で使う）. */
  def tokens: IO[List[(UUID, Array[Byte])]] =
    tx(sql"select user_id, token_enc from skawau_link order by user_id".query[(UUID, Array[Byte])].to[List])

  /** 値が enc のままなら消す（確かめている間に連携し直したトークンは消さない）. */
  def deleteTokenIf(userId: UUID, enc: Array[Byte]): IO[Unit] =
    tx(sql"delete from skawau_link where user_id = $userId and token_enc = $enc".update.run.void)

  /** 利用者の IdP の sub（連携を始めた利用者と、skawau のトークンの持ち主を照らす）. */
  def subOf(userId: UUID): IO[Option[String]] = tx(AccountSql().subOf(userId))

  def saveState(state: String, userId: UUID, verifier: String, returnTo: String, expires: Instant): IO[Unit] = tx(
    sql"delete from oauth_state where expires_at < now()".update.run *>
      sql"""insert into oauth_state (state, user_id, verifier, return_to, expires_at)
            values ($state, $userId, $verifier, $returnTo, $expires)""".update.run.void
  )

  /** 状態を使う（期限内のものを1回だけ）. (ユーザー, verifier, 戻り先). */
  def takeState(state: String): IO[Option[(UUID, String, String)]] =
    tx(sql"delete from oauth_state where state = $state and expires_at > now() returning user_id, verifier, return_to".query[
      (UUID, String, String)
    ].option)
}
