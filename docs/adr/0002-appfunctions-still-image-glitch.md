# 0002. Android AppFunctions 対応とヘッドレス静止画グリッチ・マスク合成の設計

- ステータス: Accepted
- 日付: 2026-12-11
- 関連 Issue: #14

## 背景と要件

Pixelfray を Android の AppFunctions に対応させ、Gemini などのオンデバイスエージェントから静止画へのグリッチ処理とマスク合成を呼び出せるようにします。関連する仕様は Issue #14 に定義しており、既存の設計原則と不変条件は [CLAUDE.md](../../CLAUDE.md) および [AGENTS.md](../../AGENTS.md) に定めています。

現在の Pixelfray はカメラのライブフレーム処理に特化しています。[GlitchEngine.kt](../../app/src/main/kotlin/info/chikoski/pixelfray/GlitchEngine.kt) が `png-glitch-component.wasm` のセッションを管理し、3 段フレームパイプラインがカメラ映像を 360p、540p、または 720p で処理してプレビュー表示と録画を行います。背景および前景の分離は [FrameMaskCompositor.kt](../../app/src/main/kotlin/info/chikoski/pixelfray/FrameMaskCompositor.kt) が担当し、プリセットと単一フィルタのレシピ生成は [RecipePresets.kt](../../app/src/main/kotlin/info/chikoski/pixelfray/RecipePresets.kt)、MediaStore への PNG 保存は [MediaStoreHelper.kt](../../app/src/main/kotlin/info/chikoski/pixelfray/MediaStoreHelper.kt) が担っています。しかし、外部アプリや AI エージェントから任意の静止画 URI を受け取り、ヘッドレスでグリッチや合成を実行して返す経路は存在しません。

想定する代表的なワークフローは、Gemini 上での画像編集モデルと Pixelfray の連携です。まず Gemini が nanobanana3 などの画像モデルを用いて元画像から対象物をセグメンテーションし、透過切り抜き画像または白黒マスク画像を生成します。次に Gemini が AppFunctions 経由で Pixelfray を呼び出し、切り抜き画像または元画像の指定領域へ PNG 予測フィルタ破壊を含むグリッチを適用します。最後に元画像とグリッチ済み画像を合成して仕上げます。

役割分担は両対応とします。切り抜き画像へ単体でグリッチを掛けて透過情報を保持したまま返す経路、元画像とマスクを受け取って Pixelfray 側でピクセル単位の合成まで一括完了する経路、およびベース画像と重ねる画像を合成する単独合成経路のすべてを提供します。これにより、Gemini 側で段階的に確認しながら合成する手順と、Pixelfray 側で非適用領域を劣化させずに一括合成する手順の双方に対応できます。

既存のライブカメラ機能に対する次の不変条件は維持しなければなりません。

* `GlitchEngine` における `Mutex` 直列化と `ColorType.RGB` 固定
* 3 段フレームパイプラインにおけるバッファおよび `Surface` 所有権
* `CpuSelfieSegmenterGraph` のパッケージ配置規約
* `Mp4VideoRecorder` と `MediaStoreHelper` の資源解放規約
* `app/proguard-rules.pro` の R8 保持ルール

カメラ用の `GlitchEngine` は `ColorType.RGB` でライブセッションを維持し、破棄時は `tryLock` とバックグラウンド解放によってメインスレッドの停止を防ぎます。このライブ経路とロックや状態が競合してはなりません。

現行のビルド環境は [app/build.gradle.kts](../../app/build.gradle.kts) に定義されており、`minSdk = 26`、`compileSdk = 35`、`targetSdk = 35`、Android Gradle Plugin 9.5.1、および built-in Kotlin とともに Kotlin 2.4.21 を使用しています。[baselineprofile/build.gradle.kts](../../baselineprofile/build.gradle.kts) も `compileSdk = 35` です。また、[third_party/png-glitch/crates/png-glitch-component/wit/world.wit](../../third_party/png-glitch/crates/png-glitch-component/wit/world.wit) の `glitch` インターフェースには 6400 万画素およびスキャンライン長基準で展開後 256 MiB の上限があり、`live` インターフェースは `ColorType.RGB` と `ColorType.RGBA` を含む 8 ビット色空間と `FilterStrategy` を公開しています。ローカル開発環境の Android SDK には現時点で API 35 と API 36 のみが導入されていますが、`androidx.appfunctions:1.0.0` は `compileSdk = 37` を要求するため、ビルド構成と CI 環境の引き上げが伴います。

