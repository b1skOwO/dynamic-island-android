# Dynamic Island for Android (Xiaomi 13T)

`jp.co.kosku.dynamicisland` は、Xiaomi 13T（Android 15 / targetSdk 35、minSdk 31）向けの独立した Android アプリです。画面上部のカメラ穴付近に常駐オーバーレイ（「島」）を表示し、再生中のメディア情報と歌詞同期、タイマー、通知アイコンと新着通知の一時表示をまとめて提示します。

> この README は実装済みのコードに存在する挙動のみを記載しています。実機（Xiaomi 13T）での動作確認・インストールは行っていません。

---

## 主な機能

- **オーバーレイ島**: `SYSTEM_ALERT_WINDOW` を使った `TYPE_APPLICATION_OVERLAY` ウィンドウを、常駐フォアグラウンドサービス（`specialUse`）から表示します。
- **メディア表示**: `MediaSessionManager` から再生中セッションのタイトル・アーティスト・アルバム・アルバムアートを取得し、折りたたみ／展開表示します。展開時は再生/一時停止、前後スキップ、シークバーを操作できます（セッションが対応を報告している操作のみ有効）。アートワークの周囲には再生の経過時間を示す円形リングを表示し、曲開始時は空、再生に伴って進捗100%の満円まで増加します。島を長押ししてからドラッグすると画面上の好きな位置へ移動でき、離した位置は自動保存されます。
- **歌詞同期**: PetitLyrics、LyricsPlus、Unison、LRCLIB、NetEaseを並列検索し、採用したタイムスタンプ付き歌詞（LRC/TTML等）を現在位置に合わせて表示します。単語タイムスタンプがある場合は段階ハイライトし、行の切り替わりは単語・CJK文字単位のstaggerで表示します。展開した島内で曲ごとの同期オフセットを調整・保存でき、次回同じ曲の再生時にも適用します。採用したプロバイダーも曲単位で記憶し、次回同じ曲ではそのプロバイダーを優先します。現在のプロバイダーを却下して別候補へ切り替える操作にも対応し、残る同期候補がなければ歌詞表示をやめます。
- **タイマー**: 通知の chronometer または `alarm` / `timer` / `stopwatch` カテゴリからタイマーを推定し、残り時間（または経過時間）を表示します。通知にアクションがあれば展開表示から実行できます。
- **通知**: 通常通知のアプリアイコンを最大 4 件＋オーバーフロー件数で表示し、展開すると一覧から通知をタップして開けます。新着通知は、音楽再生中でも曲情報・歌詞を置き換えず、右側に通知元アプリのアイコンバッジを一定時間追加します。展開すると通知のアプリ名・タイトル・本文をカードで表示し、タップで開けます。通知のみの場合は、折りたたみ時にアプリ名とタイトル／本文をまとめて表示します。
- **設定画面**: 権限状態の確認と設定ジャンプ、オーバーレイの開始/停止、表示・歌詞設定、Xiaomi（MIUI / HyperOS）向けの追加設定ボタンを備えます。島の位置は設定画面ではなく、島の長押し→ドラッグで変更します。
- **選択アプリ中の非表示**: ゲームなど対象アプリを設定画面で選ぶと、そのアプリが前面にある間は島を隠します。対象アプリの上に別アプリのポップアップが重なっている間も、対象アプリがresumedのままなら島を隠し続けます。ポップアップを閉じた後に元のアプリへ戻るための再resumeイベントが届かなくても、対象アプリが前面に残っていれば非表示を維持します。初期状態は OFF で、対象判定には任意の「使用状況へのアクセス」が必要です。

