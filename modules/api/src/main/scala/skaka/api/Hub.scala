package skaka.api

import skaka.core.ErrorCode
import cats.effect.*
import cats.effect.std.{AtomicCell, Queue}
import cats.syntax.all.*
import skaka.core.{Conference, Effect, Live}
import skaka.db.*
import skaka.shared.*

import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.*

/** 入るための切符（POST /api/rooms/{code}/join で発行し、WebSocket の接続で1回だけ使う）. key は会議中に文字起こしの音声を送るときの鍵. */
final case class Ticket(room: Room, user: Option[User], guestName: Option[String], expires: Instant, key: String = "")

/**
 * 会議中の状態（メモリ上. このノードの会議室だけ）. 状態の変化は Conference の純粋な関数で行い、
 * 送る・切るは状態を変えたのと同じ順番で各接続のキューに入れる（AtomicCell で1つずつ）. DB への書き込みは裏で順に行う.
 * 中継（Signal）は状態を変えないので、セルを通さずに読むだけで送る. 最後に何か届いた時刻（seen）も別に持つ.
 * 接続ごとのキューには上限があり、受け取りが追いつかない接続は切る（読まない接続にメモリを使い切らせない）.
 */
final class Hub private (cell: AtomicCell[IO, Hub.State],
                         seen: Ref[IO, Map[String, Instant]],
                         tickets: Ref[IO, Map[String, Ticket]],
                         dbq: Queue[IO, Hub.DbTask],
                         notices: Notices,
                         ice: IceConfig,
                         transcription: Boolean) {
  import Hub.{Conn, GuestTurnTtl, MaxQueue, State}

  // ---------------------------------------------------------------- 切符

  /** 切符を発行する: (切符, 音声を送るときの鍵). */
  def issue(t: Ticket): IO[(String, String)] = {
    val id = sbirds.auth.Crypto.randomToken(24)
    val key = sbirds.auth.Crypto.randomToken(24)
    IO.realTimeInstant.flatMap(now =>
      tickets.update(m => m.filter(_._2.expires.isAfter(now)).updated(id, t.copy(key = key)))
    ).as(id -> key)
  }

  private def take(id: String): IO[Option[Ticket]] =
    IO.realTimeInstant.flatMap(now => tickets.modify(m => (m - id, m.get(id).filter(_.expires.isAfter(now)))))

  // ---------------------------------------------------------------- 接続

  /** 切符で接続する. 接続（id・送るメッセージのキュー・切る合図）を返す. 切符が使えなければ None. */
  def connect(ticketId: String): IO[Option[Conn]] =
    take(ticketId).flatMap {
      case None => IO.pure(None)
      case Some(t) =>
        for {
          q <- Queue.bounded[IO, Option[ServerMsg]](MaxQueue)
          kill <- Deferred[IO, Unit]
          now <- IO.realTimeInstant
          id = sbirds.auth.Crypto.randomToken(9)
          peer = PeerInfo(
            id,
            t.user.map(_.id),
            t.user.fold(t.guestName.getOrElse("ゲスト"))(_.name),
            t.user.flatMap(_.avatarUrl),
            host = false,
            guest = t.user.isEmpty,
            MediaState(audio = false, video = false),
            now.toString
          )
          conn = Conn(id, q, kill)
          _ <- seen.update(_.updated(id, now))
          ba <- runWith { s =>
            val live = s.lives.getOrElse(t.room.id, Live(t.room.id, t.room.ownerId, t.room.lobby))
            val s1 = s.copy(
              conns = s.conns.updated(id, conn),
              roomOf = s.roomOf.updated(id, t.room.id),
              keys = s.keys.updated(t.key, id)
            )
            apply(s1, t.room.id, Conference.arrive(live, peer, now, () => UUID.randomUUID()))
          }
          (before, after) = ba
          _ <- arrived(t.room, id, before.lives.get(t.room.id), after.lives.get(t.room.id))
        } yield Some(conn)
    }

  /** 入ってきた後: 待機室に入った（持ち主がいなければプッシュ通知）・会議が始まった（招待された人にプッシュ通知）. */
  private def arrived(room: Room, peer: String, before: Option[Live], after: Option[Live]): IO[Unit] =
    after.traverse_ { l =>
      val knock = l.waiting.find(p => p.id == peer && !p.userId.contains(room.ownerId))
      val started = l.meetingId.isDefined && before.flatMap(_.meetingId) != l.meetingId
      knock.traverse_(p =>
        sbirds.observe.Metrics.count("skaka.lobby.knocks", "guest" -> p.guest.toString) *>
          IO.whenA(!l.peers.exists(_.userId.contains(room.ownerId)))(notices.knock(room, p.name))
      ) *>
        IO.whenA(started)(notices.started(room, l.peers.flatMap(_.userId).toSet).start.void)
    }

  def receive(peer: String, msg: ClientMsg): IO[Unit] =
    IO.realTimeInstant.flatMap { now =>
      seen.update(m => if m.contains(peer) then m.updated(peer, now) else m) *>
        (msg match {
          case ClientMsg.Transcribe(true) if !transcription =>
            run(s => (s, List(Effect.Send(peer, Conference.error(ErrorCode.TranscriptionUnavailable)))))
          // 中継は状態を変えないので、読むだけで送る（全部の会議室のセルを待たせない）
          case _: ClientMsg.Signal => cell.get.flatMap(s => deliver(s, s, step(s, peer, msg, now)._2))
          case _ => run(s => step(s, peer, msg, now))
        })
    }

  private def step(s: State, peer: String, msg: ClientMsg, now: Instant): (State, List[Effect]) =
    s.roomOf.get(peer).flatMap(r => s.lives.get(r).map(r -> _)) match {
      case Some((r, live)) => apply(s, r, Conference.handle(live, peer, msg, now, () => UUID.randomUUID()))
      case None => (s, Nil)
    }

  /**
   * しばらく何も届かない接続を切る（画面は20秒ごとに Ping を送る. スリープ・回線断で TCP が残っても、参加者に残らないように）.
   * あわせて、無効にされた・消された利用者の接続も切る（active は、渡した利用者のうち有効な人を返す）.
   */
  def reap(silent: FiniteDuration, active: Set[UUID] => IO[Set[UUID]] = IO.pure): IO[Unit] =
    for {
      now <- IO.realTimeInstant
      quiet <- seen.get.map(_.collect { case (p, t) if t.plusMillis(silent.toMillis).isBefore(now) => p }.toList)
      _ <- quiet.traverse_(kick(_, ErrorCode.PeerUnresponsive.message))
      members <- cell.get.map(userPeers)
      ok <- if members.isEmpty then IO.pure(Set.empty[UUID]) else active(members.map(_._2).toSet)
      _ <- members.filterNot((_, u) => ok(u)).traverse_((p, _) => kick(p, ErrorCode.UserDisabled.message))
    } yield ()

  /** その利用者たちの会議の接続（入っている人・待機室の人）を今すぐ切る（IdP で止めたとき. reap を待たない）. */
  def kickUsers(ids: Set[UUID]): IO[Unit] =
    if ids.isEmpty then IO.unit
    else
      cell.get.flatMap(s =>
        userPeers(s).filter((_, u) => ids(u)).traverse_((p, _) => kick(p, ErrorCode.UserDisabled.message))
      )

  /** ログインした人の接続（接続の ID, 利用者の ID）. ゲストは除く. */
  private def userPeers(s: State): List[(String, UUID)] =
    s.lives.values.flatMap(l => l.peers ++ l.waiting).flatMap(p => p.userId.map(p.id -> _)).toList

  private def kick(peer: String, reason: String): IO[Unit] =
    run(s => (s, List(Effect.Send(peer, ServerMsg.Closed(reason)), Effect.Disconnect(peer)))) *> disconnect(peer)

  /** 接続が切れた（何度呼んでもよい）. */
  def disconnect(peer: String): IO[Unit] =
    IO.realTimeInstant.flatMap(now =>
      seen.update(_ - peer) *> run { s =>
        val s1 = s.copy(
          conns = s.conns - peer,
          roomOf = s.roomOf - peer,
          keys = s.keys.filterNot(_._2 == peer)
        )
        s.roomOf.get(peer).flatMap(r => s.lives.get(r).map(r -> _)) match {
          case Some((r, live)) => apply(s1, r, Conference.leave(live, peer, now))
          case None => (s1, Nil)
        }
      }
    )

  // ---------------------------------------------------------------- 会議室の変更

  /** 会議室の設定が変わった（待機室を使うか）. */
  def roomChanged(r: Room): IO[Unit] =
    run(s => (s.copy(lives = s.lives.updatedWith(r.id)(_.map(_.copy(lobbyAll = r.lobby)))), Nil))

  /** 録画が始まった・終わったことを、会議室の全員に知らせる. */
  def recording(roomId: UUID, notice: Option[RecordingNotice], id: UUID): IO[Unit] =
    run(s => s.lives.get(roomId).fold((s, Nil))(l => apply(s, roomId, Conference.recording(l, notice, id))))

  /** 文字起こしの1行を、会議室の全員に送って保存する（文字起こし中のときだけ）. */
  def caption(roomId: UUID, line: TranscriptLine): IO[Unit] =
    IO.realTimeInstant.flatMap(now =>
      run(s => s.lives.get(roomId).fold((s, Nil))(l => apply(s, roomId, Conference.caption(l, line, now))))
    )

  /** 音声を送ってきた参加者（key は切符と一緒に発行した鍵. 会議に入っている間だけ使える）: (会議室, いまの会議, 参加者). */
  def speaker(key: String): IO[Option[(UUID, Live, PeerInfo)]] = cell.get.map { s =>
    for {
      peer <- s.keys.get(key)
      room <- s.roomOf.get(peer)
      live <- s.lives.get(room)
      p <- live.peer(peer)
    } yield (room, live, p)
  }

  /** 会議室を消した: 全員を退出させる. */
  def close(roomId: UUID, reason: String): IO[Unit] = run { s =>
    s.lives.get(roomId) match {
      case None => (s, Nil)
      case Some(l) =>
        val fx = (l.peers ++ l.waiting).toList.flatMap(p =>
          List(Effect.Send(p.id, ServerMsg.Closed(reason)), Effect.Disconnect(p.id))
        )
        (s.copy(lives = s.lives - roomId), fx)
    }
  }

  // ---------------------------------------------------------------- 読む

  def live(roomId: UUID): IO[Option[Live]] = cell.get.map(_.lives.get(roomId))

  /** 会議室ごとの入っている人数. */
  def counts: IO[Map[UUID, Int]] = cell.get.map(_.lives.view.mapValues(_.peers.size).filter(_._2 > 0).toMap)

  /** いまの数（メトリクス）: 会議中の会議室・会議に入っている人・待機室の人. */
  def stats: IO[(Long, Long, Long)] = cell.get.map { s =>
    val ls = s.lives.values
    (ls.count(_.peers.nonEmpty).toLong, ls.map(_.peers.size.toLong).sum, ls.map(_.waiting.size.toLong).sum)
  }

  // ---------------------------------------------------------------- 内部

  private def apply(s: State, room: UUID, r: (Live, List[Effect])): (State, List[Effect]) = {
    val (l, fx) = r
    (s.copy(lives = if l.isEmpty then s.lives - room else s.lives.updated(room, l)), fx)
  }

  /** 状態を変え、同じ順番のまま送る. DB への書き込みは裏のキューへ. */
  private def run(f: State => (State, List[Effect])): IO[Unit] = runWith(f).void

  /** run と同じ. 変える前と後の状態を返す. */
  private def runWith(f: State => (State, List[Effect])): IO[(State, State)] =
    cell.evalModify { s =>
      val (s2, fx) = f(s)
      deliver(s, s2, fx).as(s2 -> (s, s2))
    }

  /** 送る・切る・DB に書く. 宛先の接続は変えた後（なければ前）の状態から引く. */
  private def deliver(before: State, after: State, fx: List[Effect]): IO[Unit] =
    fx.traverse_ {
      case Effect.Send(to, m) =>
        (after.conns.get(to) orElse before.conns.get(to)).traverse_(c => withIce(m).flatMap(x => offer(c, Some(x))))
      case Effect.Disconnect(to) => (after.conns.get(to) orElse before.conns.get(to)).traverse_(offer(_, None))
      case db => dbq.offer(Right(db))
    }

  /** ここまでの DB への書き込みが終わるのを待つ（会議の行を参照するものを書く前に. DB が詰まっていたら、待つのをやめる）. */
  def flushed: IO[Unit] =
    Deferred[IO, Unit].flatMap(d => dbq.offer(Left(d)) *> d.get).timeoutTo(Hub.FlushTimeout, IO.unit)

  /** キューに入れる. いっぱいなら（受け取りが追いつかない）その接続を切る. */
  private def offer(c: Conn, m: Option[ServerMsg]): IO[Unit] =
    c.queue.tryOffer(m).flatMap(ok =>
      IO.unlessA(ok)(
        sbirds.observe.Metrics.count("skaka.ws.overflow") *>
          sbirds.observe.Log.report(ErrorCode.PeerTooSlow, s"peer=${c.id}") *> c.kill.complete(()).void
      )
    )

  /**
   * 入室が決まった人に、ICE サーバー（TURN の一時的な認証情報）を渡す. 待機室の人には渡さない.
   * TURN のユーザー名は、メンバーは利用者の ID、ゲストは接続の id. ゲストの分は期限を短くする.
   */
  private def withIce(m: ServerMsg): IO[ServerMsg] = m match {
    case w: ServerMsg.Welcome =>
      IO.realTimeInstant.map { now =>
        val servers = w.self.userId match {
          case Some(u) => ice.forPeer(u.toString, now)
          case None => ice.copy(ttl = ice.ttl.min(GuestTurnTtl)).forPeer(s"guest-${w.self.id}", now)
        }
        w.copy(iceServers = servers)
      }
    case other => IO.pure(other)
  }
}

