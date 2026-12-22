package skaka.app

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import doobie.implicits.*
import org.http4s.*
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import sbirds.http.ServerTls.buildWithTls
import skaka.api.*
import sbirds.auth.{Crypto, IdpDirectory, OidcClient, OidcConfig}
import skaka.auth.SecretBox
import skaka.db.*
import sbirds.observe.{HttpClientTelemetry, HttpTelemetry, Metrics, RumRoutes, Telemetry}
import sbirds.http.{AvatarSync, Errors, Health, Spa, UserEventRoutes, UserReconciler}
import skaka.core.ErrorCode

import scala.concurrent.duration.*

final case class AppConfig(port: Int,
                           bindHost: com.comcast.ip4s.Host,
                           db: DbConfig,
                           oidc: Option[OidcConfig],
                           api: ApiConfig,
                           staticDir: Option[String],
                           skuakaUrl: Option[String],
                           secretKey: Option[String],
                           secretKeyPrevious: List[String],
                           skawau: Option[SkawauConfig],
                           whisper: Option[WhisperConfig] = None,
                           skakapo: Option[SkakapoConfig] = None,
                           retention: RetentionPolicy = RetentionPolicy())

object Main extends IOApp.Simple {

  // ログにトレースの ID・操作したユーザーを載せるため、IOLocal の文脈を Java のライブラリから見えるようにする
  // （IORuntime を作る前に設定する必要がある. オブジェクトの初期化は main より先に動く）
  Telemetry.prepare()

  private val version =
    Option(getClass.getPackage.getImplementationVersion).orElse(sys.env.get("APP_VERSION")).getOrElse("dev")

  private given org.typelevel.log4cats.LoggerFactory[IO] = org.typelevel.log4cats.slf4j.Slf4jFactory.create[IO]

