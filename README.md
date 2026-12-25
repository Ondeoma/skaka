# skaka

<p align="center"><img src="frontend/public/logo.svg" width="112" height="112" alt="skaka のロゴ"></p>

skaka は、チームのための Web 会議システムです（ブラウザだけで使えます. アプリのインストールは要りません）。ログインは OpenID Connect（OIDC）。ライセンス: MIT

- **会議室**: URL（`/r/abc-defg-hij`）で入る. 1人に1つの「自分の会議室」（ずっと同じ URL）と、定例会議などのための会議室を作れる.
  ホームから「すぐに会議を始める」、コード・URL を入れて入る、最近入った会議室
- **会議**: カメラ・マイク（オン・オフ、機器の選択、スピーカーの選択）、画面共有（音声付きのタブも）、
  ギャラリー（全員を並べる）とスピーカー（話している人・画面共有を大きく）の表示、枠の固定（自分が共有している画面も）・全画面、話している人の枠を光らせる、
  挙手、リアクション（👍 👏 😂 🎉 など）、チャット（全員宛・個別. URL はリンクに）、参加者の一覧、経過時間、入退室の音、
  入る前にカメラ・マイクを確かめる画面、キーボードの操作（`m` マイク・`v` カメラ・`h` 挙手・`c` チャット・`p` 参加者・`g` 表示）
- **送る映像・音声の品質**（カメラ・マイクの設定. 端末ごとに保存し、会議中もすぐ反映）: カメラの解像度（360p〜1080p）・フレームレート（15〜30fps）・
  画質（節約・自動・高画質）、画面共有（文字をくっきり・動きをなめらかに）、マイクのエコー除去・雑音抑制・音量の自動調整、高音質（128kbps）
- **背景のぼかし・差し替え**（カメラ・マイクの設定. 端末ごとに保存）: なし・ぼかし・強くぼかす・用意した画像（部屋・青空・紺・skaka）・自分の画像.
  人物の切り抜き（MediaPipe）は端末の中で行い、映像を外に送らない. 初回は切り抜きの WASM（約14MB）を読み込む. WebGL2 が使えるブラウザで使える
- **主催者**（会議室の持ち主と、主催者にした人）: マイクをオフにする（1人・全員）、挙手を下ろす、主催者にする・外す、退出させる、
  会議のロック（新しく入れなくする）、全員の会議を終了
- **待機室**: ゲスト（ログインしない人）は待機室で待ち、主催者（いなければチームのメンバー）が許可してから入る.
  会議室ごとに、メンバーも待機室で待たせる設定ができる
- **ゲスト**: 会議室ごとに、ログインしない人も URL から入れるようにできる（名前を入れて待機室へ）
- **アイコン**: 設定の画面で画像を選ぶと、中央を正方形に切り抜いて保存する（PNG・JPEG・GIF・WebP。消すと IdP（sruru など）の画像に戻る）. カメラがオフのときや参加者の一覧に出る. sruru の管理画面でアイコンの連携を有効にしたときは、変えたアイコンを skaka には保存せず sruru に送り、表示も sruru のアイコンにする（連携をやめると保存したアイコンに戻る）
- **会議の履歴**: いつ・誰が入って出たか、全員宛のチャットの記録（コピー・Markdown でダウンロード）
- **skuaka（カレンダー）との連携**: 設定で skuaka の API トークンを登録すると
  - ホームに今後7日の予定が並び、会議室のある予定は「参加」から入れる（予定の場所に skaka の URL がある予定）
  - 「会議の予定を立てる」で、会議室を作って skuaka に予定を作り、参加者を招待する（場所に会議室の URL が入る）
  - 既存の予定に「会議室を付ける」（予定の場所に会議室の URL を足す. 繰り返しの予定もそのまま）
  - 逆向き: skuaka で予定を登録するときに「Web 会議（skaka）を付ける」. skuaka が OAuth で skaka を使い、会議室を作って場所に URL を入れる
    （取り決めは [docs/skuaka-integration.md](docs/skuaka-integration.md)）