## 検討した選択肢

設計にあたり、AppFunctions 統合方式、公開関数の粒度、カタログ契約の表現、ヘッドレス Wasm セッションとプロセス分離、解像度とアルファおよびマスク処理、ならびにファイル共有とキャッシュ寿命の 6 つの軸で選択肢を比較しました。

### AppFunctions 統合方式

AppFunctions をアプリへ組み込む方式として次の 4 案を比較しました。

* Jetpack `androidx.appfunctions:appfunctions:1.0.0` と KSP コンパイラの採用
* 旧版 `AppFunctionConfiguration.Provider` と `appfunctions-service` の採用
* プラットフォーム生 API と手動 XML スキーマ定義
* カスタム `Intent` と `ContentProvider` のみによる連携

案 A は Jetpack の安定版 `androidx.appfunctions:appfunctions:1.0.0` と `androidx.appfunctions:appfunctions-compiler:1.0.0` を採用し、スタンドアロン形式の KSP 2.3 系以降で `@AppFunctionServiceEntryPoint` からサービス実装と XML メタデータをコンパイル時生成する方式です。`AppFunctionContext` および `AppFunctionConfiguration.Provider` は `1.0.0-alpha12` 以降で廃止されており、生成元の `AppFunctionService` 抽象クラス自身が Android の `Context` を継承するため追加のコンテキスト引数は不要です。また、DI フレームワークとして Hilt や Dagger を新規導入せず、サービス内部からアプリコンテキスト単位の軽量なファクトリで依存を組み立てることで、既存のモジュール構成とビルド時間を抑えます。

案 B の `AppFunctionConfiguration.Provider` は現行ライブラリから削除済みであり採用できません。案 C は手動で `AppFunctionService` を継承し XML スキーマとメタデータを手書きする案ですが、関数シグネチャや KDoc との乖離を招きやすく保守性に劣ります。案 D の独自 `Intent` 連携は Android の AppFunctions レジストリに登録されず、Gemini がオンデバイスツールとして発見および呼び出しできないため要件を満たしません。

### 公開関数の粒度とカタログ契約

Gemini へ公開する関数の分割単位として次の 3 案を比較しました。

* カタログ 2 関数と処理 3 関数の合計 5 関数構成
* 引数フラグで全モードを切り替える単一 `processImage` 関数
* 単独合成関数を持たない 3 関数または 4 関数構成

案 A は `listGlitchPresets`、`listGlitchFilters`、`applyGlitch`、`applyMaskedGlitch`、および `compositeGlitchedImage` の 5 関数へ責務を分離する構成です。照会系と処理系を明確に分け、各関数の入力パラメータ数を抑えることで LLM のツール選択と引数組み立ての誤りを減らせます。案 B は入力 URI と排他引数の組み合わせが複雑化して LLM の誤呼び出しを招きます。案 C は `applyGlitch` の出力を確認してから元画像と合成する段階的ワークフローを完結できないため見送りました。

また、`listGlitchFilters` が返すフィルタ情報の表現についても次の 2 案を比較しました。

* `RecipePresets.buildSingleFilterYaml` で生成した YAML 例と `requiresUnfilteredRegenerate` の構造化返却
* Wasm の `FilterInfo` をそのまま写像し KDoc のみで構築規則を指示する方式

Wasm 側の `FilterInfo.example` は `-f 'pixel-sort:magnitude=0.2,criterion=hue'` のような CLI フラグ文字列であり、YAML レシピの例ではありません。さらに、既定の Paeth セッションで `RecipePresets.PIXEL_DOMAIN_FILTERS` に含まれるフィルタを使う場合は前段に `Regenerate` の `fixed: none` を置く必要があります。KDoc のみに頼ると Gemini が誤った YAML を生成しやすいため、構造化フィールドを拡張して返却する案 A を採用します。

### ヘッドレス静止画処理とプロセス分離およびメモリ管理

バックグラウンドの静止画グリッチ実行におけるプロセス構成、Wasm セッション管理、および高解像度メモリ制限について次の 3 案を比較しました。

* 専用プロセス `:appfunctions` 分離、呼び出し単位セッション生成・破棄、およびメモリクラス連動の上限検査
* 同一プロセス内での無縮小 64 MP 実行またはカメラ用 `GlitchEngine` の共有
* 一定解像度を超える場合の強制自動縮小

