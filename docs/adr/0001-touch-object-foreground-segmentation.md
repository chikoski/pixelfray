# 0001. タッチ選択による前景物体セグメンテーションと追従の設計

- ステータス: Accepted
- 日付: 2026-12-02
- 関連 Issue: #10

## 背景と要件

カメラプレビュー上でユーザーがタッチした任意の物体を認識し、その物体を前景として扱う機能を Pixelfray へ追加します。関連する仕様は Issue #10 に定義しており、既存の設計規約は [CLAUDE.md](../../CLAUDE.md) と [AGENTS.md](../../AGENTS.md) に定めています。

現在の Pixelfray は [MediaPipeFrameSegmenter.kt](../../app/src/main/kotlin/info/chikoski/pixelfray/MediaPipeFrameSegmenter.kt) と [CpuSelfieSegmenterGraph.kt](../../app/src/main/kotlin/com/google/mediapipe/tasks/core/CpuSelfieSegmenterGraph.kt) を使い、MediaPipe の `selfie_segmenter.tflite` を CPU 上で実行しています。[GlitchEngine.kt](../../app/src/main/kotlin/info/chikoski/pixelfray/GlitchEngine.kt) の `processFrameWithPass` は `Mutex` を保持したまま `async` で人物推論と Wasm 処理を並列に走らせ、推論完了を待って [FrameMaskCompositor.kt](../../app/src/main/kotlin/info/chikoski/pixelfray/FrameMaskCompositor.kt) の `FrameMaskCompositor.blendInPlace` で 256×256 の `ForegroundMask` を合成しています。この仕組みは人物を自動検出して分離するため、人物以外の物体を指定して前景または背景にすることはできません。

本機能では既存の人物自動セグメンテーションと共存させ、タッチで選んだ単一物体を前景として扱えるようにします。対象パスごとの振る舞いは次の要素で構成します。

- `全体` パスでの自動切替
- `前景` パスおよび `背景` パスでの現状維持選択
- `なし` パスでのタッチ無効化
- 未選択時の人物自動検出への復帰

`全体` パスでプレビューをタッチした場合は、対象パスを自動で `前景` へ切り替えて物体を選択します。`前景` パスおよび `背景` パスでタッチした場合は、現在のパスを維持したまま選択した物体を前景マスクへ反映します。`なし` パスではエフェクト無効の意図を保ち、タッチに反応しません。物体が未選択の状態では、これまでどおり人物の自動セグメンテーションを使用します。

ライブカメラでの利用に向けて、選択と解除および視覚フィードバックの仕様も定めています。

- 単一物体の選択とタッチ切り替え
- フレーム間の自動追従と見失い時の自動解除
- 解除チップおよびパス変更による手動解除
- ワンショットのタッチアニメーション表示
- 静止画および録画映像からのオーバーレイ除外
- 録画中の操作許可とカメラ設定変更時の状態遷移

別の場所をタッチすると選択対象が切り替わります。カメラや被写体が動いた場合はフレーム間で物体を追従し、表示中のプレビュー領域から外れるなどして見失ったときは選択を自動解除して人物自動検出へ戻ります。プレビューにはタッチ時の短いリップルまたはフォーカス枠を一度だけ出し、選択中は解除チップとステータス表示のみを配置して毎フレーム更新される追従マーカーは置きません。録画中でも選択と解除を行える一方、前後カメラ切替、ズーム変更、画面回転、およびフォルダブルの姿勢変化時は画角や向きが変わるため自動解除し、処理解像度変更時は正規化座標で選択を維持します。

性能面では、物体セグメンテーションの推論負荷が Wasm のグリッチ処理を上回る場合でもプレビューの滑らかさを優先します。あわせて `GlitchEngine.kt` における `Mutex` 直列化と `ColorType.RGB` エンコード、3 段フレームパイプラインにおける `FrameBufferPool` と `LatestFrameSlot` の所有権、[PreviewRenderer.kt](../../app/src/main/kotlin/info/chikoski/pixelfray/PreviewRenderer.kt) の `Surface` 排他制御、および録画と保存の資源解放規約を維持することが制約です。また、`com.google.mediapipe:tasks-vision:0.10.21` の AAR は `arm64-v8a`、`armeabi-v7a`、および `x86` のネイティブライブラリのみを同梱しており、`x86_64` を含まないことも前提条件です。