- **録画（保存先は skawau）**: 主催者が会議中に「その他」→「録画する」. 参加者全員に「録画中」と表示する.
  録画する人のブラウザが全員の映像（画面共有があれば大きく）と音を1つにまとめて録り、録り終えると、その人の skawau の「skaka 録画」フォルダに置いて、
  会議に参加したメンバーと共有する（閲覧のみ）. 会議の記録の画面から skawau で開ける. skawau とは設定の画面で OAuth で連携する
- **文字起こし（自前の Whisper）**: 主催者が会議中に「その他」→「文字起こしを始める」. 参加者全員に「文字起こし中」と表示する.
  各自のブラウザが自分のマイクの音を話の切れ目ごとに切り出してサーバーへ送り、サーバーが Whisper（OpenAI 互換の API）で日本語の文字にする.
  音声は人ごとに分かれている（メッシュ）ので、話した人を推定せずに確実に区別できる. 話した人の名前で全員に字幕を出し（「字幕を隠す」もできる）、会議の記録に残す
- **議事録・要約（skakapo）**: 会議の記録の画面で「skakapo で議事録を作る」. 参加者・文字起こし・チャットを Markdown のファイルにして skakapo に依頼し、
  エージェントの返事（要約・決まったこと・宿題・話し合ったこと）を取り込む. skakapo の会話で直してもらい「取り込み直す」こともできる.
  取り込んだ議事録は、頼んだ人の skawau の「skaka 議事録」フォルダに Markdown で置き、会議に参加したメンバーと共有する（閲覧のみ. 取り込み直すと同じファイルを書き換え、版が残る）
  skakapo とは設定の画面で API トークン（読み書き）を登録して連携する（依頼はその人の skakapo の会話になり、skakapo のクレジットを使う）
- **API トークンと MCP**: 設定の画面で作成・失効（読み書き / 参照のみ、有効期限）. `Authorization: Bearer skaka_…` で画面と同じ REST API を呼べる.
  `POST /mcp`（Streamable HTTP）で、MCP に対応した AI アシスタントから会議室・会議の記録・会議の予定を扱える
- 画面の色（自動・ライト・ダーク）、スマホの幅

