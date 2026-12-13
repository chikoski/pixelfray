# 0003. R8 出力に基づくベースラインプロファイル自動生成プラグインの設計

- ステータス: Accepted
- 日付: 2026-12-12

## 背景と要件

Pixelfray では、アプリ起動時間と `png-glitch-component.wasm` の AOT 実行コードを事前最適化するため、ART ベースラインプロファイルをリリースビルドへ組み込んでいます。従来の `app/build.gradle.kts` では、`androidx.baselineprofile` を適用した上で `providers.gradleProperty("generateBaselineProfileOnBuild")` の既定値を `true` としていました。そのため、実機やエミュレーターを接続せずに `:app:assembleRelease` を実行する場合は、`-PgenerateBaselineProfileOnBuild=false` の指定が必須でした。

また、`app/src/release/generated/baselineProfiles/` 配下には、リポジトリ移行時に旧パッケージ記述を機械的に書き換えて引き継いだ `baseline-prof.txt` と `startup-prof.txt` が置かれていました。実ファイルは各 14,931 行、合計 29,862 行に及びます。これらの静的ファイルは、その後に追加されたタッチ物体追従機能や AppFunctions 機能、および R8 による実際の残存コード構成と乖離しています。実機やエミュレーターを毎回起動して再収集するとビルド時間が延び、CI 環境でもエミュレーター起動のコストと不安定さが課題になります。

本設計の目的は、エミュレーターや実機を起動せずに、R8 のコンパイル結果からベースラインプロファイルを生成してリリースビルドへ組み込むことです。あわせて、既存の `:baselineprofile` モジュールが提供する `FramePipelineBenchmark` は、カメラなしのエミュレーター上でフレーム処理パイプラインの性能を計測するために引き続き維持します。

## 検討した選択肢

R8 の結果からベースラインプロファイルを生成して統合するにあたり、ビルドパイプラインへの組み込み方式、生成対象の選定方針、フラグと最適化設定、および DEX 解析手段の 4 つの軸で選択肢を比較しました。

### ビルドパイプラインへの組み込み方式

リリースビルドへ組み込む方式として、次の 5 案を比較しました。

* AGP の `R8_ART_PROFILE` 変換による同一ビルド内プロファイル生成
* AGP 公開 API `variant.sources.baselineProfiles.addGeneratedSourceDirectory` の利用
* 明示タスクによる難読化前プロファイルの生成とリポジトリコミット
* 公開 API `SingleArtifact.APK` の後処理によるバイナリ差し替え
* R8 実行前の静的ワイルドカードプロファイル注入

案 A は、独立した Composite Build `r8-baseline-profile-plugin` を作成して AGP の `InternalArtifactType.R8_ART_PROFILE` を変換タスクで置き換える方式です。`minifyReleaseWithR8` が難読化後の DEX と `mapping.txt` およびライブラリ由来プロファイルを出力した直後にプラグインのタスクが実行されます。生成されたプロファイルは後続の `compileReleaseArtProfile` へ渡されます。APK と AAB のどちらのパッケージング経路でも AGP 標準の `profgen` コンパイルを通るため、再署名や ZIP 再構築が不要です。

案 B は、AGP 公開 API の `variant.sources.baselineProfiles.addGeneratedSourceDirectory` へ生成タスクを登録する方式です。しかし、この公開 API は R8 より手前の `MergeArtProfileTask` へ入力を渡すため、R8 後の DEX と `mapping.txt` を参照できません。

案 C は、R8 実行後に難読化前のクラスとメソッド名一覧を `app/src/release/generated/baselineProfiles/` へ書き出し、Git へコミットして次回ビルドで使う方式です。毎回のビルドでエミュレーターが不要になる点は共通ですが、コード変更のたびに手動で再生成してコミットを更新する運用負荷が残ります。

案 D は、AGP の公開 API である `SingleArtifact.APK` を変換して `assets/dexopt/baseline.prof` を作り直し、APK を再署名する方式です。AGP の内部型に依存しない一方で、AAB への個別対応が必要になり、APK の展開と再署名によるビルド時間も増えます。

案 E は、`ExpandArtProfileWildcardsTask` の手前でワイルドカードプロファイルを注入する方式です。AGP の既存パイプラインへ素直に乗りますが、R8 が実際に残したメソッド集合を参照できず、不要な保持や記述肥大化を防げません。

以上から、同一ビルド内で最新の R8 結果とライブラリ由来プロファイルを統合でき、APK と AAB の双方へ標準経路で組み込める案 A を採用しました。

### 生成対象の選定方針