object Hub {

  /** 1つの接続: 送るメッセージのキュー（None で切る. 上限 MaxQueue）と、すぐに切る合図（キューがあふれたとき）. */
  final case class Conn(id: String, queue: Queue[IO, Option[ServerMsg]], kill: Deferred[IO, Unit])

  /**
   * lives: 会議室 → いまの会議. conns: 接続 id → 接続. roomOf: 接続 → 会議室.
   * keys: 切符と一緒に発行した鍵 → 接続（文字起こしの音声を送るときに使う. 本人の画面しか知らない）.
   */
  final case class State(lives: Map[UUID, Live] = Map.empty,
                         conns: Map[String, Conn] = Map.empty,
                         roomOf: Map[String, UUID] = Map.empty,
                         keys: Map[String, String] = Map.empty)

  /**
   * Hub と、DB に履歴を書く裏の処理. ice は ICE サーバーの設定（入室が決まった人に渡す）. transcription は文字起こし（Whisper）が使えるか.
   * active は、渡した利用者のうち有効な人を返す（無効にされた人の接続を見回りで切る）.
   */
  def resource(rooms: RoomStore,
               meetings: MeetingStore,
               notices: Notices = Notices.none,
               ice: IceConfig = IceConfig(),
               transcription: Boolean = false,
               active: Set[UUID] => IO[Set[UUID]] = IO.pure): Resource[IO, Hub] =
    for {
      cell <- Resource.eval(AtomicCell[IO].of(State()))
      seen <- Resource.eval(Ref.of[IO, Map[String, Instant]](Map.empty))
      tickets <- Resource.eval(Ref.of[IO, Map[String, Ticket]](Map.empty))
      q <- Resource.eval(Queue.unbounded[IO, DbTask])
      _ <- writer(q, rooms, meetings).foreverM.background
      hub = new Hub(cell, seen, tickets, q, notices, ice, transcription)
      _ <-
      (IO.sleep(30.seconds) *> hub.reap(Silent, active).handleErrorWith(e =>
        sbirds.observe.Log.report(ErrorCode.Unexpected, s"会議の見回りに失敗しました: $e", e)
      )).foreverM.background
    } yield hub

