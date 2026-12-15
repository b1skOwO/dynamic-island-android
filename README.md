# Dynamic Island for Android (Xiaomi 13T)

`jp.co.kosku.dynamicisland` は、Xiaomi 13T（Android 15 / targetSdk 35、minSdk 31）向けの独立した Android アプリです。画面上部のカメラ穴付近に常駐オーバーレイ（「島」）を表示し、再生中のメディア情報と歌詞同期、タイマー、通知アイコンと新着通知の一時表示をまとめて提示します。

> この README は実装済みのコードに存在する挙動のみを記載しています。実機（Xiaomi 13T）での動作確認・インストールは行っていません。

---

## 主な機能

- **オーバーレイ島**: `SYSTEM_ALERT_WINDOW` を使った `TYPE_APPLICATION_OVERLAY` ウィンドウを、常駐フォアグラウンドサービス（`specialUse`）から表示します。
- **メディア表示**: `MediaSessionManager` から再生中セッションのタイトル・アーティスト・アルバム・アルバムアートを取得し、折りたたみ／展開表示します。展開時は再生/一時停止、前後スキップ、シークバーを操作できます（セッションが対応を報告している操作のみ有効）。
- **歌詞同期**: 再生中トラックのメタデータから LRCLIB（`https://lrclib.net/api/get`）を検索し、タイムスタンプ付き歌詞（LRC）を現在位置に合わせて表示します。単語タイムスタンプがある場合は段階ハイライトします。
- **タイマー**: 通知の chronometer または `alarm` / `timer` / `stopwatch` カテゴリからタイマーを推定し、残り時間（または経過時間）を表示します。通知にアクションがあれば展開表示から実行できます。
- **通知**: 通常通知のアプリアイコンを最大 4 件＋オーバーフロー件数で表示し、展開すると一覧から通知をタップして開けます。音楽再生中に新着通知が来ると、通知元アプリのアイコンと名前だけを一定時間表示します。
- **設定画面**: 権限状態の確認と設定ジャンプ、オーバーレイの開始/停止、表示・歌詞設定、島の横・縦位置調整、Xiaomi（MIUI / HyperOS）向けの追加設定ボタンを備えます。
- **選択アプリ中の非表示**: ゲームなど対象アプリを設定画面で選ぶと、そのアプリが前面にある間は島を隠します。初期状態は OFF で、対象判定には任意の「使用状況へのアクセス」が必要です。

通常の表示優先度は **再生中メディア > タイマー > 一時停止中メディア > 通知 > 待機** です。再生中に新着通知が来た場合だけ、通知元アプリ表示が一時的にメディア表示を置き換えます。下位の状態は展開表示のセカンダリ行に残ります。

---

## 対象環境とビルド設定

| 項目 | 値 |
|---|---|
| applicationId / namespace | `jp.co.kosku.dynamicisland` |
| minSdk / targetSdk / compileSdk | 31 / 35 / 35 |
| バージョン | 1.0 (versionCode 1) |
| 言語 / UI | Kotlin 2.0.21、Jetpack Compose（BOM 2024.12.01、Material3） |
| AGP / Java | Android Gradle Plugin 8.9.2 / Java 17 |
| 主な依存 | coroutines 1.9.0、lifecycle 2.8.7、activity-compose 1.9.3 |

---

## アーキテクチャ