`wasm-component-kotlin` の `LinearMemory` は単一の `ByteArray` で管理されており、メモリ拡張時には新旧の配列を一時的に二重確保します。加えて `png-glitch-component` の `Session.from_pixels` は `live` に加えて `clean` 用の複製も保持します。そのため、4000 万画素から 6400 万画素クラスの静止画をカメラ本体と同じプロセスで処理すると、Android プロセスヒープの上限である 256 MB から 512 MB を超えて `OutOfMemoryError` が発生し、稼働中のカメラプレビューや MP4 録画まで巻き添え終了する危険があります。

案 A は入力解像度を自動縮小せず維持する方針を守りつつ、`AppFunctionService` と出力共有用 `FileProvider` を専用プロセス `:appfunctions` へ分離し、カメラと録画への波及を構造的に遮断します。あわせて `Mutex` による同時実行数 1 の直列化、`Bitmap.copyPixelsToBuffer` による中間 `IntArray` 確保の削減、不透明画像に対する `ColorType.RGB` 直接 `snapshot` による 2 回目セッション省略、および端末の `ActivityManager.memoryClass` または `largeMemoryClass` に基づく安全な画素数上限の強制を組み合わせ、上限超過時は巨大割り当て前に明示的なエラーを返します。

案 B はライブカメラのロック競合や OOM 巻き添えを防ぐことができず不適です。案 C の自動縮小は元の解像度を維持する要件に反するため採用しません。

### 解像度・透過アルファ・マスク処理・エンコード方針

静止画の透過処理と PNG エンコード方式について次の 3 案を比較しました。

* Wasm `live::session` による処理と `snapshot` エンコード、および既定アルファ保持
* Wasm `glitch::glitch` 関数の直接呼び出し
* Android の `Bitmap.compress` のみによる出力 PNG 生成

案 A は `ImageDecoder` でストレートアルファの `ARGB_8888` 画素を取り出し、既定の `preserve_alpha` では `ColorType.RGB` でグリッチを実行した後に元アルファを再適用し、オプションの `glitch_rgba` では `ColorType.RGBA` でアルファ破壊を許容する方式です。出力 PNG の生成には Wasm の `snapshot` を使い、ストレートアルファの透過境界を保ったまま出力します。なお、`ColorType.RGBA` における `snapshot` のストレートアルファ保持は `png-glitch` 本体の `live.rs` と `render.rs` でテスト付きで保証されています。

案 B の `glitch::glitch` 関数は生バイト列として有効な PNG のみを受け取り、JPEG や WebP の入力、EXIF 回転の反映、アルファ再適用、およびマスク合成に対応できません。案 C の `Bitmap.compress` 単体利用は事前乗算済みアルファの影響で半透明境界の RGB が変質しやすいため見送りました。

### 出力ファイル共有とキャッシュ寿命管理

生成した PNG ファイルの返却先と一時キャッシュの削除方式について、次の 3 案を比較しました。

* 専用キャッシュ出力と `FileProvider` 共有、任意ギャラリー保存、および経過時間・上限値による清掃
* 常に MediaStore のギャラリーへ永続保存
* AppFunction の呼び出しごとに過去の一時ファイルを全削除

案 A は既定の出力先を `cacheDir/appfunctions/` とし、専用の `FileProvider` と `AppFunctionUriGrant` を用いて読み取り権限付きの `content://` URI を返す方式です。`saveToGallery` が有効な場合のみ `MediaStoreHelper.savePngSnapshot` で `Pictures/Pixelfray` へも保存します。案 B は中間生成物でフォトギャラリーが埋まるため不適です。案 C は直前の出力を即時削除するため、Gemini が `applyGlitch` の結果を保持したまま次段の `compositeGlitchedImage` を呼ぶマルチステップ実行が破綻します。

## 決定事項

前節の比較に基づき、すべての方針について案 A を採用します。各領域の設計境界と契約を以下に定めます。

### SDK・依存ライブラリ・マニフェスト互換性構成

[app/build.gradle.kts](../../app/build.gradle.kts) では `minSdk = 26` を維持したまま `compileSdk = 37` へ引き上げ、`:baselineprofile` モジュールの [baselineprofile/build.gradle.kts](../../baselineprofile/build.gradle.kts) も `compileSdk = 37` へ揃えてビルド整合性を保ちます。AGP 9.5.1 の built-in Kotlin と Kotlin 2.4.21 の構成に合わせてスタンドアロン版の KSP 2.3 系以降を導入し、`androidx.appfunctions:appfunctions:1.0.0` と `androidx.appfunctions:appfunctions-compiler:1.0.0`、さらにローカル JVM 上で Robolectric ベースのテストに用いる `androidx.appfunctions:appfunctions-testing:1.0.0` を追加します。ローカル開発環境および GitHub Actions の `ubuntu-latest` へ API 37 SDK を準備します。

