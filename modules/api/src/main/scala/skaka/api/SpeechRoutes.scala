package skaka.api

import skaka.core.ErrorCode
import cats.effect.*
import cats.syntax.all.*
import org.http4s.*
import org.typelevel.ci.CIString
import sbirds.http.RateCounter

/**
 * 文字起こしの音声を受け取る: `POST /api/speech?ago=…`（本文は音声. 見出し X-Speech-Key は切符と一緒に発行した鍵、ago は話し始めてからの ms）.
 * 鍵は URL に載せない（アクセスログ・トレースに残さない）.
 * 話した人の画面が、自分のマイクの音を話の切れ目ごとに送る（メッシュなので、音声は最初から人ごとに分かれている. 話者を推定しなくてよい）.
 * 文字にできたら、会議室の全員に字幕として送り、会議の記録に残す. ゲストも送れるよう、ログインではなく鍵で確かめる.
 * 1人の参加者が Whisper の待ちを占めないよう、参加者ごとに同時に1件・1分に MaxPerMinute 件まで.
 */
final class SpeechRoutes(hub: Hub, stt: SpeechToText, val sessions: SessionAuth) extends RouteSupport {
  import org.http4s.circe.CirceEntityCodec.*
  import skaka.shared.*
  import SpeechRoutes.*

  private val busy = Ref.unsafe[IO, Set[String]](Set.empty)
  private val perMinute = new RateCounter(MaxPerMinute)

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ POST -> Root / "api" / "speech" => postSpeech(req)
  }

  private def postSpeech(req: Request[IO]): IO[Response[IO]] =
    req.headers.get(CIString(KeyHeader)).map(_.head.value) match {
      case None => err(ErrorCode.SpeechKeyRequired)
      case Some(key) => speech(req, key)
    }

  /** 参加者ごとに同時に1件・1分に MaxPerMinute 件まで. */
  private def limited(peer: String)(f: IO[Response[IO]]): IO[Response[IO]] =
    perMinute.hit(peer).flatMap {
      case Some(_) => err(ErrorCode.SpeechBusy)
      case None =>
        busy.modify(s => if s(peer) then (s, false) else (s + peer, true)).flatMap {
          case false => err(ErrorCode.SpeechBusy)
          case true => f.guarantee(busy.update(_ - peer))
        }
    }

  private def speech(req: Request[IO], key: String): IO[Response[IO]] = {
    val mime = req.contentType.map(c => s"${c.mediaType.mainType}/${c.mediaType.subType}".toLowerCase).getOrElse("")
    val ago = req.params.get("ago").flatMap(_.toLongOption).getOrElse(0L).max(0L).min(120000L)
    hub.speaker(key).flatMap {
      case None => err(ErrorCode.NotInMeeting)
      case Some((_, live, _)) if live.transcribing.isEmpty => err(ErrorCode.TranscriptionStopped)
      case Some(_) if !Transcriber.Mimes(mime) => err(ErrorCode.AudioTypeUnsupported)
      case Some((room, _, peer)) => limited(peer.id)(for {
          start <- IO.realTimeInstant.map(_.minusMillis(ago))
          data <- req.body.take(Transcriber.MaxBytes + 1L).compile.to(Array)
          res <-
            if data.length > Transcriber.MaxBytes then err(ErrorCode.AudioTooLong)
            else if !peer.media.audio then NoContent() // マイクを切った直後に届いたもの
            else
              sbirds.observe.Telemetry.span(
                "speech.transcribe",
                "bytes" -> data.length.toString
              )(stt.transcribe(data, mime)).flatMap {
                case Left(m) => sbirds.observe.Metrics.count("skaka.transcript.failed") *>
                    err(ErrorCode.TranscriptionFailed, s"文字にできませんでした: $m")
                case Right(text) =>
                  Transcriber.clean(text) match {
                    case None => NoContent()
                    case Some(t) =>
                      val line = TranscriptLine(
                        java.util.UUID.randomUUID().toString,
                        peer.id,
                        peer.name,
                        peer.userId,
                        t,
                        start.toString
                      )
                      hub.caption(room, line) *> Ok(line)
                  }
              }
        } yield res)
    }
  }
}

object SpeechRoutes {

  /** 音声の鍵を送る見出し. */
  val KeyHeader = "X-Speech-Key"

  /** 1人の参加者が1分に送れる音声の数（画面は話の切れ目ごとに送る）. */
  val MaxPerMinute = 40
}
