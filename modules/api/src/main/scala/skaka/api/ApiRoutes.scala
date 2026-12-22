package skaka.api

import cats.effect.*
import cats.syntax.all.*
import org.http4s.*
import skaka.db.*

/** アプリのルートをまとめる（REST API・会議の WebSocket・MCP）. MCP は REST API をトークンで内部から呼ぶ. */
object ApiRoutes {

  /**
   * recorder は skawau（録画の保存先）、stt は Whisper（文字起こし）、minutes は skakapo（議事録）を設定したときだけ.
   * mcpOAuth は sruru につないでいるときだけ（Claude Code などが OAuth で MCP を使う）.
   */
  final case class Deps(oidc: Option[sbirds.auth.OidcClient],
                        users: UserStore,
                        rooms: RoomStore,
                        meetings: MeetingStore,
                        links: LinkStore,
                        hub: Hub,
                        skuaka: Option[SkuakaClient],
                        box: skaka.auth.SecretBox,
                        sessions: SessionAuth,
                        cfg: ApiConfig,
                        recordings: RecordingStore,
                        skawauLinks: SkawauStore,
                        oauth: OAuthStore,
                        idp: sbirds.auth.IdpDirectory,
                        recorder: Option[Recorder] = None,
                        stt: Option[SpeechToText] = None,
                        minutes: Option[MinutesService] = None,
                        mcpOAuth: Option[sbirds.mcp.McpServer.OAuthResource] = None,
                        avatarSync: sbirds.http.AvatarSync = sbirds.http.AvatarSync.none)

  /** REST API と MCP（WebSocket は SignalRoutes）. */
  def apply(d: Deps): HttpRoutes[IO] = {
    val rooms = new RoomRoutes(d)
    val rest = new AuthRoutes(d).routes <+> rooms.routes <+> new MeetingRoutes(d, rooms).routes <+>
      new SkuakaRoutes(d, rooms).routes <+>
      new SkawauRoutes(d).routes <+> new RecordingRoutes(d).routes <+>
      new OAuthRoutes(d.oauth, d.cfg.oauthClients, d.sessions, d.cfg).routes <+>
      d.minutes.fold(HttpRoutes.empty[IO])(new MinutesRoutes(_, d.sessions).routes) <+>
      d.stt.fold(HttpRoutes.empty[IO])(new SpeechRoutes(d.hub, _, d.sessions).routes)
    rest <+> new McpRoutes(rest, d.sessions, d.cfg.publicUrl, d.cfg.version, d.mcpOAuth).routes
  }
}