API 35 以下の端末では AppFunctions エントリポイントを実行時に無効化し、既存のカメラ機能が影響を受けないようにします。`@RequiresApi(36)` は静的解析向けの注釈でありマニフェスト登録を無効化しないため、`res/values/bools.xml` で `appfunctions_enabled` を `false`、`res/values-v36/bools.xml` で `true` と定義し、[app/src/main/AndroidManifest.xml](../../app/src/main/AndroidManifest.xml) の `<service>` に `android:enabled="@bool/appfunctions_enabled"` を設定します。あわせて `android:exported="true"`、`android:permission="android.permission.BIND_APP_FUNCTION_SERVICE"`、インテントフィルタ、`<property>` メタデータ、および専用プロセス `android:process=":appfunctions"` を宣言します。出力共有用の `FileProvider` も同じ `:appfunctions` プロセスに配置し、`android:exported="false"` と `android:grantUriPermissions="true"` を設定します。

ここで API 36 実機における `AppFunctionUriGrant` の動作リスクに備えたゲートを設けます。`androidx.appfunctions` の実装では `ExecuteAppFunctionResponse` への `uriGrants` 付与が API 37 分岐に依存する箇所があります。実装前のスパイクで API 36 実機またはエミュレーターにおいて `AppFunctionUriGrant` による読み取り権限付与が成立しないことが判明した場合は、有効化条件を `values-v37` へ絞るか、あるいは共有方式を切り替えるため本 ADR を改訂します。

生成されるサービスおよび各 `@AppFunctionDeclaration` と `@AppFunctionSerializable` には `isDescribedByKDoc = true` を設定し、Gemini が関数の使い分けと引数の意味を正確に解釈できる KDoc 契約を記述します。

### 5 関数のシグネチャ・シリアライズ型・エラー契約

公開する 5 関数は `@AppFunctionServiceEntryPoint` を付与した `AppFunctionService` 基底クラスから公開します。各メソッドは `AppFunctionContext` を引数に取らず、サービス自身が継承する `Context` を通じて `ContentResolver`、`ActivityManager`、およびキャッシュ領域へアクセスします。

照会系の 2 関数は入力パラメータなしで次のカタログ情報を返します。

* `listGlitchPresets` は `GlitchPresetCatalogResult` として組み込みプリセット一覧を返す
* `listGlitchFilters` は `GlitchFilterCatalogResult` として PNG 対応フィルタ一覧を返す

`GlitchPresetCatalogResult` の各要素には `id`、`title`、`subtitle`、および `yaml` を含めます。`GlitchFilterCatalogResult` の各要素には `name`、`yamlType`、`doc`、`yamlExample`、`requiresUnfilteredRegenerate`、およびパラメータ定義リストを含めます。`yamlExample` は `RecipePresets.buildSingleFilterYaml` で生成した有効な YAML 文字列とし、`requiresUnfilteredRegenerate` は `RecipePresets.PIXEL_DOMAIN_FILTERS` に含まれるかを返します。パラメータ定義には `name`、`kind`、`min`、`max`、`defaultValue`、`choices`、および `doc` を持たせます。

処理系の 3 関数は入出力を `@AppFunctionSerializable` データクラスで表現します。

* `applyGlitch` は単一画像へグリッチを掛けて `GlitchImageResult` を返す
* `applyMaskedGlitch` は元画像とマスクを受け取り部分グリッチを合成して `GlitchImageResult` を返す
* `compositeGlitchedImage` はベース画像と重ねる画像を合成して `GlitchImageResult` を返す

`applyGlitch` の入力型 `ApplyGlitchParams` には `imageUri: Uri`、`presetId: String?`、`recipeYaml: String?`、`seed: Long = 42L`、`pngFilterStrategy: String = "paeth"`、`alphaMode: String = "preserve_alpha"`、および `saveToGallery: Boolean = false` を持たせます。`presetId` と `recipeYaml` は排他指定とし、両方指定された場合はエラーを返します。双方とも省略された場合は既定プリセット `rgb_drift` を適用します。`seed` は 0 以上の整数を受け取り、`ULong` へ変換して Wasm へ渡します。

