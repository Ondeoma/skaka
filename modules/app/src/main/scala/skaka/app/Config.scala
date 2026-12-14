package skaka.app

import sbirds.http.Env.*
import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import skaka.api.*
import sbirds.auth.OidcConfig

import scala.concurrent.duration.*

/** 設定は環境変数から読む. */
object Config {

  /** OAUTH_CLIENTS: [{"id":"skuaka","secret":"…（16文字以上）","redirectUri":"https://…/api/integrations/skaka/callback","name":"skuaka","scopes":["read","write"]}] */
  private val oauthItemError =
    "OAUTH_CLIENTS の各要素には id・secret（16文字以上）・redirectUri（https://）を指定してください（scopes は read・write）"

  /** 保存の期限の日数（未設定・0 は期限なし. 負の数・数でないものは起動を止める）. */
  private def retentionDays(name: String): Either[String, Option[Int]] = opt(name) match {
    case None => Right(None)
    case Some(v) =>
      v.toIntOption.filter(_ >= 0).toRight(s"$name は 0 以上の日数で指定してください（0・未設定は期限なし）")
        .map(Some(_).filter(_ > 0))
  }

  def load: IO[AppConfig] = IO.fromEither(
    (for {
      dbUrl <- required("DATABASE_URL")
      dbUser <- required("DATABASE_USER")
      dbPass <- required("DATABASE_PASSWORD")
      pub <- required("PUBLIC_URL").map(_.stripSuffix("/"))
      // 開発用のログインは名前だけでだれにでもなれるので、手元（localhost）かプレビューの URL でしか使わせない（sbirds.http.Env.devLogin）
      devLogin <- devLogin(pub)
      // 待ち受けるアドレス（BIND_HOST. 既定 0.0.0.0. 開発用のログインのときは 127.0.0.1）
      bind <- bindHost(devLogin)
      // IP ごとの回数の制限（RATE_LIMIT_AUTH・RATE_LIMIT_PUBLIC・TRUSTED_PROXIES. 0 で制限しない）
      rate <- sbirds.http.RateLimitConfig.fromEnv()
      ice <- IceConfig.fromEnv()
      clients <-
        OAuthClient.fromEnv(OAuthClient.Rules(itemError = oauthItemError, scopeError = Some(_ => oauthItemError)))
      oidc <- (opt("OIDC_ISSUER"), opt("OIDC_CLIENT_ID"), opt("OIDC_CLIENT_SECRET")) match {
        case (Some(i), Some(c), Some(s)) =>
          Right(Some(OidcConfig(
            i,
            c,
            s,
            s"$pub/auth/callback",
            opt("OIDC_GROUPS_CLAIM").getOrElse("groups"),
            Some(list("OIDC_SCOPES")).filter(_.nonEmpty).getOrElse(List("openid", "profile", "email")),
            list("OIDC_ALLOWED_GROUPS").toSet
          )))
        case (None, None, None) if devLogin => Right(None)
        case _ => Left("OIDC_ISSUER・OIDC_CLIENT_ID・OIDC_CLIENT_SECRET を設定してください（開発中は DEV_LOGIN=true で省略できます）")
      }
      // 連携のトークンを暗号化する鍵（32 文字以上）. 無いと再起動で読めなくなるので、開発用のログインのとき以外は必須
      secretKey <- (if devLogin then Right(opt("SECRET_KEY")) else required("SECRET_KEY").map(Some(_)))
        .flatMap(_.traverse(sbirds.auth.SecretBox.checkSecret(_, "SECRET_KEY")))
      skawau <- (opt("SKAWAU_URL"), opt("SKAWAU_CLIENT_ID"), opt("SKAWAU_CLIENT_SECRET")) match {
        case (Some(u), Some(id), Some(sec)) =>
          // 録画中の一時ファイルの置き場所. 本番では OS の一時ディレクトリ（ほかの利用者も書ける）を使わない
          val dir = opt("RECORDING_DIR") match {
            case Some(d) => Right(d)
            case None if devLogin =>
              Right(java.nio.file.Paths.get(sys.props("java.io.tmpdir"), "skaka-recordings").toString)
            case None => Left("skawau と連携するときは RECORDING_DIR（録画中の一時ファイルの置き場所）を設定してください")
          }
          dir.map(d =>
            Some(SkawauConfig(
              u.stripSuffix("/"),
              opt("SKAWAU_INTERNAL_URL").getOrElse(u).stripSuffix("/"),
              id,
              sec,
              d,
              int("RECORDING_MAX_MB").getOrElse(8192).toLong * 1024 * 1024
            ))
          )
        case (None, None, None) => Right(None)
        case _ => Left("skawau と連携するときは SKAWAU_URL・SKAWAU_CLIENT_ID・SKAWAU_CLIENT_SECRET を設定してください")
      }
      // チャット・文字起こし・議事録の保存の期限（skaka.db.RetentionPolicy）
      chatDays <- retentionDays("CHAT_RETENTION_DAYS")
      transcriptDays <- retentionDays("TRANSCRIPT_RETENTION_DAYS")
      minutesDays <- retentionDays("MINUTES_RETENTION_DAYS")
    } yield AppConfig(
      port = int("HTTP_PORT").getOrElse(8080),
      bindHost = bind,
      db = DbConfig(dbUrl, dbUser, dbPass, int("DATABASE_POOL_SIZE").getOrElse(10)),
      oidc = oidc,
      api = ApiConfig(
        cookieSecure = pub.startsWith("https://"),
        publicUrl = pub,
        sessionTtl = int("SESSION_DAYS").getOrElse(14).days,
        devLogin = devLogin,
        ice = ice,
        oauthClients = clients,
        rateLimit = rate
      ),
      staticDir = opt("STATIC_DIR"),
      skuakaUrl = opt("SKUAKA_URL").map(_.stripSuffix("/")),
      secretKey = secretKey,
      secretKeyPrevious = sbirds.auth.SecretBox.previous(opt("SECRET_KEY_PREVIOUS")),
      skawau = skawau,
      whisper = opt("WHISPER_URL").map(u =>
        WhisperConfig(
          u.stripSuffix("/"),
          opt("WHISPER_MODEL").getOrElse("whisper-1"),
          opt("WHISPER_LANGUAGE").getOrElse("ja"),
          opt("WHISPER_API_KEY"),
          int("WHISPER_CONCURRENCY").getOrElse(2).max(1).min(32),
          opt("WHISPER_PROMPT")
        )
      ),
      skakapo = opt("SKAKAPO_URL").map(u =>
        SkakapoConfig(
          u.stripSuffix("/"),
          opt("SKAKAPO_INTERNAL_URL").getOrElse(u).stripSuffix("/"),
          opt("SKAKAPO_REQUEST_TYPE").getOrElse("other")
        )
      ),
      retention = skaka.db.RetentionPolicy(chatDays, transcriptDays, minutesDays)
    )).left.map(new IllegalArgumentException(_))
  )
}