R8 の出力からプロファイルへ含める対象範囲について、次の 3 案を比較しました。

* パッケージおよびクラス条件の DSL 指定とライブラリ由来プロファイルの統合
* R8 後の DEX に残存する全クラスと全メソッドの無条件登録
* H・S・P フラグおよび起動対象ルールの細粒度メソッド単位 DSL

案 A は、DSL で対象パッケージとクラスを指定し、既定では Pixelfray 本体パッケージ、Wasm AOT ランタイムパッケージ、および MediaPipe の純 CPU グラフクラスを対象にします。その上で AAR ライブラリ付属プロファイルと合流させます。不要なサードパーティコードの過剰コンパイルを抑えつつ、ビルド構成の変化へ追従できます。

案 B は、APK 内の全 DEX メソッドをすべてベースラインプロファイルへ含める方式です。設定は不要になりますが、Jetpack Compose や MediaPipe、Protobuf などの巨大な依存コード全体が事前コンパイル対象となります。その結果、端末でのインストール時間とストレージ消費が増えます。

案 C は、メソッド名やシグネチャ単位の正規表現とフラグを細かく指定する方式です。難読化や Kotlin コンパイラ生成メソッドの変化に対して壊れやすく、維持コストが過大になります。

以上から、維持のしやすさと対象制御の両立ができる案 A を採用しました。

### フラグ設定と DEX レイアウト最適化

プロファイルエントリのフラグと `dexLayoutOptimization` の扱いについて、次の 3 案を比較しました。

* 既定 `HPL` と起動経路クラスへの `HSPL` 指定による `dexLayoutOptimization` 無効化
* 全対象メソッドへの `HSPL` 付与による `dexLayoutOptimization` 無効化
* 既定 `HPL` と最小限の静的 `startup-prof.txt` 併用による `dexLayoutOptimization` 維持

R8 の DEX 出力後にプロファイルを生成する構成では、R8 実行中に作用する `dexLayoutOptimization` へ同一ビルド内の生成結果を戻すことはできません。全メソッドへ `S` フラグを付ける案 B は、起動時に使われない Wasm 生成コードまで起動プロファイル扱いになり不適切です。静的ファイルを残す案 C は二重管理を招きます。そのため、通常対象を `HPL`、起動経路クラスを `HSPL` とし、`dexLayoutOptimization` は無効化する案 A を採用しました。

### DEX ファイルの解析手段

R8 が出力した DEX ファイルから残存クラスと具象メソッドを読み取る手段について、次の 2 案を比較しました。

* 標準 JDK と純 Kotlin による最小限の DEX リーダー実装
* `com.android.tools.profgen` などの外部 DEX 解析ライブラリの利用

案 A は、プラグイン自身のランタイム依存を増やさず、ヘッダーと `string_ids`、`type_ids`、`proto_ids`、`method_ids`、および `class_defs` のみを読み取る純 Kotlin リーダーを実装する方式です。`codeOff` による具象メソッド判定まで自己完結で制御でき、AGP や `profgen` の内部クラス変更に左右されません。一方で、DEX フォーマットバージョン 035 から 041 までの ULEB128 差分デコードや MUTF-8 復号を自前で検証する保守コストを負います。

案 B は、AGP が同梱する `profgen` 等の内部クラスを `compileOnly` で呼び出す方式です。パーサー実装を省ける一方で、公開 API が安定しておらず、抽象メソッドやネイティブメソッドの除外に必要な `codeOff` 判定も取り出しにくい制約があります。

以上から、依存が小さくユニットテストで直接検証しやすい案 A を採用しました。

## 決定事項

本設計では、独立ディレクトリ `r8-baseline-profile-plugin` に Gradle プラグインを実装します。プラグイン ID は `info.chikoski.r8-baseline-profile`、DSL ブロック名は `r8BaselineProfile` として Pixelfray のビルド環境へ統合します。

### プラグイン構成と AGP ライフサイクル配線

`settings.gradle.kts` の `pluginManagement` へ `includeBuild` で `r8-baseline-profile-plugin` を追加し、`app/build.gradle.kts` に `info.chikoski.r8-baseline-profile` を適用します。プラグインは `plugins.withId("com.android.application")` の内部で `ApplicationAndroidComponentsExtension.onVariants` を呼び出し、`isMinifyEnabled` が有効なバリアントを収集します。対象バリアントには `release` に加えて `benchmarkRelease` も含まれます。収集したバリアントに対し、同じく `withId` 内で登録した `project.afterEvaluate` で変換タスクを配線します。