## 検討した選択肢

設計にあたっては、推論バックエンド、フレーム間追従方式、およびパイプライン同期方針の 3 つの軸で選択肢を比較しました。

### 推論バックエンドとモデル選定

利用可能な技術候補として次の 5 案を比較しました。

- MediaPipe Tasks Vision `InteractiveSegmenter` と `magic_touch.tflite` の純 CPU 実行
- 案 A 派生案としての純 Kotlin アルファチャネル ROI 入力と `CpuSelfieSegmenterGraph` 流用
- Google ML Kit Subject Segmentation
- MobileSAM または EdgeSAM などの ONNX Runtime 系モデル
- MediaPipe 多クラスセマンティックセグメンテーション

案 A は既存の `com.google.mediapipe:tasks-vision:0.10.21` に同梱されている `InteractiveSegmenter` の Java API とネイティブランタイムを利用し、モデル本体 `magic_touch.tflite` はビルド時に取得する方式です。AAR 自体には `.tflite` モデルが同梱されていないため、[app/build.gradle.kts](../../app/build.gradle.kts) にある既存の `DownloadSelfieSegmenterTask` へファイル名パラメータを追加して汎用化し、SHA-256 検証付きで 2 つのモデルを取得できるようにします。JAR のバイトコード解析から、`InteractiveSegmenter` は `mediapipe.tasks.vision.interactive_segmenter.InteractiveSegmenterGraph` を `RunningMode.IMAGE` で起動し、`IMAGE:image_in`、`ROI:roi_in`、`NORM_RECT:norm_rect_in` の入力を受け取って `TensorsToSegmentationCalculator` を経由する構造を確認しています。`CpuSelfieSegmenterGraph.kt` と同様に純 CPU グラフへ書き換えることで、Google Play Services 依存を増やさずオフラインで動作させられます。

案 A 派生案は、純 Kotlin で RGBA 画像のアルファチャネルへ ROI ヒートマップを書き込み、実績のある `CpuSelfieSegmenterGraph` に `magic_touch.tflite` を読み込ませて実行する方式です。`InteractiveSegmenterGraph` が内部で ROI を画像のアルファチャネルへ変換してから推論グラフへ渡す構成であれば、`RenderDataProto.RenderData` の生成や ROI 計算器の GL 依存、およびグラフ書き換えの除外規則に関する不確実性を丸ごと回避できる利点があります。一方で、内部モデルが期待する正確なアルファ表現を誤ると精度が落ちるリスクがあるため、スパイクで案 A と案 A 派生案の両方を比較検証する価値があります。

案 B の Google ML Kit Subject Segmentation は、Google Play Services 依存が増える点と顕著な被写体を自動抽出する設計が任意の位置の小物選択に向かない点から見送りました。案 C の MobileSAM 系モデルは分割精度が高い反面、モデルサイズと新規ネイティブ依存の増加、およびモバイル CPU でのエンコーダ実行負荷が大きい点が課題です。案 D の多クラスセグメンテーションは事前定義されたクラスしか区別できず、同種別個体や未知の物体をタッチで分離できないため要件を満たしません。

### ライブ映像でのフレーム間追従方式

タッチ後の物体移動へ追従する方式として次の 3 案を比較しました。

- マスク内部点サンプリングと軽量動き補償を組み合わせたプロンプト点または Scribble 追従とヒステリシス見失い判定
- タッチ時の固定画面座標による毎フレーム再推論
- 外観埋め込みを用いた再同定付きトラッカー