  /** DB への書き込みの列に入れるもの: 書くこと、または「ここまで書き終えた」の合図. */
  private type DbTask = Either[Deferred[IO, Unit], Effect]

  /** DB に履歴を書く（会議の開始・終了・入室・退出・チャットの数もここで数える）. */
  private def writer(q: Queue[IO, DbTask], rooms: RoomStore, meetings: MeetingStore): IO[Unit] = {
    import sbirds.observe.Metrics.count
    def write(e: Effect): IO[Unit] = (e match {
      case Effect.StartMeeting(id, room, at) => count("skaka.meetings.started") *> meetings.start(id, room, at)
      case Effect.EndMeeting(id, at) => count("skaka.meetings.ended") *> meetings.end(id, at)
      case Effect.Joined(row, m, p, at) =>
        count("skaka.participants.joined", "guest" -> p.guest.toString) *>
          meetings.joined(row, m, p.userId, p.name, p.guest, at)
      case Effect.LeftMeeting(row, at) => count("skaka.participants.left") *> meetings.left(row, at)
      case Effect.SaveChat(m, msg, at) => count("skaka.chat.messages") *> meetings.chat(m, msg, at)
      case Effect.SaveTranscript(m, line, _) => count("skaka.transcript.lines") *> meetings.transcript(m, line)
      case _ => IO.unit
    }).handleErrorWith(e => sbirds.observe.Log.report(ErrorCode.MeetingHistoryWriteFailed, e.toString, e))
    q.take.flatMap {
      case Left(done) => done.complete(()).void
      case Right(e) => write(e)
    }
  }

  val TicketTtl: FiniteDuration = 2.minutes

  /** 書き込みが終わるのを待つ上限. */
  val FlushTimeout: FiniteDuration = 5.seconds

  /** これより長く何も届かない接続は切る（画面の Ping は20秒ごと）. */
  val Silent: FiniteDuration = 75.seconds

  /** 1つの接続の送るキューの上限（大人数で入った直後の SDP・ICE の中継が収まる数）. あふれたら切る. */
  val MaxQueue = 2000

  /** ゲストに渡す TURN の認証情報の期限（メンバーは IceConfig の ttl）. */
  val GuestTurnTtl: FiniteDuration = 3.hours
}
