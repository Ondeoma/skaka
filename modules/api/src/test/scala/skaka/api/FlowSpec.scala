package skaka.api

import sbirds.db.*
import cats.effect.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.headers.{Authorization, Cookie, Location}
import org.http4s.implicits.*
import org.typelevel.ci.CIString
import sbirds.auth.{OidcClient, OidcConfig}
import skaka.auth.SecretBox
import skaka.core.ErrorCode
import skaka.db.*
import sbirds.devidp.DevIdp
import skaka.shared.*

import java.util.UUID
import scala.concurrent.duration.*

/**
 * OIDC のログインから会議室・会議・MCP・skuaka との連携までを、開発用の IdP（DevIdp）・偽の skuaka・本物の DB（skaka_test）で通しで確かめる.
 * DB は docker-compose.dev.yml（:54350）. TEST_DATABASE_URL で変えられる.
 */
class FlowSpec extends munit.CatsEffectSuite {

  private val dbCfg = DbConfig(
    sys.env.getOrElse("TEST_DATABASE_URL", "jdbc:postgresql://localhost:54350/skaka_test"),
    "skaka",
    "skaka",
    4
  )
  private val issuer = "http://localhost:9999"
  private val apiCfg = ApiConfig(
    cookieSecure = false,
    publicUrl = "http://localhost:8096",
    ice = IceConfig(turnUrls = List("turn:turn.example.com:3478"), turnSecret = Some("turn-secret")),
    oauthClients = List(OAuthClient(
      "skuaka",
      "skuaka-test-secret-0123456789",
      "http://skuaka.test/api/integrations/skaka/callback",
      "skuaka",
      List("read", "write")
    ))
  )

  final case class App(idp: HttpApp[IO],
                       app: HttpApp[IO],
                       hub: Hub,
                       skuaka: FakeSkuaka,
                       skawau: FakeSkawau,
                       recorder: Recorder,
                       skakapo: FakeSkakapo)

  /** IdP・偽の skuaka・アプリ（ルート）を用意する. DB はまっさらにする. */
  /** テストの SECRET_KEY（32 文字以上）. */
  private val TestKey = "skaka-test-secret-key-0123456789-abcdef"

  /** 前の形（12 バイトの IV + 暗号文の生のバイト列. 鍵は SHA-256(SECRET_KEY)、AAD なし）を作る（書き直しの確かめ用）. */
  private def legacy(plain: String): Array[Byte] = {
    val key = java.security.MessageDigest.getInstance("SHA-256").digest(TestKey.getBytes("UTF-8"))
    val iv = new Array[Byte](12)
    new java.security.SecureRandom().nextBytes(iv)
    val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
    c.init(
      javax.crypto.Cipher.ENCRYPT_MODE,
      new javax.crypto.spec.SecretKeySpec(key, "AES"),
      new javax.crypto.spec.GCMParameterSpec(128, iv)
    )
    iv ++ c.doFinal(plain.getBytes("UTF-8"))
  }

  private val fixture = ResourceSuiteLocalFixture(
    "app",
    for {
      _ <- Resource.eval(IO.blocking {
        val c = java.sql.DriverManager.getConnection(dbCfg.url, dbCfg.user, dbCfg.password)
        try c.createStatement().execute("drop schema public cascade; create schema public")
        finally c.close()
      })
      _ <- Resource.eval(Database.migrate(dbCfg))
      xa <- Database.transactor(dbCfg)
      idp <- Resource.eval(DevIdp.create(issuer, "skaka", "skaka-test-secret-0123456789"))
      oidc <- Resource.eval(OidcClient.create(
        OidcConfig(issuer, "skaka", "skaka-test-secret-0123456789", "http://localhost:8096/auth/callback"),
        Client.fromHttpApp(idp.routes.orNotFound)
      ))
      users = new UserStore(xa)
      rooms = new RoomStore(xa, users)
      meetings = new MeetingStore(xa)
      hub <- Hub.resource(rooms, meetings, ice = apiCfg.ice, transcription = true)
      fake <- Resource.eval(FakeSkuaka.create)
      fsw <- Resource.eval(FakeSkawau.create)
      dir <- Resource.make(IO.blocking(java.nio.file.Files.createTempDirectory("skaka-rec")))(d =>
        IO.blocking { d.toFile.listFiles().foreach(_.delete()); d.toFile.delete() }.void
      )
      box = new SecretBox(TestKey)
      recs = new RecordingStore(xa)
      links = new SkawauStore(xa)
      swc = Client.fromHttpApp(fsw.routes.orNotFound)
      files = new SkawauFiles(
        new SkawauClient(
          SkawauConfig(
            "http://skawau.test",
            "http://skawau.test",
            "skaka",
            "skaka-secret-0123456789",
            dir.toString,
            1024 * 1024
          ),
          swc,
          swc
        ),
        links,
        box,
        recs.participantEmails
      )
      rec <- Recorder.resource(recs, links, files, hub)
      fkp <- Resource.eval(FakeSkakapo.create)
      kpApi = new TokenApi(
        "skakapo",
        "SKAKAPO_URL",
        "http://skakapo.test",
        "http://skakapo.test",
        "skakapo_",
        Client.fromHttpApp(fkp.routes.orNotFound)
      )
      mins <- MinutesService.resource(
        new MinutesStore(xa),
        meetings,
        new TokenLinks(
          Some(kpApi),
          new LinkStore(xa, "skakapo_link"),
          box,
          new SessionAuth(users, apiCfg),
          "skakapo"
        ),
        SkakapoConfig("http://skakapo.test", "http://skakapo.test"),
        Some(files),
        apiCfg.publicUrl,
        interval = 20.millis
      )
    } yield {
      val sk = SkuakaClient("http://skuaka.test", Client.fromHttpApp(fake.routes.orNotFound))
      val app = ApiRoutes(ApiRoutes.Deps(
        Some(oidc),
        users,
        rooms,
        meetings,
        new LinkStore(xa),
        hub,
        Some(sk),
        box,
        new SessionAuth(users, apiCfg),
        apiCfg,
        recs,
        links,
        new OAuthStore(xa),
        sbirds.auth.IdpDirectory.none,
        Some(rec),
        Some(FakeStt),
        Some(mins)
      )).orNotFound
      App(idp.routes.orNotFound, app, hub, fake, fsw, rec, fkp)
    }
  )

  override def munitFixtures = List(fixture)

  private def location(r: Response[IO]): Uri =
    r.headers.get[Location].map(_.uri).getOrElse(fail(s"no Location (${r.status})"))

  /** IdP でログインして、セッションの Cookie を受け取る. */
  private def login(name: String, email: String): IO[String] = {
    val f = fixture()
    for {
      r1 <- f.app.run(Request[IO](Method.GET, uri"/auth/login?returnTo=/r/abc"))
      _ = assertEquals(r1.status, Status.Found)
      auth = location(r1)
      _ = assertEquals(auth.params.get("code_challenge_method"), Some("S256"))
      form =
        UrlForm(List("client_id", "redirect_uri", "state", "nonce", "code_challenge").map(k => k -> auth.params(k)) ++
          List("name" -> name, "email" -> email)*)
      r2 <- f.idp.run(Request[IO](Method.POST, uri"/authorize").withEntity(form))
      cb = location(r2)
      // ログインを始めたブラウザの Cookie がなければ断る（他人のログインを踏ませる攻撃を防ぐ）
      r0 <- f.app.run(Request[IO](Method.GET, Uri(path = cb.path, query = cb.query)))
      _ = assertEquals(r0.status, Status.BadRequest, "callback without the login cookie")
      back = Request[IO](Method.GET, Uri(path = cb.path, query = cb.query))
      r3 <- f.app.run(r1.cookies.foldLeft(back)((q, c) => q.addCookie(c.name, c.content)))
      _ = assertEquals(r3.status, Status.Found, "callback")
      _ = assertEquals(location(r3).renderString, "/r/abc")
    } yield r3.cookies.find(_.name == "skaka_session").map(_.content).getOrElse(fail("no session cookie"))
  }

  test("callback: IdP の error・error_description の文言は画面に出さない（固定の文言だけ）") {
    val f = fixture()
    f.app.run(Request[IO](
      Method.GET,
      uri"/auth/callback".withQueryParams(
        Map("error" -> "access_denied_XYZ", "error_description" -> "管理者に 03-0000-0000 へ電話してください", "state" -> "s")
      )
    )).flatMap { r =>
      assertEquals(r.status, Status.Unauthorized)
      r.bodyText.compile.string.map { html =>
        assert(
          html.contains(skaka.core.ErrorCode.IdpRefused.message) && html.contains(skaka.core.ErrorCode.IdpRefused.code),
          html
        )
        assert(!html.contains("access_denied_XYZ") && !html.contains("03-0000-0000"), html)
      }
    }
  }