技術: Scala 3.9 LTS、Cats Effect 3、http4s 1.0（マイルストーン版. WebSocket）、doobie、Flyway、PostgreSQL 17、
Scala.js + [Scalactive](https://github.com/Ondeoma/scalactive)、Vite、WebRTC（メッシュ）。設計は [docs/design.md](docs/design.md) を参照してください。

兄弟のシステム: skea（タスク管理）、skiwi（Wiki）、skawau（ファイル共有）、skuaka（カレンダー）、skakapo（AI エージェント）。

## 構成

| モジュール | 内容 |
|---|---|
| `modules/shared` | バックエンドと画面（Scala.js）で共有する API の型と、会議中のやり取り（WebSocket）の型（circe） |
| `modules/core` | 会議の状態の変化（入る・待機室・主催者の操作・チャット. 純粋な関数）と、予定から会議室の URL を探す処理 |
| `modules/db` | doobie のストア、Flyway のマイグレーション |
| `modules/auth` | OIDC（Authorization Code + PKCE + nonce、ID トークンの署名の検証（JWKS）、IdP からのログアウト）、暗号化 |
| `modules/devidp` | 開発・テスト用の簡易 OIDC プロバイダ（本番では使わない） |
| `modules/api` | http4s のルート（認証・会議室・会議の WebSocket・履歴・skuaka・skawau との連携・録画・MCP） |
| `modules/app` | 起動・設定（環境変数）・画面の配信 |
| `modules/web` | 画面（Scalactive の `.st` 単一ファイルコンポーネント）と WebRTC（`Meeting.scala`） |
| `frontend/` | Vite（Scala.js の出力をまとめてビルドする） |

## 開発

必要なもの: JDK 25、sbt、Node.js、Docker。

```bash
docker compose -f docker-compose.dev.yml up -d --wait   # PostgreSQL（:54350. テスト用の DB skaka_test も作る）
scripts/dev-restart.sh                                   # バックエンドを :8096 で起動（DEV_LOGIN=true. 名前だけでログインできる）
(cd frontend && npm install && npm run dev)              # 画面の開発サーバー http://localhost:5177（/api・/auth・/oauth・/ws・/mcp は :8096 へ中継）
sbt ~web/fastLinkJS                                      # 画面の変更を再リンクし続ける（ブラウザを再読み込みすると反映）
```

カメラ・マイク・画面共有は、ブラウザが「安全な場所」とみなすページ（`https://` か `http://localhost`）でだけ使えます。
同じパソコンの2つのタブ（別のブラウザのプロファイル）で入ると、2人の会議を試せます。

**OIDC で試す**: 開発用の IdP（:9096）を起動し、バックエンドを OIDC の設定で起動し直します。

```bash
scripts/dev-idp.sh
OIDC=dev scripts/dev-restart.sh
```

**skuaka と試す**: skuaka の開発環境（画面 :5175）を起動しておくと、`SKUAKA_URL=http://localhost:5175`（`scripts/dev-env.sh` の既定）で連携できます。
skuaka の設定の画面で「読み書き」の API トークンを作り、skaka の設定の画面に貼り付けてください。

**skawau と試す（録画）**: skawau の開発環境（画面 :8092）を起動しておくと、`SKAWAU_URL=http://localhost:8092`（`scripts/dev-env.sh` の既定）で連携できます。
skawau 側の `scripts/dev-env.sh` の `OAUTH_CLIENTS` に skaka（`read write`）が登録してあります。skaka の設定の画面で「skawau と連携する」を押して許可してください。

**文字起こしを試す**: OpenAI 互換の Whisper のサーバー（speaches・faster-whisper-server・whisper.cpp の server など）を手元で起動し、
`WHISPER_URL=http://localhost:8000/v1 WHISPER_MODEL=<そのサーバーのモデル名> scripts/dev-restart.sh` で起動し直します。

**skakapo と試す（議事録）**: skakapo の開発環境（画面 :5199）を起動しておくと、`SKAKAPO_URL=http://localhost:5199`（`scripts/dev-env.sh` の既定）で連携できます。
skakapo の設定の画面で「読み書き」の API トークンを作り、skaka の設定の画面に貼り付けてください。

テスト（会議の状態の変化・WebM の長さの補正・OIDC の検証・開発用 IdP と偽の skuaka・skawau を使った通しのテスト. DB は docker-compose.dev.yml）:

```bash
sbt test
```

**DB マイグレーション**（`modules/db/src/main/resources/db/migration`）: スキーマを変えるときは新しい番号の `V<n>__*.sql` を追加し、適用済みのファイルは書き換えないでください。

## 配布・起動

```bash
scripts/dist.sh                   # dist/lib/*.jar と dist/static（画面）を作る
java -cp 'dist/lib/*' skaka.app.Main
```

Docker: `scripts/dist.sh` のあと `docker build -f deploy/docker/app.Dockerfile -t skaka .`

環境変数（すべては `modules/app/src/main/scala/skaka/app/Config.scala`）:

| 変数 | 内容 |
|---|---|
| `DATABASE_URL` / `DATABASE_USER` / `DATABASE_PASSWORD` | PostgreSQL（`jdbc:postgresql://…`） |
| `PUBLIC_URL` | 公開 URL（`https://` なら Cookie に Secure が付く. 会議室の URL にも使う） |
| `OIDC_ISSUER` / `OIDC_CLIENT_ID` / `OIDC_CLIENT_SECRET` | OIDC. IdP には Redirect URI `${PUBLIC_URL}/auth/callback`、ログアウト後の戻り先 `${PUBLIC_URL}/` を登録する. sruru では、アプリの設定に `user_update_uri = ${PUBLIC_URL}/auth/user-events` も登録する（sruru で使えなくなった人を skaka でも止める: 画面のセッションを消し、API トークン・MCP を断り、会議・待機室の接続を切る. sruru で戻すと自動で戻る. 1 日 1 回の照らし合わせもある） |
| `OIDC_SCOPES` | 要求するスコープ（既定 `openid profile email`） |
| `OIDC_GROUPS_CLAIM` / `OIDC_ALLOWED_GROUPS` | 所属グループのクレーム名（既定 `groups`）と、ログインを許すグループ（カンマ区切り. 未設定ならだれでも） |
| `SESSION_DAYS` | ログインの有効日数（既定 14） |
| `ICE_SERVERS` | WebRTC の STUN・TURN（JSON. 例 `[{"urls":["stun:turn.example.com:3478"]}]`. 既定は空で、外部の公開 STUN は使わない. 会議はメッシュなので、本番では自前の STUN か TURN（下）が無いと NAT の向こうの参加者とつながらない. どちらも無いと起動のときに警告を出す） |
| `TURN_URLS` / `TURN_SECRET` / `TURN_TTL_HOURS` | TURN サーバー（coturn の `use-auth-secret`）. 入室が決まった参加者ごとに一時的な認証情報を作る（既定 12 時間有効. ゲストは 3 時間まで. 待機室の人には渡さない） |
| `SKUAKA_URL` | 連携する skuaka の URL（未設定なら連携の機能を出さない） |
| `SECRET_KEY` | skuaka・skawau・skakapo のトークンを DB に暗号化して保存する鍵（32 文字以上の乱数. 必須. 開発用のログインのときだけ省ける. 入れ替えるときは前の値を `SECRET_KEY_PREVIOUS` に入れる） |
| `SECRET_KEY_PREVIOUS` | 前の `SECRET_KEY`（カンマ区切りで複数可）。`SECRET_KEY` を入れ替えるときだけ入れる。起動のときに保存したトークンを今の鍵に書き直す（ログの `[secret-rewrap]`）ので、済んだら外す |
| `SKAWAU_URL` / `SKAWAU_CLIENT_ID` / `SKAWAU_CLIENT_SECRET` | 録画の保存先の skawau（3つとも設定したときだけ録画できる）. skawau の `OAUTH_CLIENTS` に、同じ id・secret と `redirectUri` = `${PUBLIC_URL}/api/integrations/skawau/callback`、`scopes` = `["read","write"]` を登録する |
| `SKAWAU_INTERNAL_URL` | このサーバーから見た skawau の URL（既定は `SKAWAU_URL`） |
| `RECORDING_DIR` | 録画中の一時ファイルを置くディレクトリ（skawau と連携するときは必須. 開発用のログインのときだけ省けて、OS の一時ディレクトリの `skaka-recordings`. 1時間でおよそ 0.5〜1GB. 保存できなかった録画は 7 日で消す. 空きが 1 録画の上限より少ないと録画を始めない） |
| `RECORDING_MAX_MB` | 1つの録画の上限（既定 8192） |
| `WHISPER_URL` | 文字起こしに使う Whisper のサーバー（OpenAI 互換の API の `/v1` まで. 例 `http://whisper:8000/v1`）. 未設定なら文字起こしの機能を出さない |
| `WHISPER_MODEL` | Whisper のモデルの名前（そのサーバーでの名前. 既定 `whisper-1`. 例: speaches なら `Systran/faster-whisper-large-v3`・日本語向けの `kotoba-tech/kotoba-whisper-v2.0-faster`） |
| `WHISPER_LANGUAGE` / `WHISPER_API_KEY` / `WHISPER_CONCURRENCY` / `WHISPER_PROMPT` | 言語（既定 `ja`）・API キー（要るサーバーだけ. Bearer で送る）・同時に送る数（既定 2）・認識のヒントにする文（社名・用語など） |
| `SKAKAPO_URL` | 議事録・要約を頼む skakapo の URL（未設定なら議事録の機能を出さない） |
| `SKAKAPO_INTERNAL_URL` / `SKAKAPO_REQUEST_TYPE` | このサーバーから見た skakapo の URL（既定は `SKAKAPO_URL`）・議事録を頼むときの依頼の種類（項目 `title`・`description` を持つもの. 既定 `other`） |
| `CHAT_RETENTION_DAYS` / `TRANSCRIPT_RETENTION_DAYS` / `MINUTES_RETENTION_DAYS` | チャット・文字起こし・議事録を残す日数（未設定・0 は期限なしで消さない. 既定）. 設定すると、期限を過ぎたものを 1 日 1 回消す（複数台でも 1 ノードだけ. 消した件数はログの `[skaka] retention:`）. 古いとみなす基準は、チャット・文字起こしは会議が終わった時刻（会議中のものは消さない）、議事録は作った時刻（作っている途中のものは消さない. skawau に置いたファイルは消さない）. 会議の履歴（いつ・誰が入ったか）は残る |
| `OAUTH_CLIENTS` | skaka を使う外部のサービス（skuaka）. `[{"id":"skuaka","secret":"…（16文字以上）","redirectUri":"https://…/api/integrations/skaka/callback","name":"skuaka","scopes":["read","write"]}]`. 発行したトークンで呼べるのは、会議室の作成（`POST /api/rooms`）・予定の写しの更新（`PUT /api/rooms/{コード}/event`）・`GET /api/me` だけ |
| `RATE_LIMIT_AUTH` / `RATE_LIMIT_PUBLIC` | IP ごとの1分あたりの回数の上限。ログインと OAuth の認可の画面（`/auth/…`・`/oauth/authorize`、既定 20）と、OAuth のトークンの発行・失効（`/oauth/token`・`/oauth/revoke`）・ログインなしで使える会議室の入口（`/api/rooms/{コード}/entry`・`join`）（既定 120）。0 で制限しない。超えたら 429 |
| `TRUSTED_PROXIES` | リバースプロキシの IP か CIDR（カンマ区切り）。そこから来た要求だけ `X-Forwarded-For` から利用者の IP を読む。未設定なら直接つないできた相手の IP で数える（リバースプロキシの後ろに置くときは必ず設定する） |
| `HTTP_PORT` | 待ち受けるポート（既定 8080） |
| `BIND_HOST` | 待ち受けるアドレス（既定 `0.0.0.0`。`DEV_LOGIN` のときは既定 `127.0.0.1`） |
| `STATIC_DIR` | ビルド済みの画面（`dist/static`） |
| `OTEL_EXPORTER_OTLP_ENDPOINT` / `OTEL_EXPORTER_OTLP_HEADERS` | ログ・メトリクス・トレースの送り先（skorimako の URL と `Authorization=Bearer sko_…`（ingest のキー））。未設定なら送らない。そのほか OpenTelemetry の標準の `OTEL_*` が使える |
| `LOG_FORMAT` / `LOG_LEVEL` | 標準出力のログの形（`text`（既定）・`json`）と水準（既定 `INFO`）。ログにはトレースの ID と操作したユーザーが付く |
| `SKORIMAKO_RUM_TOKEN` / `SKORIMAKO_RUM_URL` / `SKORIMAKO_RUM_SAMPLE_RATE` | 画面のブラウザの観測（skorimako の RUM）。トークンは skorimako の管理の画面で登録したアプリのもの。URL を省略すると `SKORIMAKO_URL` |
| `VAPID_SUBJECT` | プッシュ通知（PWA）の連絡先（`mailto:…` か `https://…`。省略すると `PUBLIC_URL`）。VAPID の鍵は初回の起動で作って DB に保存する |
| `DEV_LOGIN` | `true` で開発用のログイン（名前だけ。OIDC を設定しないときだけ）。`PUBLIC_URL` が手元（`localhost`・`127.0.0.1`・`[::1]`・`*.localhost`）か、sweka のプレビュー（`DEPLOY_ENV=preview`）のときだけ使える（それ以外では起動しない） |

### 会議の通信（WebRTC）について

- 映像・音声は参加者どうしが直接送り合います（メッシュ. サーバーは中継しません）. 人数が増えるほど各端末が送る量が増えるため、
  自動で映像の送る量を下げます. 目安は 2〜8 人、上限は 50 人（会議室ごと）です.
- メッシュなので、参加者どうし（ゲストを含む）には互いの IP アドレスが見えます（TURN だけを使わせる設定にしない限り）.
- 社内の LAN の中ではそのままつながりますが、会社の外・モバイル回線・厳しいファイアウォールの中からは、**TURN サーバー**が必要になることがあります.
  coturn を `use-auth-secret` で動かし、`TURN_URLS=turn:turn.example.com:3478,turns:turn.example.com:5349` と `TURN_SECRET` を設定してください.
  TURN の認証情報は、入室が決まった人（待機室で許可された人）にだけ渡します. coturn の側でも、社内・ループバックのアドレスへの中継を断り
  （`denied-peer-ip=10.0.0.0-10.255.255.255`・`172.16.0.0-172.31.255.255`・`192.168.0.0-192.168.255.255`・`127.0.0.0-127.255.255.255`・`::1` など）、
  1 人・全体の量に上限を置いてください（`user-quota`・`total-quota`）.
- 定員は会議に入っている人で数えます（50 人. 主催者は満員でも入れます）. 待機室には別に 20 人まで待てます.
  主催者が退出させた人は、その会議の間は入り直しても待機室に回ります.
- 会議中の状態はアプリのメモリにあります. 複数ノードで動かすときは、同じ会議室が同じノードに届くように（`/ws/` と `/api/rooms/{code}/join` を
  会議室のコードで振り分けるか、スティッキーセッションで）してください.
- リバースプロキシでは `/ws/` の WebSocket（`Upgrade` ヘッダー）を通してください.

### OIDC の IdP の設定

OpenID Connect の Discovery（`/.well-known/openid-configuration`）に対応した IdP で使えます。

- クライアントの種類: コンフィデンシャル（クライアントシークレットあり）、フロー: Authorization Code（PKCE の S256 を使う）
- Redirect URI: `${PUBLIC_URL}/auth/callback`
- ログアウト後の戻り先（post_logout_redirect_uri）: `${PUBLIC_URL}/`
- ID トークンに `email`・`name` があると、会議の予定に招待する相手（skuaka）や、録画を共有する相手（skawau）を探せます
- IdP が sruru なら、まだ一度も skaka にログインしていない人も招待する相手の候補に出ます（探すときに sruru の利用者を先に登録する）

## API トークンと MCP

設定の画面（右上のメニュー →「設定」）の「API トークンと MCP」でトークンを作ります。値は作成したときだけ表示され、DB には SHA-256 だけを保存します。
トークンの権限は作った人と同じで、「参照のみ」のトークンは GET（MCP では参照のツール）だけが使えます。トークンの作成・失効は画面からだけできます。

REST API（一覧は `GET /api/endpoints`）:

```bash
curl -H "Authorization: Bearer skaka_…" https://meet.example.com/api/rooms
```

MCP（URL は `${PUBLIC_URL}/mcp`、トランスポートは Streamable HTTP）. MCP クライアントの設定の例:

```json
{
  "mcpServers": {
    "skaka": {
      "type": "http",
      "url": "https://meet.example.com/mcp",
      "headers": { "Authorization": "Bearer skaka_…" }
    }
  }
}
```

| ツール | 内容 |
| --- | --- |
| `get_me` | 自分の情報・タイムゾーン・今日の日付 |
| `list_rooms` / `get_room` | 会議室の一覧（入っている人数）・会議室の情報といま入っている人 |
| `create_room` / `update_room` / `delete_room` | 会議室の作成・変更・削除 |
| `list_meetings` / `get_meeting` | 会議の履歴・参加者とチャットの記録（議事録や要約に） |
| `list_recordings` | 会議の録画と、skawau で開く URL |
| `list_upcoming` | skuaka の今後の予定と、その会議室 |
| `schedule_meeting` | 会議の予定を立てる（会議室を作り、skuaka に予定を作って招待） |
| `add_room_to_event` | skuaka の予定に会議室を付ける |
| `list_api_endpoints` / `call_api` | 専用のツールがない操作を REST API で |

MCP のツールでは、日時をトークンの持ち主のタイムゾーン（`yyyy-MM-ddTHH:mm`）で読み書きします。会議室はコードか URL で指定できます。

## 同梱しているもの

- 人物の切り抜きのモデル `frontend/public/models/selfie_segmenter_landscape.tflite`（Google MediaPipe. Apache License 2.0）
- ビルドのときに `@mediapipe/tasks-vision`（Apache License 2.0）の WASM を `dist/static/assets/mediapipe-{版}/` に入れる
- ロゴ・背景の画像（`frontend/public/`）は skaka のために作ったもの（MIT）

