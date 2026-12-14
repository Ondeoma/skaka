package skaka.db

import sbirds.db.*
import cats.effect.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 会議の記録の保存の期限（日数. None・0 は期限なしで消さない. CHAT_RETENTION_DAYS・TRANSCRIPT_RETENTION_DAYS・MINUTES_RETENTION_DAYS）.
 * 古いとみなす基準:
 *   - チャット・文字起こし: 会議が終わった時刻（meeting.ended_at）. 会議ごとにまとめて消え、会議中のもの（ended_at が無い）は消さない.
 *   - 議事録: 議事録を作った時刻（minutes.created_at）. 会議のあとで頼んだものも、頼んでから期限まで残る. 作っている途中（running）は消さない.
 *     skawau に置いた議事録のファイルは skawau の側のもので、ここでは消さない.
 */
final case class RetentionPolicy(chatDays: Option[Int] = None,
                                 transcriptDays: Option[Int] = None,
                                 minutesDays: Option[Int] = None) {
  def enabled: Boolean = List(chatDays, transcriptDays, minutesDays).exists(_.nonEmpty)
}

/** 消した件数. */
final case class RetentionResult(chat: Int, transcript: Int, minutes: Int) {
  def total: Int = chat + transcript + minutes
}

/** 保存の期限を過ぎた会議の記録を消す. */
final class RetentionStore(xa: Transactor[IO]) extends TxStore(xa) {
  import RetentionStore.*

  /** 期限を過ぎたものを消す（期限の無いものは 0 件）. */
  def purge(policy: RetentionPolicy, now: Instant): IO[RetentionResult] = {
    def cutoff(days: Option[Int])(f: Instant => IO[Int]): IO[Int] =
      days.fold(IO.pure(0))(d => f(now.minus(d.toLong, ChronoUnit.DAYS)))
    for {
      c <- cutoff(policy.chatDays)(purgeChat)
      t <- cutoff(policy.transcriptDays)(purgeTranscript)
      m <- cutoff(policy.minutesDays)(purgeMinutes)
    } yield RetentionResult(c, t, m)
  }

  /** before より前に終わった会議のチャット. */
  def purgeChat(before: Instant): IO[Int] = batched(
    sql"""delete from chat_message where id in (
            select c.id from chat_message c join meeting m on m.id = c.meeting_id
            where m.ended_at < $before limit $Batch)"""
  )

  /** before より前に終わった会議の文字起こし. */
  def purgeTranscript(before: Instant): IO[Int] = batched(
    sql"""delete from transcript_line where id in (
            select t.id from transcript_line t join meeting m on m.id = t.meeting_id
            where m.ended_at < $before limit $Batch)"""
  )

  /** before より前に作った議事録（作っている途中のものは除く）. */
  def purgeMinutes(before: Instant): IO[Int] = batched(
    sql"""delete from minutes where id in (
            select id from minutes where created_at < $before and status <> 'running' limit $Batch)"""
  )

  /** Batch 件ずつ、残りが無くなるまで消す（1 回のトランザクションを長くしない）. */
  private def batched(q: Fragment): IO[Int] = {
    def loop(acc: Int): IO[Int] =
      tx(q.update.run).flatMap(n => if n < Batch then IO.pure(acc + n) else loop(acc + n))
    loop(0)
  }
}

object RetentionStore {

  /** 1 回のトランザクションで消す件数. */
  val Batch: Int = 5000
}