AGP 9.5.1 では、`BasePlugin` が自身の `afterEvaluate` 内でバリアント生成とタスク生成を実行します。この中で `ExpandArtProfileWildcardsTask$CreationAction` が `setInitialProvider` で `InternalArtifactType.R8_ART_PROFILE` を初期化し、続けて `R8Task$CreationAction` が `toTransform` で変換を登録します。`withId` コールバックは `BasePlugin.apply` の後に実行されるため、プラグイン側の `afterEvaluate` は `R8Task` の登録完了後かつ `ArtifactsImpl` が確定した状態で動作します。これにより、循環依存を起こさずに `CompileArtProfileTask` が参照する最終プロファイルを差し替えられます。

プラグインは `com.android.tools.build:gradle-api` と `com.android.tools.build:gradle` の 9.5.1 に合わせてビルドし、`ArtifactsImpl` へのキャスト時に型不一致があれば明確な例外を送出します。また、Gradle Configuration Cache に対応するため、設定時の値解決とタスクの入出力プロパティ分離を徹底し、同じバリアントで動作する `androidx.baselineprofile` 1.5.0 との順序競合がないことを実ビルドで検証します。

### R8 マッピング解析と DEX メソッド抽出

`app/build.gradle.kts` は `proguard-android-optimize.txt` を有効にしているため、R8 はクラスの統合、静的メソッドの他クラスへの移動、インライン化、およびクラス削除を行います。そのため、単純に難読化クラス単位で全メソッドを抽出すると、別クラスから移動してきた無関係なメソッドまで取り込む問題や、他クラスへ移動したアプリ側メソッドを取り落とす問題が起きます。

この問題を解決するため、`R8MappingParser` は `SingleArtifact.OBFUSCATION_MAPPING_FILE` を行単位でストリーミング走査し、次の 2 種類の情報を構築します。

* クラスヘッダーに基づく難読化クラスと元クラス群の対応表
* メンバー行に基づく難読化メソッドと最も外側の所有元クラスの対応表

まず `R8$$REMOVED$$CLASS$$` を除いたクラスヘッダーを走査し、対象条件に合致するクラスを記録します。メンバー行を解析する際は、各行範囲ブロックの最も外側のフレームと直後の `residualsignature` コメントから、その難読化メソッドを所有する元のクラス名とメソッド名を特定します。対象クラスが `mapping.txt` に全く含まれない場合や、完全にインライン化されて DEX 上に残らない場合はエラーにせずスキップします。

次に、純 Kotlin の `DexClassMethodReader` が `InternalMultipleArtifactType.DEX` 配下の全 `classes*.dex` ファイルを読み込みます。各 DEX メソッドについて、`mapping.txt` 上に所有元クラスの記録がある場合は、その所有元クラスが DSL の対象および除外条件を満たすときのみ出力対象とします。これにより、他クラスへ移動したアプリ側メソッドを取り込みつつ、対象クラスへ統合された対象外ライブラリのメソッドを除外できます。また、`mapping.txt` にメソッド行が存在しない `-keep` 指定メソッドや合成メソッドは、その難読化クラスのヘッダー自体が対象条件を満たす場合に限り出力対象とします。既定では `codeOff` が 0 ではない具象メソッドのみを採用し、抽象メソッドやネイティブメソッドは除外します。

### 上流プロファイルの統合と L8 連携

タスク `GenerateR8BaselineProfileTask` は、上流から渡される `R8_ART_PROFILE` を `@Optional` 入力として受け取ります。AGP 9.5.1 の `ExpandArtProfileWildcardsTask` と `R8Task` は、アプリ側プロファイルやライブラリ付属プロファイルが存在しない場合に `R8_ART_PROFILE` ファイルを出力せずに終了する経路を持ちます。そのため、入力ファイルが存在しない場合や空の場合でもタスクは失敗させず、ライブラリ由来のエントリを 0 件として処理を継続し、必ず出力ファイル `R8_ART_PROFILE` を生成します。

上流のライブラリ由来プロファイルが存在する場合は、クラス単体行と `[HSP]+` 付きのメソッド行を解析します。空行と `#` コメント行を除いた上で R8 生成結果と統合します。同一メソッドが双方に存在する場合はフラグのビット論理和を取ります。出力の決定論性を保つためクラス名とメソッド名の辞書順で整形して書き出します。なお、後段の `CompileArtProfileTask` は `R8_ART_PROFILE` が存在すれば `L8_ART_PROFILE` を自動的に結合するため、`coreLibraryDesugaring` を利用する構成とも整合します。DEX 内に L8 由来の `j$` クラスが含まれていても、パッケージおよびクラス条件に合致しない限り対象外となります。

