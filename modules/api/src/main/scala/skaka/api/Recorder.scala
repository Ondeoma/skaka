package skaka.api

import sbirds.db.*
import skaka.core.ErrorCode
import sbirds.shared.AppError
import cats.data.EitherT
import cats.effect.*
import cats.effect.std.{Mutex, Supervisor}
import cats.syntax.all.*
import fs2.{Chunk, Stream}
import fs2.io.file.{Files, Flags, Path}
import skaka.core.Webm
import skaka.db.*
import skaka.shared.*

import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import scala.concurrent.duration.*

/**
 * 録画. 録画する人の画面が会議の映像と音を1つにまとめて MediaRecorder で録り、数秒ごとの断片を順に送ってくる.
 * サーバーは一時ファイルに追記し、録り終えたら（画面が終えた・しばらく届かない）、録画した人の skawau に置いて参加者と共有する.
 * skawau のアップロードは1回で全体を送るため、録画中は一時ファイルにためる（途中で切れても、それまでの分は残る）.
 */
final class Recorder private (store: RecordingStore,
                              links: SkawauStore,
                              val files: SkawauFiles,
                              hub: Hub,
                              sup: Supervisor[IO],
                              active: Ref[IO, Map[UUID, Recorder.Active]],
                              starting: Mutex[IO],
                              notices: Notices) {
  import Recorder.*

  val client: SkawauClient = files.client

  private def file(id: UUID): Path = Path(client.cfg.dir) / s"$id.part"

  private def stamp(at: Instant, tz: String): String =
    DateTimeFormatter.ofPattern(
      "yyyy-MM-dd HH-mm"
    ).withZone(sbirds.http.TimeZones.of(tz)).format(at)

  /**
   * 録画を始める（会議に主催者として入っている人だけ. 1つの会議室で同時に1つ. 1人も同時に1つ）.
   * 確かめてから登録するまでを1つずつ行う（同時に呼んでも2つ始まらないように）.
   */
  def start(u: User, room: Room, mime: String, share: Boolean): IO[Either[AppError, Recording]] =
    starting.lock.surround((hub.live(room.id), links.token(u.id)).tupled.flatMap {
      case (_, None) => IO.pure(Left(AppError(ErrorCode.SkawauNotLinked)))
      case (None, _) => IO.pure(Left(AppError(ErrorCode.MeetingNotOpen)))
      case (Some(l), _) if !l.peers.exists(p => p.userId.contains(u.id) && p.host) =>
        IO.pure(Left(AppError(ErrorCode.RecordingHostOnly)))
      case (Some(l), _) if l.recording.isDefined =>
        IO.pure(Left(AppError(ErrorCode.RecordingInProgress, s"${l.recording.get.by} さんが録画しています")))
      // 中身の種類は skawau に置くときの Content-Type になる. 動画（WebM・MP4）だけを受け付ける
      case _ if !Mimes.contains(baseMime(mime)) => IO.pure(Left(AppError(ErrorCode.RecordingFormatUnsupported)))
      case (Some(l), _) =>
        active.get.map(_.values.exists(_.rec.userId == u.id)).flatMap {
          case true => IO.pure(Left(AppError(ErrorCode.RecordingInOtherRoom)))
          case false =>
            freeSpace.flatMap(free =>
              if free < client.cfg.maxBytes then IO.pure(Left(AppError(ErrorCode.RecordingDiskFull)))
              else begin(u, room, l, mime, share)
            )
        }
    })

  /** 一時ファイルの置き場所の空き（バイト）. */
  private def freeSpace: IO[Long] =
    Files[IO].createDirectories(Path(client.cfg.dir)) *>
      IO.blocking(java.nio.file.Files.getFileStore(java.nio.file.Paths.get(client.cfg.dir)).getUsableSpace)

  /** 保存できなかった録画の一時ファイルのうち、keep より古いものを消す（ディスクを埋めないように）. 消した数. */
  def cleanup(keep: FiniteDuration): IO[Int] =
    for {
      now <- IO.realTimeInstant
      live <- active.get.map(_.keySet.map(id => s"$id.part"))
      dir = Path(client.cfg.dir)
      old <- Files[IO].exists(dir).flatMap {
        case false => IO.pure(Nil)
        case true =>
          Files[IO].list(dir).filter(p => p.fileName.toString.endsWith(".part") && !live(p.fileName.toString))
            .evalFilter(p =>
              Files[IO].getLastModifiedTime(p).map(t => t.toMillis + keep.toMillis < now.toEpochMilli)
            ).compile.toList
      }
      _ <- old.traverse_(Files[IO].deleteIfExists)
    } yield old.size

  private def begin(u: User,
                    room: Room,
                    l: skaka.core.Live,
                    mime: String,
                    share: Boolean): IO[Either[AppError, Recording]] =
    for {
      now <- IO.realTimeInstant
      rec = Recording(
        UUID.randomUUID(),
        room.id,
        l.meetingId,
        u.id,
        s"${room.name} ${stamp(now, u.timezone)}".take(200),
        baseMime(mime),
        share,
        RecordingStatus.Recording,
        0,
        None,
        now,
        None
      )
      // 会議の開始は裏で書くので、会議の行ができてから、それを参照する録画の行を作る
      _ <- hub.flushed
      _ <- Files[IO].createDirectories(Path(client.cfg.dir))
      _ <- Files[IO].createFile(file(rec.id))
      _ <- store.create(rec)
      mx <- Mutex[IO]
      _ <- active.update(_.updated(rec.id, Active(rec, 0, 0, now, mx)))
      _ <- hub.recording(room.id, Some(RecordingNotice(rec.id, u.name, now.toString)), rec.id)
      _ <- sbirds.observe.Metrics.count("skaka.recordings.started", "mime" -> rec.mime)
    } yield Right(rec)

  /** 断片を足す（seq は 0 から順に. 送り直しで同じものが来たら受け流す）. 返すのはここまでの大きさ. */
  def append(u: User, id: UUID, seq: Int, data: Array[Byte]): IO[Either[AppError, Long]] =
    active.get.map(_.get(id)).flatMap {
      case None => IO.pure(Left(AppError(ErrorCode.RecordingEnded)))
      case Some(a) if a.rec.userId != u.id => IO.pure(Left(AppError(ErrorCode.RecordingChunkOwnerOnly)))
      case Some(a) =>
        a.lock.lock.surround(active.get.map(_.get(id)).flatMap {
          case None => IO.pure(Left(AppError(ErrorCode.RecordingEnded)))
          case Some(cur) if seq < cur.seq => IO.pure(Right(cur.bytes))
          case Some(cur) if seq > cur.seq =>
            IO.pure(Left(AppError(ErrorCode.RecordingChunkMissing, s"断片が抜けています（${cur.seq} 番目から送ってください）")))
          case Some(cur) if cur.bytes + data.length > client.cfg.maxBytes =>
            IO.pure(Left(AppError(
              ErrorCode.RecordingTooLarge,
              s"録画の大きさの上限（${client.cfg.maxBytes / 1024 / 1024} MB）を超えました"
            )))
          case Some(cur) =>
            for {
              _ <- Stream.chunk(Chunk.array(data)).through(Files[IO].writeAll(file(id), Flags.Append)).compile.drain
              now <- IO.realTimeInstant
              next = cur.copy(seq = seq + 1, bytes = cur.bytes + data.length, last = now)
              _ <- active.update(_.updated(id, next))
            } yield Right(next.bytes)
        })
    }

  /** 録り終えた: skawau に置く（裏で. 画面は待たない）. */
  def finish(u: User, id: UUID, durationMs: Option[Long]): IO[Either[AppError, Unit]] =
    active.get.map(_.get(id)).flatMap {
      case Some(a) if a.rec.userId != u.id => IO.pure(Left(AppError(ErrorCode.RecordingFinishOwnerOnly)))
      case Some(a) => a.lock.lock.surround(stop(id, durationMs)).as(Right(()))
      case None =>
        store.find(id).map {
          case Some(r) if r.userId != u.id => Left(AppError(ErrorCode.RecordingFinishOwnerOnly))
          case Some(_) => Right(()) // もう終えている（送り直し）
          case None => Left(AppError(ErrorCode.RecordingNotFound))
        }
    }

  /** 保存できなかった録画を、もう一度 skawau に置く. */
  def retry(u: User, id: UUID): IO[Either[AppError, Unit]] =
    store.find(id).flatMap {
      case Some(r) if r.userId != u.id => IO.pure(Left(AppError(ErrorCode.RecordingOwnerOnly)))
      case Some(r) if r.status != RecordingStatus.Failed => IO.pure(Left(AppError(ErrorCode.RecordingNotFailed)))
      case Some(r) =>
        Files[IO].exists(file(id)).flatMap {
          case false => IO.pure(Left(AppError(ErrorCode.RecordingDataGone)))
          case true => store.stopped(id, r.bytes, None, r.endedAt.getOrElse(r.startedAt)) *>
              sup.supervise(save(id)).as(Right(()))
        }
      case None => IO.pure(Left(AppError(ErrorCode.RecordingNotFound)))
    }

  /** 録画を消す（録画中なら止めて捨てる. skawau に置いたファイルは skawau で消す）. */
  def discard(r: Recording): IO[Unit] = {
    val remove =
      active.modify(m => (m - r.id, m.get(r.id))).flatMap(_.traverse_(_ => hub.recording(r.roomId, None, r.id))) *>
        store.delete(r.id) *> Files[IO].deleteIfExists(file(r.id)).void
    // 録画中なら、断片の書き込みと重ならないように
    active.get.map(_.get(r.id)).flatMap(_.fold(remove)(_.lock.lock.surround(remove)))
  }

  /** 録画中のまま断片がしばらく届かない（画面を閉じた・回線が切れた）ものを終える. */
  def sweep(silent: FiniteDuration): IO[Unit] =
    IO.realTimeInstant.flatMap { now =>
      active.get.flatMap(_.values.toList.filter(_.last.plusMillis(silent.toMillis).isBefore(now)).traverse_ { a =>
        a.lock.lock.surround(stop(a.rec.id, Some(now.toEpochMilli - a.rec.startedAt.toEpochMilli)))
      })
    }

  /** 起動したとき: 前に動いていたときの録画中・保存中のものを保存する（中身が残っていれば）. */
  def recover: IO[Int] =
    store.open.flatMap(_.traverse { r =>
      Files[IO].exists(file(r.id)).flatMap {
        case false => store.failed(r.id, ErrorCode.RecordingDataLost)
        case true =>
          Files[IO].size(file(r.id)).flatMap(n => store.stopped(r.id, n, None, r.endedAt.getOrElse(Instant.now()))) *>
            sup.supervise(save(r.id)).void
      }
    }).map(_.size)

  private def stop(id: UUID, durationMs: Option[Long]): IO[Unit] =
    active.modify(m => (m - id, m.get(id))).flatMap {
      case None => IO.unit
      case Some(a) =>
        IO.realTimeInstant.flatMap(now => store.stopped(id, a.bytes, durationMs.filter(_ > 0), now)) *>
          hub.recording(a.rec.roomId, None, id) *> sup.supervise(save(id)).void
    }

  /** skawau に置き、参加者と共有する. 失敗したら一時ファイルを残す（もう一度保存できる）. 終わったら録画した人にプッシュ通知. */
  private def save(id: UUID): IO[Unit] =
    sbirds.observe.Telemetry.span("recording.save", "recording.id" -> id.toString)(saveImpl(id))

  private def saveImpl(id: UUID): IO[Unit] =
    store.find(id).flatMap {
      case None => Files[IO].deleteIfExists(file(id)).void
      case Some(r) =>
        val path = file(id)
        val go: files.Res[Unit] =
          for {
            token <- files.token(r.userId)
            size <- EitherT.liftF(Files[IO].size(path))
            head <- EitherT.liftF(Files[IO].readRange(path, 64 * 1024, 0, HeadBytes.min(size)).compile.to(Array))
            fixed = r.durationMs.filter(_ => r.mime.contains("webm")).flatMap(ms =>
              Webm.withDuration(head, ms.toDouble)
            ).getOrElse(head)
            body = Stream.chunk(Chunk.array(fixed)) ++ Files[IO].readRange(path, 256 * 1024, head.length, size)
            folder <- files.monthFolder(Folder, r.userId, r.startedAt)
            fileId <- files.put(
              token,
              r.userId,
              folder,
              fileName(r.title) + ext(r.mime),
              body,
              fixed.length + size - head.length,
              r.mime
            )
            shared <- EitherT.liftF(if r.share then
              r.meetingId.fold(IO.pure(0))(files.share(token, r.userId, fileId, _))
            else IO.pure(0))
            _ <- EitherT.liftF(store.saved(id, fileId, files.url(fileId), shared))
            _ <- EitherT.liftF(Files[IO].deleteIfExists(path))
          } yield ()
        val result = go.value.flatMap {
          case Right(_) => IO.pure(true)
          case Left(code) => store.failed(id, code).as(false)
        }.handleErrorWith(e =>
          sbirds.observe.Log.report(ErrorCode.RecordingSaveFailed, s"recording=$id: $e", e) *>
            store.failed(id, ErrorCode.RecordingSaveFailed).as(false)
        )
        result.flatMap(ok =>
          sbirds.observe.Metrics.count("skaka.recordings.saved", "result" -> (if ok then "ok" else "failed")) *>
            notices.recording(r, ok)
        )
    }
}