通常の表示優先度は **再生中メディア > タイマー > 一時停止中メディア > 通知 > 待機** です。新着通知は再生中メディアやタイマーを置き換えず、折りたたみ時はアプリアイコンバッジとして追加表示し、展開時はセカンダリ行の通知カードで内容を確認できます。通知だけが表示対象の場合は、一定時間アプリ名とタイトル／本文を表示してから通常のアイコン一覧に戻ります。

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
├── core/foreground/                前面アプリのresumedアクティビティ追跡、使用状況権限
├── core/time/                      MonotonicClock（単調時刻の抽象）
├── domain/
│   ├── StateCoordinator.kt         メディア/タイマー/通知/待機の優先度解決（純粋関数）
│   ├── TimerDetector.kt            通知からのタイマー推定（純粋関数）
│   └── model/IslandState.kt        IslandUiState / IslandContent などのモデル
├── lyrics/
│   ├── model/                      Lyrics, SyncedLine, FetchResult, LookupState 等
│   ├── parser/                     LrcParser, KrcParser, TtmlParser, ParserLimits
│   ├── provider/                    LyricsProvider + PetitLyrics / LyricsPlus / Unison / LRCLIB / NetEase
│   ├── lookup/                     LyricsLookupService（非同期検索の窓口）, LyricsLookupRace
│   ├── ranking/LyricsRanker.kt     候補の整合性検証とスコアリング
│   ├── cache/                      LyricsCache（LRU） + ProviderRateLimiter（トークンバケット）
│   └── sync/                       PositionResolver, LyricsTimeline, LyricsSyncAdjustments, PlaybackGate
├── service/
│   ├── IslandNotificationService.kt  NotificationListenerService。通知とメディアセッションを収集
│   ├── IslandOverlayService.kt       フォアグラウンドサービス。Compose オーバーレイと長押しドラッグを保持
│   └── IslandOverlayPosition.kt      島ウィンドウ位置の画面内クランプ（純粋関数）
└── ui/
    ├── MainActivity.kt             権限確認・設定画面（Compose）
    ├── island/DynamicIslandComposables.kt  島の折りたたみ/展開 UI とティッカー
    └── lyrics/LyricsView.kt        歌詞表示（行送り、単語ハイライト、マーキー）
