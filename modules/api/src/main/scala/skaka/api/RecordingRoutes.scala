package skaka.api

import skaka.core.ErrorCode
import sbirds.shared.AppError
import cats.effect.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import skaka.db.*
import skaka.shared.*

import java.util.UUID

/** 録画（会議の映像を録り、録画した人の skawau に置く. 録る・置くは Recorder）. */
final class RecordingRoutes(d: ApiRoutes.Deps) extends RouteSupport {

  import d.recordings
  val sessions: SessionAuth = d.sessions

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ POST -> Root / "api" / "recordings" => postRecordings(req)
    case req @ PUT -> Root / "api" / "recordings" / UuidVar(id) / "chunks" / IntVar(seq) =>
      putRecordingChunk(req, id, seq)
    case req @ POST -> Root / "api" / "recordings" / UuidVar(id) / "finish" => postRecordingFinish(req, id)
    case req @ GET -> Root / "api" / "recordings" => getRecordings(req)
    case req @ GET -> Root / "api" / "recordings" / UuidVar(id) => getRecording(req, id)
    case req @ POST -> Root / "api" / "recordings" / UuidVar(id) / "retry" => postRecordingRetry(req, id)
    case req @ DELETE -> Root / "api" / "recordings" / UuidVar(id) => deleteRecording(req, id)
  }

  private def postRecordings(req: Request[IO]): IO[Response[IO]] =
    interactive(req)(u =>
      withRecorder(rec =>
        body[RecordingStartReq](req) { r =>
          roomOf(r.room).flatMap {
            case None => err(ErrorCode.RoomNotFound)
            case Some((room, _)) =>
              rec.start(u, room, r.mime, r.share).flatMap(answer(_)(x => recording(u, x.id)(Created(_))))
          }
        }
      )
    )

  private def putRecordingChunk(req: Request[IO], id: UUID, seq: Int): IO[Response[IO]] =
    interactive(req)(u =>
      withRecorder(rec =>
        req.body.take(Recorder.MaxChunk.toLong + 1).compile.to(Array).flatMap { data =>
          if data.length > Recorder.MaxChunk then err(ErrorCode.RecordingChunkTooLarge)
          else
            rec.append(u, id, seq, data).flatMap(answer(_)(n =>
              Ok(io.circe.Json.obj("bytes" -> io.circe.Json.fromLong(n)))
            ))
        }
      )
    )

  private def postRecordingFinish(req: Request[IO], id: UUID): IO[Response[IO]] =
    interactive(req)(u =>
      withRecorder(rec =>
        body[RecordingFinishReq](req)(r =>
          rec.finish(u, id, Some(r.durationMs)).flatMap(answer(_)(_ => recording(u, id)(Accepted(_))))
        )
      )
    )

  private def getRecordings(req: Request[IO]): IO[Response[IO]] =
    authed(req) { u =>
      val limit = limitParam(req)
      (param(req, "meeting"), param(req, "room")) match {
        case (Some(m), _) =>
          scala.util.Try(UUID.fromString(m)).toOption.fold(err(ErrorCode.RecordingMeetingIdInvalid))(id =>
            recordings.forMeeting(u.id, id).flatMap(Ok(_))
          )
        case (_, Some(c)) => roomOf(c).flatMap(_.fold(err(ErrorCode.RoomNotFound))((r, _) =>
            recordings.list(u.id, Some(r.id), limit).flatMap(Ok(_))
          ))
        case _ => recordings.list(u.id, None, limit).flatMap(Ok(_))
      }
    }

  private def getRecording(req: Request[IO], id: UUID): IO[Response[IO]] =
    authed(req)(u => recording(u, id)(Ok(_)))

  private def postRecordingRetry(req: Request[IO], id: UUID): IO[Response[IO]] =
    authed(req)(u => withRecorder(rec => rec.retry(u, id).flatMap(answer(_)(_ => recording(u, id)(Accepted(_))))))

  private def deleteRecording(req: Request[IO], id: UUID): IO[Response[IO]] =
    authed(req)(u =>
      recording(u, id) { _ =>
        recordings.find(id).flatMap {
          case None => err(ErrorCode.RecordingNotFound)
          case Some(r) =>
            d.rooms.byId(r.roomId).flatMap { room =>
              if r.userId != u.id && !room.exists(_._1.ownerId == u.id) then
                err(ErrorCode.RecordingDeleteNotAllowed)
              else d.recorder.fold(recordings.delete(id))(_.discard(r)) *> NoContent()
            }
        }
      }
    )

  private def withRecorder(f: Recorder => IO[Response[IO]]): IO[Response[IO]] =
    d.recorder.fold(err(ErrorCode.RecordingStorageNotConfigured))(f)

  private def answer[A](r: Either[AppError, A])(ok: A => IO[Response[IO]]): IO[Response[IO]] = r.fold(fail, ok)

  private def recording(u: User, id: UUID)(f: RecordingDto => IO[Response[IO]]): IO[Response[IO]] =
    recordings.dto(u.id, id).flatMap(_.fold(err(ErrorCode.RecordingNotFound))(f))

  private def roomOf(code: String): IO[Option[(Room, UserBrief)]] =
    RoomCode.parse(code).fold(IO.pure(None))(d.rooms.byCode)
}
