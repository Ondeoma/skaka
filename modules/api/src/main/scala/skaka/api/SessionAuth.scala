package skaka.api

import cats.effect.*
import org.http4s.*
import sbirds.auth.{McpAccessTokens, McpGrant}
import sbirds.http.{SessionAuthBase, SessionCookie}
import skaka.shared.TokenScope
import skaka.auth.ApiKeys
import skaka.db.*

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

/**
 * 認証: Cookie のセッション、または `Authorization: Bearer <API トークン>`（どちらも DB にはハッシュだけ保存する）.
 * 振り分け・アプリの名前・取り消しは sbirds-lib の SessionAuthBase. 形の違う Bearer は、Cookie を見ずに断る.
 * mcp を渡すと、sruru が MCP 用に出したアクセストークン（JWT）も受け付ける（Claude Code などが OAuth で MCP〈とツールが呼ぶ REST〉を使う）.
 */
final class SessionAuth(users: UserStore, cfg: ApiConfig, mcp: Option[McpAccessTokens] = None)
  extends SessionAuthBase[Principal](
    new SessionCookie(cfg.cookieName, cfg.cookieSecure, cfg.sessionTtl),
    ApiKeys.looksLike,
    strictBearer = true
  ) {

  override protected def mcpTokens: Option[McpAccessTokens] = mcp

  /**
   * MCP のアクセストークンの持ち主: sub の利用者（一度 skaka にログインした人. 無効・IdP で停止中は除く）.
   * API トークンと同じ扱い（スコープは read〈:write があれば write〉・外部のサービス向けの OAuth のトークン〈oauthClient〉ではない）.
   * トークンの ID はクライアントごとに決まった値（クライアントの ID から作る）.
   */
  override protected def findOAuth(g: McpGrant, req: Request[IO]): IO[Option[Principal]] =
    users.usableBySub(g.sub).map(_.map { u =>
      val scope = if g.canWrite then TokenScope.Write else TokenScope.Read
      val kid = UUID.nameUUIDFromBytes(("oauth:" + g.clientId).getBytes(StandardCharsets.UTF_8))
      Principal(u, Some(kid -> scope))
    })

  protected def findKey(hash: Array[Byte], req: Request[IO], now: Instant): IO[Option[Principal]] =
    users.findToken(hash, now).map(_.map((u, id, scope, client) => Principal(u, Some(id -> scope), client)))

  protected def findSession(hash: Array[Byte], now: Instant): IO[Option[Principal]] =
    users.findSession(hash, now).map(_.map(Principal(_, None)))

  protected def sessionClaims(hash: Array[Byte]): IO[Option[String]] = users.sessionClaims(hash)

  protected def deleteSession(hash: Array[Byte]): IO[Unit] = users.deleteSession(hash)

  /** セッションを発行する. claims は OIDC でログインしたときの LoginResult.sessionClaims（アプリの一覧・アカウントの確かめに要る項目だけ）. */
  def issue(user: User, claims: Option[String]): IO[ResponseCookie] =
    cookie.issue((hash, expires) => users.createSession(hash, user.id, claims, expires))
}