```
app/src/main/java/jp/co/kosku/dynamicisland/
├── DynamicIslandApp.kt            Application。プロセス共有の AppContainer を生成
├── AppContainer.kt                依存の配線、状態フロー、歌詞検索の起動、メディア操作
├── core/settings/IslandSettings.kt  SharedPreferences 永続化 + StateFlow
├── core/time/                      MonotonicClock（単調時刻の抽象）
├── domain/
│   ├── StateCoordinator.kt         メディア/タイマー/通知/待機の優先度解決（純粋関数）
│   ├── TimerDetector.kt            通知からのタイマー推定（純粋関数）
│   └── model/IslandState.kt        IslandUiState / IslandContent などのモデル
├── lyrics/
│   ├── model/                      Lyrics, SyncedLine, FetchResult, LookupState 等
│   ├── parser/                     LrcParser, KrcParser, TtmlParser, ParserLimits
│   ├── provider/LyricsProvider.kt  LyricsProvider インターフェース + LrcLibProvider
│   ├── lookup/                     LyricsLookupService（非同期検索の窓口）, LyricsLookupRace
│   ├── ranking/LyricsRanker.kt     候補の整合性検証とスコアリング
│   ├── cache/                      LyricsCache（LRU） + ProviderRateLimiter（トークンバケット）
│   └── sync/                       PositionResolver, LyricsTimeline, PlaybackGate
├── service/
│   ├── IslandNotificationService.kt  NotificationListenerService。通知とメディアセッションを収集
│   └── IslandOverlayService.kt       フォアグラウンドサービス。Compose オーバーレイを保持
└── ui/
    ├── MainActivity.kt             権限確認・設定画面（Compose）
    ├── island/DynamicIslandComposables.kt  島の折りたたみ/展開 UI とティッカー
    └── lyrics/LyricsView.kt        歌詞表示（行送り、単語ハイライト、マーキー）
```

### データフロー

1. `IslandNotificationService`（通知アクセス権限が必要）が通知とメディアセッションを監視し、`AppContainer` の `StateFlow` を更新します。
2. `AppContainer` がメディアスナップショットの変化を `LyricsLookupService.update()` に渡します。同一トラックでは再検索しません。
3. `StateCoordinator.resolve()` が各状態を統合し、`islandState` を生成します。歌詞・タイマー・通知は画面更新のたびに現在時刻から再計算されます。
4. `IslandOverlayService` が `TYPE_APPLICATION_OVERLAY` の `ComposeView` で `DynamicIslandRoot` を描画します。ウィンドウは画面幅 × 520dp の固定サイズで、島の矩形だけをタッチ領域として指定します。`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL` とディスプレイカットアウト常時使用を設定し、位置は横 -80〜80dp、縦 0〜64dp（既定は中央・上端から 8dp）です。
5. 展開・縮小はComposeの `AnimatedContent` とspring `SizeTransform` で行い、WindowManagerのウィンドウは毎フレームリサイズしません。歌詞表示中は約30fps、メディア再生中またはタイマー動作中は1秒ごとに `tick()` を呼び、停止・待機中はポーリングしません。30fpsの時刻収集は表示中の子Composableに閉じています。

### メディアと位置解決

- メディアセッションは通知リスナーのコンポーネント権限で取得し、再生中セッションを優先して選択します。
- 位置は `PlaybackState` のサンプル時刻（`lastPositionUpdateTime`）と単調時刻から補間し、0〜曲長にクランプします。一時停止中は進みません。
- `PlaybackGate` は同一トラックで位置が 2 秒以上連続して進んだ場合に歌詞表示を許可し、一時停止・トラック変更・5 秒の停滞・シークバックで閉じます。OS の位置情報が古い/固着している間の誤同期を避けるためです。
- 一時停止中も直近のメディアと操作ボタンを保持します。タイマーが動作中ならタイマーが優先され、メディアは展開時のセカンダリ行に残ります。
- アルバムアートは埋め込みビットマップまたは URI から取得し、長辺 512px 以下に縮小します。同じトラックidentityでは再生状態の更新ごとに再スケール／再デコードしません。

### 歌詞パイプライン