  def run: IO[Unit] =
    for {
      cfg <- Config.load
      n <- Database.migrateWithRetry(cfg.db)
      _ <- sbirds.observe.Log.println(s"[skaka] database migrated ($n migration(s) applied)")
      _ <- (for {
        _ <- Telemetry.resource("skaka", version, runtime)
        xa <- Database.transactor(cfg.db)
        _ <- gauges(xa)
        // 外への呼び出しもトレースに出す（traceparent を付けて送る）
        http <- EmberClientBuilder.default[IO].withTimeout(30.seconds).build.map(HttpClientTelemetry(_))
        // 録画を skawau へ送る（大きいので、時間で切らない）
        upload <- EmberClientBuilder.default[IO].withTimeout(
          Duration.Inf
        ).withIdleTimeInPool(30.seconds).build.map(HttpClientTelemetry(_))
        oidc <- Resource.eval(cfg.oidc.traverse(OidcClient.create(_, http)))
        users = new UserStore(xa)
        rooms = new RoomStore(xa, users)
        meetings = new MeetingStore(xa)
        // MCP の OAuth（sruru が resource を指定されて出した JWT）. リソースの URL は sruru のアプリの「MCP のリソースの URL」と同じ値
        mcpResource = cfg.api.publicUrl.stripSuffix("/") + "/mcp"
        sess = new SessionAuth(users, cfg.api, oidc.map(new sbirds.auth.McpAccessTokens(_, mcpResource)))
        _ <- Resource.eval(IO.whenA(
          oidc.isEmpty
        )(sbirds.observe.Log.println("[skaka] WARNING: OIDC が未設定です。開発用のログイン（DEV_LOGIN）を使います。本番では使わないでください")))
        box <- Resource.eval(cfg.secretKey match {
          case Some(k) => IO.pure(new SecretBox(k, cfg.secretKeyPrevious))
          // 開発用のログインのときだけ（Config で、それ以外は必須にしている）
          case None => sbirds.observe.Log.println(
              "[skaka] WARNING: SECRET_KEY が未設定です。skuaka・skawau・skakapo のトークンは再起動すると読めなくなります"
            ) *>
              IO(new SecretBox(Crypto.randomToken(32)))
        })
        ended <- Resource.eval(IO.realTimeInstant.flatMap(meetings.endAll))
        _ <- Resource.eval(IO.whenA(
          ended > 0
        )(sbirds.observe.Log.println(s"[skaka] closed $ended meeting(s) left open by the previous run")))
        _ <- Resource.eval(cfg.api.ice.warning.traverse_(w => sbirds.observe.Log.println(s"[skaka] WARNING: $w")))
        skuaka = cfg.skuakaUrl.map(SkuakaClient(_, http))
        links = new LinkStore(xa)
        pushStore = new sbirds.push.PushStore(xa, cfg.secretKey.map(_ => box.lib))
        push <- Resource.eval(sbirds.push.PushService.create(pushStore, http, cfg.api.publicUrl, "skaka"))
        notices = Notices(push, users, links, skuaka, box)
        hub <- Hub.resource(rooms, meetings, notices, cfg.api.ice, cfg.whisper.isDefined, users.activeIds)
        // 文字起こし（自前の Whisper）. 音声を送ってから文字が返るまで待つ（長い音声でも切れないよう長めに）
        // 使い回す接続は短めに捨てる（Whisper のサーバーが先に切っていると送れないため）
        sttHttp <- EmberClientBuilder.default[IO].withTimeout(
          2.minutes
        ).withIdleTimeInPool(3.seconds).build.map(HttpClientTelemetry(_))
        stt <- Resource.eval(cfg.whisper.traverse(WhisperClient.create(_, sttHttp)))
        _ <- Resource.eval(cfg.whisper.traverse_(w =>
          sbirds.observe.Log.println(s"[skaka] whisper: ${w.url} (model ${w.model}, ${w.language})")
        ))
        _ <- hubGauges(hub)
        recs = new RecordingStore(xa)
        sklinks = new SkawauStore(xa)
        // skawau にファイルを置く（録画・議事録）
        skFiles =
          cfg.skawau.map(c =>
            new SkawauFiles(
              new SkawauClient(c, http, upload),
              sklinks,
              box,
              recs.participantEmails,
              uid =>
                users.find(uid).map(_.fold(sbirds.http.TimeZones.DefaultZone)(u =>
                  sbirds.http.TimeZones.of(u.timezone)
                ))
            )
          )
        recorder <- skFiles.traverse(f => Recorder.resource(recs, sklinks, f, hub, notices))
        // 議事録（skakapo）. 利用者の skakapo の API トークンで依頼を作る
        minutes <- cfg.skakapo.traverse { c =>
          val api = new TokenApi("skakapo", "SKAKAPO_URL", c.url, c.internalUrl, "skakapo_", http)
          MinutesService.resource(
            new MinutesStore(xa),
            meetings,
            new TokenLinks(Some(api), new LinkStore(xa, "skakapo_link"), box, sess, "skakapo"),
            c,
            skFiles,
            cfg.api.publicUrl
          )
        }
        _ <- Resource.eval(cfg.skawau.traverse_(c =>
          sbirds.observe.Log.println(s"[skaka] skawau: ${c.url} (recordings in ${c.dir})")
        ))
        // OIDC の設定の誤り（issuer の URL など）は起動時に知らせる（IdP が止まっていても起動はする）
        _ <- Resource.eval(oidc.traverse_(_.discover.attempt.flatMap {
          case Right(m) => sbirds.observe.Log.println(s"[skaka] OIDC: ${m.issuer}")
          case Left(e) => Errors.report(ErrorCode.OidcDiscoveryFailed, e.getMessage)
        }))
        // 定期処理を複数台のうち1ノードだけで動かすリース（ノードの名前は NODE_ID か、ホスト名と乱数）
        lock = new JobLock(xa, sbirds.http.Env.nodeId)
        _ <- purgeLoop(users, lock).background
        // 保存の期限を過ぎたチャット・文字起こし・議事録を消す（期限を設定したときだけ）
        _ <- retentionLoop(new RetentionStore(xa), cfg.retention, lock).background
        // 連携のトークンを今の鍵の v2 に書き直す（JobLock で 1 台だけ. SECRET_KEY が無い開発用の仮の鍵では、どれも開けないので動かさない）
        _ <-
          cfg.secretKey.traverse_(_ => sbirds.http.SecretRewrap.run(xa, lock, box.lib)(TokenLinks.columns)).background
        // IdP（sruru）で使えなくなった利用者を止める（知らせの受け口と、1 日 1 回の照らし合わせ. OIDC を使うときだけ）
        idpEvents = new IdpUserEvents(users, hub)
        directory = new IdpDirectory(http, cfg.oidc)
        // アイコンの sruru との連携の設定を定期的に読む（OIDC なしなら常に無効）
        avatarSync = new AvatarSync(directory)
        _ <- avatarSync.poll()().background
        _ <- UserReconciler.optional(oidc, http, lock, idpEvents)(users.oidcSubs).background
        // 保存した skawau のトークンが、連携を始めた利用者のものかを確かめる（別のアカウントで許可されたものを消す）
        _ <- skFiles.traverse_(f => SkawauRoutes.accountCheck(f.client, sklinks, box, lock)).background
        app = health(xa) <+> UserEventRoutes.optional(oidc, idpEvents) <+>
          ApiRoutes(ApiRoutes.Deps(
            oidc,
            users,
            rooms,
            meetings,
            links,
            hub,
            skuaka,
            box,
            sess,
            cfg.api,
            recs,
            sklinks,
            new OAuthStore(xa),
            directory,
            recorder,
            stt,
            minutes,
            cfg.oidc.map(o =>
              sbirds.mcp.McpServer.OAuthResource(mcpResource, o.issuer, List("skaka:read", "skaka:write"))
            ),
            avatarSync
          )) <+> RumRoutes.routes <+> new PushRoutes(pushStore, push, sess).routes
        // ログイン・OAuth の認可は IP ごとに回数を制限する（本文の上限・ヘッダーの内側）
        limited = RateLimit(app, cfg.api.rateLimit)
        all = Guard(cfg.staticDir.fold(limited)(d => limited <+> spa(d, sess.appNames)))
        // 会議の WebSocket（/ws）は接続の数（skaka.ws.connections）で見るので、スパンにはしない
        traced <- HttpTelemetry.middleware(List("/api", "/auth", "/oauth", "/mcp"))
        _ <- EmberServerBuilder.default[IO]
          .withHost(cfg.bindHost)
          .withPort(Port.fromInt(cfg.port).getOrElse(port"8080"))
          .withShutdownTimeout(5.seconds)
          // 会議のやり取りの1つのメッセージの上限（大きなフレームでメモリを使い切らせない）
          .withMaxWebSocketMessageSize(SignalRoutes.MaxFrame)
          .withHttpWebSocketApp(ws =>
            traced(Errors.handle((SignalRoutes(hub, ws) <+> all).orNotFound, ErrorCode.Unexpected))
          )
          // HTTP_TLS_CERT_FILE・HTTP_TLS_KEY_FILE があれば TLS で待ち受ける（sbirds-lib の ServerTls. 無ければ build と同じ）
          .buildWithTls
        _ <- Resource.eval(sbirds.observe.Log.println(s"[skaka] listening on :${cfg.port} (${cfg.api.publicUrl})"))
      } yield ()).useForever
    } yield ()