案 A は前フレームで得た前景マスクの内部から次のプロンプト点を更新し、連続フレームでのパッチ照合または動き推定を補助に使って背景への誤乗り移りを抑える方式です。リング状や L 字型など凹形状の物体では単純な重心がマスクの外へ出るため、距離変換の最大点または収縮後のマスク内部点をプロンプトに使います。あわせて、`RegionOfInterest` が対応する複数点の `Scribble` 入力も候補に含め、単一点追従より背景への誤乗り移りを抑えられるかをスパイクで評価します。連続フレームで前景面積が下限を下回る場合、追従点が可視プレビュー領域外へ出た場合、または前後マスクの重なり率が急落した状態が一定フレーム続いた場合に見失いと判定して自動解除します。追加の深層学習モデルが不要で CPU 負荷が小さく、見失い時の自動解除という仕様とも一致します。

案 B の固定座標方式はカメラや被写体が動くと即座に背景を誤選択するため不適です。案 C の再同定付きトラッカーは計算量とメモリ消費が過剰であり、見失い時に選択を解除して人物自動検出へ戻す要件に対して過剰な複雑さを招きます。

### 3 段フレームパイプラインとの同期方針

推論負荷が高い端末でプレビューの滑らかさを保つため、次の 2 案を比較しました。

- プレビュー滑らかさ優先の非同期デカップリング推論
- 現行の人物検出と同じ毎フレーム同期並列実行

案 A は `GlitchEngine.kt` に手を加えず、`FrameSegmenter.segment` の実装側で非同期推論を切り離す方式です。タッチ選択中、`FrameSegmenter.segment` は最新かつ整合条件を満たすキャッシュ済みマスクを即座に返却しつつ、ワーカーが待機中であれば入力フレームを同期的にコピーして専用の低優先度スレッドで推論を起動します。エンジン段は推論完了を待たずに Wasm 処理と `FrameMaskCompositor.blendInPlace` を完了させるため、プレビューと録画の FPS を推論速度から切り離せます。

案 B はマスクと映像のフレーム単位の完全同期を優先する方式ですが、物体セグメンテーションの推論時間が Wasm グリッチ処理時間を上回る端末でプレビューのフレームレートが推論速度に律速されます。要件でプレビューの滑らかさ優先が定まっているため、案 A を基本方針とします。ただし、高解像度モデルを CPU で実行すると推論時間が数十ミリ秒から 100 ミリ秒を超える可能性があり、速く動く物体ではプレビューと録画映像の双方で境界のずれが目立つ課題があります。そのため、スパイク実測値をもとにした撤退基準と補償策を明示して判断します。

## 決定事項

前節の比較を踏まえ、本設計では 3 つの軸で案 A を第一方針として採用し、本実装に先立つスパイク検証で案 A 派生案との比較および実測閾値の確認を行います。特に案 A と案 A 派生案の選択、および遅延許容閾値と録画時の同期方針については、本 ADR のレビュー段階で人間の承認を得てから確定します。各要素の具体的な設計境界を以下に定めます。

### タッチ座標の正規化逆変換と対象領域

`PreviewRenderer.kt` の `drawLocked` は、フレームの縦横比を保って画面全体を埋めるセンタークロップで `AndroidExternalSurface` へ描画しています。そのため、Compose 側のビュー座標はフレーム端の切り落とし量と拡大率を考慮して処理フレーム空間へ逆変換する必要があります。

`PreviewRenderer` から最新のサーフェス寸法と描画対象フレーム寸法のスナップショットを安全に取得できるようにし、純 Kotlin の座標変換ヘルパーでセンタークロップの逆計算を行います。この変換により `0.0` から `1.0` の正規化プロンプト座標を算出します。[RgbaFrameTransform.kt](../../app/src/main/kotlin/info/chikoski/pixelfray/RgbaFrameTransform.kt) が前段で画面回転と前面カメラの左右反転を適用済みであるため、逆変換後の正規化座標は前後カメラ、縦横向き、およびフォルダブル端末の 2 ペインやテーブルトップ配置でもセグメンテーション入力と一致します。

`PreviewRenderer` の描画領域と重なるドロップダウン、ズームバー、解除チップなどの Compose コントロールは独自のクリック処理でタップを消費し、プレビューのタッチ検出へ流さないようにします。また、ビュー上で有効なプレビュー矩形外のタップは無視します。追従における見失い判定の画面外条件も、生フレーム全体の端ではなく `PreviewRenderer` が計算する可視センタークロップ領域からの逸脱として定義し、表示されていない切り落とし領域に物体が残って選択が維持され続ける問題を防ぎます。