- **プロバイダー**: 同梱は LRCLIB のみです。まず `/api/get` を試し、ミス時はアルバム名なしで再試行した後、`/api/search` の候補をランキングします。レスポンスが `instrumental` の場合は検索を打ち切ります。
- **トラック同一性**: 正規化したアーティスト名・タイトルで判定し、アルバム名と曲長はidentityから除外します。タイトルかアーティストが空の場合は検索しません。
- **検索の開始条件**: 同一キーが 2 秒（`settleMs`）継続した場合のみ検索します。キー変更・結果到着時に世代番号を照合し、古い曲の結果は破棄します。
- **キャッシュ**: LRU 256 件（`providerId|identity` キー）。`Found` と決定的な `Miss` のみ保存し、`Failed` は保存しません。
- **レート制限**: プロバイダーごとにトークンバケット（burst 10、以降 0.5 request/秒、1 リクエストで 1 トークン消費）。
- **レース**: 未キャッシュのプロバイダーを並列実行し、最初の `Found` から 2 秒の猶予、全体で 12 秒の締切で打ち切ります。各プロバイダー呼び出しにはタイムアウト（既定 8 秒）を適用します。
- **ランキング**: 曲長差 ±3 秒超または最終行が曲長 +2 秒を超える候補を除外し、複数候補では行テキストの整列から中央値ずれ 2.5 秒超・ドリフト 1.5 秒超の候補を除外します。残りを整合性・曲長一致・単語同期・プロバイダー優先度で採点します。
- **表示**: 同期歌詞（`syncedLines`）が取得でき、再生ゲートが開いているときだけ歌詞を表示します。表示幅に収まる歌詞行は中央揃え、長くてはみ出す行は左揃えのマーキー表示です。同期歌詞がないプレーン歌詞のみのレスポンスは取得されますが島には表示されず、曲名・アーティスト表示になります。
- **パーサー**: LRC（複数タイムスタンプ、`[offset:]`、拡張単語タグ `<mm:ss.xx>`、プレーン歌詞）、KRC（`krc1` ヘッダー + XOR + zlib、単語タイミング）、TTML（`<p>`/`<span>`、`ttm:role="x-bg"`、XXE 無効、深さ制限）を実装しています。現状、LRCLIB 経由で実際に使われるのは LRC パーサーのみで、KRC/TTML パーサーはプロバイダー未接続です。
- **安全上限**: 最大 2000 行、時刻は 24 時間以内、TTML の XML 深さ 32、KRC 展開後 2MB など。不正入力は例外ではなく `ParseResult.Error` を返します。

### タイマーと通知

- 通知リスナーは自パッケージの通知とグループサマリーを除外し、進行中・メディアスタイルの通知を「通知アイコン一覧」から除外します（タイマー検出には利用）。
- 新着通知は、進行中でもメディアスタイルでもなく、タイトルまたは本文がある場合のみ一時表示（既定 3 秒）します。音楽再生中は、通知元アプリのアイコンと名前だけを表示し、期限後に通常の音楽表示へ戻ります。
- 通知タップは元の `contentIntent` を発火し、失敗時は対象アプリの起動インテントを試します。
- タイマーはメディアスタイルでない通知で、chronometer を持つかカテゴリが `alarm` / `timer` / `stopwatch` のものを候補にし、スコア順で 1 件を選びます。`Notification.when` を目標時刻として単調時刻に変換します。chronometer がある場合、カウントダウン指定または `alarm`/`timer` カテゴリならカウントダウン、それ以外はカウントアップとして扱います。展開表示のアクションボタンは通知のアクション `PendingIntent` を実行します。
- タイマーは元の通知が消えると島からも消えます。0 秒に達しても自動で消えず、一時停止状態の検出は行いません（`isPaused` は常に false）。

---

## 権限と開始手順

### 使用する権限（AndroidManifest.xml）

| 権限 | 用途 |
|---|---|
| `SYSTEM_ALERT_WINDOW` | 他アプリの上に島を表示 |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | 常駐オーバーレイサービス（`specialUse`、サブタイプ説明を manifest に記載） |
| `POST_NOTIFICATIONS` | Android 13+ で常駐通知を表示 |
| `INTERNET` | LRCLIB への歌詞取得 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | バッテリー最適化の除外をユーザーに依頼 |
| `QUERY_ALL_PACKAGES` | 通知元アプリのラベル・アイコン解決、非表示対象アプリ一覧の取得（Google Play 外配布前提） |
| `PACKAGE_USAGE_STATS` | 選択したアプリが前面にあるかの判定（機能を有効にした場合のみ） |

`android:allowBackup="true"` は意図的に有効にしています。Androidのバックアップ／端末移行で、選択アプリなどのローカル設定を引き継げるようにするためです。アプリはアカウントや認証情報を保存しません。

通知リスナー（`IslandNotificationService`）は `BIND_NOTIFICATION_LISTENER_SERVICE` 保護のサービスとして宣言しており、利用にはシステム設定での「通知へのアクセス」許可が必要です。

### 開始手順