  /** token は Cookie のセッション（Bearer で始まれば API トークン）. None ならログインしていない（画面からの要求）. */
  private def call(token: Option[String], m: Method, path: String, body: Option[Json] = None): IO[Response[IO]] = {
    val base0 = Request[IO](m, Uri.unsafeFromString(path))
    val base = token match {
      case Some(t) if t.startsWith("skaka_") => base0.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, t)))
      case Some(t) => base0.putHeaders(Cookie(RequestCookie("skaka_session", t)), Header.Raw(CIString("X-Skaka"), "1"))
      case None => base0.putHeaders(Header.Raw(CIString("X-Skaka"), "1"))
    }
    fixture().app.run(body.fold(base)(base.withEntity(_)))
  }

  private def call(token: String, m: Method, path: String): IO[Response[IO]] = call(Some(token), m, path)
  private def call(token: String, m: Method, path: String, body: Json): IO[Response[IO]] =
    call(Some(token), m, path, Some(body))

  private def json[A: io.circe.Decoder](r: Response[IO]): IO[A] =
    if r.status.isSuccess then r.as[A] else r.bodyText.compile.string.flatMap(t => IO(fail(s"${r.status}: $t")))

  /** 切符で接続し、届いたメッセージを読むための小道具. */
  private final class Conn(val hc: Hub.Conn) {
    val id: String = hc.id
    private val q = hc.queue

    /** 条件に合うメッセージが届くまで読む（それまでのものは捨てる）. */
    def await[A](pf: PartialFunction[ServerMsg, A]): IO[A] =
      q.take.flatMap {
        case Some(m) if pf.isDefinedAt(m) => IO.pure(pf(m))
        case Some(_) => await(pf)
        case None => IO.raiseError(new AssertionError("切断された"))
      }.timeout(3.seconds)
    def closed: IO[String] = await { case ServerMsg.Closed(r) => r }
  }

  private def connect(ticket: String): IO[Conn] =
    fixture().hub.connect(ticket).map(_.getOrElse(fail("切符が使えない"))).map(Conn(_))

  private def join(token: Option[String], code: String, guest: Option[String] = None): IO[JoinDto] =
    call(token, Method.POST, s"/api/rooms/$code/join", Some(JoinReq(guest).asJson)).flatMap(json[JoinDto])

  test("OIDC でログインすると自分の会議室ができる. ログアウトで IdP からもログアウトする") {
    for {
      t <- login("山田 太郎", "yamada@example.com")
      rs <- call(t, Method.GET, "/api/rooms").flatMap(json[List[RoomDto]])
      _ = assertEquals(rs.map(r => (r.name, r.personal, r.isOwner)), List(("山田 太郎 の会議室", true, true)))
      _ = assert(RoomCode.valid(rs.head.code), rs.head.code)
      out <- call(t, Method.POST, "/auth/logout").flatMap(json[Json])
      url = out.hcursor.get[String]("redirect").getOrElse("")
      // ID トークンは持っていないので、id_token_hint は渡さず client_id で知らせる
      _ = assert(url.startsWith(s"$issuer/logout?") && url.contains("client_id=skaka"), url)
      _ = assert(!url.contains("id_token_hint"), url)
      gone <- call(t, Method.GET, "/api/me")
      _ = assertEquals(gone.status, Status.Unauthorized)
    } yield ()
  }

  test("セッションには ID トークンを持たず、要る項目だけを持つ. 前の版が持った ID トークンからもアプリの一覧を読む") {
    val stored = (t: String) =>
      Database.transactor(dbCfg).use(xa =>
        sql"select sso_claims from session where token_hash = ${sbirds.auth.Crypto.sha256(t)}".query[Option[String]]
          .unique.transact(xa)
      )
    val b64 = (s: String) => java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(s.getBytes("UTF-8"))
    for {
      t <- login("項目 花子", "hanako@example.com")
      s <- stored(t)
      keys = s.flatMap(io.circe.parser.parse(_).toOption).flatMap(_.asObject).map(_.keys.toSet).getOrElse(fail(s"$s"))
      _ = assert(keys.subsetOf(sbirds.auth.AppNames.StoredClaims.toSet), keys)
      _ = assert(Set("iss", "aud", "sub").subsetOf(keys), keys)
      me <- call(t, Method.GET, "/api/me").flatMap(json[MeDto])
      _ = assertEquals(me.appNames.get("_sso:iss"), Some(issuer))
      // 前の版（ID トークンそのもの）の値
      old = Json.obj("iss" -> issuer.asJson, "sub" -> "x".asJson, "sbirds_apps" -> Json.obj("stui" -> "チャット".asJson))
      _ <- Database.transactor(dbCfg).use(xa =>
        sql"""update session set sso_claims = ${b64("""{"alg":"none"}""") + "." + b64(old.noSpaces) + ".sig"}
              where token_hash = ${sbirds.auth.Crypto.sha256(t)}""".update.run.transact(xa)
      )
      me2 <- call(t, Method.GET, "/api/me").flatMap(json[MeDto])
      _ = assertEquals(me2.appNames.get("stui"), Some("チャット"))
    } yield ()
  }

  test("IdP の利用者を先に登録すると招待の候補に出て、ログインしたときに同じ利用者になる") {
    val sub = s"test:${UUID.randomUUID()}"
    val name = s"先に登録${UUID.randomUUID().toString.take(8)}"
    Database.transactor(dbCfg).use { xa =>
      val users = new UserStore(xa)
      for {
        _ <- users.preRegister(sub, name, Some("pre@example.com"))
        _ <- users.preRegister(sub, "別の名前", None) // すでにあれば何もしない
        found <- users.search(name, 20)
        _ = assertEquals(found.map(_.name), List(name))
        u <- users.upsert(sub, name, Some("pre@example.com"), None)
        _ = assertEquals(u.id, found.head.id)
      } yield ()
    }
  }

  test("アイコンの sruru との連携: 連携中は保存したアイコンでなく IdP のアイコンを出し、やめると元に戻る") {
    val picture = "https://sruru.test/avatars/1"
    Database.transactor(dbCfg).use { xa =>
      val users = new UserStore(xa)
      def get(id: UUID) = users.find(id).map(_.getOrElse(fail("利用者がいない")))
      (for {
        u <- users.upsert(s"test:${UUID.randomUUID()}", "連携 太郎", None, Some(picture))
        _ <- users.saveAvatar(u.id, "image/png", Array[Byte](1, 2, 3))
        local <- get(u.id)
        _ = assert(local.avatarUrl.exists(_.startsWith(s"/api/users/${u.id}/avatar?v=")), local.avatarUrl)
        _ = assert(local.avatarUploaded && !local.me.avatarSynced)
        _ <- IO(IdpAvatar.set(true))
        on <- get(u.id)
        _ = assertEquals(on.avatarUrl, Some(picture))
        _ = assert(!on.avatarUploaded && on.me.avatarSynced)
        listed <- users.search("連携 太郎", 20)
        _ = assertEquals(listed.find(_.id == u.id).flatMap(_.avatarUrl), Some(picture))
        // sruru に送ったあとは、版を付けた IdP の URL になる（保存したアイコンはそのまま）
        _ <- users.bustIdpAvatar(u.id, java.time.Instant.ofEpochSecond(100))
        busted <- get(u.id)
        _ = assertEquals(busted.avatarUrl, Some(s"$picture?v=100"))
        _ <- IO(IdpAvatar.set(false))
        off <- get(u.id)
        _ = assertEquals(off.avatarUrl, local.avatarUrl)
        _ = assert(off.avatarUploaded && !off.me.avatarSynced)
      } yield ()).guarantee(IO(IdpAvatar.set(false)))
    }
  }

  test("会議室: 作成・変更は持ち主だけ・自分の会議室は削除できない・X-Skaka のない更新は断る") {
    val f = fixture()
    for {
      a <- login("鈴木", "suzuki@example.com")
      b <- login("田中", "tanaka@example.com")
      bad <- call(a, Method.POST, "/api/rooms", RoomReq("  ").asJson)
      _ = assertEquals(bad.status, Status.BadRequest)
      r <- call(a, Method.POST, "/api/rooms", Json.obj("name" -> "定例".asJson)).flatMap(json[RoomDto])
      _ = assertEquals((r.guestAccess, r.lobby, r.url), (false, false, s"http://localhost:8096/r/${r.code}"))
      // コードは URL・大文字・ハイフンなしでも
      got <- call(b, Method.GET, s"/api/rooms/${r.code.toUpperCase.replace("-", "")}").flatMap(json[RoomDto])
      _ = assertEquals((got.id, got.isOwner), (r.id, false))
      nb <- call(b, Method.PUT, s"/api/rooms/${r.code}", RoomReq("乗っ取り").asJson)
      _ = assertEquals(nb.status, Status.Forbidden)
      up <- call(
        a,
        Method.PUT,
        s"/api/rooms/${r.code}",
        RoomReq("定例（変更）", "毎週", guestAccess = true, lobby = true).asJson
      ).flatMap(json[RoomDto])
      _ = assertEquals((up.name, up.guestAccess, up.lobby), ("定例（変更）", true, true))
      csrf <- f.app.run(Request[IO](
        Method.DELETE,
        Uri.unsafeFromString(s"/api/rooms/${r.code}")
      ).putHeaders(Cookie(RequestCookie("skaka_session", a))))
      _ = assertEquals(csrf.status, Status.Forbidden)
      personal <- call(a, Method.GET, "/api/rooms").flatMap(json[List[RoomDto]]).map(_.find(_.personal).get)
      np <- call(a, Method.DELETE, s"/api/rooms/${personal.code}")
      _ = assertEquals(np.status, Status.BadRequest)
      del <- call(a, Method.DELETE, s"/api/rooms/${r.code}")
      _ = assertEquals(del.status, Status.NoContent)
      nf <- call(a, Method.GET, s"/api/rooms/${r.code}")
      _ = assertEquals(nf.status, Status.NotFound)
    } yield ()
  }

  test("会議: 入る・シグナリングの中継・チャット・ゲストの待機室・ロック・履歴") {
    for {
      a <- login("主催 花子", "host@example.com")
      b <- login("参加 次郎", "member@example.com")
      r <- call(a, Method.POST, "/api/rooms", RoomReq("週次", guestAccess = true).asJson).flatMap(json[RoomDto])
      // 入る前の画面はゲストにも見える（ゲスト可の会議室だけ）
      en <- call(None, Method.GET, s"/api/rooms/${r.code}/entry").flatMap(json[RoomEntryDto])
      _ = assertEquals((en.name, en.me, en.guestAccess), ("週次", None, true))
      // ログインしていない人には、持ち主のメールアドレスを見せない
      _ = assertEquals((en.owner.name, en.owner.email), ("主催 花子", None))
      // ICE サーバー（一時的な TURN の認証情報. 既定では外部の公開 STUN は渡さない）は、入室が決まったとき（Welcome）に渡す
      ja <- join(Some(a), r.code)
      ca <- connect(ja.ticket)
      me <- ca.await { case ServerMsg.Welcome(self, peers, _, _, _, _, _, ice) => (self, peers, ice) }
      _ = assertEquals((me._1.host, me._2), (true, Nil))
      _ = assertEquals(me._3.size, 1)
      _ = assert(me._3(0).username.exists(_.endsWith(s":${me._1.userId.get}")) && me._3(0).credential.nonEmpty)
      // 切符は1回だけ
      again <- fixture().hub.connect(ja.ticket)
      _ = assertEquals(again, None)
      cb <- join(Some(b), r.code).flatMap(j => connect(j.ticket))
      wb <- cb.await { case ServerMsg.Welcome(self, peers, _, _, _, _, _, _) => (self, peers) }
      _ = assertEquals((wb._1.host, wb._2.map(_.name)), (false, List("主催 花子")))
      jn <- ca.await { case ServerMsg.Joined(p) => p }
      _ = assertEquals(jn.name, "参加 次郎")
      // SDP の中継
      _ <- fixture().hub.receive(
        cb.id,
        ClientMsg.Signal(ca.id, Json.obj("description" -> Json.obj("type" -> "offer".asJson)))
      )
      sg <- ca.await { case ServerMsg.Signal(from, d) => (from, d) }
      _ = assertEquals(sg._1, cb.id)
      // チャット（全員宛は履歴に残る）・参加者でない人は主催者の操作ができない
      _ <- fixture().hub.receive(cb.id, ClientMsg.Chat("  こんにちは  "))
      ch <- ca.await { case ServerMsg.Chat(m) => m }
      _ = assertEquals((ch.text, ch.name), ("こんにちは", "参加 次郎"))
      _ <- fixture().hub.receive(cb.id, ClientMsg.Lock(true))
      er <- cb.await { case ServerMsg.Error(m, _) => m }
      _ = assert(er.contains("主催者"))
      // ゲスト: ログインしていなければ名前が要る. 待機室で待ち、主催者が許可する
      noName <- call(None, Method.POST, s"/api/rooms/${r.code}/join", Some(JoinReq(None).asJson))
      _ = assertEquals(noName.status, Status.BadRequest)
      cg <- join(None, r.code, Some("ゲスト")).flatMap(j => connect(j.ticket))
      _ <- cg.await { case ServerMsg.Waiting(hp) => assert(hp) }
      lb <- ca.await { case ServerMsg.Lobby(ws) => ws }
      _ = assertEquals(lb.map(p => (p.name, p.guest)), List(("ゲスト", true)))
      _ <- fixture().hub.receive(ca.id, ClientMsg.Admit(cg.id))
      wg <- cg.await { case ServerMsg.Welcome(_, peers, chat, _, _, _, _, ice) => (peers, chat, ice) }
      _ = assertEquals((wg._1.size, wg._2.map(_.text)), (2, List("こんにちは")))
      // ゲストの TURN のユーザー名は接続ごと（期限は短い）
      _ = assert(wg._3.exists(_.username.exists(_.endsWith(s":guest-${cg.id}"))), wg._3)
      // ロック中は新しく入れない
      _ <- fixture().hub.receive(ca.id, ClientMsg.Lock(true))
      cl <- join(Some(b), r.code).flatMap(j => connect(j.ticket))
      rs <- cl.closed
      _ = assert(rs.contains("ロック"), rs)
      live <- call(b, Method.GET, s"/api/rooms/${r.code}/live").flatMap(json[LiveDto])
      _ = assertEquals((live.peers.size, live.locked), (3, true))
      // 主催者が全員の会議を終える → 履歴
      _ <- fixture().hub.receive(ca.id, ClientMsg.EndAll())
      _ <- cb.closed
      _ <- cg.closed
      _ <- IO.sleep(300.millis) // 履歴は裏で書く
      ms <- call(b, Method.GET, "/api/meetings").flatMap(json[List[MeetingDto]])
      _ = assertEquals(
        ms.map(m => (m.roomName, m.participants, m.messages, m.endedAt.isDefined)),
        List(("週次", 3, 1, true))
      )
      d <- call(a, Method.GET, s"/api/meetings/${ms.head.id}").flatMap(json[MeetingDetailDto])
      _ = assertEquals(d.participants.map(_.name).sorted, List("ゲスト", "主催 花子", "参加 次郎"))
      // 参加していない人には見えない
      c <- login("無関係", "other@example.com")
      no <- call(c, Method.GET, s"/api/meetings/${ms.head.id}")
      _ = assertEquals(no.status, Status.NotFound)
    } yield ()
  }

  test("ゲストを受け付けない会議室は、ログインしていない人には見せない. API トークンでは入れない") {
    for {
      a <- login("内緒", "secret@example.com")
      r <- call(a, Method.POST, "/api/rooms", RoomReq("非公開").asJson).flatMap(json[RoomDto])
      e <- call(None, Method.GET, s"/api/rooms/${r.code}/entry")
      _ = assertEquals(e.status, Status.Unauthorized)
      j <- call(None, Method.POST, s"/api/rooms/${r.code}/join", Some(JoinReq(Some("誰か")).asJson))
      _ = assertEquals(j.status, Status.Unauthorized)
      tk <- call(
        a,
        Method.POST,
        "/api/tokens",
        ApiTokenReq("t", TokenScope.Write, Some(1)).asJson
      ).flatMap(json[ApiTokenCreated])
      jt <- call(Some(tk.token), Method.POST, s"/api/rooms/${r.code}/join", Some(JoinReq(None).asJson))
      _ = assertEquals(jt.status, Status.Forbidden)
    } yield ()
  }

  private def mcp(token: String, method: String, params: Json = Json.obj()): IO[Json] =
    call(
      Some(token),
      Method.POST,
      "/mcp",
      Some(Json.obj("jsonrpc" -> "2.0".asJson, "id" -> 1.asJson, "method" -> method.asJson, "params" -> params))
    )
      .flatMap(json[Json]).map(_.hcursor.downField("result").focus.getOrElse(fail("no result")))

  private def tool(token: String, name: String, args: (String, Json)*): IO[(Boolean, String)] =
    mcp(token, "tools/call", Json.obj("name" -> name.asJson, "arguments" -> Json.obj(args*))).map { r =>
      (
        r.hcursor.get[Boolean]("isError").getOrElse(true),
        r.hcursor.downField("content").downArray.get[String]("text").getOrElse("")
      )
    }

  test("MCP: 参照のみのトークンには変更するツールを出さない. 会議室の作成・一覧") {
    for {
      a <- login("AI 使い", "ai@example.com")
      rw <- call(
        a,
        Method.POST,
        "/api/tokens",
        ApiTokenReq("rw", TokenScope.Write, None).asJson
      ).flatMap(json[ApiTokenCreated])
      ro <- call(
        a,
        Method.POST,
        "/api/tokens",
        ApiTokenReq("ro", TokenScope.Read, None).asJson
      ).flatMap(json[ApiTokenCreated])
      init <- mcp(rw.token, "initialize", Json.obj("protocolVersion" -> "2025-03-26".asJson))
      _ = assertEquals(init.hcursor.get[String]("protocolVersion"), Right("2025-03-26"))
      all <- mcp(
        rw.token,
        "tools/list"
      ).map(_.hcursor.downField("tools").as[List[Json]].toOption.get.flatMap(_.hcursor.get[String]("name").toOption))
      rdo <- mcp(
        ro.token,
        "tools/list"
      ).map(_.hcursor.downField("tools").as[List[Json]].toOption.get.flatMap(_.hcursor.get[String]("name").toOption))
      _ = assert(all.contains("create_room") && all.contains("schedule_meeting"))
      _ = assert(!rdo.contains("create_room") && rdo.contains("list_rooms"), rdo.toString)
      no <- tool(ro.token, "create_room", "name" -> "x".asJson)
      _ = assert(no._1 && no._2.contains("参照のみ"), no.toString)
      cr <- tool(rw.token, "create_room", "name" -> "AI の会議室".asJson, "guestAccess" -> true.asJson)
      _ = assert(!cr._1 && cr._2.contains("AI の会議室") && cr._2.contains("ゲスト可"), cr.toString)
      ls <- tool(ro.token, "list_rooms")
      _ = assert(ls._2.contains("AI の会議室") && ls._2.contains("自分の会議室"), ls.toString)
      // 参照のみのトークンでは REST API の更新もできない
      up <- call(Some(ro.token), Method.POST, "/api/rooms", Some(RoomReq("x").asJson))
      _ = assertEquals(up.status, Status.Forbidden)
    } yield ()
  }

  test("skuaka との連携: トークンの登録・会議の予定を立てる・予定に会議室を付ける・今後の予定") {
    val f = fixture()
    for {
      a <- login("予定 太郎", "plan@example.com")
      bad <- call(a, Method.PUT, "/api/skuaka", TokenLinkReq("skuaka_wrong").asJson)
      _ = assertEquals(bad.status, Status.BadRequest)
      ln <- call(a, Method.PUT, "/api/skuaka", TokenLinkReq(FakeSkuaka.Token).asJson).flatMap(json[TokenLinkDto])
      _ = assertEquals((ln.linked, ln.account, ln.canWrite), (true, Some("予定 太郎"), true))
      // DB には v2 で入り、平文は残らない
      enc <- Database.transactor(dbCfg).use(xa =>
        sql"select k.token_enc from skuaka_link k join app_user u on u.id = k.user_id where u.email = 'plan@example.com'"
          .query[Array[Byte]].unique.transact(xa)
      )
      _ = assert(new String(enc, "UTF-8").startsWith("v2:"))
      _ = assert(!new String(enc, "UTF-8").contains(FakeSkuaka.Token))
      // 予定を立てる: skuaka に予定（場所に会議室の URL）. 招待はメールで skuaka の人を探す
      sc <- call(
        a,
        Method.POST,
        "/api/skuaka/schedule",
        ScheduleReq(
          "設計レビュー",
          "2026-11-20T01:00:00Z",
          "2026-11-20T02:00:00Z",
          attendees = List("guest@example.com", "nobody@example.com")
        ).asJson
      ).flatMap(json[ScheduleDto])
      _ = assertEquals((sc.invited, sc.notFound), (List("guest@example.com"), List("nobody@example.com")))
      ev <- f.skuaka.events.get.map(_(sc.eventId))
      _ = assertEquals(ev.hcursor.get[String]("location"), Right(sc.room.url))
      _ = assertEquals(ev.hcursor.get[List[UUID]]("attendees"), Right(List(FakeSkuaka.Guest)))
      _ = assertEquals(sc.room.event.map(_.title), Some("設計レビュー"))
      // ほかの予定に会議室を付ける（場所の後ろに URL を足す. 2回目は同じ会議室）
      other <- f.skuaka.add("朝会", "会議室A")
      r1 <- call(a, Method.POST, s"/api/skuaka/events/$other/room").flatMap(json[RoomDto])
      loc <- f.skuaka.events.get.map(_(other).hcursor.get[String]("location").getOrElse(""))
      _ = assertEquals(loc, s"会議室A / ${r1.url}")
      r2 <- call(a, Method.POST, s"/api/skuaka/events/$other/room").flatMap(json[RoomDto])
      _ = assertEquals(r2.code, r1.code)
      up <- call(a, Method.GET, "/api/skuaka/events?from=2026-11-19&to=2026-11-26").flatMap(json[List[UpcomingDto]])
      _ = assertEquals(
        up.map(u => (u.title, u.room)).toSet[(String, Option[String])],
        Set[(String, Option[String])](("設計レビュー", Some(sc.room.code)), ("朝会", Some(r1.code)))
      )
      // 連携をやめると使えない
      _ <- call(a, Method.DELETE, "/api/skuaka")
      gone <- call(a, Method.GET, "/api/skuaka/events")
      _ = assertEquals(gone.status, Status.Conflict)
    } yield ()
  }

  /** 録画の断片（WebM の先頭: EBML・Segment（大きさ不明）・Info と、Cluster の始まり）. */
  private val webmHead: Array[Byte] = Array(
    0x1a, 0x45, 0xdf, 0xa3, 0x80, 0x18, 0x53, 0x80, 0x67, 0x01, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff,
    0x15, 0x49, 0xa9, 0x66, 0x87, 0x2a, 0xd7, 0xb1, 0x83, 0x0f, 0x42, 0x40, 0x1f, 0x43, 0xb6, 0x75, 0x01, 0xff, 0xff,
    0xff, 0xff, 0xff, 0xff, 0xff
  )
    .map(_.toByte)

  private def chunk(t: String, id: UUID, seq: Int, b: Array[Byte]): IO[Response[IO]] =
    fixture().app.run(Request[IO](
      Method.PUT,
      Uri.unsafeFromString(s"/api/recordings/$id/chunks/$seq")
    ).withEntity(b)(using EntityEncoder.byteArrayEncoder)
      .putHeaders(Cookie(RequestCookie("skaka_session", t)), Header.Raw(CIString("X-Skaka"), "1")))

  /** 保存し終わるまで待つ. */
  private def saved(t: String, id: UUID, n: Int = 30): IO[RecordingDto] =
    call(t, Method.GET, s"/api/recordings/$id").flatMap(json[RecordingDto]).flatMap { r =>
      if r.status == RecordingStatus.Saving && n > 0 then IO.sleep(100.millis) *> saved(t, id, n - 1) else IO.pure(r)
    }

  test("skawau との連携と録画: OAuth で許可・主催者だけが録画・全員に録画中を知らせる・断片を順に受け取り・skawau に置いて参加者と共有") {
    val f = fixture()
    for {
      a <- login("録画 主催", "host2@example.com")
      b <- login("録画 参加", "member2@example.com")
      st <- call(a, Method.GET, "/api/skawau").flatMap(json[SkawauLinkDto])
      _ = assertEquals((st.available, st.linked), (true, false))
      // 連携: skawau の許可の画面へ（read write・PKCE）→ 戻ってきたらトークンを保存
      cn <- call(a, Method.GET, "/api/integrations/skawau/connect?returnTo=/settings")
      au = location(cn)
      _ = assertEquals(
        (au.path.renderString, au.params.get("scope"), au.params.get("code_challenge_method")),
        ("/oauth/authorize", Some("read write"), Some("S256"))
      )
      // ほかの人の状態では使えない
      st2 <-
        call(b, Method.GET, s"/api/integrations/skawau/callback?state=${au.params("state")}&code=${FakeSkawau.Code}")
      _ = assert(location(st2).renderString.contains("skawau=error"))
      cn2 <- call(a, Method.GET, "/api/integrations/skawau/connect?returnTo=/settings").map(location)
      cb <-
        call(a, Method.GET, s"/api/integrations/skawau/callback?state=${cn2.params("state")}&code=${FakeSkawau.Code}")
      _ = assertEquals(location(cb).renderString, "/settings?skawau=connected")
      ok <- call(a, Method.GET, "/api/skawau").flatMap(json[SkawauLinkDto])
      _ = assert(ok.linked)
      // 会議: 主催者と参加者
      r <- call(a, Method.POST, "/api/rooms", RoomReq("録画する会議").asJson).flatMap(json[RoomDto])
      ca <- join(Some(a), r.code).flatMap(j => connect(j.ticket))
      _ <- ca.await { case w: ServerMsg.Welcome => () }
      cb2 <- join(Some(b), r.code).flatMap(j => connect(j.ticket))
      _ <- cb2.await { case w: ServerMsg.Welcome => () }
      nb <- call(b, Method.POST, "/api/recordings", RecordingStartReq(r.code, "video/webm").asJson)
      _ = assertEquals(nb.status, Status.Conflict) // b は skawau と連携していない
      // 動画以外の形式は断る（skawau に置くときの Content-Type になるため）
      html <- call(a, Method.POST, "/api/recordings", RecordingStartReq(r.code, "text/html").asJson)
      _ = assertEquals(html.status, Status.BadRequest)
      rec <- call(
        a,
        Method.POST,
        "/api/recordings",
        RecordingStartReq(r.code, "video/webm;codecs=vp8,opus").asJson
      ).flatMap(json[RecordingDto])
      _ = assertEquals((rec.status, rec.mine, rec.title.startsWith("録画する会議 ")), (RecordingStatus.Recording, true, true))
      on <- cb2.await { case ServerMsg.Recording(n) => n }
      _ = assertEquals(on.map(x => (x.id, x.by)), Some((rec.id, "録画 主催")))
      two <- call(a, Method.POST, "/api/recordings", RecordingStartReq(r.code, "video/webm").asJson)
      _ = assertEquals(two.status, Status.Conflict)
      // 断片: 順に. 同じものの送り直しは受け流し、飛ばしたものは断る. 録画した人だけ
      c0 <- chunk(a, rec.id, 0, webmHead)
      _ = assertEquals(c0.status, Status.Ok)
      c0b <- chunk(a, rec.id, 0, webmHead)
      _ = assertEquals(c0b.status, Status.Ok)
      c2 <- chunk(a, rec.id, 2, Array[Byte](1))
      _ = assertEquals(c2.status, Status.Conflict)
      cbx <- chunk(b, rec.id, 1, Array[Byte](1))
      _ = assertEquals(cbx.status, Status.Forbidden)
      c1 <- chunk(a, rec.id, 1, Array.fill[Byte](100)(7))
      _ = assertEquals(c1.status, Status.Ok)
      big <- chunk(a, rec.id, 2, Array.fill[Byte](1024 * 1024)(0))
      _ = assertEquals(big.status, Status.PayloadTooLarge)
      fin <- call(a, Method.POST, s"/api/recordings/${rec.id}/finish", RecordingFinishReq(5000).asJson)
      _ = assertEquals(fin.status, Status.Accepted)
      off <- cb2.await { case ServerMsg.Recording(n) => n }
      _ = assertEquals(off, None)
      sv <- saved(a, rec.id)
      _ = assertEquals(
        (sv.status, sv.error, sv.shared, sv.fileUrl),
        (RecordingStatus.Saved, None, 1, Some(s"http://skawau.test/view/${FakeSkawau.File}"))
      )
      up <- f.skawau.uploads.get.map(_.last)
      _ = assertEquals(up._1.get("path").exists(_.startsWith("skaka 録画/")), true)
      _ = assert(up._1("name").startsWith("録画する会議 ") && up._1("name").endsWith(".webm"), up._1.toString)
      // WebM の Info に長さ（Duration）が足されている（11 バイト増える）
      _ = assertEquals(up._2.length, webmHead.length + 100 + 11)
      _ = assertEquals(java.nio.ByteBuffer.wrap(up._2, 29 + 3, 8).getDouble, 5000.0)
      sh <- f.skawau.shares.get
      _ = assertEquals(sh, List(FakeSkawau.File -> FakeSkawau.Member))
      // 会議の履歴にも出る（参加者に見える. 関係ない人には見えない）
      _ <- fixture().hub.receive(ca.id, ClientMsg.EndAll())
      _ <- IO.sleep(300.millis)
      ms <- call(b, Method.GET, s"/api/recordings?room=${r.code}").flatMap(json[List[RecordingDto]])
      _ = assertEquals(ms.map(x => (x.id, x.mine)), List(rec.id -> false))
      md <- call(b, Method.GET, s"/api/meetings/${sv.meetingId.get}").flatMap(json[MeetingDetailDto])
      _ = assertEquals(md.recordings.map(_.id), List(rec.id))
      c <- login("部外者", "outsider@example.com")
      nf <- call(c, Method.GET, s"/api/recordings/${rec.id}")
      _ = assertEquals(nf.status, Status.NotFound)
      // MCP からも見える
      tk <- call(
        b,
        Method.POST,
        "/api/tokens",
        ApiTokenReq("ro", TokenScope.Read, None).asJson
      ).flatMap(json[ApiTokenCreated])
      lr <- tool(tk.token, "list_recordings", "room" -> r.code.asJson)
      _ = assert(!lr._1 && lr._2.contains("保存済み") && lr._2.contains(s"/view/${FakeSkawau.File}"), lr.toString)
      // 消せるのは録画した人（と会議室の持ち主）
      db <- call(b, Method.DELETE, s"/api/recordings/${rec.id}")
      _ = assertEquals(db.status, Status.Forbidden)
      da <- call(a, Method.DELETE, s"/api/recordings/${rec.id}")
      _ = assertEquals(da.status, Status.NoContent)
    } yield ()
  }

  /** 会議の表への書き込みを止めておく（読むこと・外部キーの確かめは止めない）. */
  private def holdMeetingWrites: Resource[IO, Unit] =
    Resource.make(IO.blocking {
      val c = java.sql.DriverManager.getConnection(dbCfg.url, dbCfg.user, dbCfg.password)
      c.setAutoCommit(false)
      c.createStatement().execute("lock table meeting in share row exclusive mode")
      c
    })(c => IO.blocking { c.rollback(); c.close() }).void

  test("録画: 会議の開始がまだ DB に書かれていなくても、書かれるのを待って始める") {
    for {
      a <- login("すぐ録る人", "quick@example.com")
      cn <- call(a, Method.GET, "/api/integrations/skawau/connect").map(location)
      _ <- call(a, Method.GET, s"/api/integrations/skawau/callback?state=${cn.params("state")}&code=${FakeSkawau.Code}")
      r <- call(a, Method.POST, "/api/rooms", RoomReq("すぐ録る").asJson).flatMap(json[RoomDto])
      start = call(a, Method.POST, "/api/recordings", RecordingStartReq(r.code, "video/webm").asJson)
      f <- holdMeetingWrites.surround(for {
        ca <- join(Some(a), r.code).flatMap(j => connect(j.ticket))
        _ <- ca.await { case w: ServerMsg.Welcome => () }
        f <- start.start
        _ <- IO.sleep(300.millis)
      } yield f)
      res <- f.joinWithNever
      _ = assertEquals(res.status, Status.Created)
      rec <- json[RecordingDto](res)
      _ <- call(a, Method.POST, s"/api/recordings/${rec.id}/finish", RecordingFinishReq(1000).asJson)
      _ <- saved(a, rec.id)
    } yield ()
  }

  test("録画: 画面を閉じて断片が届かなくなったら、それまでの分を保存する. 録画中を知らせる表示も消える") {
    val f = fixture()
    for {
      a <- login("閉じる人", "closer@example.com")
      cn <- call(a, Method.GET, "/api/integrations/skawau/connect").map(location)
      _ <- call(a, Method.GET, s"/api/integrations/skawau/callback?state=${cn.params("state")}&code=${FakeSkawau.Code}")
      r <- call(a, Method.POST, "/api/rooms", RoomReq("途中で閉じる").asJson).flatMap(json[RoomDto])
      ca <- join(Some(a), r.code).flatMap(j => connect(j.ticket))
      _ <- ca.await { case w: ServerMsg.Welcome => () }
      rec <- call(
        a,
        Method.POST,
        "/api/recordings",
        RecordingStartReq(r.code, "video/webm").asJson
      ).flatMap(json[RecordingDto])
      _ <- chunk(a, rec.id, 0, webmHead)
      _ <- ca.await { case ServerMsg.Recording(Some(_)) => () }
      _ <- f.recorder.sweep(0.millis)
      off <- ca.await { case ServerMsg.Recording(n) => n }
      _ = assertEquals(off, None)
      sv <- saved(a, rec.id)
      _ =
        assertEquals((sv.status, sv.bytes, sv.endedAt.isDefined), (RecordingStatus.Saved, webmHead.length.toLong, true))
      // 終えた録画には断片を足せない
      late <- chunk(a, rec.id, 1, Array[Byte](1))
      _ = assertEquals(late.status, Status.Conflict)
    } yield ()
  }

  test("録画: skawau に置けなかったら、原因のコードを残し、決まった文言を出す（skawau の文言・接続先は出さない）. もう一度保存できる") {
    val f = fixture()
    for {
      a <- login("失敗する人", "failer@example.com")
      cn <- call(a, Method.GET, "/api/integrations/skawau/connect").map(location)
      _ <- call(a, Method.GET, s"/api/integrations/skawau/callback?state=${cn.params("state")}&code=${FakeSkawau.Code}")
      r <- call(a, Method.POST, "/api/rooms", RoomReq("置けない録画").asJson).flatMap(json[RoomDto])
      ca <- join(Some(a), r.code).flatMap(j => connect(j.ticket))
      _ <- ca.await { case w: ServerMsg.Welcome => () }
      // 会議の記録は裏で書かれる（録画は会議に結び付く）
      _ <- IO.sleep(300.millis)
      rec <- call(
        a,
        Method.POST,
        "/api/recordings",
        RecordingStartReq(r.code, "video/webm").asJson
      ).flatMap(json[RecordingDto])
      _ <- chunk(a, rec.id, 0, webmHead)
      _ <- f.skawau.fail.set(Some(500 -> "internal-store.example:9000 に書けません"))
      _ <- call(a, Method.POST, s"/api/recordings/${rec.id}/finish", RecordingFinishReq(1000).asJson)
      sv <- saved(a, rec.id)
      _ <- f.skawau.fail.set(None)
      _ = assertEquals(
        (sv.status, sv.errorCode, sv.error),
        (RecordingStatus.Failed, Some(ErrorCode.SkawauSaveFailed.code), Some(ErrorCode.SkawauSaveFailed.message))
      )
      // MCP にも決まった文言で出る
      tk <- call(a, Method.POST, "/api/tokens", ApiTokenReq("ro", TokenScope.Read, None).asJson)
        .flatMap(json[ApiTokenCreated])
      lr <- tool(tk.token, "list_recordings", "room" -> r.code.asJson)
      _ = assert(lr._2.contains(ErrorCode.SkawauSaveFailed.message) && !lr._2.contains("internal-store"), lr.toString)
      // もう一度保存すれば、コードも消える
      re <- call(a, Method.POST, s"/api/recordings/${rec.id}/retry")
      _ = assert(re.status.isSuccess, re.status.toString)
      ok <- saved(a, rec.id)
      _ = assertEquals((ok.status, ok.errorCode, ok.error), (RecordingStatus.Saved, None, None))
    } yield ()
  }

  test("skuaka への認可（OAuth）: 許可の画面・コードをトークンに・トークンで予定付きの会議室を作る・予定の写しを変える・失効") {
    val f = fixture()
    val redirect = "http://skuaka.test/api/integrations/skaka/callback"
    val verifier = sbirds.auth.Crypto.randomToken(48)
    val basic = Authorization(BasicCredentials("skuaka", "skuaka-test-secret-0123456789"))
    def authorize(t: String, extra: String = "") =
      call(
        t,
        Method.GET,
        s"/oauth/authorize?client_id=skuaka&redirect_uri=${java.net.URLEncoder.encode(redirect, "UTF-8")}&response_type=code" +
          s"&scope=read+write&state=st1&code_challenge=${sbirds.auth.Crypto.pkceChallenge(verifier)}&code_challenge_method=S256$extra"
      )
    def token(code: String, auth: Authorization = basic) =
      f.app.run(Request[IO](Method.POST, uri"/oauth/token").withEntity(UrlForm(
        "grant_type" -> "authorization_code",
        "code" -> code,
        "redirect_uri" -> redirect,
        "code_verifier" -> verifier
      )).putHeaders(auth))
    for {
      a <- login("予定から会議", "fromcal@example.com")
      // 登録していない戻り先には戻さない
      bad <-
        call(a, Method.GET, "/oauth/authorize?client_id=skuaka&redirect_uri=https://evil.example/cb&response_type=code")
      _ = assertEquals(bad.status, Status.BadRequest)
      // ログインしていなければログインへ
      anon <- call(
        None,
        Method.GET,
        "/oauth/authorize?client_id=skuaka&redirect_uri=" + java.net.URLEncoder.encode(redirect, "UTF-8") +
          "&response_type=code&code_challenge=" +
          sbirds.auth.Crypto.pkceChallenge(verifier) + "&code_challenge_method=S256"
      )
      _ = assert(location(anon).renderString.startsWith("/auth/login?returnTo="))
      pg <- authorize(a)
      html <- pg.bodyText.compile.string
      _ = assert(html.contains("skuaka との連携") && html.contains("会議室を作成"), html.take(300))
      csrf = pg.cookies.find(_.name == "skaka_oauth_csrf").map(_.content).getOrElse(fail("no csrf cookie"))
      form = UrlForm(List(
        "client_id" -> "skuaka",
        "redirect_uri" -> redirect,
        "response_type" -> "code",
        "scope" -> "read write",
        "state" -> "st1",
        "code_challenge" -> sbirds.auth.Crypto.pkceChallenge(verifier),
        "code_challenge_method" -> "S256",
        "csrf" -> csrf,
        "decision" -> "allow"
      )*)
      // CSRF の値がなければ断る
      nocs <- f.app.run(Request[IO](
        Method.POST,
        uri"/oauth/authorize"
      ).withEntity(form).putHeaders(Cookie(RequestCookie("skaka_session", a))))
      _ = assertEquals(nocs.status, Status.BadRequest)
      ok <- f.app.run(Request[IO](Method.POST, uri"/oauth/authorize").withEntity(form)
        .putHeaders(Cookie(RequestCookie("skaka_session", a), RequestCookie("skaka_oauth_csrf", csrf))))
      cb = location(ok)
      _ =
        assertEquals((cb.path.renderString, cb.params.get("state")), ("/api/integrations/skaka/callback", Some("st1")))
      code = cb.params("code")
      wrong <- token(code, Authorization(BasicCredentials("skuaka", "wrong-secret-0123456789")))
      _ = assertEquals(wrong.status, Status.Unauthorized)
      tk <- token(code).flatMap(json[Json])
      at = tk.hcursor.get[String]("access_token").getOrElse("")
      _ = assertEquals((at.startsWith("skaka_"), tk.hcursor.get[String]("scope")), (true, Right("write")))
      // トークンで、予定の写し付きの会議室を作る（skuaka の予定の場所に URL を入れる）
      ev = RoomEventDto(UUID.randomUUID(), "設計レビュー", "2026-11-20T01:00:00Z", "2026-11-20T02:00:00Z", allDay = false)
      room <- call(
        Some(at),
        Method.POST,
        "/api/rooms",
        Some(RoomReq("設計レビュー", event = Some(ev)).asJson)
      ).flatMap(json[RoomDto])
      _ = assertEquals((room.event, room.isOwner, room.url), (Some(ev), true, s"http://localhost:8096/r/${room.code}"))
      moved = ev.copy(title = "設計レビュー（延期）", start = "2026-11-21T01:00:00Z", end = "2026-11-21T02:00:00Z")
      up <- call(Some(at), Method.PUT, s"/api/rooms/${room.code}/event", Some(moved.asJson)).flatMap(json[RoomDto])
      _ = assertEquals(up.event, Some(moved))
      // 名前が予定のタイトルのままなら、名前も合わせる. 手で名前を変えた会議室は変えない
      _ = assertEquals(up.name, "設計レビュー（延期）")
      // 連携のトークンで呼べるのは、会議室の作成・予定の写しの更新・自分の情報だけ
      denied <- List(
        (Method.GET, "/api/rooms"),
        (Method.GET, "/api/meetings"),
        (Method.GET, "/api/recordings"),
        (Method.PUT, s"/api/rooms/${room.code}"),
        (Method.DELETE, s"/api/rooms/${room.code}")
      ).traverse((m, p) => call(Some(at), m, p, Some(RoomReq("レビュー会").asJson)).map(_.status))
      _ = assertEquals(denied.distinct, List(Status.Forbidden))
      meOk <- call(Some(at), Method.GET, "/api/me")
      _ = assertEquals(meOk.status, Status.Ok)
      _ <- call(a, Method.PUT, s"/api/rooms/${room.code}", RoomReq("レビュー会").asJson).flatMap(json[RoomDto])
      kept <- call(
        Some(at),
        Method.PUT,
        s"/api/rooms/${room.code}/event",
        Some(moved.copy(title = "設計レビュー（再延期）").asJson)
      ).flatMap(json[RoomDto])
      _ = assertEquals((kept.name, kept.event.map(_.title)), ("レビュー会", Some("設計レビュー（再延期）")))
      cl <- call(Some(at), Method.PUT, s"/api/rooms/${room.code}/event", Some(Json.Null)).flatMap(json[RoomDto])
      _ = assertEquals(cl.event, None)
      // 設定の API トークンの一覧に「skuaka 連携」として出る
      ts <- call(a, Method.GET, "/api/tokens").flatMap(json[List[ApiTokenDto]])
      _ = assertEquals(ts.map(t => (t.name, t.scope)), List(("skuaka 連携", "write")))
      // 失効させると使えない
      _ <- f.app.run(Request[IO](Method.POST, uri"/oauth/revoke").withEntity(UrlForm("token" -> at)).putHeaders(basic))
      gone <- call(Some(at), Method.GET, "/api/me")
      _ = assertEquals(gone.status, Status.Unauthorized)
      // コードは1回だけ. もう一度使われたら（漏れた）、そのコードで発行したトークンも失効させる
      ok2 <- f.app.run(Request[IO](Method.POST, uri"/oauth/authorize").withEntity(form)
        .putHeaders(Cookie(RequestCookie("skaka_session", a), RequestCookie("skaka_oauth_csrf", csrf))))
      code2 = location(ok2).params("code")
      at2 <- token(code2).flatMap(json[Json]).map(_.hcursor.get[String]("access_token").getOrElse(""))
      live <- call(Some(at2), Method.GET, "/api/me")
      _ = assertEquals(live.status, Status.Ok)
      again <- token(code2)
      _ = assertEquals(again.status, Status.BadRequest)
      dead <- call(Some(at2), Method.GET, "/api/me")
      _ = assertEquals(dead.status, Status.Unauthorized)
    } yield ()
  }

  /** 文字起こしの音声を送る（本文はそのまま. 偽の Whisper は本文を UTF-8 の文字として返す）. */
  private def speech(key: String, text: String, mime: String = "audio/wav"): IO[Response[IO]] =
    fixture().app.run(Request[IO](Method.POST, uri"/api/speech?ago=1500")
      .withEntity(text.getBytes("UTF-8"))(using EntityEncoder.byteArrayEncoder).putHeaders(
        Header.Raw(CIString("Content-Type"), mime),
        Header.Raw(CIString(SpeechRoutes.KeyHeader), key)
      ))

  test("文字起こしと議事録: 主催者だけが始める・話した人の名前で全員に字幕・会議の記録に残る・skakapo に議事録を頼んで取り込む") {
    val f = fixture()
    for {
      a <- login("文字 主催", "tr-host@example.com")
      b <- login("文字 参加", "tr-member@example.com")
      r <- call(a, Method.POST, "/api/rooms", RoomReq("文字起こしの会議").asJson).flatMap(json[RoomDto])
      cfg <- call(None, Method.GET, "/api/client-config").flatMap(json[ClientConfigDto])
      _ = assertEquals((cfg.transcription, cfg.skakapo), (true, Some("http://skakapo.test")))
      ja <- join(Some(a), r.code)
      ca <- connect(ja.ticket)
      _ <- ca.await { case w: ServerMsg.Welcome => () }
      jb <- join(Some(b), r.code)
      _ = assert(jb.key.nonEmpty && jb.key != jb.ticket)
      cb <- connect(jb.ticket)
      _ <- cb.await { case w: ServerMsg.Welcome => () }
      _ <- f.hub.receive(cb.id, ClientMsg.Media(MediaState(audio = true, video = false)))
      // 始める前は受け付けない. 主催者でなければ始められない
      s0 <- speech(jb.key, "まだです")
      _ = assertEquals(s0.status, Status.Conflict)
      _ <- f.hub.receive(cb.id, ClientMsg.Transcribe(true))
      e <- cb.await { case ServerMsg.Error(m, _) => m }
      _ = assert(e.contains("主催者"), e)
      _ <- f.hub.receive(ca.id, ClientMsg.Transcribe(true))
      n <- cb.await { case ServerMsg.Transcribing(n) => n }
      _ = assertEquals(n.map(_.by), Some("文字 主催"))
      // 話した人の名前で、全員に字幕を送る
      s1 <- speech(jb.key, "  来週の予算について決めましょう ").flatMap(json[TranscriptLine])
      _ = assertEquals((s1.name, s1.text, s1.peer), ("文字 参加", "来週の予算について決めましょう", cb.id))
      c1 <- ca.await { case ServerMsg.Caption(l) => l }
      _ = assertEquals(c1, s1)
      _ <- cb.await { case ServerMsg.Caption(l) => l }
      // Whisper の空振り（無音から作りがちな文）は捨てる. 鍵が違う・音声でないものは断る
      s2 <- speech(jb.key, "ご視聴ありがとうございました。")
      _ = assertEquals(s2.status, Status.NoContent)
      s3 <- speech("wrong-key", "だれ？")
      _ = assertEquals(s3.status, Status.Forbidden)
      s4 <- speech(jb.key, "テキスト", "text/plain")
      _ = assertEquals(s4.status, Status.UnsupportedMediaType)
      // マイクを切った人の音声は文字にしない
      _ <- f.hub.receive(ca.id, ClientMsg.Media(MediaState(audio = false, video = false)))
      s5 <- speech(ja.key, "聞こえないはず")
      _ = assertEquals(s5.status, Status.NoContent)
      _ <- f.hub.receive(ca.id, ClientMsg.Media(MediaState(audio = true, video = false)))
      s6 <- speech(ja.key, "では予算は十万円で").flatMap(json[TranscriptLine])
      _ <- f.hub.receive(ca.id, ClientMsg.Transcribe(false))
      _ <- cb.await { case ServerMsg.Transcribing(None) => () }
      s7 <- speech(ja.key, "止めたあと")
      _ = assertEquals(s7.status, Status.Conflict)
      _ <- f.hub.disconnect(cb.id) *> f.hub.disconnect(ca.id)
      // 会議の記録に残る（話した順）
      ms <- call(a, Method.GET, s"/api/meetings?room=${r.code}").flatMap(json[List[MeetingDto]])
      mid = ms.head.id
      d <- IO.sleep(200.millis) *> call(a, Method.GET, s"/api/meetings/$mid").flatMap(json[MeetingDetailDto])
      _ = assertEquals(d.transcript.map(t => (t.name, t.text)), List("文字 参加" -> s1.text, "文字 主催" -> s6.text))
      // 議事録: skakapo と連携していなければ頼めない. 参照のみのトークンでは頼めない
      st <- call(a, Method.GET, "/api/skakapo").flatMap(json[TokenLinkDto])
      _ = assertEquals((st.available, st.linked), (true, false))
      m0 <- call(a, Method.POST, s"/api/meetings/$mid/minutes")
      _ = assertEquals(m0.status, Status.Conflict)
      bad <- call(a, Method.PUT, "/api/skakapo", TokenLinkReq("skuaka_wrong").asJson)
      _ = assertEquals(bad.status, Status.BadRequest)
      ro <- call(a, Method.PUT, "/api/skakapo", TokenLinkReq(FakeSkakapo.ReadOnly).asJson).flatMap(json[TokenLinkDto])
      _ = assertEquals((ro.linked, ro.canWrite, ro.account), (true, false, Some("エージェント 利用者")))
      m1 <- call(a, Method.POST, s"/api/meetings/$mid/minutes")
      _ = assertEquals(m1.status, Status.Forbidden)
      _ <- call(a, Method.PUT, "/api/skakapo", TokenLinkReq(FakeSkakapo.Token).asJson).flatMap(json[TokenLinkDto])
      // 議事録は頼んだ人の skawau に置く（録画と同じ連携）
      sw <- call(a, Method.GET, "/api/integrations/skawau/connect?returnTo=/settings").map(location)
      _ <- call(a, Method.GET, s"/api/integrations/skawau/callback?state=${sw.params("state")}&code=${FakeSkawau.Code}")
      // 頼む: 会議の記録を Markdown で添付した「その他の依頼」を作り、返事を待って取り込む
      m2 <- call(a, Method.POST, s"/api/meetings/$mid/minutes").flatMap(json[MinutesDto])
      _ = assertEquals(
        (m2.status, m2.sessionUrl),
        (MinutesStatus.Running, s"http://skakapo.test/sessions/${FakeSkakapo.Session}")
      )
      att <- f.skakapo.attachment.get
      _ = assert(att.contains("## 文字起こし") && att.contains("文字 参加: 来週の予算について決めましょう"), att)
      req <- f.skakapo.request.get
      _ = assertEquals(req.hcursor.get[String]("requestType").toOption, Some("other"))
      _ = assert(
        req.hcursor.downField("values").get[String]("description").exists(_.contains(MinutesService.AttachmentName))
      )
      _ = assertEquals(req.hcursor.get[List[UUID]]("attachments").toOption, Some(List(FakeSkakapo.Attachment)))
      done <- call(a, Method.GET, s"/api/meetings/$mid").flatMap(json[MeetingDetailDto]).map(_.minutes)
        .iterateUntil(_.exists(x =>
          x.status != MinutesStatus.Running && (x.fileUrl.isDefined || x.fileError.isDefined)
        )).timeout(5.seconds)
      _ = assertEquals(done.map(x => (x.status, x.body, x.mine)), List((MinutesStatus.Done, FakeSkakapo.Answer, true)))
      // skawau の「skaka 議事録/yyyy-MM」に Markdown で置き、参加したメンバーと共有する
      _ = assertEquals(
        done.map(x => (x.fileUrl, x.fileError)),
        List((Some(s"http://skawau.test/view/${FakeSkawau.File}"), None))
      )
      up <- f.skawau.uploads.get.map(_.last)
      _ = assert(
        up._1("path").startsWith("skaka 議事録/") && up._1("name").startsWith("議事録 文字起こしの会議") &&
          up._1("name").endsWith(".md"),
        up._1.toString
      )
      doc = new String(up._2, "UTF-8")
      _ = assert(
        doc.startsWith("# 議事録: 文字起こしの会議") && doc.contains(FakeSkakapo.Answer) && doc.contains(s"/meetings/$mid"),
        doc
      )
      sh <- f.skawau.shares.get
      _ = assert(sh.contains(FakeSkawau.File -> FakeSkawau.Member), sh.toString)
      // skakapo で直してもらったら取り込み直す（頼んだ人だけ）
      _ <- f.skakapo.answer.set("## 要約\n直しました")
      rb <- call(b, Method.POST, s"/api/minutes/${m2.id}/refresh")
      _ = assert(rb.status == Status.Forbidden || rb.status == Status.NotFound, rb.status.toString)
      _ <- call(a, Method.POST, s"/api/minutes/${m2.id}/refresh").map(r => assertEquals(r.status, Status.Accepted))
      d2 <- call(a, Method.GET, s"/api/meetings/$mid").flatMap(json[MeetingDetailDto])
      _ = assertEquals(d2.minutes.map(_.body), List("## 要約\n直しました"))
      // 取り込み直したら、置いたファイルの中身を書き換える（新しいファイルは作らない）
      wr <- f.skawau.writes.get
      _ = assertEquals(wr.map(_._1), List(FakeSkawau.File))
      _ = assert(new String(wr.head._2, "UTF-8").contains("直しました"))
      ups <- f.skawau.uploads.get
      _ = assertEquals(ups.count(_._1("path").startsWith("skaka 議事録/")), 1)
      // skawau に置けなかったら、原因のコードを残し、決まった文言を出す（skawau の文言はログにだけ）
      _ <- f.skawau.fail.set(Some(507 -> "internal-store.example:9000 が一杯です"))
      fl <- call(a, Method.POST, s"/api/minutes/${m2.id}/file")
      _ <- f.skawau.fail.set(None)
      _ = assert(fl.status.isSuccess, fl.status.toString)
      d3 <- call(a, Method.GET, s"/api/meetings/$mid").flatMap(json[MeetingDetailDto])
      _ = assertEquals(
        d3.minutes.map(x => (x.fileErrorCode, x.fileError)),
        List((Some(ErrorCode.SkawauQuotaExceeded.code), Some(ErrorCode.SkawauQuotaExceeded.message)))
      )
      // もう一度置けたら消える
      _ <- call(a, Method.POST, s"/api/minutes/${m2.id}/file")
      d4 <- call(a, Method.GET, s"/api/meetings/$mid").flatMap(json[MeetingDetailDto])
      _ = assertEquals(d4.minutes.map(x => (x.fileErrorCode, x.fileError)), List((None, None)))
    } yield ()
  }

  test("守り: 本文の大きさの上限・セキュリティのヘッダー・ログアウトの CSRF・メッセージの連投") {
    val echo = Guard(HttpRoutes.of[IO] {
      case req @ POST -> Root / "api" / "echo" => req.bodyText.compile.string.flatMap(t => Ok(t.length.toString))
      case GET -> Root / "page" => IO.pure(sbirds.http.HttpParts.text(Status.Ok, "<p>hi</p>", MediaType.text.html))
    }).orNotFound
    val big = "x" * (Guard.MaxBody.toInt + 1)
    for {
      small <- echo.run(Request[IO](Method.POST, uri"/api/echo").withEntity("hello"))
      _ = assertEquals(small.status, Status.Ok)
      // Content-Length で分かるときはすぐ断る. 分からない（chunked）ときは上限を超えたところで止める
      large <- echo.run(Request[IO](Method.POST, uri"/api/echo").withEntity(big))
      _ = assertEquals(large.status, Status.PayloadTooLarge)
      chunked <- echo.run(Request[IO](
        Method.POST,
        uri"/api/echo"
      ).withBodyStream(fs2.Stream.emits(big.getBytes).covary[IO]))
      _ = assertEquals(chunked.status, Status.PayloadTooLarge)
      page <- echo.run(Request[IO](Method.GET, uri"/page"))
      _ = assertEquals(
        List("X-Frame-Options", "X-Content-Type-Options").map(h => page.headers.get(CIString(h)).map(_.head.value)),
        List(Some("DENY"), Some("nosniff"))
      )
      _ = assert(
        page.headers.get(CIString("Content-Security-Policy")).exists(_.head.value.contains("frame-ancestors 'none'"))
      )
      // ログアウトは画面からだけ（他のサイトに送らせない）
      a <- login("守り", "guard@example.com")
      out <- fixture().app.run(Request[IO](
        Method.POST,
        uri"/auth/logout"
      ).putHeaders(Cookie(RequestCookie("skaka_session", a))))
      _ = assertEquals(out.status, Status.Forbidden)
      still <- call(a, Method.GET, "/api/me")
      _ = assertEquals(still.status, Status.Ok)
      // 会議のメッセージ: チャットは10秒に40件まで
      fl <- Flood.create
      oks <- (1 to 45).toList.traverse(_ => fl.allow(ClientMsg.Chat("hi")))
      _ = assertEquals(oks.count(identity), Flood.MaxBroadcasts)
      ping <- fl.allow(ClientMsg.Ping())
      _ = assert(ping)
    } yield ()
  }

  test("守り（会議）: 自分あての中継はしない・受け取らない接続はキューがあふれたら切る") {
    val f = fixture()
    for {
      a <- login("受信 遅い", "slow@example.com")
      b <- login("送信 多い", "flood@example.com")
      r <- call(a, Method.POST, "/api/rooms", RoomReq("あふれ").asJson).flatMap(json[RoomDto])
      ca <- join(Some(a), r.code).flatMap(j => connect(j.ticket))
      _ <- ca.await { case w: ServerMsg.Welcome => () }
      cb <- join(Some(b), r.code).flatMap(j => connect(j.ticket))
      _ <- cb.await { case w: ServerMsg.Welcome => () }
      // 自分あての中継は捨てる（自分のキューに溜められない）
      _ <- f.hub.receive(cb.id, ClientMsg.Signal(cb.id, Json.obj("x" -> 1.asJson)))
      _ <- f.hub.receive(cb.id, ClientMsg.Ping())
      first <- cb.await { case m @ (_: ServerMsg.Signal | _: ServerMsg.Pong) => m }
      _ = assertEquals(first, ServerMsg.Pong())
      // a が読まないまま、上限を超えて送られると、a の接続を切る合図が出る
      _ <- (1 to Hub.MaxQueue + 10).toList.traverse_(_ =>
        f.hub.receive(cb.id, ClientMsg.Signal(ca.id, Json.obj("candidate" -> "c".asJson)))
      )
      killed <- ca.hc.kill.tryGet
      _ = assert(killed.isDefined)
      _ <- f.hub.disconnect(ca.id) *> f.hub.disconnect(cb.id)
    } yield ()
  }

  test("待機室を使う会議室: 入っている人の一覧は持ち主と入っている人だけ. 会議室の URL は持ち主が作り直せる") {
    for {
      a <- login("待機 持ち主", "lobby-owner@example.com")
      b <- login("待機 他人", "lobby-other@example.com")
      r <- call(a, Method.POST, "/api/rooms", RoomReq("待つ部屋", lobby = true).asJson).flatMap(json[RoomDto])
      ca <- join(Some(a), r.code).flatMap(j => connect(j.ticket))
      _ <- ca.await { case w: ServerMsg.Welcome => () }
      mine <- call(a, Method.GET, s"/api/rooms/${r.code}/live").flatMap(json[LiveDto])
      _ = assertEquals(mine.peers.map(_.name), List("待機 持ち主"))
      other <- call(b, Method.GET, s"/api/rooms/${r.code}/live").flatMap(json[LiveDto])
      _ = assertEquals(other.peers, Nil)
      // 作り直せるのは持ち主だけ. 前のコードでは見つからない
      no <- call(b, Method.POST, s"/api/rooms/${r.code}/code")
      _ = assertEquals(no.status, Status.Forbidden)
      nr <- call(a, Method.POST, s"/api/rooms/${r.code}/code").flatMap(json[RoomDto])
      _ = assert(nr.code != r.code && nr.url.endsWith(nr.code))
      old <- call(a, Method.GET, s"/api/rooms/${r.code}")
      _ = assertEquals(old.status, Status.NotFound)
      _ <- fixture().hub.disconnect(ca.id)
    } yield ()
  }

  test("文字起こしの音声: 鍵は見出しで送る（無ければ 401）") {
    fixture().app.run(Request[IO](Method.POST, uri"/api/speech?ago=0").withEntity("x")).map(r =>
      assertEquals(r.status, Status.Unauthorized)
    )
  }

  test("返事のない接続は切る（参加者から外す）") {
    for {
      a <- login("寝落ち", "sleep@example.com")
      r <- call(a, Method.POST, "/api/rooms", RoomReq("夜").asJson).flatMap(json[RoomDto])
      c <- join(Some(a), r.code).flatMap(j => connect(j.ticket))
      _ <- c.await { case ServerMsg.Welcome(_, _, _, _, _, _, _, _) => () }
      _ <- IO.sleep(20.millis) *> fixture().hub.reap(10.millis)
      rs <- c.closed
      _ = assert(rs.contains("応答"), rs)
      lv <- call(a, Method.GET, s"/api/rooms/${r.code}/live").flatMap(json[LiveDto])
      _ = assertEquals(lv.peers, Nil)
    } yield ()
  }

  // ---------------------------------------------------------------- IdP（sruru）で使えなくなった利用者を止める

  /** 本物の DB の利用者の表と、テストのハブで動く IdpUserEvents. */
  private def withIdp[A](f: (UserStore, IdpUserEvents) => IO[A]): IO[A] =
    Database.transactor(dbCfg).use { xa =>
      val users = new UserStore(xa)
      f(users, new IdpUserEvents(users, fixture().hub))
    }

  private def subOf(users: UserStore, cookie: String): IO[String] =
    call(cookie, Method.GET, "/api/me").flatMap(json[MeDto]).flatMap(m => users.find(m.id)).map(_.get.sub)

  private def token(cookie: String): IO[String] =
    call(cookie, Method.POST, "/api/tokens", ApiTokenReq("t", TokenScope.Write, None).asJson).flatMap(
      json[ApiTokenCreated]
    ).map(_.token)

  private def status(t: String): IO[Status] = call(t, Method.GET, "/api/me").map(_.status)

  test("IdP で止める: セッションが消え、トークンも断り、会議の接続（入っている・待機室）を今すぐ切る. 戻すとトークンが使える") {
    withIdp { (users, h) =>
      for {
        a <- login("止める 主催", "idp-host@example.com")
        b <- login("止める 参加", "idp-member@example.com")
        tb <- token(b)
        sub <- subOf(users, b)
        bid <- call(b, Method.GET, "/api/me").flatMap(json[MeDto]).map(_.id)
        open <- call(a, Method.POST, "/api/rooms", RoomReq("止める部屋").asJson).flatMap(json[RoomDto])
        lobby <- call(a, Method.POST, "/api/rooms", RoomReq("止める待機", lobby = true).asJson).flatMap(json[RoomDto])
        ca <- join(Some(a), lobby.code).flatMap(j => connect(j.ticket))
        _ <- ca.await { case _: ServerMsg.Welcome => () }
        cb1 <- join(Some(b), open.code).flatMap(j => connect(j.ticket))
        _ <- cb1.await { case _: ServerMsg.Welcome => () }
        cb2 <- join(Some(b), lobby.code).flatMap(j => connect(j.ticket))
        _ <- cb2.await { case ServerMsg.Waiting(_) => () }
        _ <- h.revoked(sub, "disabled")
        r1 <- cb1.closed
        r2 <- cb2.closed
        _ = assert(r1.contains("無効") && r2.contains("無効"), s"$r1 / $r2")
        _ <- status(b).map(assertEquals(_, Status.Unauthorized, "画面のセッションは消える"))
        _ <- status(tb).map(assertEquals(_, Status.Unauthorized, "トークンは断る"))
        _ <- users.activeIds(Set(bid)).map(ids => assertEquals(ids, Set.empty[UUID], "見回りでも切る"))
        // 何度呼ばれても同じ. 戻すとトークンはそのまま使える
        _ <- h.revoked(sub, "deleted")
        _ <- h.restored(sub) *> h.restored(sub)
        _ <- status(tb).map(assertEquals(_, Status.Ok))
        _ <- status(b).map(assertEquals(_, Status.Unauthorized, "消したセッションは戻らない"))
        // 管理者が無効にした人は、IdP で戻しても無効のまま
        _ <- Database.transactor(dbCfg).use(xa =>
          sql"update app_user set disabled = true where sub = $sub".update.run.transact(xa)
        )
        _ <- h.revoked(sub, "disabled") *> h.restored(sub)
        _ <- status(tb).map(assertEquals(_, Status.Unauthorized))
        _ <- Database.transactor(dbCfg).use(xa =>
          sql"update app_user set disabled = false where sub = $sub".update.run.transact(xa)
        )
        // 知らない sub は何もしない
        _ <- h.revoked("unknown-sub", "deleted") *> h.restored("unknown-sub")
        _ <- fixture().hub.disconnect(ca.id)
      } yield ()
    }
  }

  test("IdP で止めた人も、OIDC でログインし直すと戻る") {
    withIdp { (users, h) =>
      for {
        b <- login("戻る 人", "idp-back@example.com")
        tb <- token(b)
        sub <- subOf(users, b)
        _ <- h.revoked(sub, "access_removed")
        _ <- status(tb).map(assertEquals(_, Status.Unauthorized))
        b2 <- login("戻る 人", "idp-back@example.com")
        _ <- subOf(users, b2).map(assertEquals(_, sub))
        _ <- status(tb).map(assertEquals(_, Status.Ok))
      } yield ()
    }
  }

  test("IdP で止めた人は、招待の候補・メールでの照会に出ない（戻すと出る）") {
    withIdp { (users, h) =>
      def shown(in: Boolean) =
        for {
          found <- users.search("候補 人", 20)
          byEmail <- users.idsByEmail(List("idp-candidate@example.com"))
        } yield {
          assertEquals(found.exists(_.name == "候補 人"), in, "招待する人の候補")
          assertEquals(byEmail.nonEmpty, in, "予定に招待された人の照会")
        }
      for {
        b <- login("候補 人", "idp-candidate@example.com")
        sub <- subOf(users, b)
        _ <- shown(true)
        _ <- h.revoked(sub, "disabled")
        _ <- shown(false)
        _ <- h.restored(sub)
        _ <- shown(true)
      } yield ()
    }
  }

  test("値の変更の知らせで、名前・メールアドレス・画像をログインを待たずに合わせる") {
    withIdp { (users, h) =>
      for {
        c <- login("改名 する人", "idp-rename@example.com")
        sub <- subOf(users, c)
        _ <- Database.transactor(dbCfg).use(xa => sbirds.testkit.IdpUpdatedCheck(xa, h, sub))
        // 確かめていないと明示されたメールアドレスは使わない（ログインと同じ）
        _ <- h.updated(sub, Json.obj("email" -> "victim@example.com".asJson, "email_verified" -> false.asJson))
        me <- users.idsByEmail(List("victim@example.com"))
      } yield assertEquals(me.size, 0)
    }
  }

  test("/auth/user-events: 偽の JWT は 401、本文が無ければ 400、確かめた知らせで止める・戻す") {
    withIdp { (users, h) =>
      val form = (t: String) =>
        Request[IO](Method.POST, uri"/auth/user-events").withEntity(UrlForm("user_update_token" -> t))
      for {
        oidc <- OidcClient.create(
          OidcConfig(issuer, "skaka", "skaka-test-secret-0123456789", "http://localhost:8096/auth/callback"),
          Client.fromHttpApp(HttpApp.notFound[IO])
        )
        real = sbirds.http.UserEventRoutes(oidc, h).orNotFound
        _ <- real.run(form("abc.def.ghi")).map(r => assertEquals(r.status, Status.Unauthorized))
        _ <- real.run(Request[IO](Method.POST, uri"/auth/user-events").withEntity(UrlForm()))
          .map(r => assertEquals(r.status, Status.BadRequest))
        b <- login("知らせ 人", "idp-event@example.com")
        tb <- token(b)
        sub <- subOf(users, b)
        stub = (ev: sbirds.auth.UserEvent) =>
          sbirds.http.UserEventRoutes.of(_ => IO.pure(Right(ev)), h).orNotFound
        _ <- stub(sbirds.auth.UserEvent.Revoked(sub, "consent_revoked")).run(form("x"))
          .map(r => assertEquals(r.status, Status.NoContent))
        _ <- status(tb).map(assertEquals(_, Status.Unauthorized))
        _ <- stub(sbirds.auth.UserEvent.Updated(sub, Json.obj())).run(form("x"))
          .map(r => assertEquals(r.status, Status.NoContent))
        _ <- status(tb).map(assertEquals(_, Status.Ok))
      } yield ()
    }
  }

  test("1 日 1 回の照らし合わせ: revoked の人を止め、active で戻す") {
    def directory(answer: String => Json) = new sbirds.auth.IdpDirectory(
      Client.fromHttpApp(HttpRoutes.of[IO] {
        case req @ POST -> Root / "api" / "directory" / "status" =>
          req.as[Json].flatMap(j =>
            Ok(Json.obj("users" -> Json.fromValues(j.hcursor.get[List[String]]("subs").getOrElse(Nil).map(answer))))
          )
      }.orNotFound),
      Some(OidcConfig(issuer, "skaka", "skaka-test-secret-0123456789", "http://localhost:8096/auth/callback"))
    )
    withIdp { (users, h) =>
      for {
        b <- login("照合 人", "idp-reconcile@example.com")
        tb <- token(b)
        sub <- subOf(users, b)
        _ <- users.oidcSubs.map(s => assert(s.contains(sub)))
        revoke = directory(s => Json.obj("sub" -> s.asJson, "status" -> "revoked".asJson, "reason" -> "deleted".asJson))
        r <- new sbirds.http.UserReconciler(revoke, IO.pure(List(sub)), h).runOnce
        _ = assertEquals(r.revoked, 1)
        _ <- status(tb).map(assertEquals(_, Status.Unauthorized))
        active = directory(s => Json.obj("sub" -> s.asJson, "status" -> "active".asJson))
        _ <- new sbirds.http.UserReconciler(active, IO.pure(List(sub)), h).runOnce
        _ <- status(tb).map(assertEquals(_, Status.Ok))
      } yield ()
    }
  }

  test("保存の期限: チャット・文字起こしは会議の終わり、議事録は作った時刻で古いものだけを消す. 期限なしなら消さない") {
    Database.transactor(dbCfg).use { xa =>
      val store = new RetentionStore(xa)
      val now = java.time.Instant.now()
      def ago(d: Int) = now.minus(d.toLong, java.time.temporal.ChronoUnit.DAYS)
      val (u, room) = (UUID.randomUUID(), UUID.randomUUID())
      val (old, recent, live) = (UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
      def meeting(id: UUID, start: java.time.Instant, end: Option[java.time.Instant]) =
        sql"insert into meeting (id, room_id, started_at, ended_at) values ($id, $room, $start, $end)".update.run
      // チャットは n 件（1 回に消す件数より多くても全部消えることを確かめる）・文字起こしは 1 行
      def records(m: UUID, n: Int, at: java.time.Instant) =
        sql"""insert into chat_message (id, meeting_id, name, body, created_at)
               select gen_random_uuid(), $m, '話者', 'チャット', $at from generate_series(1, $n)""".update.run *>
          sql"""insert into transcript_line (id, meeting_id, name, body, spoken_at)
                 values (${UUID.randomUUID()}, $m, '話者', '文字起こし', $at)""".update.run
      def minutes(m: UUID, status: String, at: java.time.Instant) =
        sql"""insert into minutes (id, meeting_id, user_id, session_id, session_url, title, status, created_at, updated_at)
               values (${UUID.randomUUID()}, $m, $u, ${UUID.randomUUID()}, 'http://skakapo.test/s', '議事録', $status, $at, $at)"""
          .update.run
      def count(table: String, m: UUID) =
        (fr"select count(*) from" ++ doobie.Fragment.const(table) ++ fr"where meeting_id = $m").query[Int].unique
      def counts = List(old, recent, live).traverse(m =>
        (count("chat_message", m), count("transcript_line", m), count("minutes", m)).tupled
      ).transact(xa)
      for {
        _ <-
        (sql"insert into app_user (id, sub, name) values ($u, ${"dev:retention-" + u}, '期限 太郎')".update.run *>
          sql"insert into room (id, code, owner_id, name) values ($room, ${"ret-" + room}, $u, '期限の確かめ')".update.run *>
          meeting(old, ago(40), Some(ago(40))) *> meeting(recent, ago(40), Some(ago(5))) *>
          meeting(live, ago(60), None) *>
          records(old, RetentionStore.Batch + 1, ago(40)) *> records(recent, 2, ago(40)) *> records(live, 2, ago(60)) *>
          minutes(old, "done", ago(40)) *> minutes(old, "running", ago(40)) *> minutes(recent, "done", ago(5)) *>
          minutes(live, "failed", ago(31))).transact(xa)
        // 期限なし（既定）: 何も消さない
        none <- store.purge(RetentionPolicy(), now)
        _ = assertEquals(none, RetentionResult(0, 0, 0))
        // 文字起こしだけ 30 日: チャット・議事録は残る
        t <- store.purge(RetentionPolicy(transcriptDays = Some(30)), now)
        _ = assertEquals(t, RetentionResult(0, 1, 0))
        // 全部 30 日: 40 日前に終わった会議のチャット（Batch を超える件数も）と、30 日より前に作った議事録（作っている途中を除く）
        all <- store.purge(RetentionPolicy(Some(30), Some(30), Some(30)), now)
        _ = assertEquals(all, RetentionResult(RetentionStore.Batch + 1, 0, 2))
        left <- counts
        _ = assertEquals(left, List((0, 0, 1), (2, 1, 1), (2, 1, 0)))
        // 会議そのものは消さない
        ms <- sql"select count(*) from meeting where room_id = $room".query[Int].unique.transact(xa)
        _ = assertEquals(ms, 3)
        _ <- sql"delete from app_user where id = $u".update.run.transact(xa)
      } yield ()
    }
  }

  test("連携のトークン: 前の形（IV + 暗号文の生のバイト列）は起動の書き直しで v2 になり、同じ値として読める. 別の利用者・表に写すと開けない") {
    val box = new SecretBox(TestKey)
    Database.transactor(dbCfg).use { xa =>
      def enc(table: String, id: UUID): IO[Array[Byte]] =
        (fr"select token_enc from" ++ doobie.Fragment.const(table) ++ fr"where user_id = $id").query[Array[Byte]].unique
          .transact(xa)
      for {
        _ <- login("書き直し 花子", "rewrap-a@example.com")
        _ <- login("書き直し 次郎", "rewrap-b@example.com")
        ids <- sql"select id from app_user where email like 'rewrap-%@example.com' order by email".query[UUID].to[List]
          .transact(xa)
        (a, b) = (ids(0), ids(1))
        _ <- sql"""insert into skuaka_link (user_id, token_enc, prefix, account, can_write)
                   values ($a, ${legacy("skuaka_old_token")}, 'skuaka_old', '花子', true)""".update.run.transact(xa)
        _ <- sql"insert into skawau_link (user_id, token_enc) values ($a, ${legacy("skawau_old_token")})".update.run
          .transact(xa)
        // 書き直す前も読める
        before <- enc("skuaka_link", a)
        _ = assertEquals(box.open(before, "skuaka_link", a), Some("skuaka_old_token"))
        r <- TokenLinks.columns.traverse(sbirds.http.SecretRewrap.column(xa, box.lib, _))
        _ = assertEquals((r.map(_.done).sum, r.map(_.failed).sum), (2, 0))
        k <- enc("skuaka_link", a)
        w <- enc("skawau_link", a)
        prefix = box.lib.currentPrefix.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        _ = assert(k.startsWith(prefix) && w.startsWith(prefix))
        _ = assertEquals(box.open(k, "skuaka_link", a), Some("skuaka_old_token"))
        _ = assertEquals(box.open(w, "skawau_link", a), Some("skawau_old_token"))
        // 別の利用者・別の表の文脈では開けない
        _ = assertEquals(box.open(k, "skuaka_link", b), None)
        _ = assertEquals(box.open(k, "skakapo_link", a), None)
        // もう一度動かしても、書き直したものは対象にならない
        again <- TokenLinks.columns.traverse(sbirds.http.SecretRewrap.column(xa, box.lib, _))
        _ = assertEquals(again.map(r => r.done + r.failed).sum, 0)
        _ <- sql"delete from skuaka_link where user_id = $a".update.run.transact(xa)
        _ <- sql"delete from skawau_link where user_id = $a".update.run.transact(xa)
      } yield ()
    }
  }
}