### 既存パイプラインおよび不変条件との整合

[GlitchViewModel.kt](../../app/src/main/kotlin/info/chikoski/pixelfray/GlitchViewModel.kt) の 3 段パイプラインでは、`runEngine` の `finally` ブロックで入力バッファを `FrameBufferPool` へ直ちに返却します。入力コピーが推論スレッドと競合して読み取り中のデータを壊さないよう、単一バッファの共有は禁止します。ワーカーが推論中なら新規コピーをスキップする制御、またはダブルバッファによる最新 1 枚保持のいずれかを採用し、入力コピー自体は `FrameSegmenter.segment` の同期呼び出し内で `framePool.release` より前に完了させます。

推論ワーカーは、`analysisExecutor`、`engineLoop`、および人物推論が共有する `Dispatchers.Default` へ載せず、専用の単一低優先度スレッドで実行します。連続実行による CPU 枯渇を防ぐため、1 回の推論完了後に最新 1 フレームのみを処理する仕組みと推論間隔の上限を設けます。

人物グラフと対話型グラフの 2 つを扱うため、物体を選択している間は人物自動推論を停止して CPU 負荷の重複を避けます。対話型グラフは初回タッチ時に遅延初期化し、人物グラフは選択解除時に即座へ復帰できるようメモリ上に保持する方針を既定とします。メモリ圧迫時の解放と再構築が必要かはスパイクで検証します。また、現行の `GlitchViewModel.onCleared` は `cleared` フラグを立ててセグメンターを同期的に終了させていますが、専用ワーカーの推論中に終了するとグラフの `synchronized` ロックでメインスレッドが待たされます。そのため、`GlitchEngine.kt` と同じ `tryLock` およびバックグラウンドスレッドでの非同期解放手順を `GlitchViewModel.onCleared` へ新たに導入し、両方のグラフと専用ワーカーを安全に終了させます。

`GlitchEngine.kt` の `Mutex` 直列化と `ColorType.RGB` エンコード、および `png-glitch-component.wasm` の WIT 境界には手を加えません。既存の `FrameMaskCompositor.blendInPlace` はマスク解像度とフレーム解像度が異なっても最近傍参照で合成できるため、出力マスク次元を 256 固定にせずモデルの出力テンソル形状から動的に取得して扱います。

CPU グラフ実装は `CpuSelfieSegmenterGraph.kt` と同じく `com.google.mediapipe.tasks.core` パッケージへ配置し、`TaskInfo`、`ModelResourcesCache`、および `ModelResourcesCacheService` へリフレクションなしでアクセスします。`CpuSelfieSegmenterGraph.kt` の `rewriteExpandedConfigForCpuSpec` は `ImagePropertiesCalculator`、`MergeImagesToVectorCalculator`、および `image_out` の `PassThroughCalculator` を除外しますが、これをそのまま流用すると `InteractiveSegmenterGraph` の ROI 前処理ノードまで削除される恐れがあります。そのため、グラフ種別ごとに除外規則を分離します。さらに `InteractiveSegmenter` クラスが内部で行う `TensorsToSegmentationCalculatorOptions` の書き換えと活性化関数の読み取りを CPU グラフ構築時に再現します。[app/proguard-rules.pro](../../app/proguard-rules.pro) の既存ルールは `RenderDataProto` も保持するため、R8 設定の追加変更は不要です。

Compose の視覚フィードバックは `AndroidExternalSurface` 上のオーバーレイ層に限定し、`PreviewRenderer` が描画する `previewBitmap` や `Mp4VideoRecorder.kt` へは一切書き込みません。これにより PNG 静止画と MP4 録画映像に UI 要素が混入することを構造的に防ぎます。

### 状態遷移、ステータス判定、および異常系の扱い