`applyMaskedGlitch` の入力型 `ApplyMaskedGlitchParams` には `baseImageUri: Uri`、`maskImageUri: Uri`、`presetId: String?`、`recipeYaml: String?`、`target: String = "foreground"`、`maskSource: String = "auto"`、`invertMask: Boolean = false`、`seed: Long = 42L`、`pngFilterStrategy: String = "paeth"`、および `saveToGallery: Boolean = false` を定義します。`presetId` と `recipeYaml` の排他指定、双方省略時の `rgb_drift` 既定適用、および 0 以上の `seed` 受け取りは `applyGlitch` と共通の仕様です。

`compositeGlitchedImage` の入力型 `CompositeGlitchedImageParams` には `baseImageUri: Uri`、`overlayImageUri: Uri`、`maskImageUri: Uri? = null`、`maskSource: String = "auto"`、`invertMask: Boolean = false`、および `saveToGallery: Boolean = false` を定義します。`maskImageUri` が省略された場合は `overlayImageUri` のアルファチャンネルを重みとして合成します。その状態で `maskSource` に `luminance` など `auto` および `alpha` 以外の値が指定された場合は `AppFunctionInvalidArgumentException` を返します。一方で `invertMask` は `maskImageUri` 省略時にも有効とし、重ねる画像の不透明領域と透明領域を反転して扱えるようにします。

文字列で列挙値を表すパラメータは `@AppFunctionStringValueConstraint` と KDoc によって許可値を明示し、`world.wit` および `RecipePresets.kt` の表記と一致させます。

* `pngFilterStrategy` は `paeth`、`sub`、`up`、`average`、`none`、`adaptive-fast` の 6 種
* `alphaMode` は `preserve_alpha` と `glitch_rgba` の 2 種
* `target` は `foreground` と `background` の 2 種
* `maskSource` は `auto`、`alpha`、`luminance` の 3 種

出力型 `GlitchImageResult` には `outputImageUri: Uri`、`uriGrant: AppFunctionUriGrant`、`galleryImageUri: Uri?`、`width: Int`、`height: Int`、`appliedPresetId: String?`、`resolvedTarget: String?`、`resolvedMaskSource: String?`、および `processingTimeMs: Long` を含めます。なお、`AppFunctionUriGrant` による読み取り権限付与は専用 `FileProvider` が発行する `outputImageUri` のみに適用され、MediaStore に保存された `galleryImageUri` へは権限を付与しません。`androidx.appfunctions:1.0.0` における `AppFunctionUriGrant` の正確な返却位置は実装前スパイクで確認します。

エラーは例外を握りつぶさず、エージェントが原因を判別できるよう `AppFunctionException` の適切なサブクラスへ写像します。

* `AppFunctionInvalidArgumentException` は不明プリセット、レシピ構文エラー、不正列挙値、負のシード、排他引数重複、`content://` 以外の URI スキーム、`ImageDecoder.DecodeException` を含む画像形式不正、メモリおよびサイズ上限超過、アスペクト比乖離に対して送出する
* `AppFunctionPermissionRequiredException` は入力 URI への `SecurityException` 発生時に送出する
* `AppFunctionElementNotFoundException` は `FileNotFoundException` または `openInputStream` の結果が欠落し URI 先の画像が開けない場合に送出する
* `AppFunctionAppUnknownException` は上記以外の内部障害および `saveToGallery` 有効時の MediaStore 保存失敗時に送出する

コルーチンの `CancellationException` は捕捉して握りつぶさず、そのまま再送出します。

### ヘッドレス処理パイプラインと Wasm セッション寿命

AppFunctions 経由の静止画処理は `:appfunctions` プロセス内で動作する `StillImageGlitchEngine` と純 Kotlin の画像加工コンポーネントで構成し、カメラ用の `GlitchViewModel` および `GlitchEngine` とはインスタンスもメモリ空間も分離します。`StillImageGlitchEngine` は専用の `Mutex` により同時に 1 件ずつ処理を直列化し、複数リクエストの同時実行によるメモリ枯渇を防ぎます。ただし実行中の Wasm 呼び出し自体は途中中断できないため、後続が待機中にキャンセルされた場合は即座に抜けつつ、先行リクエストの Wasm 処理完了後にロックが解放される挙動となります。

