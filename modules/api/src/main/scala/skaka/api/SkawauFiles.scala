package skaka.api

import cats.data.EitherT
import cats.effect.*
import fs2.Stream
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import skaka.auth.SecretBox
import skaka.core.ErrorCode
import skaka.db.*

import java.time.{Instant, ZoneId}
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * skawau にファイルを置く（録画・議事録で共通）: 利用者の skawau のトークン、自分のルートの下のフォルダへのアップロード、中身の書き換え、
 * 会議に参加したメンバーとの共有. 失敗はエラーコード（詳しい文はログにだけ出す）. zone は利用者のタイムゾーン（月ごとのフォルダの名前に使う）.
 */
final class SkawauFiles(val client: SkawauClient,
                        links: SkawauStore,
                        box: SecretBox,
                        emails: (UUID, UUID) => IO[List[String]],
                        zone: UUID => IO[ZoneId] = _ => IO.pure(sbirds.http.TimeZones.DefaultZone)) {

  type Res[A] = EitherT[IO, ErrorCode, A]

  /** skawau の呼び出しの失敗を、エラーコードにする（401 なら連携を消す. 相手の文言はログにだけ出す）. */
  private def failure(userId: UUID)(e: (Int, String)): IO[ErrorCode] = e match {
    case (401, _) => links.deleteToken(userId).as(ErrorCode.SkawauLinkExpired)
    // 接続できなかった（理由は RemoteJson がログに出している）
    case (502, SkawauFiles.Unreachable) => IO.pure(ErrorCode.SkawauUnreachable)
    case (status, m) =>
      val code = SkawauFiles.codeOf(status)
      sbirds.observe.Log.report(code, s"user=$userId skawau $status: $m").as(code)
  }

  private def sk(userId: UUID)(r: IO[Either[(Int, String), Json]]): Res[Json] =
    EitherT(r).leftSemiflatMap(failure(userId))

  /** base の下の、月ごとのフォルダ（利用者のタイムゾーンで yyyy-MM）. */
  def monthFolder(base: String, userId: UUID, at: Instant): Res[String] =
    EitherT.liftF(zone(userId).map(z => s"$base/${DateTimeFormatter.ofPattern("yyyy-MM").withZone(z).format(at)}"))

  /** 利用者の skawau のトークン. */
  def token(userId: UUID): Res[String] =
    EitherT.fromOptionF(links.token(userId), ErrorCode.SkawauNotLinked)
      .flatMap(enc =>
        EitherT.fromOption[IO](
          box.open(enc._1, links.table, userId),
          ErrorCode.SkawauTokenUnreadable
        )
      )

  /** 自分のルートの下の folder（なければ作る）に置く（同じ名前があれば名前を変える）. 置いたファイルの ID. */
  def put(token: String,
          userId: UUID,
          folder: String,
          name: String,
          body: Stream[IO, Byte],
          length: Long,
          mime: String): Res[UUID] =
    for {
      root <- sk(userId)(client.call(token, Method.GET, "/api/files/root"))
      rootId <- EitherT.fromOption[IO](
        root.hcursor.downField("folder").get[UUID]("id").toOption,
        ErrorCode.SkawauBadResponse
      )
      node <- sk(userId)(client.put(token, rootId, folder, name, body, length, mime))
      fileId <- EitherT.fromOption[IO](node.hcursor.get[UUID]("id").toOption, ErrorCode.SkawauBadResponse)
    } yield fileId

  /** 置いたファイルの中身を書き換える（skawau に新しい版が残る）. ファイルが消されていれば None. */
  def write(token: String, userId: UUID, fileId: UUID, data: Array[Byte], mime: String): Res[Option[UUID]] =
    EitherT(client.write(token, fileId, data, mime)).map(_ => Some(fileId)).recoverWith {
      case (404, _) => EitherT.rightT(None)
    }.leftSemiflatMap(failure(userId))

  def url(fileId: UUID): String = s"${client.cfg.url}/view/$fileId"

  /** 会議に参加したメンバーと共有する（閲覧のみ. skawau でメールアドレスが一致する人だけ）. 共有できた人数. */
  def share(token: String, owner: UUID, fileId: UUID, meetingId: UUID): IO[Int] =
    emails(meetingId, owner).flatMap {
      case Nil => IO.pure(0)
      case es =>
        client.call(token, Method.POST, "/api/users/lookup", Some(Json.obj("emails" -> es.take(100).asJson))).flatMap {
          case Left(_) => IO.pure(0)
          case Right(j) =>
            val uids = j.hcursor.downField("users").as[List[Json]].getOrElse(Nil)
              .flatMap(_.hcursor.get[UUID]("id").toOption).distinct
            // 4 人ずつ並べて共有する
            IO.parTraverseN(4)(uids)(uid =>
              client.call(
                token,
                Method.POST,
                s"/api/files/$fileId/shares",
                Some(Json.obj("kind" -> "user".asJson, "userId" -> uid.asJson, "permission" -> "view".asJson))
              ).map(_.isRight)
            ).map(_.count(identity))
        }
    }
}

object SkawauFiles {

  /** 接続できなかったときの RemoteJson の文言. */
  private val Unreachable = "skawau に接続できません"

  /** skawau の応答の状態から、エラーコード. */
  def codeOf(status: Int): ErrorCode = status match {
    case 403 => ErrorCode.SkawauForbidden
    case 413 => ErrorCode.SkawauFileTooLarge
    case 507 => ErrorCode.SkawauQuotaExceeded
    case _ => ErrorCode.SkawauSaveFailed
  }
}