非同期で生成されたマスクが古いフレームや別設定の映像へ誤って適用されないよう、単調増加の選択世代番号に加えてソースフレームの `lensFacing`、向き、およびアスペクト比をマスクへ付与します。合成時に現在のフレーム属性または世代番号と一致しないマスクは破棄します。あわせて、プロンプト点の更新時にも推論遅延分の動き補償を適用し、追従ずれの累積を抑えます。

ユーザーがタッチしてから最初のマスクが到着するまでの過渡状態では、無関係な人物マスクを一瞬表示したりせず、`前景` パスでは元フレーム、`背景` パスではグリッチ済みフレームの未合成状態を保って初回の有効マスク到着を待ちます。`GlitchEngine.processFrameWithPass` は `segment` が `null` を返すと合成を飛ばして全面グリッチを表示し `SegmentationStatus.UNAVAILABLE` を報告するため、この過渡状態では `null` ではなく全要素ゼロの `ForegroundMask` を返します。その際に返る `SegmentationStatus.NO_SUBJECT` は、UI 側で選択処理中として扱いエラー表示を抑止します。連続して高速にタップされた場合は、最新のプロンプト座標のみを上書き保持して世代番号を更新します。実行中のネイティブ推論は中断できないため、完了後に世代番号の不一致で破棄します。

次の操作や事象が発生した際は世代番号を更新して選択を解除し、進行中の古い推論結果を破棄します。

- ユーザーによる別物体の新規タッチ
- 解除チップまたは `全体` および `なし` へのパス変更
- 追従見失い判定の確定
- 前後カメラの切り替えおよびズーム倍率の変更
- 画面回転およびフォルダブルの姿勢変化

処理解像度を変更した際は [GlitchCameraScreen.kt](../../app/src/main/kotlin/info/chikoski/pixelfray/GlitchCameraScreen.kt) の `DisposableEffect` によりカメラが再バインドされフレームが一時的に途切れますが、正規化プロンプト座標を保持したまま見失い判定カウンタをリセットし、再開後の最初のフレームから追従を再開します。

既存の `FrameMaskCompositor.computeHasForegroundSubject` は `SUBJECT_COVERAGE_PER_MILLE = 15` としてフレーム面積の 1.5 パーセントを閾値にしているため、小さな物体を選択した場合に `SegmentationStatus.NO_SUBJECT` と誤判定する問題があります。そのため、物体選択モード専用の小さな面積閾値を導入し、見失い下限の判定と整合させます。`GlitchEngine.kt` には手を加えない方針を守るため、`SegmentationStatus` 列挙型自体は変更せず、`GlitchUiState` など ViewModel および UI 状態側を拡張して人物検出状態と物体選択・追従中のステータス表示を区別します。

障害およびフォールバック時の振る舞いは故障範囲に応じて切り分けます。`magic_touch.tflite` の欠落や対話型モデルの初期化のみが失敗し人物自動セグメンテーションが動作する場合は、タッチ選択機能だけを無効化して短い通知を出し、`全体` パスでのタッチによる自動切替を行わずに `前景` および `背景` パスの人物自動検出を維持します。`x86_64` エミュレーターなどネイティブライブラリ自体が利用できない場合や双方の初期化に失敗した場合に限り、`SegmentationStatus.UNAVAILABLE` を報告して全体パス相当へ縮退します。

初回タッチ位置で有効な前景領域が得られない場合は、短い通知を表示した上で選択状態を残さず人物自動検出へ戻します。

### 本実装前のスパイク検証項目と撤退基準

`AGENTS.md` の設計判断ゲートに基づき、本番実装へ着手する前に次の項目をスパイクで検証します。

- 公式 `magic_touch.tflite` の配布元 URL、ファイルサイズ、SHA-256、および入出力テンソル仕様の確認
- 実機 `arm64-v8a` 上での案 A グラフ書き換えと案 A 派生案の動作および精度比較
- `InteractiveSegmenterGraph` の ROI 前処理ノード存続、オプション書き換え、および活性化関数の検証
- 各解像度における 1 フレームあたりの推論時間、メモリ使用量、およびプレビュー FPS の実測
- 移動、カメラパン、部分遮蔽、凹形状物体、および画面外退出に対する Point と Scribble 追従の安定性評価