Wasm セッションは呼び出しごとに `openSession` で生成し、`try ... finally` ブロックで必ず `LiveSession` を先に閉じてから `WorldSession` を閉じる順序を厳守します。これは `AotComponentRuntime` の再入禁止規約と既存の `GlitchEngine.closeSessionsLocked` に準拠するためです。`listGlitchFilters` や `validateRecipe` の軽量照会では、入力仕様の変換オーバーヘッドを測定した上でキャッシュ可否を判断します。

プリセット解決および YAML 生成は `RecipePresets.curated` と `RecipePresets.buildSingleFilterYaml` を再利用し、任意 YAML の事前検証には Wasm の `validateRecipe` を用います。

### 画像デコード・解像度・メモリ上限・リサイズ・マスク合成

画像 URI の読み取りは `UriImageDecoder` が担います。最初にスキームが `content` であることを検証し、`content://` 以外は `AppFunctionInvalidArgumentException` で拒否します。デコードには `ImageDecoder.createSource` を使用し、`OnHeaderDecodedListener` 内でビットマップ確保前に寸法を取得して次の 3 つの上限を検査します。

* 画素数 `width.toLong() * height.toLong()` が 64,000,000 以下であること
* スキャンライン長を含む RGBA 展開サイズ `(width.toLong() * 4L + 1L) * height.toLong()` が 268,435,456 バイト以下であること
* 端末の `ActivityManager.memoryClass` から算出する安全画素数上限以下であること

上記の安全画素数上限の算出係数は、実装前のスパイクで `LinearMemory` の `copyOf` 拡張ピークと `Session.from_pixels` の `clean` クローン消費量を実測して確定します。なお `android:largeHeap="true"` は `<application>` 要素の属性であり `:appfunctions` プロセスのみへ限定できないため、メインのカメラプロセスにおける GC やメモリ管理への影響を含めて採用可否を判断し、非採用時は `memoryClass` のみを上限算出の基準とします。`applyMaskedGlitch` および `compositeGlitchedImage` は最大 2 枚から 3 枚の画像を扱うため、デコード直後に `Bitmap.recycle` を徹底しつつ複数画像分のバッファを考慮した係数を適用します。上限を超える場合はビットマップ確保前に `AppFunctionInvalidArgumentException` を送出して失敗させます。また、`UriImageDecoder` には API 28 未満のローカル補助経路として `BitmapFactory` と `ExifInterface` のフォールバックを備えますが、AppFunctions 実行環境である API 36 以降では常に `ImageDecoder` を使用します。

デコード設定では `ALLOCATOR_SOFTWARE`、`isUnpremultipliedRequired = true`、および `ColorSpace.Named.SRGB` を指定し、EXIF 回転を反映したソフトウェアビットマップを得ます。16 ビット PNG や広色域画像により `bitmap.config` が `Bitmap.Config.RGBA_F16` など `ARGB_8888` 以外になった場合は、変換処理を破綻させないよう処理前に `ARGB_8888` へ正規化するか、変換不能時は `AppFunctionInvalidArgumentException` を返します。RGBA バイト配列の取り出しには中間 `IntArray` を確保する `getPixels` を使わず、`ByteBuffer` と `Bitmap.copyPixelsToBuffer` を用いてヒープ消費を抑えます。

`applyGlitch` の透過処理は `alphaMode` に従って分岐します。既定の `preserve_alpha` では、入力全画素のアルファを走査して 255 未満の画素が存在するかを先に判定します。全画素が完全不透明であれば `ColorType.RGB` でセッションを開いてグリッチを実行し、そのまま同セッションで `snapshot` を呼ぶことで 2 回目の `ColorType.RGBA` セッション生成を省略します。255 未満の透過画素が含まれる場合は、元アルファを退避してから `ColorType.RGB` でグリッチを実行し、`renderRgba` の結果へ元アルファを再適用した上で `ColorType.RGBA` セッションの `snapshot` で PNG 化します。`glitch_rgba` では入力 RGBA をそのまま `ColorType.RGBA` セッションへ渡してグリッチし、`snapshot` で出力します。

マスク処理と合成処理では、元画像またはベース画像の解像度を基準解像度とします。マスク画像または重ねる画像の解像度が基準解像度と異なる場合、まず双方の縦横比を比較し、相対誤差 `|ratioA - ratioB| / max(ratioA, ratioB)` が `0.05` を超えている場合はエラーとします。`0.05` 以内であれば純 Kotlin のバイリニア補間リサイザーで基準解像度へ揃えます。マスク重み配列の補間は 0 から 255 のスカラー補間とし、RGBA の重ね画像 `overlayImageUri` の補間は透過境界の色滲みを防ぐため事前乗算空間でバイリニア補間した上でストレートアルファへ戻します。また、リサイザーは `srcWidth == 1` または `srcHeight == 1` の極小画像でも境界外参照を起こさないよう補間座標を `0 .. (size - 1)` へクランプします。