```

### データフロー

1. `IslandNotificationService`（通知アクセス権限が必要）が通知とメディアセッションを監視し、`AppContainer` の `StateFlow` を更新します。
2. `AppContainer` がメディアスナップショットの変化を `LyricsLookupService.update()` に渡します。同一トラックでは再検索しません。歌詞表示がOFFのとき、またはオーバーレイ停止中は検索せず、進行中の検索も破棄します。
3. `StateCoordinator.resolve()` が各状態を統合し、`islandState` を生成します。歌詞・タイマー・通知は画面更新のたびに現在時刻から再計算されます。
4. `IslandOverlayService` が `TYPE_APPLICATION_OVERLAY` の `ComposeView` で `DynamicIslandRoot` を描画します。ウィンドウはコンテンツの安定サイズに合わせて可変リサイズします。`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL` とディスプレイカットアウト常時使用を設定し、位置は島を長押ししてからドラッグすると画面上の任意の場所へ移動できます（ウィンドウは画面内にクランプされ、既定は中央・上端から14dp）。離した位置は端末内に自動保存されます。展開・縮小アニメーション中やサイズ変更のデバウンス中は `FLAG_NOT_TOUCHABLE` を付け、透明余白が背面タップを吸わないようにします。
5. 展開・縮小はComposeの `AnimatedContent` とspring `SizeTransform` で行い、WindowManagerのウィンドウは毎フレームリサイズしません。実際のメディア／タイマー状態を基準に、再生中またはタイマー動作中は1秒ごとに `tick()` を呼び、歌詞表示中は加えて約30fpsで更新します。停止・待機中はポーリングしません。30fpsの時刻収集は表示中の子Composableに閉じています。一時停止中の波形アニメーションは停止し、選択アプリで隠している間はComposeのライフサイクルを一時停止します。

### メディアと位置解決

- メディアセッションは通知リスナーのコンポーネント権限で取得し、再生中セッションを優先して選択します。
- 位置は `PlaybackState` のサンプル時刻（`lastPositionUpdateTime`）と単調時刻から補間し、0〜曲長にクランプします。一時停止中は進みません。
- `PlaybackGate` は同一トラックで位置が 2 秒以上連続して進んだ場合に歌詞表示を許可し、一時停止・トラック変更・5 秒の停滞・明示的な停滞サンプルで閉じます。OS の位置情報が古い/固着している間の誤同期を避けるためです。表示中にシークした場合は歌詞を消さずに新しい位置へ追従し、閉じている間にシークした場合は従来どおり進行確認を待ちます。
- 一時停止中も直近のメディアと操作ボタンを保持します。タイマーが動作中ならタイマーが優先され、メディアは展開時のセカンダリ行に残ります。
- アルバムアートは埋め込みビットマップまたは URI から取得し、長辺 512px 以下に縮小します。同じトラックidentityでは再生状態の更新ごとに再スケール／再デコードしません。

### 歌詞パイプライン

- **プロバイダーと優先度**: PetitLyrics、LyricsPlus、Unison、LRCLIB、NetEaseを同梱しています。5つは並列に検索し、既定優先順は PetitLyrics → LyricsPlus → Unison → LRCLIB → NetEase です（順番にフォールバックする意味ではありません）。優先度は候補の採点が同点のときの優先に使います。優先順は保存設定に接続済みですが、設定画面に変更UIはありません。
- **LRCLIB**: `/api/get` を試し、アルバム指定時のミスはアルバム名なしでも試します。その後 `/api/search` を最大3種類のクエリで候補検索します。プロバイダー内は逐次実行し、要求間に250ms空けます。`instrumental` 応答はMissとして扱います。検索候補では曲名類似度が閾値以上のものを使い、アーティストが一致する候補群を優先したうえで、一致する候補がない場合だけ緩い候補群へフォールバックします。
- **LyricsPlus**: `lyricsplus.binimum.org/v2/lyrics/get` を `title` / `artist` / `album` / `duration` で検索します。`type=Word` の場合は `syllabus` の時刻を単語タイミングとして使い、全シラブルが行内で時刻を持ち、連結文字列が行本文と一致する場合だけ採用します。背景ボーカルは別行に分離し、曲長検証には明示的な `metadata.totalDuration` だけを使います。`metadata.songParts` は曲全体の長さではなくセクション情報のため曲長には使いません。
- **Unison**: `unison.betterlyrics.org/lyrics` を `song` / `artist` / `album` / `duration` で検索します。TTML（単語同期・x-bg・翻訳除外）またはLRCを返します。APIキーは不要です。
- **PetitLyrics**: 構造化POST APIに`lyricsType=3`で検索可能な曲ごとに1回だけ問い合わせます（曲名またはartistが正規化後に空なら送信しません）。単語同期`<wsy>`、LRC、プレーン歌詞を解析し、`duration`はミリ秒として扱います（[参照実装](https://raw.githubusercontent.com/sydlexius/canticle/main/internal/petitlyrics/client.go)）。tier 2のLSYバイナリはテキスト歌詞を組み合わせる別要求が必要なため、1要求制約により扱いません。PetitLyricsには設定でOFFにできない30秒の最低間隔も設定しています。
- **NetEase**: 非公式の旧HTTPS検索APIで上位10件を調べ、曲名・アーティストの厳格一致と、両方の曲長がある場合は差±8秒以内で候補を絞ってから歌詞APIを呼びます。歌詞APIの`lrc.lyric`（原文）だけを使い、翻訳欄は混ぜません。
- **トラック同一性**: 正規化したアーティスト名・タイトルで判定し、アルバム名と曲長はidentityから除外します。タイトルかアーティストが空の場合は検索しません。
- **ユーザー補正・却下・プロバイダー記憶**: 展開したメディア島内の「歌詞同期」から −0.25秒 / 0に戻す / +0.25秒 を操作できます（+は歌詞を遅らせる方向、範囲は±10秒）。補正値は曲の正規化 identity 単位で SharedPreferences `lyrics_sync_adjustments` に保存し、タイムライン生成時に全行・単語時刻へ加算するため、次回同じ曲の再生時にも適用されます。同期歌詞を実際に採用したプロバイダーIDも同じ曲単位で保存し、次回はそのプロバイダーが同期歌詞を返した場合にランキング・優先度より記憶を優先します。記憶したプロバイダーが応答しない/同期歌詞を返さない場合は通常の次候補へフォールバックし、その候補を新しく記憶します。「この歌詞を却下」は現在採用中のプロバイダーをその曲の対象から除外して永続化し、記憶も解除します。キャッシュ済みの次候補をランキング順で即時選択し、キャッシュになければ rejected を除いて残りのプロバイダーを再検索します。同期歌詞が得られなければ歌詞表示をやめます。
- **検索の開始条件**: 同一キーが2秒（`settleMs`）継続した場合のみ検索します。キー変更・結果到着時に世代番号を照合し、古い曲の結果は破棄します。歌詞表示OFFまたはオーバーレイ停止中は検索を開始せず、進行中の検索も破棄します。
- **キャッシュ**: LRU 256件（`providerId|identity`キー）。`Found`と`Miss`を保存し、`Failed`は保存しません。同期歌詞以外の結果とMissは10分で失効します。429由来のMissは30秒で失効します。
- **レート制限**: プロバイダー別トークンバケット（burst 10、以降0.5 request/秒）。HTTP 429は当該曲で即時再試行せずMissとして扱い、`Retry-After`を受け取った場合は同じプロバイダーへの後続要求をcooldownします。PetitLyricsにはさらに30秒の最低間隔があります。cooldownとキャッシュの失効後は、同一トラックでも検索が再開され得ます。
- **レースとtimeout**: 未キャッシュのプロバイダーを並列実行し、最初の同期歌詞`Found`から2秒の猶予、全体で12秒の締切で打ち切ります。プロバイダーtimeoutは設定可能で、既定15秒（2〜20秒）。全体期限が先に来ればキャンセルされます。ブロッキングHTTPはキャンセル時に接続を切断して中断します。
- **ランキング**: 曲長が分かる候補は差±8秒超、最終歌詞行が曲長+2秒を超える候補を除外します。複数の歌詞候補は行テキストのLCSで対応付け、3行以上の一致がある場合だけ時刻差を評価します。対応付けの中央値ずれ2.5秒超または複数行のドリフト1.5秒超は棄却しますが、全候補がそれだけで棄却される場合は最有力の同期候補を最終フォールバックとして返します。同期歌詞候補が1件でもあればプレーン歌詞候補は採用対象から外し、残りを曲長一致・word sync・alignment・曲長検証（provider-reported duration +5点）で採点し、provider優先度は同点時のタイブレークにします。
- **診断**: 設定画面には直近20曲分のprovider結果、実際に採用されたプロバイダー（採用なしを含む）、検索所要時間を表示します。履歴は端末メモリ内のみです。PetitLyricsの`NoSongs`が3曲連続すると、API変更またはclientAppId問題の疑いを表示します。
- **表示**: 同期歌詞（`syncedLines`）が取得でき、再生ゲートが開いているときだけ歌詞を表示します。プレーン歌詞のみのレスポンスは取得・記録しますが島には表示せず、曲名・アーティスト表示になります。
- **パーサー**: LRC（複数タイムスタンプ、`[offset:]`、`[length:]`、拡張単語タグ `<mm:ss.xx>`、プレーン歌詞。offsetはファイル全体の解析後に全行へ適用）、PetitLyricsの`<wsy>`、KRC（`krc1`ヘッダー+XOR+zlib）、TTML（`<p>`/`<span>`、`dur`、`<br>`、`ttm:role="x-bg"`、翻訳・転写ロールの除外、body dur、XXE無効、深さ制限）を実装しています。KRCを返すproviderはまだ接続していませんが、TTMLはUnisonで使用しています。選択された歌詞はHTMLタグ除去・基本エンティティ復号・カンマ後のスペース補正を行ってから表示します。
- **安全上限**: 最大2000行、時刻は24時間以内、TTMLのXML深さ32、KRC展開後2MBなど。不正入力は例外ではなく`ParseResult.Error`を返します。

### タイマーと通知

- 通知リスナーは自パッケージの通知とグループサマリーを除外し、進行中・メディアスタイルの通知を「通知アイコン一覧」から除外します（タイマー検出には利用）。
- 新着通知は、進行中でもメディアスタイルでもなく、タイトルまたは本文がある場合のみ一時表示（既定 3 秒）します。同じ通知キーの更新でもタイトルまたは本文が変わり、進行中通知・プログレス通知でなければ新着として扱います。音楽再生中でも曲情報・歌詞を置き換えず、折りたたみ表示に通知元アプリのアイコンバッジを追加します。展開時のセカンダリ行には通知カードを表示し、タップで元の通知を開けます。メディア・タイマーがない場合は、折りたたみ表示自体にアプリ名とタイトル／本文を一時表示します。通知が元の通知シェードから消えた場合は、残り時間を待たずヘッドアップも解除します。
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
| `INTERNET` | PetitLyrics、LyricsPlus、Unison、LRCLIB、NetEaseからの歌詞取得 |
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
| プロバイダー タイムアウト | 15 秒 | 2〜20 秒 | 次回プロセス起動時（`AppContainer` 生成時）に読み込み |
| 歌詞の最大表示行数 | 3 行 | 1〜5 行 | 即時 |
| 歌詞フォントサイズ | 12sp | 9〜20sp | 即時 |
| 新着通知の展開時間 | 3 秒 | 1〜8 秒 | 即時 |
| キャッシュ件数 | 256 件 | 16〜512（保存値の補正範囲） | 設定画面に UI なし。`AppContainer` 生成時に読み込み |
| プロバイダー優先度 | `petitlyrics`, `lyricsplus`, `unison`, `lrclib`, `netease` | 5 providerの並べ替え | 設定画面にUIなし。保存設定に反映され、次回プロセス起動時に読み込み。旧既定順は新既定順へ移行 |

設定画面は `enableEdgeToEdge()` と `safeDrawingPadding()` を使い、Android 15 / targetSdk 35 の edge-to-edge 表示に対応しています。

島の位置は設定画面には置かず、島の長押し→ドラッグで変更します。位置は `island_settings` の `island_x` / `island_y` に自動保存され、旧来の `offset_x` / `offset_y` は初回読み込み時に新しい座標へ移行します。

### 島の操作

- タップで折りたたみ／展開を切り替えます。
- 島を長押ししてからドラッグすると、画面上の好きな位置へ移動できます（ウィンドウは画面内にクランプ）。離した位置は端末内に自動保存され、次回起動時にも復元されます。短いタップは従来どおり折りたたみ／展開の切り替えです。
- 展開時は中身をクロスフェードしながらspringでサイズが変わります。背景は不透明レイヤーとしてクロスフェードの外側に固定し、オーバーレイウィンドウの alpha とウィンドウアニメーションも無効化しているため、開閉中も背景の透過度は変化しません。展開・縮小やサイズ変更のアニメーション中は、透明余白が背面タップを吸わないよう島のタッチを一時的に無効化します。
- 展開時のメディア表示にはアートワーク、曲情報、歌詞、シークバー、前後スキップ、再生/一時停止があります。再生/一時停止・スキップ・シークは、セッションが報告した対応操作に応じて有効になります。折りたたみ・展開・セカンダリ行のアートワークには、再生経過に比例する円形リング（開始時0%、終了時100%）が付きます。
- 展開時の歌詞には同期補正UI（−0.25秒 / 0に戻す / +0.25秒）と「この歌詞を却下」ボタンが付きます。補正値と採用プロバイダーは曲単位で保存され、次回同じ曲へ引き継がれます。却下は次のプロバイダーへの切替または歌詞非表示につながります。
- 展開時の通知一覧は行タップで通知を開きます（通知アクションボタンは一覧には表示しません）。
- 待機時に「完全に隠す」が ON の場合、オーバーレイの中身は描画されません。

### 島の表示・タッチの実機確認手順（未実施）

Android実機でオーバーレイ権限と通知アクセス権限を許可して島を起動し、次を確認します。

1. 島を折りたたみ／展開する操作を10回繰り返し、文字の重なり、段階的な跳び、シークバーのつまみ位置のずれがないか確認します。
2. 島の左右の余白や、通知到着・消去でサイズが変わった直後の領域をタップ・スワイプし、背面アプリのタップやスクロールが反応するか確認します。
3. 展開・縮小アニメーション完了後に島の内側をタップし、展開／折りたたみが反応するか確認します。アニメーション中は背面にタップが通ることを確認します。
4. Logcatで `IslandOverlayService` の `Unable to resize overlay window` / `Unable to update overlay touchability` 警告が出ていないか確認します。ウィンドウのタッチ可能状態は、表示状態とアニメーション中フラグから決まります。
5. 島を長押し→ドラッグして画面の四隅・端へ移動し、画面外へはみ出さないことと、離した位置が次回起動時にも保持されることを確認します。長押しだけで移動せず離した場合は、タップ扱い（展開／折りたたみ）にならないことも確認します。

このリポジトリのビルド環境では実機確認は行っていません。結果は端末名、Androidバージョン、タッチ透過・アニメーションの各結果とともに記録してください。

---

## ビルドとテスト

前提: JDK 17 以上、Android SDK（Platform 35 / Build-Tools 35.0.0）。`ANDROID_HOME` / `ANDROID_SDK_ROOT` をSDKのパスに設定してください。

```bash
ANDROID_HOME=/path/to/Android/Sdk ANDROID_SDK_ROOT=/path/to/Android/Sdk \
  ./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon
