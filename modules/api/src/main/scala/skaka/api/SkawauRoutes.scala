package skaka.api

import skaka.core.ErrorCode
import cats.effect.*
import cats.syntax.all.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import sbirds.auth.Crypto
import skaka.db.*
import skaka.shared.*

import sbirds.links.{LinkAccountCheck, LinkClient}
import sbirds.observe.Log
import sbirds.shared.{LibErrorCode, LinkResult}

import java.time.Instant

/**
 * skawau（ファイル共有）との連携（録画の API は RecordingRoutes）.
 * 連携: 各ユーザーが OAuth 2.0（認可コード + PKCE）で skawau を許可し（スコープ read write）、skaka は本人の権限で録画を置く.
 * 取り決めは skawau の README の「skea・skiwi・skaka との連携」.
 */
final class SkawauRoutes(d: ApiRoutes.Deps) extends RouteSupport {

  import d.{box, cfg}
  val sessions: SessionAuth = d.sessions
  private val links = d.skawauLinks

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "skawau" => getSkawau(req)
    case req @ GET -> Root / "api" / "integrations" / "skawau" / "connect" => getIntegrationsSkawauConnect(req)
    case req @ GET -> Root / "api" / "integrations" / "skawau" / "callback" => getIntegrationsSkawauCallback(req)
    case req @ DELETE -> Root / "api" / "integrations" / "skawau" / "connection" =>
      deleteIntegrationsSkawauConnection(req)
  }

  private def getSkawau(req: Request[IO]): IO[Response[IO]] =
    authed(req)(u => linkDto(u).flatMap(Ok(_)))

  private def getIntegrationsSkawauConnect(req: Request[IO]): IO[Response[IO]] =
    interactive(req)(u =>
      withClient { c =>
        val state = Crypto.randomToken(24)
        val verifier = Crypto.randomToken(48)
        links.saveState(
          state,
          u.id,
          verifier,
          SafePath.orElse(param(req, "returnTo"), "/settings"),
          Instant.now().plusSeconds(600)
        ) *>
          redirect(Uri.unsafeFromString(s"${c.cfg.url}/oauth/authorize").withQueryParams(Map(
            "response_type" -> "code",
            "client_id" -> c.cfg.clientId,
            "redirect_uri" -> callback,
            "scope" -> "read write",
            "state" -> state,
            "code_challenge" -> Crypto.pkceChallenge(verifier),
            "code_challenge_method" -> "S256"
          ) ++ Option(u.sub).filter(_.nonEmpty).map("login_hint" -> _)).renderString)
      }
    )

  private def getIntegrationsSkawauCallback(req: Request[IO]): IO[Response[IO]] =
    interactive(req)(u =>
      withClient { c =>
        param(req, "state").fold(IO.pure(None))(links.takeState).flatMap {
          case None => done("/settings", "error")
          case Some((uid, _, back)) if uid != u.id => done(back, "error")
          case Some((_, _, back)) if param(req, "error").isDefined =>
            done(back, if param(req, "error").contains("access_denied") then "denied" else "error")
          case Some((_, verifier, back)) =>
            param(req, "code").fold(done(back, "error")) { code =>
              c.exchange(code, callback, verifier).flatMap {
                // skawau で許可した人が、連携を始めた人と違う（skawau に別のアカウントでログインしていた）. 古い版の skawau は sub を返さない
                case Right((token, _, sub)) if LinkClient.mismatched(Option(u.sub).filter(_.nonEmpty), sub) =>
                  c.revoke(token) *> Log.report(LibErrorCode.LinkAccountMismatch, s"provider=skawau user=${u.id}") *>
                    done(back, LinkResult.AccountMismatch)
                case Right((token, scopes, _)) if scopes.contains("write") =>
                  links.saveToken(u.id, box.seal(token, links.table, u.id)) *> done(back, "connected")
                // 書き込みを許されていない（skawau の OAUTH_CLIENTS の scopes に write がない）
                case Right((token, _, _)) => c.revoke(token) *> done(back, "readonly")
                case Left(e) => sbirds.http.Errors.report(ErrorCode.SkawauTokenExchangeFailed, e.toString) *>
                    done(back, "error")
              }
            }
        }
      }
    )

  private def deleteIntegrationsSkawauConnection(req: Request[IO]): IO[Response[IO]] =
    interactive(req)(u =>
      withClient { c =>
        links.token(u.id).flatMap(_.flatMap(t => box.open(t._1, links.table, u.id)).traverse_(c.revoke)) *>
          links.deleteToken(u.id) *>
          NoContent()
      }
    )

  private def callback: String = s"${cfg.publicUrl}/api/integrations/skawau/callback"

  /** 設定の画面へ戻る（結果を skawau=… に付ける）. 戻り先は同じサイトのパスだけ. */
  private def done(returnTo: String, result: String): IO[Response[IO]] = {
    val back = SafePath.orElse(Option(returnTo), "/settings")
    redirect(back + (if back.contains("?") then "&" else "?") + s"skawau=$result")
  }

  private def withClient(f: SkawauClient => IO[Response[IO]]): IO[Response[IO]] =
    d.recorder.fold(err(ErrorCode.SkawauNotConfigured, "skawau との連携が設定されていません（SKAWAU_URL）"))(r => f(r.client))

  private def linkDto(u: User): IO[SkawauLinkDto] =
    links.token(u.id).map(t =>
      SkawauLinkDto(d.recorder.isDefined, d.recorder.map(_.client.cfg.url), t.isDefined, t.map(_._2.toString))
    )

}

object SkawauRoutes {

  /**
   * 保存した skawau のトークンが、連携を始めた利用者のものかを確かめ、違うものを失効させて消す
   * （別のアカウントで許可されたトークンの片付け. 起動の後と 1 日 1 回. 1 ノードだけ）.
   */
  def accountCheck(c: SkawauClient,
                   links: SkawauStore,
                   box: skaka.auth.SecretBox,
                   lock: sbirds.db.JobLock): IO[Nothing] =
    LinkAccountCheck.schedule(Some(lock))(
      links.tokens.flatMap(ts =>
        LinkAccountCheck.verifyAll[(java.util.UUID, Array[Byte])](
          ts,
          (uid, enc) => IO.pure(box.open(enc, links.table, uid)),
          (uid, _) => links.subOf(uid),
          c.owner,
          (item, t) => c.revoke(t) *> links.deleteTokenIf(item._1, item._2),
          (uid, _) => s"provider=skawau user=$uid"
        )
      )
    )
}