`maskSource` の解釈と抽出は純 Kotlin の `StillImageCompositor` が担います。既定の `auto` では 255 未満のアルファ画素が 1 画素でもあれば `alpha` を選び、全画素が 255 であれば `luminance` を選びます。なお、全画素のアルファが `0` の空マスクが渡された場合も `alpha` として扱い前景重み 0 のマスクになります。白黒画像に透明背景が含まれる場合や出力ツールが透明余白を付与した場合は、呼び出し側が `luminance` を明示指定できます。`luminance` モードでは透明背景の白が前景と誤認されないよう RGB に `alpha / 255` を乗算した上で整数演算の Rec. 709 輝度式 `(54 * R + 183 * G + 19 * B + 128) shr 8` により前景重みを算出します。さらに `invertMask` が真の場合は `255 - weight` へ反転します。

`applyMaskedGlitch` では、ベース画像の RGB に対して `ColorType.RGB` で全面グリッチを生成した上で、既存の `FrameMaskCompositor.blendInPlace` を再利用して `FOREGROUND` または `BACKGROUND` パスの線形補間合成を行います。`FrameMaskCompositor.blendInPlace` は出力配列のアルファバイトを `0xFF` へ上書きするため、元のベース画像が 255 未満の透過画素を持つ場合は合成後に元画像のアルファを再適用し、`ColorType.RGBA` セッションの `snapshot` で PNG 化します。不透明ベースであれば `ColorType.RGB` で PNG 化します。

`compositeGlitchedImage` では、透過を持つベース画像へ重ねる場合にも対応するため、事前乗算空間での Porter-Duff Source-Over 合成を行います。有効前景重みを `effA` とするとき、`maskImageUri` 省略時は重ねる画像のアルファ値または `invertMask` が真の場合は `255 - overlayA` を `effA` とし、前景の事前乗算色は重ねる画像のストレート RGB に `effA` を乗算した `overlayStraightRGB * effA` として扱います。そのため、`overlayA == 0` の透明領域に有効な RGB を持たない切り抜き画像へ `invertMask` を適用すると背景側が黒色で塗られる点を利用仕様として明記します。`maskImageUri` が指定された場合は、マスク重みと重ねる画像のアルファ値を乗算して `effA` を求め、前景の事前乗算色は重ねる画像の事前乗算 RGB へマスク重みを乗算します。合成後の不透明度 `outA` は `effA + baseA * (1 - effA)` とし、`outA == 0` の完全透明画素ではゼロ除算を避けてストレート RGBA の `(0, 0, 0, 0)` を出力し、`outA > 0` の画素では事前乗算 RGB を `outA` で除算してストレートアルファへ戻します。

### 一時キャッシュ清掃・`FileProvider`・ギャラリー保存

AppFunction が生成した PNG バイト列は `cacheDir/appfunctions/` へ書き出します。書き込み時は `.tmp` 接尾辞付きの一時ファイルへフラッシュした後に最終ファイル名へリネームします。出力完了後、`:appfunctions` プロセスに紐づく専用 `FileProvider` である `${applicationId}.appfunctions.fileprovider` と `res/xml/appfunctions_file_paths.xml` を通じて `content://` URI を発行し、`Intent.FLAG_GRANT_READ_URI_PERMISSION` を設定した `AppFunctionUriGrant` を添えて返します。

`saveToGallery` が真の場合は、一時キャッシュファイルへの書き出し後に `AppFunctionCacheCleaner` を実行する前に `MediaStoreHelper.savePngSnapshot` で `Pictures/Pixelfray` へ永続保存します。MediaStore への保存が失敗した場合は、過去の有効キャッシュを削除せずに該当呼び出しで作成した一時キャッシュファイルのみを削除した上で `AppFunctionAppUnknownException` を送出します。また、連続呼び出し時のミリ秒単位ファイル名衝突を避けるため、必要に応じて保存ファイル名のサフィックス一意化も検討します。

全体の保存処理が成功した後に、純 Kotlin の `AppFunctionCacheCleaner` で一時キャッシュを清掃します。書き出しに成功した今回の出力ファイルは無条件で保護しつつ、`cacheDir/appfunctions/` を走査して次の規則で不要ファイルを削除します。