1. アプリを起動します。
2. カード「1. オーバーレイ表示」から `SYSTEM_ALERT_WINDOW` を許可します。
3. カード「2. 通知へのアクセス」から通知リスナーを許可します（必要なら「リスナーを再バインド（MIUIの復旧用）」も使用）。
4. 必要に応じて「常駐通知の表示権限を許可 (Android 13+)」から `POST_NOTIFICATIONS` を許可します。
5. 「オーバーレイを開始」（またはスイッチ）を押します。オーバーレイ権限や通知アクセスが未許可の場合、開始ボタンは該当する設定画面を開きます。両方許可済みならフォアグラウンドサービスが開始されます。
6. 選択アプリ中の非表示を使う場合は、設定で「選択したアプリを開いている間は隠す」を ON にして対象を選びます。表示される「使用状況へのアクセス」カードからシステム設定を開いて許可してください。許可がない／失効した場合や検知に失敗した場合は、島を表示する側に倒します。

サービスは `START_STICKY` で動作し、終了時にフォアグラウンド通知とオーバーレイビューを除去します。設定画面の「オーバーレイを停止」またはスイッチで停止できます。

---

## Xiaomi 13T / MIUI・HyperOS での案内

設定画面とコードに含まれる案内は以下のとおりです。

- **バックグラウンドでのポップアップ画面の表示**: アプリ情報から許可します（「アプリ情報を開く（バックグラウンドでのポップアップ表示 等）」ボタン）。
- **バッテリーセーバー: 制限なし**: 「バッテリーセーバー: 制限なしにする」ボタンからシステムの確認ダイアログを開きます。許可済みならボタン表示が「バッテリー: 制限なし（許可済み）」になります。
- **MIUI 自動起動設定**: MIUI の自動起動管理画面（`com.miui.securitycenter` の `AutoStartManagementActivity`）を開くボタンがあります。開けない端末ではアプリ情報画面にフォールバックします。
- **通知リスナーの切断対策**: MIUI はメモリ解放時などに通知リスナーを切断することがあるため、次の復旧手段を実装しています。
  - リスナー切断時に 1.5 秒後に `requestRebind` を要求
  - アプリが前面に戻ったとき（`MainActivity.onResume`）に `requestRebind`
  - オーバーレイサービス開始時に `requestRebind`
  - 設定画面の手動再バインドボタン
- MIUI/HyperOS の設定画面名・パスや挙動は端末・OS バージョンにより異なります。上記のインテントや再バインドが常に成功する保証はありません。

---

## 設定項目とデフォルト値

設定は `SharedPreferences`（`island_settings`）に保存され、`StateFlow` で UI と島に反映されます。

| 設定 | デフォルト | 範囲 | 反映 |
|---|---|---|---|
| 歌詞を表示 | ON | ON/OFF | 即時 |
| 単語同期の演出 | ON | ON/OFF | 即時 |
| 何もないとき完全に隠す | OFF | ON/OFF | 即時（OFF の待機時は 32×20dp の黒いピルを表示） |
| 歌詞検索のレート制限 | ON | ON/OFF | 即時（ON: burst 10、以降 0.5 request/秒。OFF: 制限なし） |
| 選択したアプリ中は隠す | OFF | ON/OFF | 選択対象が前面の間だけ非表示。使用状況へのアクセスが必要 |
| 非表示対象アプリ | 未選択 | インストール済みアプリ一覧 | トグルが ON のとき選択。対象が未選択なら隠しません |
| プロバイダー タイムアウト | 8 秒 | 2〜20 秒 | 次回プロセス起動時（`AppContainer` 生成時）に読み込み |
| 歌詞の最大表示行数 | 3 行 | 1〜5 行 | 即時 |
| 歌詞フォントサイズ | 12sp | 9〜20sp | 即時 |
| 新着通知の展開時間 | 3 秒 | 1〜8 秒 | 即時 |
| 島の横位置 | 0dp（中央） | -80〜80dp | 即時（オーバーレイ実行中も反映） |
| 島の縦位置 | 8dp | 0〜64dp | 即時（オーバーレイ実行中も反映） |
| キャッシュ件数 | 256 件 | 16〜512（保存値の補正範囲） | 設定画面に UI なし。`AppContainer` 生成時に読み込み |
| プロバイダー優先度 | `lrclib` | — | 設定画面に UI なし。現状は LRCLIB のみのため順位選択はありません |