/**
 * テスト用の偽の skawau（OAuth のトークンの発行・ルート・アップロード・ユーザーの照会・共有）.
 * fail を入れると、アップロードと中身の書き換えをその状態と文言（{"error": …}）で断る.
 */
final class FakeSkawau(val uploads: Ref[IO, List[(Map[String, String], Array[Byte])]],
                       val shares: Ref[IO, List[(UUID, UUID)]],
                       val writes: Ref[IO, List[(UUID, Array[Byte])]],
                       val fail: Ref[IO, Option[(Int, String)]]) {
  import FakeSkawau.*

  private def authed(req: Request[IO])(f: => IO[Response[IO]]): IO[Response[IO]] =
    if req.headers.get[Authorization].exists(_.credentials == Credentials.Token(AuthScheme.Bearer, Token)) then f
    else IO.pure(Response[IO](Status.Unauthorized))

  /** fail が入っていれば断る. */
  private def failing(f: => IO[Response[IO]]): IO[Response[IO]] = fail.get.flatMap {
    case Some((st, m)) =>
      IO.pure(Response[IO](Status.fromInt(st).toOption.get).withEntity(Json.obj("error" -> m.asJson)))
    case None => f
  }

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ POST -> Root / "oauth" / "token" =>
      req.as[UrlForm].flatMap { f =>
        val client = req.headers.get[Authorization].collect { case Authorization(BasicCredentials(u, p)) =>
          (u, p)
        }.contains(("skaka", "skaka-secret-0123456789"))
        if client && f.getFirst("code").contains(Code) && f.getFirst("code_verifier").exists(_.length >= 43) then
          Ok(Json.obj(
            "access_token" -> Token.asJson,
            "token_type" -> "Bearer".asJson,
            "scope" -> "read write".asJson
          ))
        else BadRequest(Json.obj("error" -> "invalid_grant".asJson))
      }
    case POST -> Root / "oauth" / "revoke" => Ok(Json.obj())
    case req @ GET -> Root / "api" / "files" / "root" =>
      authed(req)(Ok(Json.obj("folder" -> Json.obj("id" -> Root0.asJson))))
    case req @ PUT -> Root / "api" / "files" / _ / "upload" =>
      authed(req)(failing(req.body.compile.to(Array).flatMap { b =>
        uploads.update(_ :+ (req.params -> b)) *> Ok(Json.obj("id" -> File.asJson, "name" -> req.params("name").asJson))
      }))
    case req @ PUT -> Root / "api" / "files" / id / "content" =>
      authed(req)(failing(req.body.compile.to(Array).flatMap(b =>
        writes.update(_ :+ (UUID.fromString(id) -> b)) *> Ok(Json.obj("id" -> id.asJson))
      )))
    case req @ POST -> Root / "api" / "users" / "lookup" =>
      authed(req)(req.as[Json].flatMap(j =>
        Ok(Json.obj("users" -> j.hcursor.get[List[String]]("emails").getOrElse(Nil)
          .filter(e => e == "member2@example.com" || e == "tr-member@example.com").map(_ =>
            Json.obj("id" -> Member.asJson)
          ).asJson))
      ))
    case req @ POST -> Root / "api" / "files" / id / "shares" =>
      authed(req)(req.as[Json].flatMap(j =>
        shares.update(_ :+ (UUID.fromString(id), j.hcursor.get[UUID]("userId").toOption.get)) *> Created(Json.obj())
      ))
  }
}