```

- `:app:testDebugUnitTest`: debug の JVM 単体テストを実行します。
- `assembleDebug`: `app/build/outputs/apk/debug/app-debug.apk` を生成します（デバッグ署名）。
- リリースビルド種別は存在しますが、署名設定はなく、`isMinifyEnabled = false` です。リリースビルドや難読化は検証していません。

### 最終確認結果

- 変更後に上記コマンドを実行し、**BUILD SUCCESSFUL（exit code 0）** を確認しました。debugのJVM単体テストは **153件成功・失敗0・skip 0** です。JSON解析にはtest-scopeの`org.json`依存を使い、provider fixtureテストも実行しています。
- デバッグ APK: `app/build/outputs/apk/debug/app-debug.apk`。
- 実機・エミュレータでのインストールや動作確認は行っていません（Xiaomi 実機は未接続）。instrumentation テストもありません。

### 20曲の歌詞API比較

J-POP・アニメ曲・ボカロから選んだ20曲について、2026年12月15日に各APIへ読み取り専用で問い合わせました。LRCLIB `/api/search`は厳格な曲名・アーティスト照合後に19/20で同期歌詞候補を確認しました。その候補があった19曲に対して候補アルバム・曲長で`/api/get`を調べ、18/19で同期歌詞を確認しました（残る1曲はexact miss）。検索候補がなかった「ロキ」はexactを実行していません。NetEaseは上位10件を厳格照合し、曲長±8秒以内かつ原文LRCがある候補が0/20で、LRCLIB searchとの合算は19/20です。NetEaseはこの標本では追加ヒットを生みませんでした。

PetitLyricsは別計測として各曲1回、30秒以上の間隔で構造化POSTし、タイトル・アーティスト一致と同期／プレーン別の応答を確認しています。20件すべてHTTP 200、19/20件で一致する歌詞データがありましたが、その19件はすべてプレーンまたは未対応形式で、同期歌詞は0/20でした。これは本アプリのduration±8秒判定や実機再生を通したend-to-end検証ではありません。各曲の結果と計測条件は次の表に示します。

| 区分 | 曲 | LRCLIB `/api/get` | LRCLIB `/api/search` | NetEase | PetitLyrics API応答 |
|---|---|---:|---:|---:|---|
| J-POP | Lemon — 米津玄師 | ✓ | ✓ | — | plain |
| J-POP | Pretender — Official髭男dism | ✓ | ✓ | — | plain |
| J-POP | 夜に駆ける — YOASOBI | — | ✓ | — | plain |
| アニメ | アイドル — YOASOBI | ✓ | ✓ | — | plain |
| アニメ | 怪物 — YOASOBI | ✓ | ✓ | — | plain |
| アニメ | 青のすみか — キタニタツヤ | ✓ | ✓ | — | plain |
| アニメ | 新時代 — Ado | ✓ | ✓ | — | plain |
| J-POP | うっせぇわ — Ado | ✓ | ✓ | — | plain |
| アニメ | 炎 — LiSA | ✓ | ✓ | — | plain |
| アニメ | 紅蓮華 — LiSA | ✓ | ✓ | — | plain |
| アニメ | 廻廻奇譚 — Eve | ✓ | ✓ | — | plain |
| アニメ | 残響散歌 — Aimer | ✓ | ✓ | — | plain |
| アニメ | 前前前世 — RADWIMPS | ✓ | ✓ | — | plain |
| アニメ | 打上花火 — DAOKO・米津玄師 | ✓ | ✓ | — | no match |
| ボカロ | 千本桜 — 黒うさP | ✓ | ✓ | — | plain |
| ボカロ | KING — Kanaria | ✓ | ✓ | — | plain |
| ボカロ | シャルル — バルーン | ✓ | ✓ | — | plain |
| ボカロ | ロキ — みきとP | 未実行 | — | — | plain |
| ボカロ | カゲロウデイズ — じん | ✓ | ✓ | — | plain |
| ボカロ | サマータイムレコード — じん | ✓ | ✓ | — | plain |

LRCLIB/NetEaseの✓は同期LRC候補、—は今回確認できなかったことを表します。PetitLyricsの`plain`は一致した歌詞データがプレーンまたは未対応形式だったこと、`no match`は厳格な曲名・アーティスト照合を通る候補がなかったことを表します。PetitLyrics欄は本番の曲長±8秒条件を適用していません。測定時はLRCLIB検索APIを先に呼んでおり、本番実装（`/api/get`から開始し、albumless exact後にsearch）をそのまま再現していません。これはAPI在庫のスナップショットで、再生位置・表示ゲート・端末上の表示まで検証した成功率ではありません。

---

## テストカバレッジ

JVM 単体テストは18ファイル・153ケースで、Androidフレームワークに依存しないロジックを対象にしています。

| ファイル | 件数 | 対象 |
|---|---|---|
| `core/foreground/ForegroundAppTrackerTest.kt` | 12 | resumed/PAUSED/STOPPEDのアクティビティ追跡、ポップアップ下の対象アプリ保持と復帰、同一パッケージ内の別アクティビティ、選択アプリによる非表示判定、権限なし・検知失敗時のfail-open |
| `ui/HiddenAppsPickerDialogTest.kt` | 6 | インストール済みアプリの変換、除外・重複排除、ラベル補完、並べ替え、古い選択、選択切り替え |
| `ui/lyrics/LyricLineMappingTest.kt` | 5 | TTMLシラブル・単語タイミングの本文への対応付け、CJK/欧文のアニメーション分割 |
| `domain/StateCoordinatorTest.kt` | 7 | 再生中メディアとヘッドアップ、通知のセカンダリ保持、タイマー・一時停止メディアの優先順位、歌詞表示ゲート |
| `domain/TimerDetectorTest.kt` | 3 | 通知からのタイマー検出、誤検出防止、カウントアップ／カウントダウンの実行中判定 |
| `service/IslandOverlayPositionTest.kt` | 3 | 長押しドラッグ位置の画面内クランプ（四辺、ウィンドウ超過、サイズ不明） |
| `lyrics/LyricsParserTest.kt` | 12 | LRC/KRC/TTMLの解析、offsetの全行適用、複数stampのword時刻、length/body dur、TTMLの背景・翻訳除外、安全上限、XXE拒否 |
| `lyrics/LyricsProviderTest.kt` | 10 | LRCLIB exact/search、アーティスト一致優先、逐次クエリ間隔、slow exact後のsearch、429処理 |
| `lyrics/NewLyricsProvidersTest.kt` | 8 | LyricsPlus/Unisonのクエリ、単語・行同期、背景分離、totalDuration優先、songParts非曲長扱い、LRC/TTML、429 |
| `lyrics/LyricsRankingTest.kt` | 12 | LCS alignment（繰り返し行を含む）、曲長、word sync、検証済みduration、provider優先度タイブレーク、全候補不一致時のフォールバック |
| `lyrics/LyricsSyncTest.kt` | 18 | 位置補間、経過・残り時間と割合、再生速度、一時停止、歌詞行とユーザーオフセット、PlaybackGate（seek時維持を含む） |
| `lyrics/LyricsLookupTest.kt` | 33 | identity、settle、miss TTL、Found格上げ、provider別cooldown、診断履歴・採用provider、rate limiter、race、同期歌詞の採用、マークアップ除去、却下と次プロバイダー切替、採用プロバイダーの記憶・次回優先・フォールバック更新 |
| `lyrics/LyricsSyncAdjustmentsTest.kt` | 4 | 曲単位オフセットのクランプ・保存、却下プロバイダー蓄積、プロバイダー記憶とオフセット併存、JSONコーデックの往復・破損耐性 |
| `lyrics/LyricsTextCleanerTest.kt` | 2 | HTMLタグ除去、エンティティ復号、カンマ後スペース、単語タイミング保持 |
| `lyrics/LyricsTrackIdentityTest.kt` | 1 | アーティスト・曲名のidentity正規化 |
| `lyrics/LyricsVisibilityDiagnosticsTest.kt` | 6 | 歌詞表示可否の理由分類 |
| `lyrics/PetitLyricsProviderTest.kt` | 6 | POST値、XML/Base64、単語同期、正規化後metadata空の拒否、曲長ms単位、空応答・入力上限 |
| `lyrics/NetEaseProviderTest.kt` | 5 | 候補厳格照合、原文LRC、翻訳除外、空応答、429 |

### テストで未カバーの範囲

- Android フレームワーク層: `IslandNotificationService`、`IslandOverlayService`、`MainActivity`、通知/メディアセッション収集、`UsageStatsManager` のイベント取得、`WindowManager`、`SharedPreferences`、Compose UI（`DynamicIslandComposables` のアートワーク再生経過リング・歌詞同期補正UI、`LyricsView` の単語ハイライト／行送りstagger／マーキー描画）、長押しドラッグの `MotionEvent` 処理と位置の永続化
- 5 providerのライブHTTP通信・実APIの応答変化（providerのJSON/XML/TTML解析はfixtureを使った単体テストで確認）
- `StateCoordinator` のタイマーを含む全複合パターン、`TimerDetector` の全通知バリエーション
- `AppContainer` の配線（歌詞機能ON/OFF・オーバーレイ実行状態による検索ゲート、キャッシュ・レート制限・設定反映・補正/却下のSharedPreferences永続化を含む）
- 実機での MIUI/HyperOS 挙動、オーバーレイ表示、通知リスナー、メディアセッション、音楽アプリ再生から島表示までのend-to-end動作

---

## 既知の制限・注意事項

- **実機未検証**: Xiaomi 13T での表示位置（カメラ穴との重なり）、MIUI の権限画面・バッテリー制限・自動起動・通知リスナー切断挙動は検証していません。
- **API運用上のリスク**: PetitLyricsの構造化APIで使う`clientAppId`の利用条件・継続性は明確ではなく、APIの利用条件を確認できていません。NetEase・LyricsPlus・Unisonは非公式またはコミュニティ運営のAPIで、仕様・利用可否は予告なく変わる可能性があります。BetterLyricsのエンドポイントは本比較時点でAPIキー必須だったため搭載していません。
- **優先度・timeoutの反映**: プロバイダー優先度は既定順を保存設定から読みますが、設定画面に並べ替えUIはありません。優先度は採用候補の採点が同点のときのタイブレークに使います。タイムアウトは2〜20秒で調整でき、`AppContainer`生成時に読み込むため次回起動時に反映します。キャッシュ件数の変更UIはありません。
- **ネットワーク検索**: 5 providerは並列に走ります。優先度は候補の採点が同点のときのタイブレークです。ネットワーク不通、候補不一致、timeout時は同期歌詞なし表示（曲名・アーティスト表示）になります。
- **プレーン歌詞は表示されない**: 同期歌詞がない場合、取得したプレーン歌詞は島に描画されません。
- **歌詞同期の補正・却下・プロバイダー記憶**: 補正値・却下プロバイダー・採用プロバイダーは曲の正規化 identity 単位で端末内 SharedPreferences に保存され、次回同じ曲の再生にも適用されます。補正は±10秒・0.25秒刻みです。記憶したプロバイダーが次回の検索で同期歌詞を返せない場合は次候補へフォールバックし、その候補を新しく記憶します。却下を解除するUIはなく、アプリデータ消去でリセットされます。同じ正規化 identity の別リリースにも適用されます。
- **KRC は未接続**: KRCパーサーとテストはありますが、KRCを返すプロバイダーは同梱していません。TTMLはUnisonで使用しています。
- **一時停止中は歌詞を表示しない**: メディア情報と操作ボタンは残りますが、歌詞は再生中かつPlaybackGateが開いている間だけ表示します。
- **タイマー検出は通知依存**: 通知の chronometer / カテゴリに依存するため、対象アプリがその形式の通知を出さない場合は検出できません。一時停止の検出、0 秒到達時の自動消去、アラームの鳴動処理は行いません。`alarm` カテゴリはカウントダウン扱いになるヒューリスティックです。
- **通知の新着表示**: 新着の一時表示は進行中・メディアスタイル・プログレス通知の更新では行われません。同じ通知キーの更新はタイトルまたは本文が変わった場合のみ新着として扱います。展開通知一覧には通知アクションを表示しません。再生中メディアやタイマー表示中の新着通知は折りたたみ時にアイコンバッジのみで、通知内容は展開後に確認します。
- **アニメーション中のタップ**: 展開・縮小やサイズ変更のアニメーション中は、透明余白が背面タップを吸わないよう島へのタッチを一時的に無効化します。アニメーション完了後に再び有効になります。
- **選択アプリ中の非表示**: `UsageStatsManager` の activity lifecycle（RESUMED / PAUSED / STOPPED）から複数のresumedアクティビティを追跡します。対象アプリの上にポップアップが重なる場合でも、対象アプリがresumedのままなら非表示を維持します。ポップアップがPAUSED/STOPPEDしても対象アプリのresumed状態が残るため、新しいresumeイベントが届かなくても非表示が継続します。UsageStatsがイベントを記録しない場合や、「使用状況へのアクセス」が未許可・失効した場合は非表示判定できず、島を表示する側に倒れます。
- **島の位置移動**: 島の位置は長押し→ドラッグでのみ変更でき、設定画面に位置スライダーはありません。位置は曲やメディア状態と無関係に端末内へ保存されます。展開中はウィンドウが画面内に収まるよう一時的にクランプされ、縮小すると保存した位置へ戻ります。長押し後、指を動かさず離した場合は位置を変更しません。
- **アイコン／ラベル解決**: PackageManager照会はバックグラウンドで行い、アイコンとラベルのメモリcacheはそれぞれ最大128件です。cacheは永続化しません。
- **フォアグラウンドサービス**: 通知権限がない場合、Android 13+ では常駐通知が表示されないことがあります。MIUI の省電力設定によりサービスやリスナーが停止される可能性があります。
- **対象外**: Google Play 配布（`QUERY_ALL_PACKAGES` を使用）、リリース署名・最適化、多言語対応（画面は主に日本語、文字列リソースの一部は英語）、タブレット/横向き最適化。