開発者が生成結果を確認できるよう、難読化前のクラス名とメソッド名へ復元した `baseline-prof-readable.txt` を `app/build/outputs/r8-baseline-profile/<variant>/` へ同時に出力します。

### 対象指定規約と Pixelfray への統合設定

DSL の `includePackages` および `excludePackages` は、設定末尾の `.*` や `.**` を正規化した上でパッケージ前方一致で判定します。`includeClasses`、`excludeClasses`、および `startupClasses` は、指定された完全修飾クラス名と完全一致する場合に加えて、`$` を伴う内部クラスおよび Kotlin コンパイラや R8 が生成する合成クラスにも一致させます。

`app/build.gradle.kts` の `r8BaselineProfile` ブロックでは、アプリ本体と生成 Wasm バインディングを覆う `info.chikoski.pixelfray` と Wasm ランタイム実体である `wasm2kt.runtime` を対象パッケージに指定します。さらに `com.google.mediapipe.tasks.core.CpuSelfieSegmenterGraph` を対象クラスに指定します。なお、`io.github.wasm2kt` は Gradle プラグイン ID であり Kotlin パッケージ名ではないため指定対象に含めません。起動経路には `info.chikoski.pixelfray` 配下の完全修飾クラス名として `MainActivity`、`GlitchCameraScreenKt`、`ComposableSingletons$GlitchCameraScreenKt`、`GlitchViewModel`、`GlitchEngine`、`PreviewRenderer`、`RecipePresets`、および `AdaptiveLayoutModeKt` を `startupClasses` に登録します。これらの一致対象へ起動フラグ `HSPL` を付与します。

既存の `androidx.baselineprofile` プラグインと `:baselineprofile` モジュールは `FramePipelineBenchmark` の実行環境として残置します。`app/build.gradle.kts` の `baselineProfile` 設定は `automaticGenerationDuringBuild = false` および `dexLayoutOptimization = false` へ変更します。これに伴い、`app/src/release/generated/baselineProfiles/` 配下の `baseline-prof.txt` と `startup-prof.txt` は削除します。なお、`BaselineProfileGenerator.kt` を用いた手動の `:app:generateBaselineProfile` タスクは既存定義のまま残りますが、通常ビルドから自動実行されることはありません。

## 結果と波及影響

この構成により、端末やエミュレーターを接続しない通常の `:app:assembleRelease` および GitHub Actions の CI ビルドで、R8 の実出力と整合した `assets/dexopt/baseline.prof` と `baseline.profm` が自動的に生成されます。`app/proguard-rules.pro` に記載された MediaPipe、Protobuf、Flogger、および AppFunctions 向けの既存保持ルールへの変更は不要です。

リポジトリ内の他の設定とドキュメントに対しても、次の波及変更を行います。

* `.github/workflows/ci.yml` の更新
* `CLAUDE.md` および `README.md` の更新
* `r8-baseline-profile-plugin` のユニットテスト追加

`.github/workflows/ci.yml` からは `-PgenerateBaselineProfileOnBuild=false` を撤廃し、`r8-baseline-profile-plugin` 自身のユニットテスト実行とプラグインを用いた `:app:assembleRelease` の検証を組み込みます。`CLAUDE.md` と `README.md` についても、リリースビルド手順の更新とプラグイン構成の説明を反映します。

一方で、次のトレードオフと制約が生じます。

* AGP 内部型への依存
* 自前 DEX リーダーの保守範囲
* `dex2oat` コンパイル時間と端末ストレージ消費の増加
* `dexLayoutOptimization` の無効化
* 実機での性能計測待ち

`InternalArtifactType.R8_ART_PROFILE` と `InternalMultipleArtifactType.DEX` は AGP 9.5.1 の内部 API であるため、AGP 更新時にはプラグイン側のテストとビルドで互換性を確認する必要があります。純 Kotlin の DEX リーダーは将来の新 DEX 形式へ追随する保守が必要になります。また、Wasm AOT 生成コード全体と `wasm2kt.runtime` の具象メソッドすべてへ `HPL` を付与するため、実際に実行されないコードも含めて端末上の `dex2oat` コンパイル時間とストレージ使用量が増加する可能性があります。さらに `dexLayoutOptimization` を無効化するため、DEX 内の起動クラス連続配置によるページング削減効果は得られません。この構成での実際のアプリ起動時間、コンパイル済みプロファイルサイズ、および `FramePipelineBenchmark` によるフレーム処理スループットの変化は、実機検証待ちとして扱います。