性能と品質の目標および撤退基準として、ミドルレンジ相当の `arm64-v8a` 検証端末における 540p 設定時を基準に数値で評価します。目標基準は、物体セグメンテーション 1 フレームの推論時間の中央値が 100 ミリ秒以内かつ 90 パーセンタイルが 140 ミリ秒以内であること、および非同期合成時のプレビュー表示が毎秒 20 フレーム以上を維持することです。推論時間の中央値が 150 ミリ秒を超えるかプレビュー表示が毎秒 20 フレームを下回り、動体境界のずれが実用に耐えない場合は撤退ラインとみなします。その場合は、マスクの動き補償の導入、録画中のみの同期モード切替、または本 ADR の改訂および `Superseded` による別モデル採用へ判断を切り替えます。ROI 前処理計算器に回避不能な GL 依存が残る場合も、案 A 派生案への切替または ADR 改訂を行います。

### スパイク事前検証の確定結果

実装開始前に公式 `magic_touch.tflite` とローカルの `tasks-vision-0.10.21.aar` を解析し、モデル仕様と ROI 前処理の依存関係を確認しました。確認済みの仕様は次の項目です。

- モデルサイズ 6,227,884 バイトおよび SHA-256 値の確定
- 入力テンソル形状 1×512×512×4 RGBA および出力テンソル形状 1×512×512×1 の確定
- 出力演算子 `LOGISTIC` による 0.0 から 1.0 確率出力の確定
- `SetAlphaCalculator` における GL 依存の存在

モデル本体の配布元は `https://storage.googleapis.com/mediapipe-models/interactive_segmenter/magic_touch/float32/1/magic_touch.tflite` で、SHA-256 値は `e24338a717c1b7ad8d159666677ef400babb7f33b8ad60c4d96db4ecf694cd25` です。入力テンソルの第 4 チャネルがユーザー ROI マスク、出力テンソルの最終演算子が `LOGISTIC` の確率マップであることを確認しました。

また、`libmediapipe_tasks_vision_jni.so` のシンボル解析により、`InteractiveSegmenterGraph` の ROI 合成に使う `SetAlphaCalculator` が `GlCalculatorHelper` の GL 依存を持つことを確認しました。この結果に基づき、純 Kotlin で RGBA アルファチャネルへ ROI を描画して既存の `CpuSelfieSegmenterGraph` 上で `magic_touch.tflite` を実行する案 A 派生案を採用します。なお、現時点で Android 実機は未接続であるため、`arm64-v8a` 実機での推論時間とプレビュー FPS の実測は引き続き実機検証待ちとして扱います。

## 結果と波及影響

この設計により、既存の人物自動検出、4 パス切り替え、Wasm グリッチ処理、および録画と保存のアーキテクチャを壊さずに任意物体のタッチ選択を追加できます。推論ワーカーを専用低優先度スレッドへ分離してプレビュー FPS と切り離すため、高負荷端末でも操作性と録画フレームレートの低下を抑えられます。

一方で、トレードオフおよび既存構成への波及影響として次の点が生じます。

- `magic_touch.tflite` の追加による数メガバイト規模の APK サイズ増加
- CI 初回ビルドにおける 2 本目のモデルダウンロードと SHA-256 検証の追加
- CPU 推論の遅延時間に応じた速い被写体移動時のマスク追従ずれ
- ネイティブライブラリ制約による `x86_64` エミュレーター上でのフォールバック動作制限
- 既存の `FramePipelineBenchmark` とベースラインプロファイルによるタッチ経路の未カバー
- 既存の `SegmentationStatusTracker` ユニットテストの更新および新規 UI 文言の追加

座標逆変換ロジック、選択世代管理と状態遷移、マスク整合性検証、ヒステリシス見失い判定、および異常系フォールバックについては、Android 型に依存しない純 Kotlin モジュールとして切り出し、ホスト JVM のユニットテストで網羅的に検証します。本実装の完了時には [README.md](../../README.md) と [CLAUDE.md](../../CLAUDE.md) へモデル取得仕様、2 本目のモデルダウンロード手順、対象パスの操作説明、および不変条件を追記します。