object FakeSkawau {
  val Token = "skawau_test-token"
  val Code = "good-code"
  val Root0 = UUID.randomUUID()
  val File = UUID.randomUUID()
  val Member = UUID.randomUUID()
  def create: IO[FakeSkawau] = (
    Ref.of[IO, List[(Map[String, String], Array[Byte])]](Nil),
    Ref.of[IO, List[(UUID, UUID)]](Nil),
    Ref.of[IO, List[(UUID, Array[Byte])]](Nil),
    Ref.of[IO, Option[(Int, String)]](None)
  ).mapN(new FakeSkawau(_, _, _, _))
}

/** テスト用の偽の skuaka（トークン1つ・ユーザー2人・メインのカレンダー1つ・予定）. */
final class FakeSkuaka(val events: Ref[IO, Map[UUID, Json]]) {
  import FakeSkuaka.*

  def add(title: String, location: String): IO[UUID] = {
    val id = UUID.randomUUID()
    events.update(_.updated(
      id,
      Json.obj(
        "id" -> id.asJson,
        "calendarId" -> Calendar.asJson,
        "title" -> title.asJson,
        "description" -> "".asJson,
        "location" -> location.asJson,
        "allDay" -> false.asJson,
        "start" -> "2026-11-21T00:00:00Z".asJson,
        "end" -> "2026-11-21T00:30:00Z".asJson,
        "timezone" -> "Asia/Tokyo".asJson,
        "attendees" -> Json.arr(),
        "canEdit" -> true.asJson,
        "version" -> 1.asJson
      )
    )).as(id)
  }