  /** DB から定期的に読むメトリクス（skorimako のダッシュボード・アラート用）. */
  private def gauges(xa: doobie.Transactor[IO]): Resource[IO, Unit] = {
    def q(sqlText: doobie.Fragment): IO[Long] = sqlText.query[Long].unique.transact(xa)
    List(
      Metrics.gauge("skaka.users.total", "有効なユーザーの数")(q(sql"select count(*) from app_user where not disabled")),
      Metrics.gauge(
        "skaka.users.active_24h",
        "24時間以内にログインしたユーザーの数"
      )(q(sql"select count(*) from app_user where last_login_at > now() - interval '24 hours'")),
      Metrics.gauge(
        "skaka.sessions.active",
        "有効なセッションの数"
      )(q(sql"select count(*) from session where expires_at > now()")),
      Metrics.gauge("skaka.rooms.total", "会議室の数")(q(sql"select count(*) from room")),
      Metrics.gauge(
        "skaka.meetings.last_24h",
        "24時間以内に開かれた会議の数"
      )(q(sql"select count(*) from meeting where started_at > now() - interval '24 hours'")),
      Metrics.gauge(
        "skaka.recordings.pending",
        "録画中・保存中の録画の数"
      )(q(sql"select count(*) from recording where status in ('recording', 'saving')")),
      Metrics.gauge(
        "skaka.recordings.failed",
        "保存できなかった録画の数"
      )(q(sql"select count(*) from recording where status = 'failed'"))
    ).sequence_
  }