設定画面は `enableEdgeToEdge()` と `safeDrawingPadding()` を使い、Android 15 / targetSdk 35 の edge-to-edge 表示に対応しています。

### 島の操作

- タップで折りたたみ／展開を切り替えます。
- 設定画面の横・縦スライダーで保存位置を調整できます（横 -80〜80dp、縦 0〜64dp）。横ドラッグは従来どおり最大 ±56dp の一時的な視覚効果です。
- 展開時はクロスフェードしながらspringでサイズが変わります。
- 展開時のメディア表示にはアートワーク、曲情報、歌詞、シークバー、前後スキップ、再生/一時停止があります。
- 展開時の通知一覧は行タップで通知を開きます（通知アクションボタンは一覧には表示しません）。
- 待機時に「完全に隠す」が ON の場合、オーバーレイの中身は描画されません。

### 島の表示・タッチの実機確認手順（未実施）

Android実機でオーバーレイ権限と通知アクセス権限を許可して島を起動し、次を確認します。

1. 島を折りたたみ／展開する操作を10回繰り返し、文字の重なり、段階的な跳び、シークバーのつまみ位置のずれがないか確認します。
2. 島の左右の余白と、固定ウィンドウ内で島より下の領域をタップ・スワイプし、背面アプリのタップやスクロールが反応するか確認します。
3. 島の内側をタップし、展開／折りたたみが反応するか確認します。
4. Logcatで `IslandOverlayService` の `Touchable-region reflection unavailable` 警告が出ていないか確認します。タッチ領域の設定はAndroidの内部ViewTreeObserver APIへのreflectionを使うため、端末・OSごとに挙動を確認してください。

このリポジトリのビルド環境では実機確認は行っていません。結果は端末名、Androidバージョン、タッチ透過・アニメーションの各結果とともに記録してください。

---

## ビルドとテスト

前提: JDK 17、Android SDK（Platform 35 / Build-Tools）。このリポジトリのワークスペースでは Android SDK が `/workspace/.android-sdk` にあります。

```bash
ANDROID_HOME=/workspace/.android-sdk ANDROID_SDK_ROOT=/workspace/.android-sdk \
  ./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon
```

- `:app:testDebugUnitTest`: debug の JVM 単体テストを実行します。
- `assembleDebug`: `app/build/outputs/apk/debug/app-debug.apk` を生成します（デバッグ署名）。
- リリースビルド種別は存在しますが、署名設定はなく、`isMinifyEnabled = false` です。リリースビルドや難読化は検証していません。

### 最終確認結果

- 変更後に上記コマンドを実行し、**BUILD SUCCESSFUL（exit code 0）** を確認しました。debug の単体テストは 59 件で、55 件成功・失敗 0 件・4 件 skip です。skip はローカルJUnit環境のAndroid `org.json` stubが機能しないため `LyricsProviderTest` が条件付きskipした4ケースです。`org.json` 依存は追加していません。
- デバッグ APK: `app/build/outputs/apk/debug/app-debug.apk`。
- 実機・エミュレータでのインストールや動作確認は行っていません（Xiaomi 実機は未接続）。instrumentation テストもありません。

---

## テストカバレッジ

JVM 単体テストは 10 ファイル・59 ケースで、Android フレームワークに依存しないロジックを対象にしています。

