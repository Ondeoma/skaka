package skaka.api

import cats.effect.*
import sbirds.auth.UserEventHandler
import skaka.db.UserStore

/**
 * IdP（sruru）で使えなくなった・戻った利用者の処理（`/auth/user-events` の知らせと、1 日 1 回の照らし合わせから呼ばれる）.
 * 止める: 印（idp_revoked_at）を付け、画面のセッションを消し、会議の WebSocket（入っている・待機室）を今すぐ切る.
 * API トークン（OAuth で発行したもの・MCP も）は消さず、使うたびに印を見て断る. 切り損ねた接続も、見回り（Hub.reap）で切れる.
 * 戻す: 印だけを外す（管理者が付けた disabled は変えない）. 何度呼ばれても同じ結果になる. 知らない sub は何もしない.
 */
final class IdpUserEvents(users: UserStore, hub: Hub) extends UserEventHandler {

  def revoked(sub: String, reason: String): IO[Unit] =
    users.idpRevoke(sub, reason).flatMap(ids => hub.kickUsers(ids.toSet))

  def restored(sub: String): IO[Unit] = users.idpRestore(sub)
}