  private def authed(req: Request[IO])(f: => IO[Response[IO]]): IO[Response[IO]] =
    if req.headers.get[Authorization].exists(_.credentials == Credentials.Token(AuthScheme.Bearer, Token)) then f
    else IO.pure(Response[IO](Status.Unauthorized))

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "me" => authed(req)(Ok(Json.obj("id" -> Me.asJson, "name" -> "予定 太郎".asJson)))
    case req @ PATCH -> Root / "api" / "me" => authed(req)(Ok(Json.obj("id" -> Me.asJson)))
    case req @ GET -> Root / "api" / "calendars" =>
      authed(req)(Ok(Json.arr(Json.obj(
        "id" -> Calendar.asJson,
        "primary" -> true.asJson,
        "role" -> "owner".asJson,
        "owner" -> Json.obj("id" -> Me.asJson)
      ))))
    case req @ GET -> Root / "api" / "users" =>
      authed(req)(Ok(if req.params.get("q").contains("guest@example.com") then
        Json.arr(Json.obj("id" -> Guest.asJson, "email" -> "guest@example.com".asJson))
      else Json.arr()))
    case req @ POST -> Root / "api" / "events" =>
      authed(req)(req.as[Json].flatMap { j =>
        val id = UUID.randomUUID()
        val e = j.deepMerge(Json.obj("id" -> id.asJson, "canEdit" -> true.asJson, "version" -> 1.asJson))
        events.update(_.updated(id, e)) *> Created(e)
      })
    case req @ GET -> Root / "api" / "events" / id =>
      authed(req)(events.get.flatMap(_.get(UUID.fromString(id)).fold(NotFound())(Ok(_))))
    case req @ PUT -> Root / "api" / "events" / id =>
      authed(req)(req.as[Json].flatMap(j =>
        events.modify { m =>
          val k = UUID.fromString(id)
          val e = m(k).deepMerge(j.mapObject(_.filterKeys(_ != "attendees")))
          (m.updated(k, e), e)
        }.flatMap(Ok(_))
      ))
    case req @ GET -> Root / "api" / "events" =>
      authed(req)(events.get.flatMap(m =>
        Ok(m.values.toList.map(e => e.deepMerge(Json.obj("eventId" -> e.hcursor.downField("id").focus.get))))
      ))
  }
}