  /** 会議中の数（このノードのメモリ上. 15秒ごと）: 会議中の会議室・会議に入っている人・待機室の人. */
  private def hubGauges(hub: Hub): Resource[IO, Unit] =
    List(
      Metrics.gauge("skaka.rooms.open", "会議中の会議室の数", 15.seconds)(hub.stats.map(_._1)),
      Metrics.gauge("skaka.participants.current", "会議に入っている人の数", 15.seconds)(hub.stats.map(_._2)),
      Metrics.gauge("skaka.lobby.waiting", "待機室で待っている人の数", 15.seconds)(hub.stats.map(_._3))
    ).sequence_

  private def health(xa: doobie.Transactor[IO]): HttpRoutes[IO] =
    Health.routes(Database.ping(xa), "ok", e => Errors.report(ErrorCode.HealthCheckFailed, e.toString, e))

  /** 期限の切れたセッション・ログイン途中の状態を消す（1時間ごと. 複数台の構成では1ノードだけが動く）. */
  private def purgeLoop(users: UserStore, lock: JobLock): IO[Unit] =
    Periodic.run(1.minute, 1.hour, ErrorCode.PurgeFailed)(lock.exclusive("purge", 50.minutes)(
      IO.realTimeInstant.flatMap(users.purgeExpired).void
    )).void

  /**
   * 保存の期限を過ぎた会議の記録を消す（全ノードを通して 1 日 1 回. 1 時間ごとに見て、止まったノードの分はほかのノードが引き継ぐ）.
   * 期限を1つも設定していなければ動かさない. 消した件数はログに出す.
   */
  private def retentionLoop(store: RetentionStore, policy: RetentionPolicy, lock: JobLock): IO[Unit] =
    if !policy.enabled then IO.unit
    else
      sbirds.observe.Log.println(
        s"[skaka] retention: chat ${days(policy.chatDays)}, transcript ${days(policy.transcriptDays)}, minutes ${days(policy.minutesDays)}"
      ) *>
        Periodic.run(5.minutes, 1.hour, ErrorCode.RetentionFailed)(lock.once("retention", 1.day)(
          IO.realTimeInstant.flatMap(store.purge(policy, _)).flatMap(r =>
            sbirds.observe.Log.println(
              s"[skaka] retention: deleted ${r.chat} chat message(s), ${r.transcript} transcript line(s), ${r.minutes} minutes"
            )
          )
        )).void

  private def days(d: Option[Int]): String = d.fold("keep")(n => s"$n day(s)")

  /** ビルド済みの画面の配信. 存在しないパスは index.html（SPA）. */
  private def spa(dir: String, names: Request[IO] => IO[Map[String, String]]): HttpRoutes[IO] =
    Spa.routes(
      dir,
      Spa.firstSegment("api", "auth", "oauth", "ws", "mcp", "healthz"),
      notFound = Errors.respond(ErrorCode.PageNotFound),
      appNames = names
    )
}