object Recorder {

  /** 録画中のもの（seq は次に受け取る断片の番号、last は最後に届いた時刻）. */
  final case class Active(rec: Recording, seq: Int, bytes: Long, last: Instant, lock: Mutex[IO])

  /** skawau の自分のルートの下に作るフォルダ（その下に月ごと）. */
  val Folder = "skaka 録画"

  /** 1つの断片の上限（画面は数秒ごとに送る. 数 MB まで）. */
  val MaxChunk: Int = 32 * 1024 * 1024

  /** 保存できなかった録画の一時ファイルを残しておく期間（その間は「もう一度保存」できる）. */
  val KeepFailed: FiniteDuration = 7.days

  /** これより長く断片が届かなければ、録り終えたものとして保存する（画面は4秒ごとに送る）. */
  val Silent: FiniteDuration = 90.seconds

  /** WebM の長さを直すときに読む先頭（Info はこの中にある）. */
  private val HeadBytes = 256L * 1024

  /** 受け付ける録画の形式（MediaRecorder の mimeType の ; より前）. */
  val Mimes: Set[String] = Set("video/webm", "video/mp4")

  def baseMime(mime: String): String = mime.takeWhile(_ != ';').trim.toLowerCase

  /** skawau に置くファイルの名前（会議室の名前から. パスの区切り・制御文字を除く）. */
  def fileName(title: String): String =
    title.map(c => if c == '/' then '／' else if c == '\\' then '＼' else c).filterNot(_.isControl).trim.stripPrefix(".")

  def ext(mime: String): String =
    if mime.contains("mp4") then ".mp4" else if mime.contains("ogg") then ".ogg" else ".webm"

  def resource(store: RecordingStore,
               links: SkawauStore,
               files: SkawauFiles,
               hub: Hub,
               notices: Notices = Notices.none): Resource[IO, Recorder] =
    for {
      sup <- Supervisor[IO](await = false)
      active <- Resource.eval(Ref.of[IO, Map[UUID, Active]](Map.empty))
      starting <- Resource.eval(Mutex[IO])
      rec = new Recorder(store, links, files, hub, sup, active, starting, notices)
      n <- Resource.eval(rec.recover)
      _ <- Resource.eval(
        IO.whenA(n > 0)(sbirds.observe.Log.println(s"[skaka] saving $n recording(s) left by the previous run"))
      )
      _ <- Periodic.run(15.seconds, 15.seconds, ErrorCode.RecordingSweepFailed)(rec.sweep(Silent)).background
      _ <- Periodic.run(1.minute, 1.hour, ErrorCode.RecordingCleanupFailed)(rec.cleanup(KeepFailed).void).background
    } yield rec
}