object FakeSkuaka {
  val Token = "skuaka_test-token"
  val Me = UUID.randomUUID()
  val Guest = UUID.randomUUID()
  val Calendar = UUID.randomUUID()
  def create: IO[FakeSkuaka] = Ref.of[IO, Map[UUID, Json]](Map.empty).map(new FakeSkuaka(_))
}

/** テスト用の偽の Whisper（本文を UTF-8 の文字として返す）. */
object FakeStt extends SpeechToText {
  def transcribe(audio: Array[Byte], mime: String): IO[Either[String, String]] =
    IO.pure(Right(new String(audio, "UTF-8")))
}

/** テスト用の偽の skakapo（API トークンの確かめ・添付・依頼の作成・会話の出来事）. 1回目の出来事の問い合わせは作業中、2回目から返事. */
final class FakeSkakapo(val attachment: Ref[IO, String],
                        val request: Ref[IO, Json],
                        val answer: Ref[IO, String],
                        polls: Ref[IO, Int]) {
  import FakeSkakapo.*

  private def authed(req: Request[IO])(f: Boolean => IO[Response[IO]]): IO[Response[IO]] =
    req.headers.get[Authorization].map(_.credentials) match {
      case Some(Credentials.Token(AuthScheme.Bearer, Token)) => f(true)
      case Some(Credentials.Token(AuthScheme.Bearer, ReadOnly)) => f(false)
      case _ => IO.pure(Response[IO](Status.Unauthorized))
    }

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "me" => authed(req)(_ => Ok(Json.obj("name" -> "エージェント 利用者".asJson)))
    case req @ PATCH -> Root / "api" / "me" =>
      authed(req)(w =>
        if w then Ok(Json.obj())
        else IO.pure(Response[IO](Status.Forbidden).withEntity(Json.obj("error" -> "参照のみ".asJson)))
      )
    case req @ POST -> Root / "api" / "attachments" =>
      authed(req)(_ =>
        req.bodyText.compile.string.flatMap(attachment.set) *> Created(Json.obj("id" -> Attachment.asJson))
      )
    case req @ POST -> Root / "api" / "sessions" =>
      authed(req)(_ => req.as[Json].flatMap(request.set) *> Created(Json.obj("id" -> Session.asJson)))
    case req @ GET -> Root / "api" / "sessions" / _ / "events" =>
      authed(req)(_ =>
        (polls.getAndUpdate(_ + 1), answer.get).flatMapN {
          (n, a) =>
            if n == 0 then Ok(Json.obj("session" -> Json.obj("status" -> "running".asJson), "events" -> Json.arr()))
            else
              Ok(Json.obj(
                "session" -> Json.obj("status" -> "idle".asJson),
                "events" -> Json.arr(
                  Json.obj("id" -> 1.asJson, "kind" -> "user".asJson, "data" -> Json.obj("text" -> "依頼".asJson)),
                  Json.obj(
                    "id" -> 2.asJson,
                    "kind" -> "assistant".asJson,
                    "data" -> Json.obj("text" -> s"  $a\n".asJson)
                  )
                )
              ))
        }
      )
  }
}

object FakeSkakapo {
  val Token = "skakapo_test-token"
  val ReadOnly = "skakapo_read-only"
  val Session = UUID.randomUUID()
  val Attachment = UUID.randomUUID()
  val Answer = "## 要約\n予算は十万円に決まった"
  def create: IO[FakeSkakapo] =
    (
      Ref.of[IO, String](""),
      Ref.of[IO, Json](Json.Null),
      Ref.of[IO, String](Answer),
      Ref.of[IO, Int](0)
    ).mapN(new FakeSkakapo(_, _, _, _))
}