* 更新から 10 分以上経過した孤立 `.tmp` ファイルの削除
* 作成または更新から 24 時間を経過した出力 PNG の削除
* 総ファイル数が 20 件を超えた分の最古ファイルの削除
* 総容量が 200 MiB を超えた分の最古ファイルの削除

最新の出力ファイル 1 件は必ず残すため、高エントロピーのグリッチ PNG 単体で 200 MiB 近くになった場合でも自らの返却 URI が削除されることはありません。ただし数千万画素クラスの非圧縮に近いグリッチ PNG は 1 枚で数十メガバイトから 100 メガバイト以上になり得るため、200 MiB 上限でのマルチステップ保持枚数はスパイク実測を踏まえて調整します。

### R8 保持ルールとベースラインプロファイル

[app/proguard-rules.pro](../../app/proguard-rules.pro) にある既存の MediaPipe、Protobuf、および Flogger 向けの保持ルールは一切削除しません。`androidx.appfunctions:1.0.0` が同梱するコンシューマー ProGuard ルールに加え、KSP が生成する具象 `AppFunctionService`、および `@AppFunctionDeclaration` メソッドと `@AppFunctionSerializable` データクラスが R8 で欠落・難読化されないようリリースビルドで検証し、必要に応じて保持ルールを追加します。`:baselineprofile` モジュールは引き続きカメラの 3 段パイプラインとアプリ起動を計測対象とし、AppFunctions 専用のベンチマーク追加は本 Issue のスコープ外とします。

### 本実装前のスパイク検証項目

ADR 承認後の本実装に着手する際、最初の段階で次の 5 項目をスパイク検証して確定します。

* `compileSdk = 37` と AGP 9.5.1 の built-in Kotlin、Kotlin 2.4.21、KSP 2.3 系以降、および `:baselineprofile` のビルド成立と GitHub Actions 上の API 37 環境整備
* `androidx.appfunctions:1.0.0` における `@AppFunctionServiceEntryPoint`、`@AppFunctionDeclaration`、`AppFunctionUriGrant` 返却位置、および `@AppFunctionStringValueConstraint` の正確なコンパイル検証
* API 36 および API 37 環境における `AppFunctionUriGrant` の読み取り権限付与動作の確認
* `:appfunctions` プロセスにおける `LinearMemory` 拡張および `Session.from_pixels` 複製時のピークヒープ実測と `memoryClass` 基準の画素数上限およびキャッシュ容量上限の校正
* R8 有効リリースビルドでのサービス・XML・`FileProvider` 保持確認と `appfunctions-testing` および `adb` を用いた実行検証

## 結果と波及影響

この設計により、カメラのライブフレーム処理、3 段パイプライン、タッチ物体選択、および録画機能へコード面でもプロセス安定性の面でも影響を与えずに、Gemini などのオンデバイスエージェントから Pixelfray のグリッチ処理と部分合成を利用できるようになります。マスク解釈、解像度検証、リサイズ、アルファ再適用、合成計算、およびキャッシュ清掃ロジックを Android 非依存の純 Kotlin モジュールとして分離するため、ホスト JVM 上で迅速かつ網羅的なユニットテストを実施できます。

一方で、次のトレードオフと波及影響が生じます。

* `androidx.appfunctions` と KSP の導入によるビルド時間および APK サイズの増加
* `compileSdk = 37` 引き上げに伴うローカル環境、CI ランナー、`:baselineprofile`、および `CLAUDE.md` や `README.md` の SDK 要件更新
* 専用 `:appfunctions` プロセスの起動コストおよびメモリクラス上限超過時の明示的エラー発生
* Gemini アプリからの本番呼び出しにおける Connected Apps コンソール登録要件の残存
* `RecipePresets` のプリセット ID とフィルタ仕様が外部エージェント向けの公開契約になることによる後方互換コスト
* R8 難読化設定と Robolectric ベースの `appfunctions-testing` テスト基盤の保守コスト

ローカル開発と CI ではユニットテスト、`appfunctions-testing` テスト、計装テスト、および `adb` を用いた AppFunction 実行までを自動および再現可能な検証範囲とし、Gemini と nanobanana3 を使った実際の会話フローは Android 16 以降の対応端末での手動確認対象として整理します。実装の完了時には [README.md](../../README.md) と [CLAUDE.md](../../CLAUDE.md) へ AppFunctions の構成、`compileSdk = 37` 前提、専用プロセス分離、およびヘッドレス処理の不変条件を追記します。
