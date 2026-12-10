package skaka.api

import skaka.core.ErrorCode
import cats.effect.*
import cats.syntax.all.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import skaka.shared.*

import java.util.UUID

/** 会議の履歴（一覧・詳細）と、録画・議事録の状態. */
final class MeetingRoutes(d: ApiRoutes.Deps, roomRoutes: RoomRoutes) extends RouteSupport {

  import d.meetings
  val sessions: SessionAuth = d.sessions

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "meetings" => getMeetings(req)
    case req @ GET -> Root / "api" / "meetings" / UuidVar(id) => getMeeting(req, id)
    case req @ GET -> Root / "api" / "meetings" / UuidVar(id) / "outputs" => getMeetingOutputs(req, id)
  }

  private def getMeetings(req: Request[IO]): IO[Response[IO]] =
    authed(req) { u =>
      val limit = limitParam(req)
      val before = param(req, "before").flatMap(Dates.instant)
      param(req, "room") match {
        case Some(c) => roomRoutes.withRoom(c)((r, _) => meetings.list(u.id, Some(r.id), before, limit).flatMap(Ok(_)))
        case None => meetings.list(u.id, None, before, limit).flatMap(Ok(_))
      }
    }

  private def getMeeting(req: Request[IO], id: UUID): IO[Response[IO]] =
    authed(req)(u =>
      meetings.detail(u.id, id).flatMap(_.fold(err(ErrorCode.MeetingNotFound))(m =>
        outputs(u.id, id).flatMap(o => Ok(m.copy(recordings = o.recordings, minutes = o.minutes)))
      ))
    )

  /** 録画・議事録だけ（会議の記録の画面が、保存中・作成中に読み直す. チャット・文字起こしは読まない）. */
  private def getMeetingOutputs(req: Request[IO], id: UUID): IO[Response[IO]] =
    authed(req)(u =>
      meetings.canSee(u.id, id).ifM(outputs(u.id, id).flatMap(Ok(_)), err(ErrorCode.MeetingNotFound))
    )

  private def outputs(viewer: UUID, id: UUID): IO[MeetingOutputsDto] =
    (d.recordings.forMeeting(viewer, id), d.minutes.fold(IO.pure(List.empty[MinutesDto]))(_.forMeeting(viewer, id)))
      .parMapN(MeetingOutputsDto(_, _))
}
