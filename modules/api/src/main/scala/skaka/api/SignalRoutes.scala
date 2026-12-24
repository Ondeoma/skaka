package skaka.api

import skaka.core.ErrorCode
import cats.effect.*
import fs2.Stream
import io.circe.parser.decode
import io.circe.syntax.*
import org.http4s.*
import org.http4s.server.websocket.WebSocketBuilder
import org.http4s.websocket.WebSocketFrame
import skaka.shared.*

/** 会議中のやり取り（WebSocket）. 切符は POST /api/rooms/{code}/join で発行する. */
object SignalRoutes {

  /** 1つのメッセージの上限（中継する SDP の上限 Conference.MaxSignal が収まる大きさ. それより大きいものは読まない）. */
  val MaxFrame = 64 * 1024

  def apply(hub: Hub, ws: WebSocketBuilder[IO]): HttpRoutes[IO] = {
    val dsl = org.http4s.dsl.io
    import dsl.*
    HttpRoutes.of[IO] {
      case GET -> Root / "ws" / ticket =>
        hub.connect(ticket).flatMap {
          case None => sbirds.http.Errors.respond(ErrorCode.JoinTicketExpired)
          case Some(c) =>
            val peer = c.id
            Flood.create.flatMap { flood =>
              // 接続中の数（メトリクス）は、送る側のストリームが続いている間
              val conn = Stream.bracket(sbirds.observe.Metrics.upDown("skaka.ws.connections", 1))(_ =>
                sbirds.observe.Metrics.upDown("skaka.ws.connections", -1)
              )
              // キューがあふれたら（受け取りが追いつかない）、残りを捨ててすぐに切る
              val send = conn >>
                (Stream.fromQueueNoneTerminated(c.queue).interruptWhen(c.kill.get.attempt)
                  .map(m => WebSocketFrame.Text(m.asJson.noSpaces)) ++
                  Stream.emit(WebSocketFrame.Close()))
              val receive: fs2.Pipe[IO, WebSocketFrame, Unit] =
                _.collect { case WebSocketFrame.Text(t, _) if t.length <= MaxFrame => t }
                  .evalMap(t =>
                    decode[ClientMsg](t).fold(_ => IO.unit, m => flood.allow(m).ifM(hub.receive(peer, m), IO.unit))
                  )
                  .onFinalize(hub.disconnect(peer))
              ws.withOnClose(hub.disconnect(peer)).build(send, receive)
            }
        }
    }
  }
}