| ファイル | 件数 | 対象 |
|---|---|---|
| `core/foreground/ForegroundAppTrackerTest.kt` | 8 | 前面イベントの追跡、選択アプリによる非表示判定、権限なし・検知失敗時のfail-open |
| `ui/HiddenAppsPickerDialogTest.kt` | 6 | インストール済みアプリの変換、除外・重複排除、ラベル補完、並べ替え、古い選択、選択切り替え |
| `domain/StateCoordinatorTest.kt` | 4 | 再生中メディア、通知元の一時表示、一時停止メディアとタイマーの優先順位 |
| `domain/TimerDetectorTest.kt` | 2 | 通知からのタイマー検出と誤検出防止 |
| `lyrics/LyricsParserTest.kt` | 9 | LRC/KRC/TTMLの解析、安全上限、不正XML、外部エンティティ拒否 |
| `lyrics/LyricsProviderTest.kt` | 4（skip） | アルバムなし再試行、`/api/search` フォールバック、instrumental、エスケープ文字。Android `org.json` が使えないローカルstub環境では全4ケースをskip |
| `lyrics/LyricsRankingTest.kt` | 4 | 候補曲長・同期品質・プロバイダー優先度のランキング |
| `lyrics/LyricsSyncTest.kt` | 7 | 位置補間、再生速度、一時停止、歌詞行、PlaybackGate |
| `lyrics/LyricsLookupTest.kt` | 14 | identity、settle、ミスTTL、Failed再試行、Found格上げ、rate limiter、race、終了処理 |
| `lyrics/LyricsTrackIdentityTest.kt` | 1 | アーティスト・曲名のidentity正規化 |

### テストで未カバーの範囲

- Android フレームワーク層: `IslandNotificationService`、`IslandOverlayService`、`MainActivity`、通知/メディアセッション収集、`WindowManager`、`SharedPreferences`、Compose UI（`DynamicIslandComposables`、`LyricsView` の単語ハイライト／マーキー描画）
- `LrcLibProvider` の実HTTP通信とAndroid framework `org.json` 実装（ローカル単体テストではAPI応答ケースをskip）
- `StateCoordinator` のタイマーを含む複合状態、`TimerDetector` のタイマー推定
- `AppContainer` の配線（キャッシュ・レート制限・設定反映を含む）
- 実機での MIUI/HyperOS 挙動、オーバーレイ表示、通知リスナー、メディアセッション、LRCLIB への実通信

---

## 既知の制限・注意事項

- **実機未検証**: Xiaomi 13T での表示位置（カメラ穴との重なり）、MIUI の権限画面・バッテリー制限・自動起動・通知リスナー切断挙動は検証していません。
- **タイムアウトは次回起動時反映**: プロバイダータイムアウトは `AppContainer` 生成時に一度だけ読み込まれます。キャッシュ件数とプロバイダー優先度は設定画面から変更できません。
- **プロバイダーは LRCLIB のみ**: `/api/get` ミス時にはアルバムなし再試行と `/api/search` を行いますが、別プロバイダーへのフォールバックはありません。ネットワーク不通・404・タイムアウト時は歌詞なし表示（曲名・アーティスト表示）になります。
- **プレーン歌詞は表示されない**: 同期歌詞がない場合、取得したプレーン歌詞は島に描画されません。
- **KRC / TTML は未接続**: パーサーとテストはありますが、これらを返すプロバイダーは同梱していません。
- **LRCLIB の JSON 抽出は簡易実装**: 依存を増やさないための文字列走査であり、完全な JSON パーサーではありません。
- **一時停止中は歌詞を表示しない**: メディア情報と操作ボタンは残りますが、歌詞は再生中かつPlaybackGateが開いている間だけ表示します。
- **タイマー検出は通知依存**: 通知の chronometer / カテゴリに依存するため、対象アプリがその形式の通知を出さない場合は検出できません。一時停止の検出、0 秒到達時の自動消去、アラームの鳴動処理は行いません。`alarm` カテゴリはカウントダウン扱いになるヒューリスティックです。
- **通知の新着表示**: 新着の一時表示は進行中・メディアスタイル通知では行われません。展開通知一覧には通知アクションを表示しません。
- **ドラッグ操作は視覚効果のみ**: 横ドラッグは一時的に島を動かし、離すと設定済みの位置に戻ります。保存位置の調整は設定画面のスライダーを使います。
- **アイコン／ラベル解決**: PackageManager照会はバックグラウンドで行い、アイコンとラベルのメモリcacheはそれぞれ最大128件です。cacheは永続化しません。
- **フォアグラウンドサービス**: 通知権限がない場合、Android 13+ では常駐通知が表示されないことがあります。MIUI の省電力設定によりサービスやリスナーが停止される可能性があります。
- **対象外**: Google Play 配布（`QUERY_ALL_PACKAGES` を使用）、リリース署名・最適化、多言語対応（画面は主に日本語、文字列リソースの一部は英語）、タブレット/横向き最適化。
