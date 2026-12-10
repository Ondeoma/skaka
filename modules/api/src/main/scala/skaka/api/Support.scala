package skaka.api

import cats.effect.*
import org.http4s.*
import sbirds.http.RateLimitConfig
import skaka.db.*
import skaka.shared.*

import java.util.UUID
import scala.concurrent.duration.*

final case class ApiConfig(cookieSecure: Boolean,
                           publicUrl: String,
                           sessionTtl: FiniteDuration = 14.days,
                           cookieName: String = "skaka_session",
                           devLogin: Boolean = false,
                           version: String = "0.1.0",
                           ice: IceConfig = IceConfig(),
                           oauthClients: List[OAuthClient] = Nil,
                           rateLimit: RateLimitConfig = RateLimitConfig())

/** WebRTC の ICE サーバーの設定（sbirds-lib）. */
export sbirds.http.IceConfig

/**
 * 認可を求める外部のサービス（OAUTH_CLIENTS で登録する）. redirectUri は完全一致で照合する.
 * scopes はそのサービスが求めてよいスコープ（read・write）.
 */
type OAuthClient = sbirds.oauth.OAuthClient
val OAuthClient = sbirds.oauth.OAuthClient

/**
 * 誰の要求か. token は API トークンで呼ばれたときの (トークンID, スコープ).
 * oauthClient は、外部のサービスに OAuth で発行したトークンのときの相手（OAUTH_CLIENTS の id. 使える API は OAuthPaths だけ）.
 */
final case class Principal(user: User, token: Option[(UUID, String)], oauthClient: Option[String] = None) {
  def canWrite: Boolean = token.forall(_._2 == TokenScope.Write)
}

/**
 * OAuth で発行したトークン（skuaka などの外部のサービス）で呼べる API. 予定に会議室を付けるのに要るものだけ
 * （会議室を作る・予定の写しを更新する・自分の情報）. 会議の記録・録画・議事録・削除などは呼べない.
 */
object OAuthPaths {
  def allowed(req: Request[IO]): Boolean = (req.method, req.pathInfo.segments.map(_.decoded()).toList) match {
    case (Method.GET, List("api", "me")) => true
    case (Method.POST, List("api", "rooms")) => true
    case (Method.PUT, List("api", "rooms", _, "event")) => true
    case _ => false
  }
}

/** 文字列の応答（JSON 以外. circe の EntityEncoder に取られないよう明示する）. */
object TextResponse {
  def apply(status: Status, body: String, media: MediaType = MediaType.text.plain): Response[IO] =
    Response[IO](status).withEntity(body)(using EntityEncoder.stringEncoder).withContentType(headers.`Content-Type`(
      media,
      Charset.`UTF-8`
    ))
}

/** タイムゾーン（利用者の設定の値. 読めなければ日本時間）. */
object Zones {
  val Default: java.time.ZoneId = java.time.ZoneId.of("Asia/Tokyo")

  def of(tz: String): java.time.ZoneId = scala.util.Try(java.time.ZoneId.of(tz)).getOrElse(Default)
}

/** 日時の文字列の読み取り（ISO 8601. 読めなければ None）. */
object Dates {
  def instant(s: String): Option[java.time.Instant] = scala.util.Try(java.time.Instant.parse(s.trim)).toOption

  /** yyyy-MM-dd. */
  def date(s: String): Option[java.time.LocalDate] = scala.util.Try(java.time.LocalDate.parse(s.trim)).toOption
}

/** 入力の確認. */
object Check {
  def text(v: String, what: String, max: Int): Either[String, String] =
    Either.cond(v.length <= max, v, s"$what は $max 文字以内にしてください")

  /** 名前など1行の値: 前後の空白を除き、改行・制御文字は空白にする（ほかの人の画面・議事録の依頼で行を偽れないように）. */
  def name(v: String, what: String, max: Int): Either[String, String] = {
    val t = oneLine(v)
    if t.isEmpty then Left(s"$what を入れてください") else text(t, what, max)
  }

  /** 改行・制御文字を空白にして、前後の空白を除く. */
  def oneLine(v: String): String = v.map(c => if Character.isISOControl(c) then ' ' else c).trim
}
