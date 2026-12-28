> **境界更新（2026-12-28）**：継続開発する Rust エンジン、コンパイラ、ネイティブバインディング、および wgpu/canvas 描画層は、MIT ライセンスの [Rusera](https://github.com/Poboking/Rusera) に統合しました。Kotera は Kotlin/JVM 互換エンジン、差分オラクル、移行用ファサードとして維持されます。`crates/` と `render-wgpu` の Rust ブリッジは既存ホスト移行のための凍結レガシーであり、新機能開発は Rusera で行います。Kotlin パッケージは `com.kotera.port` に移行しました。

<div align="center">

# Kotera

[简体中文](README.md) | [English](README_EN.md) | **日本語**

[![License: MIT](https://img.shields.io/badge/license-MIT-263146?style=flat-square)](LICENSE)
[![CI](https://github.com/Poboking/Kotera/actions/workflows/ci.yml/badge.svg)](https://github.com/Poboking/Kotera/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.0.20-7F52FF?style=flat-square)
![JDK](https://img.shields.io/badge/JDK-17-263146?style=flat-square)
![Platform](https://img.shields.io/badge/platform-JVM-6a737d?style=flat-square)
![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen?style=flat-square)

**Kotlin で実装した、純 JVM の ERA エンジン。**

</div>

Kotera は Kotlin で書かれた純 JVM の ERA ゲームランタイムです。Emuera の実際の実行時挙動を互換性の基準として、ERB スクリプトのコンパイル、バイトコード実行、ゲーム状態の管理、セーブの読み書き、描画データの出力を担います。

Kotera はゲームの実行ロジックを担当し、具体的な画面表示は担当しません。スクリプト実行、変数とキャラクター状態、セーブの読み書きはエンジンが処理し、画面を表示リストなどのデータに整理してホストアプリへ渡します。そのため Kotera は Android や Compose に依存せず、ホスト側は独自の UI・グラフィックス方式を使えます。

Kotera はもともと EraTW の Android 移植のために開発されました。[EraTW Pocket](https://github.com/Poboking/eratw-pocket)（上流：画蛇添足版 4.981）が最初に Kotera を採用したプロジェクトです。エンジンはゲームデータを含まず Android にも依存しないため、デスクトップ・サーバー・CI で独立にビルドとテストができます。

## 主な特徴

- **独立した ERA ランタイム**：ERB バイトコード実行、変数・キャラクターシステム、組み込み関数、乱数（SFMT19937 を含む）、セーブ I/O、パッチランタイムなどの中核機能を実装しています。
- **Emuera 互換性**：互換性の結論は [`specs/`](specs/) に記録し、可能な限り Emuera ソースのファイルと行番号を付けたうえで、差分テストによって実装がそれらに合っているかを検査します。
- **AOT バイトコードコンパイル**：`tools/erbcc` コンパイラが ERB / ERH スクリプトをビルド時に `.erbc` コンテナへ変換し、実行時はテキスト解析ではなく mmap で直接ロードします。
- **エンジンとフロントエンドの分離**：コアランタイムは Android API に依存せず、画面をディスプレイリストとして出力します。同じエンジンを Android アプリ、デスクトッププレビュー、ヘッドレスのテストホストで使い回せます。
- **拡張可能なランタイム**：リンク可能な ERB パッチ（`.erbc` モジュールリンク）と Himera Kotlin Mod API に対応し、Mod サンプル、テンプレート、生成ツール、エンジンを起動しない単体テスト台を用意しています。
- **クロスプラットフォームの実行とテスト**：コアモジュールは純 JVM で、デスクトップ環境やヘッドレス CI で動作します。SQL セッションはポートと `sqlite-adapter` 経由で実際のデータベースに接続されます。
- **検証可能なビルド成果物**：コンパイラの出力はバイト単位で再現可能であり、ビルド時にコンパイラバージョンとソース指紋を照合して「古いバイトコードと新しいエンジンの不整合」を防ぎます。

## 実際の採用例

[EraTW Pocket](https://github.com/Poboking/eratw-pocket) は Kotera 上に開発された最初の Android ネイティブ EraTW アプリです。Kotera のゲームランタイム、描画モデル、Android プラットフォーム機能を組み合わせ、エミュレータなしで EraTW を動かせるモバイル体験を提供し、実際のゲームアプリとして公開されています。

両プロジェクトは独立してメンテナンスされており、責務は明確に分かれています。

| プロジェクト | 責務 |
|---|---|
| [Kotera](https://github.com/Poboking/Kotera)（MIT） | ゲームの意味論、仮想マシン、スクリプトコンパイラ、描画モデル、Mod 拡張インターフェース |
| [EraTW Pocket](https://github.com/Poboking/eratw-pocket)（GPL-3.0） | Android プラットフォーム適合、UI と操作、リソース管理、Mod ホストの組み立て、アプリのライフサイクル |

Kotera と EraTW Pocket は別々にメンテナンスされています。他の ERA プロジェクトやホストアプリも、EraTW Pocket の Android 実装に依存せずに Kotera を組み込めます。

## アーキテクチャ概要

Kotera はゲームの意味論、非同期スケジューリング、描画モデル、ホストプラットフォームを別々のモジュールに置いています。下流のホストは現在、Gradle 複合ビルド（composite build）を通じて本リポジトリのモジュールを直接使用します：

```text
Kotera（本リポジトリ、MIT）—— ゲームランタイムとセマンティクス層
  ├── core-vm                  バイトコード実行、変数・キャラクター、組み込み関数、セーブ、パッチ実行
  ├── core-async               フレームポンプ、ジョブスケジューリング、ランタイムメッセージ
  ├── render / render-api      純 JVM のディスプレイリスト、テキストグリッド、当たり判定と宣言 IF
  ├── render-ir / render-wgpu  フレーム IR、wgpu レンダリングファサード（基盤は crates/ の Rust 実装）
  ├── himera-api               Mod API 契約（core-vm 非依存）
  └── tools/erbcc              ERB / ERH → erbc.v1 バイトコードコンパイラ
              ▲
              │  Git サブモジュール + Gradle includeBuild によるソース利用
              ▼
EraTW Pocket（GPL-3.0）—— Android ホストシェル
  ├── platform-android / platform-common   リソース展開、音声、セーブとプラットフォーム機能実装
  ├── render-canvas / ui-contract          画面描画、タッチ判定、UI 契約
  ├── mod-runtime                          Mod ホストの組み立てと内蔵キャリヤ登録表
  └── app                                  Jetpack Compose UI とアプリのライフサイクル
```

スクリプトの挙動、組み込み関数、変数の意味論、セーブ形式は本リポジトリの `core-vm` と `specs/` によって定義されており、Android ホスト側が独自にこれらの規則を変えるべきではありません。ゲームの挙動がオリジナルと異なる場合は、たとえスマホ上で見つけた問題でも Kotera リポジトリに提出してください。インストールパッケージ、リソース展開、画面操作、Android プラットフォーム適合に関する問題は [EraTW Pocket](https://github.com/Poboking/eratw-pocket) に提出してください。

## ビルドとテスト

必要なもの：

- **JDK 17 以上**。Gradle Wrapper が付属しているため、Gradle の個別インストールは不要です。
- **Git LFS**：内蔵フォントは Git LFS で管理されています。ローカルで LFS が有効になっていない場合は、先に `git lfs install` と `git lfs pull` を実行してください。そうしないとフォントテストが実際のフォントではなく LFS ポインタ文字列を読み込みます。
- Android 互換テストを実行する場合は Android SDK が必要です（GitHub ホステッドの CI runner には同梱済み）。

```bash
git clone https://github.com/Poboking/Kotera.git
cd Kotera
```

よく使うコマンド（すべてリポジトリのルートで実行）：

```bash
./gradlew :core-vm:test             # コア VM モジュールのテスト
./gradlew :render:test              # レンダリングモジュールのテスト
./gradlew :tools:erbcc:installDist   # erbcc コンパイラ CLI のビルド
./gradlew :tools:vmdbg:installDist   # VM デバッグ CLI のビルド
```

ゲーム語料のコンパイル（正規に入手したゲームの `ERB/` ディレクトリをご自身で用意してください）：

```bash
./gradlew :tools:erbcc:compileCorpus -Pcorpus=<ERBディレクトリ> -Pout=<出力ディレクトリ>
```

成果物は `<出力ディレクトリ>/erbc.v1/` に書き込まれます（`program.erbc`、`program.meta`、`program.stmt.idx`、`manifest.txt` を含む）。`installDist` で作った CLI を直接呼んでも構いません：

```bash
tools/erbcc/build/install/erbcc/bin/erbcc compile --corpus <ERBディレクトリ> --out <出力ディレクトリ> --mode strict
```

（Windows では実行ファイルは `tools\erbcc\build\install\erbcc\bin\erbcc.bat` です。）

CI と同等のテストコマンド（`.github/workflows/ci.yml` と一致）：

```bash
./gradlew --no-daemon \
  :core-vm:test :core-async:test :render:test :render-ir:test :render-jvm:test :render-wgpu:test :sqlite-adapter:test \
  :himera-api:test :himera-testing:test \
  :samples:family:test :samples:memory:test :samples:livingworld:test :samples:template:test \
  :desktop:test \
  :tools:erbcc:test :tools:modgen:test :tools:modgen-accessors:test \
  :tools:vmdbg:test :tools:uipreview:test :tools:wgpu-parity:test
```

一部のテストには、実際のゲーム語料、ビルド成果物、セーブサンプル、逆コンパイル参照コード、他リポジトリのソースが必要です。これらの外部入力が設定されていない場合、該当テストはリポジトリ直下の `build.gradle.kts` によって除外されます（一覧は `externalInputTestClasses` 参照）。それ以外のテストは独立して実行でき、公開リポジトリの CI はこの自足テスト群を実行しています。

<details>
<summary>外部テスト入力とフルテスト構成</summary>

| 環境変数 / プロパティ | 用途 |
|---|---|
| `KOTERA_CORPUS` | ゲームの `ERB/` ディレクトリ。実語料コンパイルと語料監査用例 |
| `KOTERA_GAMEDIR` | ゲームルート（`CSV/`・`resources/`・`emuera.config` を含む）。XML / 設定 / 画像の実測用例 |
| `KOTERA_ERBC_DIR` | コンパイル済み `erbc.v1` 成果物ディレクトリ。ロード / サイドカー / mmap 用例 |
| `KOTERA_SAVE_SAMPLES` / `-PsaveSamples` | 実 `.sav` サンプルディレクトリ。セーブ往復・変異書き込み用例 |
| `KOTERA_ANDROID_JAR` | Android `android.jar`。未設定時は `ANDROID_HOME` / `ANDROID_SDK_ROOT` を探索し、いずれも無い場合のみ `AndroidApiCompatTest` を除外 |
| `KOTERA_ROOT` | 任意の共有チェックアウトルート。少数の内部リプレイ用例のみで使い、公開リポジトリに既定値はありません |

`KOTERA_GAMEDIR` / `KOTERA_CORPUS` / `KOTERA_ERBC_DIR` / `KOTERA_SAVE_SAMPLES` のいずれかをエクスポートする、リポジトリの隣の `../reference/` に `reference/emuera-cs` を配置する、または明示的に `-PkoteraFullTests` を渡すことで、外部入力テストの構成を有効にできます。

</details>

### erbcc-rs コンパイラ対拍

リポジトリには Rust 製の `erbcc`（`tools/erbcc-rs`）も含まれており、Kotlin コンパイラとのバイト単位の一致を検証します。Cargo と Python が必要です（既定は `python3`、Windows では `python`。`-PparityPython=<パス>` で変更可能）：

```bash
cargo build --release --manifest-path tools/erbcc-rs/Cargo.toml --bin erbcc
./gradlew :tools:erbcc:erbccClasspathFile
./gradlew :tools:erbcc:rsParity
```

`rsParity` は既定でリポジトリ内の小規模テスト語料 `tools/erbcc-rs/tests/data/rust-manifest/corpus` を使い、Kotlin 側と Rust 側の両方でビルドした 4 ファイルの SHA-256 を比較します。実語料で試すには `-Pcorpus=<ERBディレクトリ>` を指定してください。ベースライン自体を更新したい場合にのみ `./gradlew :tools:erbcc:regenRsBaselines -Plane=all` を実行します。

## Kotera の使い方

Kotera は現在、Maven Central などの公共リポジトリへ安定版のバイナリ SDK を公開していません。現段階では Git サブモジュール + Gradle composite build によるソース取り込みが基本です。以下ではホストと Mod、それぞれの導入方法を説明します。

### 1. 独自の ERA ホストとして組み込む

ホストプロジェクトが本リポジトリを `Kotera/` サブディレクトリ（またはサブモジュール）に置いている前提で、ホスト側の `settings.gradle.kts` に複合ビルドとモジュール置換を記述します：

```kotlin
includeBuild("Kotera") {
    dependencySubstitution {
        substitute(module("com.kotera.port:core-vm")).using(project(":core-vm"))
        substitute(module("com.kotera.port:core-async")).using(project(":core-async"))
        substitute(module("com.kotera.port:render")).using(project(":render"))
        substitute(module("com.kotera.port:render-api")).using(project(":render-api"))
        substitute(module("com.kotera.port:erbcc")).using(project(":tools:erbcc"))
        substitute(module("com.kotera.port:sqlite-adapter")).using(project(":sqlite-adapter"))
        substitute(module("com.kotera.port:mod-api")).using(project(":himera-api"))
    }
}
```

ホストモジュールの `build.gradle.kts` では、必要な依存を宣言するだけです（置換後はバージョン指定不要）：

```kotlin
dependencies {
    implementation("com.kotera.port:core-vm")
    implementation("com.kotera.port:render")
    implementation("com.kotera.port:sqlite-adapter")
}
```

ホスト開発で使う主な公開インターフェース：

- **ロードと実行**：`ProgramLoader`（`core-vm` 内の `core/loader/ProgramLoader.kt`）がヒープ予算の事前チェックと `loadMapped` を担当し、`BootMetadata` がメタデータサイドカーを読み、`GameSession`（`core/proc/GameSession.kt`）がセッションを組み立てて `BEGIN` フローとターンを進めます。
- **入力とコンソール**：セッションの入力シンクにプレイヤー入力を渡し、`console` バッファやフレームスナップショットを読み取ります。
- **グラフィックとディスプレイリスト**：`GRAPH_*` レイヤー機能が必要なホストは `core-vm` の純 JVM インターフェース `GraphicsSink` を実装します。テキストグリッド描画を使う場合は `render` の `ConsoleScreen`、`FragmentExtractor`、`DisplayList`（および `GraphicsSinkBridge`）を利用します。
- **最小の完全なリファレンス実装**：本リポジトリの `desktop` モジュールを読むのが一番近道です：
  - `desktop/src/main/kotlin/com/kotera/port/desktop/DesktopBootMain.kt`：`core-vm` の公開 API だけでロード・boot（`BEGIN TITLE`）・ターン進行を行うヘッドレスホスト；
  - `tools/uipreview`：本物の `core-vm` + `render` をデスクトップで動かし、ブラウザに画面を表示するプレビューホスト。

上記で生成した `erbc.v1` ディレクトリがあれば、デスクトップホストを直接実行して一連の流れを検証できます（正規に入手したゲームルートが必要です）：

```bash
./gradlew :desktop:run \
  -Pdesktop.erbcDir=<出力ディレクトリ>/erbc.v1 \
  -Pdesktop.gameDir=<ゲームルート>
```

追加オプション（`--turns`、`--input`、`--work` など）は [`desktop/README.md`](desktop/README.md) をご覧ください。製品ホストでの Mod 登録表と実行時の組み立てについては、下流の `EraTW Pocket` リポジトリの `mod-runtime` モジュールを参照してください。

### 2. Himera Mod の開発

Kotera の Kotlin Mod 用インターフェースは `himera-api` モジュール（パッケージ名 `com.kotera.port.modapi`）にまとめられています。このモジュールは **`:core-vm` に依存しない**ため、Mod 制作者はエンジン内部クラスではなく、公開されたインターフェースと値型だけを相手にコードを書けます。

- **始め方**：[`samples/template`](samples/template) をコピーして書き換えるのが最も簡単です。[`samples/family`](samples/family)、[`samples/memory`](samples/memory)、[`samples/livingworld`](samples/livingworld) は 3 つの完全な内蔵リファレンス Mod です。
- **実装の入口**：`EraMod` インターフェース（`onLoad` / `onEnable` / `onDisable` / `onUnload` のライフサイクルと、`onNewGame` / `onSaveLoaded` / `onTurnBoundary` などの任意コールバック）を実装し、コールバック内では `ModContext` 経由でエンティティ、イベント、Hook、ジョブ、ストレージ、乱数、三言語文言、設定、UI 拡張などの API にアクセスします。資産の宣言には `modDeclarations` などの DSL を使います。
- **エンジンを起動しない単体テスト**：`himera-testing` モジュールのインメモリ台（`runMod` による組み立て）を使えば、VM 全体を起動せずに Mod の業務ロジックを検証できます。
- **ローカル SDK 座標**：`himera-api` は `maven-publish` を設定しています。`./gradlew :himera-api:publishToMavenLocal` を実行すると、ローカルの `~/.m2` に `com.kotera.port:mod-api:1.0.0-api35` として公開されます（artifactId の `mod-api` は意図的に維持。正確なバージョン文字列は `himera-api/build.gradle.kts` の `publishing` 設定をご確認ください）。複合ビルドで組み込む場合、この座標は自動的にソースの `:himera-api` プロジェクトへ置き換えられます。
- **骨組み生成と検査ツール**：`tools/modgen` には `new-mod` 骨組みジェネレータ（`NewModScaffold.kt`）と `check-mod` 整合性チェッカー（`ModCheck.kt`）が含まれます。CLI のエントリーポイントは `tools/modgen/src/main/kotlin/com/kotera/port/modgen/ManifestBuild.kt` です。

**現在の制限**：現在の Kotlin Mod はホストと一緒にコンパイルされて JVM クラスとしてパッケージされ、デバイス上で外部 dex を動的ロードする方式には対応していません。ロード時には `apiVersion` をチェックし、Mod が要求するバージョンがエンジンの `ModApi.VERSION` より高い場合はその Mod だけを拒否し、ゲーム本体には影響しません。現在のバージョンは 37 です（[`ModApi.kt`](himera-api/src/main/kotlin/com/kotera/port/modapi/ModApi.kt) 参照）。ホストの再コンパイルなしにゲームスクリプトを拡張したい場合は、リンク可能な ERB パッチを使います。形式と規則は `specs/patch-format.yaml` を参照してください。

## コアモジュール

よく使うコアモジュールは以下の通りです。

| モジュール | 役割 |
|---|---|
| `core-vm` | ERA セマンティック VM：ERB バイトコード実行、変数・キャラクター、セーブ、組み込み関数、パッチと Mod の実行基盤 |
| `core-platform` | クロスプラットフォームのポート契約（時刻、圧縮、ファイルシステム、ハッシュ、文字コードなど。純 JVM ポートと JVM 実装） |
| `core-async` | エンジンの非同期基盤：フレームポンプ、ジョブスケジューリング、メールボックス、タイマーキュー（純 JVM） |
| `render` / `render-api` | 純 JVM のディスプレイリスト、テキストグリッド、当たり判定モデルと、フロントエンド・Mod 共有の宣言インターフェース |
| `himera-api` / `himera-testing` | Himera Mod SDK の契約層と、エンジンなしで Mod を動かす単体テスト台 |
| `samples/*` | 公式 Mod サンプル（family、memory、livingworld）と制作者向けテンプレート（template） |
| `desktop` | JVM デスクトップホスト：実際の `erbc.v1` を読み込んで boot とターンを実行し、`wgpu` タスクによるデスクトップ描画も可能 |
| `tools/erbcc` | ERB / ERH → `erbc.v1` バイトコードコンテナコンパイラ |
| `tools/vmdbg` / `tools/uipreview` | 非対話 VM デバッグ CLI、ブラウザで見られる描画プレビューツール |
| `specs/` / `fixtures/` | ソース根拠を持つ意味論仕様、自己完結のテストフィクスチャ、差分検証データ |

<details>
<summary>すべてのモジュール・ツール・ビルド用ディレクトリを見る</summary>

| パス | 説明 |
|---|---|
| `core-vm` | ERA セマンティック VM：ERB バイトコード実行、変数・キャラクター、セーブ I/O、組み込み関数、SFMT 乱数、パッチ / Mod ランタイム |
| `core-platform` | クロスプラットフォームのポート契約（Byte / Clock / Compression / FileSystem / Hashing / Log / TextCodec のポートと JVM 実装。現段階ではポート骨組み） |
| `core-async` | エンジン非同期基盤：フレームポンプ / JobSystem / VmMailbox / TimerQueue（純 JVM、Android 非依存） |
| `sqlite-adapter` | `SqlDriver` ポートの AndroidX SQLite アダプタ：seed データベースを書き込み可能なコピーに落とし原子リフレッシュ。デスクトップのテストでは bundled-jvm ドライバで実 SQLite を使用 |
| `render` | 純 JVM レンダリング：グリフキャッシュ、テキストグリッド、ボタン当たり判定、ディスプレイリスト、グラフィックレイヤー |
| `render-api` | レンダリング公開面：純 JVM のフラグメント値型と画面宣言ワイヤ形式（RT2SCREENS/1）。`core-vm` / `himera-api` / `render` の共通上流で JDK のみに依存 |
| `render-ir` | フレームグラフ IR（FrameIR）：シーンの組み立てとバイトエンコード |
| `render-jvm` | デスクトップとツールで共有する純 JVM 描画部品：AWT 字形ラスタライズ、画像読み込み、GraphicsSink、文字ポスト処理 |
| `render-wgpu` | wgpu レンダリングの JVM ファサード（JNI エクスポートとファサードの意味論。Android の SurfaceView バインドは下流のシェルリポジトリに配置） |
| `crates/` | Rust ワークスペース：`frame-ir`（フレームエンコード）、`canvas`（wgpu キャンバスと文字描画）、`host-ffi`、`android-jni`、`vm-native`（平坦化命令のネイティブデコード）、`kotera-tools` |
| `himera-api` | Himera Mod SDK の契約層：エンティティ / イベント / 関数 / Hook の宣言とホストコンテキスト（ディレクトリは `mod-api` から改名、パッケージ `com.kotera.port.modapi` と座標 `mod-api` は維持） |
| `himera-testing` | Mod 単体テスト台：インメモリの機能面と `runMod` の組み立て。エンジンを起動せずに業務ロジックを検証 |
| `samples/family` / `samples/memory` / `samples/livingworld` | 公式内蔵 Mod のリファレンス実装：家族系譜・記憶・生界 |
| `samples/template` | コピーして書き換えられる最小 Mod 骨組み（製品の登録表には入らない） |
| `desktop` | JVM デスクトップホスト：ヘッドレスの boot / ターン検証（`:desktop:run`）とデスクトップ wgpu シェル（`:desktop:wgpu`） |
| `tools/erbcc` | ERB / ERH → `erbc.v1` バイトコードコンパイラ。語料コンパイル、シンボル監査、Rust 対拍の接続を含む |
| `tools/erbcc-rs` | `erbcc` の Rust 実装（Cargo プロジェクト）と Gradle 対拍スクリプト。Kotlin コンパイラとバイト単位で比較 |
| `tools/freshness-parity` | erbc の鮮度判定カーネル：コンパイラ指紋、パッチ面、期待値（`buildSrc` と `vmdbg` がソースを共有） |
| `tools/modgen` | Mod manifest 生成、モジュールパッケージング、制作者向けツール（`new-mod` 骨組みと `check-mod` の入口を含む） |
| `tools/modgen-accessors` | Mod の schema 宣言から型安全なアクセサを生成 |
| `tools/vmdbg` | 非対話デバッグ CLI：call / trace / where / var / disasm / sweep / ledger |
| `tools/uipreview` | デスクトップ描画プレビュー：本物の `core-vm` + `render` をブラウザで表示 |
| `tools/wgpu-parity` | wgpu レンダリング対拍ツール（Java2D の参照画像と FrameIR のジオメトリ／描画を比較） |
| `tools/fontsubset` | フォントサブセット再生成スクリプト（Python、Gradle モジュールではない）。内蔵フォントを維持 |
| `tools/kotera-render` | 初期の wgpu ウィンドウ初期化デモ crate（最小限の画面クリア確認用プローブで、主な描画入口ではない） |
| `tools/apkpack` | 同梱リソースと APK 構成の検査スクリプト（下流の Android パッケージング工程で使用） |
| `specs/` | 意味論仕様と差分検証の根拠（ISA、組み込み関数、変数、ロード、セーブ、RNG、パッチコンテナ、エンジン設定プロファイル、エラーメッセージ） |
| `fixtures/` | 自己完結のテストフィクスチャ：golden ERB、リプレイ軌跡、Rust 対拍データなど |
| `buildSrc/` | ビルド時タスクと純粋関数（語料パッチ、erbc 鮮度、アセット staging など） |
| `devtools/` | 語料コンテンツパッチ、エンジン設定プロファイル生成、性能ベースライン、`erbcc-rs` 対拍ドライバ |
| `config/detekt/` | detekt 静的解析の設定 |
| `gradle/libs.versions.toml` | 依存座標と JVM / ツールチェーンバージョンの唯一の管理場所 |

</details>

## アーキテクチャと設計原則

以下はエンジン全体の設計に影響する主な原則です。実装の詳細は表内のドキュメントとコードから確認できます：

| 設計原則 | 解決する課題 | 権威ある根拠 / 詳細の入口 |
|---|---|---|
| **仕様先行、検証可能な挙動** | ゲームの意味論を伝聞に頼らせず、すべての挙動に明確で検証可能な根拠を持たせる | [`specs/`](specs/)（ISA、組み込み、変数、ロード、セーブ、RNG など）。Emuera C# の `ファイル:行号` を添付 |
| **コンパイル時 AOT、実行時のバイトコードロード** | ERB テキストをビルド段階でコンパイルし、実行時にはバイトコードを直接ロードすることで、起動時のテキスト解析処理を減らす | [`specs/erbc-format.md`](specs/erbc-format.md)、`tools/erbcc` と `ProgramLoader.loadMapped` |
| **リンク可能なパッチと階層化された Mod** | 本体スクリプトを書き換えずにコンテンツやロジックを拡張し、個別モジュールの障害を隔離する | [`specs/patch-format.yaml`](specs/patch-format.yaml)、[`specs/mod-save.yaml`](specs/mod-save.yaml)、`himera-api` |
| **決定論的コンパイル** | 異なるマシンやファイルシステムでもビルド結果がバイト単位で一致するかを検査し、ビルド環境差による問題を減らす | `ErbcDeterminismTest` とロード順序監査（`core-vm` テストソースセット） |
| **純 JVM レイヤリング** | Android なしでデスクトップと CI でフルテストでき、複数のフロントエンドが同じ描画モデルを共有できるようにする | `core-vm` と `render`（Android API と静的ミュータブルグローバルを禁止） |
| **ビルド時のバージョン検査** | コンパイラバージョンとバイトコード成果物を検査し、古い成果物を新しいエンジンが誤ってロードするのを防ぐ | `core-vm` の `Version.kt` と `tools/freshness-parity` |

仕様と実装は次の順序でメンテナンスします：

> 仕様と実装が食い違ったら仕様を優先する。実装によって仕様の誤りが判明した場合は、先に仕様を直し、それから実装を直す——この順序は変えません。

<details>
<summary>実装の詳細を読む（差分検証・ロード・Mod リンクの仕組み）</summary>

- **Java 標準の乱数を使わない理由**：Emuera の既定 RNG は `java.util.Random` / `System.Random` ではなく、周期 2^19937−1 の SFMT19937 です。これをそのまま再現しています（`specs/rng.md` 参照）。この種の細部は一般的なドキュメントだけでは見つからず、差分検証があって初めて拾えます。
- **AOT バイトコードと mmap ゼロ解析ロード**：ERB / ERH は `erbcc` によりリトルエンディアンの `.erbc` コンテナ（i64 値、文字列インターニング、固定 `4×u32` 命令、セクションテーブル方式）へコンパイルされ、実行時には mmap で直接参照されて実行されます。テキスト解析を行わないため、Android の高速な冷起動に直結します。ローダーにはさらに `FlatPoolBudget` によるヒープ事前検査、命令ページキャッシュ、ホットパスの融合命令があり、いずれも `core-vm` に専用テストと反証があります。
- **パッチコンテナのリンク方式**：パッチコンテナは完全で正当な `.erbc` を内包します。ロード時に `ModuleLinker` / `CallRelocation` / `ExternalImportTable` がモジュールリンク、呼び出し再配置、外部インポート解決を行い、`PatchCompiler` がパッチソースをリンク可能なモジュールへコンパイルします。
- **決定性はテスト対象**：`ErbcDeterminismTest` がバイト単位の再現性を保証し、ロード順序監査が同名定義の順序がファイルシステムの列挙順に依存していないかを確認します。監査カウンタが非ゼロなら失敗とします。
- **三段階の状態ハッシュ回帰（L3）**：テスト側の L3 装置は `VariableStore` の公開された読み書き面だけを通して VM 全体の状態（変数・XML・スプライトプール・インターン表）を観測し、クラスタごとにハッシュチェーンへまとめて PC 基準（Emuera）の全実行結果と比較します。エンジン本体のコードには一切手を入れないため、内部構造のリファクタでは値が変わらず、意味論のドリフトだけがチェーン値に反映されます。

</details>

## 互換性とプロジェクトの状態

**Kotera は Emuera の挙動を互換ベースラインとし、現在は EraTW を主な対象とする ERA ゲームランタイムです。すべての Emuera の挙動や任意のサードパーティ ERA 作品に完全対応した汎用完成品ではありません。** すでに ERA ゲーム全体を動かす中核ランタイムは備わっており、EraTW Pocket の実利用で裏付けられていますが、ゲームや DLC、外部スクリプトによって依存する Emuera 機能が異なるため、互換性の差分検証は進行中です。

現在の機能ごとの状態は以下の通りです。

| 機能 | 状態 | 補足 |
|---|---|---|
| ERB 仮想マシン、変数・キャラクター、組み込み関数、セーブ | 実プロジェクトで使用中 | EraTW Pocket の通常プレイ経路。Emuera との差分検証を継続中 |
| `erbcc` AOT コンパイルと mmap バイトコードロード | 実プロジェクトで使用中 | 決定性、成果物の鮮度、指紋チェックが整備済み |
| 純 JVM ディスプレイリスト描画と Android での表示 | 実プロジェクトで使用中 | `render` / `render-api` がモデルを出力し、ホストの Canvas 系経路で表示 |
| SQL セッションとデータベース初期化 | 実プロジェクトで使用中 | `sqlite-adapter` 経由で実 SQLite を利用（デスクトップは bundled-jvm、Android は AndroidX） |
| wgpu 描画スタック（`render-wgpu` + `crates/`） | 下流に組み込み済み、改善継続中 | 下流アプリで wgpu 描画経路を提供し、Canvas への自動フォールバックを備える。対拍ツール `tools/wgpu-parity` あり |
| Himera Kotlin Mod API | 契約はバージョン管理済み、周辺は整備継続中 | 内蔵 Mod サンプルが実稼働。ホスト同梱コンパイルと `himera-testing` 単体テストに対応。外部向けの独立配布経路は引き続き整備中 |
| リンク可能な ERB パッチ | 実装済み、改善継続中 | ロード時のリンクと再配置は実装済み。形式の権威は `specs/patch-format.yaml` |
| クロスプラットフォームのポート `core-platform` | 骨組み段階 | インターフェースは定義済みで一部の下流モジュールから使われているが、非 Android の新ターゲット（iOS ネイティブ等）の消費はまだ初期段階 |

そのほか、現在の対応範囲と制限は次の記録に残されています：

- **エンジンプロファイルと語料バージョンの分離照合**：対象エンジンの方言はプロファイルで表現し（以下の 3 つの表を参照）、語料ルートと有効・退役の状態は [`specs/engine-profiles.input.yaml`](specs/engine-profiles.input.yaml) の `corpora` セクションに記録されています。現在有効な語料ルートは `V4_981`（`261116` スナップショット）のみで、`V4_980`、`261111`、`261017` はいずれも `retired: true` の参照用語料です。
- **未対応・制限パスの公開**：適合が済むまで一部の特殊スクリプトや DLC パスは禁載対象になるか、ネイティブプラグイン側で処理されます。適合待ちの項目は [`specs/erb-disable.list`](specs/erb-disable.list)（既定では無効、明示的な指定で有効化）、ネイティブプラグインの管理と派生する禁載ルールは [`specs/native-plugins.yaml`](specs/native-plugins.yaml)（AI チャット等のネイティブプラグインが引き取る ERB パスなど）にあります。永久禁載リスト `specs/erb-disable-permanent.list` には現在有効なルールはありません。
- **明確な Mod インターフェースのバージョン規律**：`ModApi.VERSION`（現在 37）は減らすことも再利用することもできず、制作者向け API の追加や意味の変更は必ずバージョンを上げます。これにより、より新しい契約を要求する Mod をロード時に拒否し、黙って誤動作するのを防ぎます。

### エンジンプロファイルと機能面

エンジンプロファイルと互換性の機能面は [`specs/engine-profiles.input.yaml`](specs/engine-profiles.input.yaml) を正とします。ビルド時に `devtools/gen_engine_profiles.py` がこれに基づいて `EngineProfileData.kt` を生成し、関数表・命令表・方言設定・ターゲットプロファイルが含まれます。実行時は [`EngineProfiles.kt`](core-vm/src/main/kotlin/com/kotera/port/core/proc/EngineProfiles.kt) を通じてこれらの設定を読み取ります。現在サポートされているターゲットは 3 つです：

| ターゲット `profileId` | スタンプの `engine` / `version` | 対応する PC エンジン系列 | 関数・命令の機能面の特徴 |
|---|---|---|---|
| `snake_4981`（既定） | `snake` / `4.981` | eraTW 4.981 / Skia 系 | `SNAKE_*` 関数・命令表で照合。`full_statement_coverage: true` を宣言（全命令列挙をカバー）、`PLAYBGM` / `STOPBGM` を含む |
| `em_ee_1824_v22` | `em_ee` / `1824+v22+EMv18+EEv57` | EM + EE 系（`1824+v22` ベース） | `EM_EE_*` 関数・命令表で照合。`PLAYBGM` / `STOPBGM` を含み、蛇版専用の命令面は持たない |
| `v24_1824` | `v24` / `1824+v24` | Emuera 1.824 / `1824+vN` / `1.824cn` 系 | `V24_*` 関数・命令表で照合。`PLAYBGM` / `STOPBGM` を**含まず**、範囲外の行頭命令は監査段階で不一致となる |

ゲーティングが実行時とコンパイル時にどう組み込まれるか：

- **実行時の組み立て**：ホストが `SessionIdentity` の `compatProfile` と `engineSurface` を介して `GameSession` に渡します（純 JVM で、`core-vm` 自身が Android リソースを読むことはありません）。下流の Android ホストでは、APK の `assets/engine-profile.json` に 4 フィールドのスタンプを書き込むのが一般的です。例：`{"schema":1,"profile":"snake_4981","engine":"snake","version":"4.981"}`。これを [`EngineStamp`](core-vm/src/main/kotlin/com/kotera/port/core/proc/EngineStamp.kt) が厳密に解析します。**スタンプ無し**（`Missing`）＝`LEGACY_KOTERA_4981` で**関数フィルター面を作らない**（eraTW への干渉ゼロ）。**形式不正や値の不整合**（`Malformed`）＝既定値へ黙って戻さず、不正なスタンプとして明示的に拒否します（「間違ったパッケージが別のエンジンの規則で動く」事故を防ぐため）。
- **関数の可視性**：[`EngineSurface`](core-vm/src/main/kotlin/com/kotera/port/core/fn/EngineSurface.kt) は可視な組み込み関数を「そのプロファイルの宣言関数集合 ∪ `PORT_EXTENSIONS` ∩ 実際の登録表」に限定します。カットされた名前はオリジナルと同じ「未定義の関数」の経路をたどります（コンパイル時の未定義エラー、実行時の `CodeEE`）。専用の別エラーメッセージは作りません。
- **行頭命令の監査とコンパイル時フィルタ**：行頭の合法集合 = 命令集合 ∪ 関数集合 ∪ `PORT_EXTENSIONS` ∪ 構造コード（`__NULL__` / `SET` / `METHOD`）。明示的な `engineSurface` がある場合、`GameSession` はロード時に `CompatCommandAudit` で走査し、プロファイル外の命令には `CompatProfileMismatchException` を投げます（`snake_4981` は全覆盖を宣言しているため走査を短絡します）。コンパイル時には `erbcc --engine-profile <profile_id>`（`scan` / `compile` / `audit` で共通）が同じ正本テーブルで行頭を絞り込みます。このフラグを付けなければ無絞り込みで、生成物はバイト単位で変わりません。

### 実測で確認された方言の相違

Emuera のブランチによっては、少数の式評価や変数検索ルールで挙動が異なります。Kotera はこれらの差異を各呼び出し箇所で個別にエンジン系統を判定するのではなく、[`RuntimeCompatibilityProfile.kt`](core-vm/src/main/kotlin/com/kotera/port/core/proc/RuntimeCompatibilityProfile.kt) に集約して管理しています。3 つの差異項目はいずれも実行時に配線済みで、具体的な値は生成された `DIALECT` 設定から供給されます：

| 実行時ファセット | `v24_1824` | `em_ee_1824_v22` | `snake_4981`（既定） |
|---|---|---|---|
| 文字列の `>=` / `<=`（`stringCompare`） | `LEGACY_BOTH_LT`（どちらも `<` に退化） | `FIXED`（通常の `>=` / `<=`） | `FIXED`（通常の `>=` / `<=`） |
| `GETNUM` のニックネームキーワード（`nicknameKeywords`） | `WITH_NICKNAME_MASTERNAME`（4 つの名前キーすべて検索可） | `NAME_CALLNAME_ONLY`（`NAME`/`CALLNAME` のみ、`NICKNAME`/`MASTERNAME` は `-1`） | `NAME_CALLNAME_ONLY`（左と同じ） |
| `RELATION` 逆引きに主人称呼を含むか（`relationMastername`） | `INCLUDED`（`RELATION:1:"主人称呼"` が解決可） | `INCLUDED`（解決可） | `EXCLUDED`（解決不可） |

後の 2 つのファセットは**1 つの真偽値にまとめられません**。EM+EE 系は `MASTERNAME` を `relationDic` に登録するため `RELATION` の逆引きでは見つかりますが、`GetKeywordDictionary` には `MASTERNAME` の分岐がないため `GETNUM(MASTERNAME, …)` は依然 `-1` を返します。

- **C# の分岐アンカー**（各オリジナルエンジン樹のルートからの相対パス）：文字列比較は v24 `GameData/Expression/OperatorMethod.cs:487`/`:518`、em は同名メソッドを持つ `Runtime/Script/Statements/Expression/OperatorMethod.cs:478`/`:509`、snake は同パス `:547`/`:578`。`GETNUM` キーワード表は v24 `GameData/ConstantData.cs:874-878`、em `ConstantData.cs:1075-1080`、snake `ConstantData.cs:1454-1459`。`RELATION` 逆引き表の構築ループは v24 `ConstantData.cs:634-641`、em `ConstantData.cs:705-712`、snake `ConstantData.cs:858-863`。
- **実測差分の証拠**：いずれも PC 版オリジナルを実際に走らせた差分実行で確認されています（2026-11-10 に `SAVETEXT` 出力を突き合わせ。結論と読数は `specs/engine-profiles.input.yaml` の `dialect.*.evidence` に記録）。`StrCompareDialectTest` や `EngineProfileDataTest` などの対象単体テストで固定されています。

### 全プロファイル共通の実行時挙動と既知の制限

上記の方言差異のほかに、`RuntimeCompatibilityProfile` には各プロファイル共通の実行時挙動も記録されています。ここでの列挙値は現在の実装状態を示すものであり、すべての機能が実装済みという意味ではありません。未対応の部分は表内にも明示しています：

| 項目（ファセット） | 現在の方針 | 意味と境界 |
|---|---|---|
| 識別子の正規化（`identifierFolding`） | `ORDINAL_IGNORE_CASE` | オリジナルの `StringComparer.OrdinalIgnoreCase`（`Config.cs:33`）に合わせ、移植側では trim + 大文字化で実装。CSV キーワードの大小文字区別はデータ層の規則であり、ここでは扱わない |
| 関数名の解決（`functionResolution`） | エンジンプロファイルは `LEGACY_LAST_WINS`、別途 `MODERN` あり | 3 つのエンジンターゲットはすべて「後に登録された方が勝つ」方式。`MODERN`（同名は明示的なオーバーライド宣言が必要）は、呼び出し側が `RuntimeCompatibilityProfile.modern(...)` または `ModuleLinker.link` への `ResolverPolicy` 引数で明示的に選ぶ |
| イベント実行順（`eventRegistration`） | `FOUR_BUCKET` | 固定 4 バケツ順 `ONLY → PRI → NORMAL → LATER`、同バケツ内はリンク順（`LabelDictionary.cs:90-105`）。プレイヤーが変更できる `CompatiCallEvent` は Config キーであり、プロファイルには属さない |
| セーブ読込 / スクリプトリロード（`saveLoad` / `reload`） | `RESET_THEN_PARSE` / `RE_REGISTER` | セーブ読込は初期値へリセットしてからキャラクターブロックを解析（`VariableEvaluator.cs:2626-2627`）。`ReloadErb` は既存のラベル辞書へ再登録し、勝者が変わりうる（`Process.cs:350-358`） |
| 語料バージョンの宣言（`corpusVersion`） | `V4_981` / `V4_980` | `LEGACY_KOTERA_4981` と `LEGACY_KOTERA_4980` は現在**`corpusVersion` フィールド以外の全フィールドが同一**。隠れたバージョン分岐コードパスは存在しない |
| 遅延ロード（`lazyLoading`） | `EAGER_ONLY`（`UseLazyLoading` 未実装） | **オリジナルの遅延ロードは未実装**で、現在はスクリプトを即時ロードとして処理する（リポジトリ内には config キーのみで消費コードが存在しない。`RuntimeCompatibilityProfile.kt:60-67` 参照） |
| 能力クエリ面 `capabilities`（schema v2） | 読み取りクエリは利用可、消費側のゲーティングは未配線 | `LOCALF`/`ARGF`/`RESULTF` の予約名や `LOCALFSIZE` 構文拡張を `EngineProfiles.capabilitiesOf` 等で照会できるが、**コンパイラ・実行時はまだこれに基づいて受理・拒否を切り替えない**（`EngineProfiles.kt:120-124`、`EngineProfileCapabilityTest.kt:27-31`） |

### 下流での実測マトリクス（EraPorter）

本リポジトリ自身のテストに加え、下流のパッケージングプロジェクト [EraPorter](https://github.com/Poboking/EraPorter)（凍結された `eratw-pocket` fork をベースに、サブモジュールとして Kotera を組み込んでいる）でも複数のサードパーティ ERA 作品がテストされています。以下の表はその `ports/<id>/compat.yaml`、`batch/games.tsv`、`MANIFEST.tsv` から整理したものです。データは EraPorter コミット `7b64a2c`、Kotera サブモジュール `1543e29`（2026-12-13 時点）に対応します：

| ポート（ゲーム） | エンジンプロファイル（出荷スタンプ） | デグレード許可リスト件数 | 語料パッチ数 | ERB/ERH 補完ファイル | 記録上の状態 |
|---|---|---:|---:|---|---|
| `akumamaid`（eraAkumaMaid） | `v24_1824` | 11 | 0 | 1（`COMPAT_TR.ERB`） | `MANIFEST.tsv` PASS |
| `eraav`（eraAV） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eraawt`（eraAWT） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erafgok`（eraFGOK） | `v24_1824` | 4 | 0 | 1（`VARIABLE_DAILY.ERH`） | `MANIFEST.tsv` PASS |
| `erafl`（eraFL） | `em_ee_1824_v22` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erainschool`（eraInSchool） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erakancolle`（eraKanColle） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eramaouex`（eraMaouEx） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eramegaten`（eraMegaten） | `em_ee_1824_v22` | 5 | 1 | — | `MANIFEST.tsv` PASS |
| `eraocg2`（eraOCG2） | `em_ee_1824_v22` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eraqueenaplus`（eraQueenA+ 拡張版） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erasqc`（eraSQC） | `em_ee_1824_v22` | 11 | 0 | — | `MANIFEST.tsv` PASS |
| `eratk`（eratk 改造版） | `em_ee_1824_v22` | 0 | 1 | — | `MANIFEST.tsv` PASS |
| `eratohoreverse`（eratohoReverse） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eratohoreverse-r9a`（eratohoReverse R9A） | `em_ee_1824_v22` | 0 | 0 | — | `games.tsv` PASS（`MANIFEST.tsv` 未掲載） |
| `eratohoymaem`（eratohoYMAEM） | `em_ee_1824_v22` | 0 | 8 | — | `MANIFEST.tsv` PASS |
| `eratwmaou`（eratw 魔王改版） | `snake_4981` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eratwt4`（eratw 画蛇添足版 4.980） | `snake_4981` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `rorona`（Rorona） | `em_ee_1824_v22` | 0 | 1 | — | `MANIFEST.tsv` PASS |

この下流テスト記録を読む際は、いくつかの集計口径を先に説明しておきます：

- **集計の口径**：EraPorter ルートの `MANIFEST.tsv` に載るのは、パッケージング環境の `out/` に APK が実在する**リリース済み 18 本**です（プロファイル内訳は `v24_1824` 9 / `em_ee_1824_v22` 7 / `snake_4981` 2）。`batch/games.tsv` と `ports/` には既に**19 ポート**が登録されており（`eratohoreverse-r9a` が増え、内訳は `9 / 8 / 2`）、すべて状態は `PASS` です。
- **補完ゼロで動く割合**：19 ポートのうち **12 ポート**（リリース済み 18 本のうち **11 本**）は、**デグレード許可・パッチ・ERB 補完のいずれもゼロ**で、正しいエンジンプロファイルとランタイム本体だけでビルド・起動しています。
- **31 件のデグレードの大半はオリジナル版も拒否するコード**：4 作品で計 31 件のデグレード（`akumamaid` 11、`erasqc` 11、`erafgok` 4、`eramegaten` 5）があります。このうち 26 件は隠しデバッグ用コード内に集中しており（`SYSTEM_DEBUG.ERB` で `#DIMS VARS` がデバッグ命令 `VARS` と同名衝突する問題、`DEBUG.ERB` の `@CSTR_DEBUG` が `{}` に文字列を入れる問題）、素の Emuera でもエラーになります（`IdentifierDictionary.cs:389-394`、`StrForm.cs:310-315`）。残りの 5 件は `eramegaten` の `ArgSubscriptOnlyConst` で、4 系統すべてのオリジナルエンジンで拒否されます。デグレードした関数は「呼び出すとオリジナルのエラーを即座に投げる」スタブに置き換わり、値を黙って偽装することはなく、通常のプレイ経路では踏みません。11 件の語料パッチは 4 作品（`eratohoymaem` 8、`eramegaten` 1、`eratk` 1、`rorona` 1）に分布し、主に語料側のタイプミスを修正するものです。例外として `eramegaten` の 1 件は、`@` の直後に半角スペースがある関数ラベルをオリジナルの字句解析器は受理するのに Kotera の事前スキャンが拾えなかった差異を補正するもので、パッチの `reason` に `TODO(verify)` が記録されており、エンジンの事前スキャン側を修正すれば撤去できます。ERB/ERH の補完 2 件は、`akumamaid` が外部ホストのネイティブ関数 `TR_NAME` を純 ERB で再実装したものと、`erafgok` が共通定数の定義を 1 つ補うものです。
- **検証範囲とスナップショットの限界**：EraPorter の README によれば、リリース済み 18 本はすべて Android エミュレータ（AVD `eratw_api34`、x86_64 + `libndk_translation`）での**初イベントスモークテスト**（インストール可能、コールドスタート、本編到達、進行可能、スクリプト赤文字なし、対象プロセスで FATAL なし）とデスクトップ `vmdbg` の確認を通過しています。**実機の機種差は未カバー**であり、スモーク通過は全編クリアの無欠陥を意味しません。また、これらの数値は固定された下流スナップショットのものであり、「検証済みの基準線」であって、任意のサードパーティ作品や将来のリビジョンに対する自動的な保証ではありません。

互換性の欠落や既知の制限は差分検証の進行に合わせて更新していきます。[`specs/`](specs/) を確認するか、[Issues](https://github.com/Poboking/Kotera/issues) で気軽に質問・相談してください。

## 貢献について

バグ修正、ツール改善、Mod のサンプル作りなど、Kotera に興味を持った開発者の参加を歓迎します。参加方法はいくつもあります。 開発上の詳しい約束事とローカルテストの実行方法は [CONTRIBUTING.md](CONTRIBUTING.md) をご覧ください。

- [Issue](https://github.com/Poboking/Kotera/issues) で互換性の問題、実行時の不具合、機能の提案を報告する；
- [Pull Request](https://github.com/Poboking/Kotera/pulls) でエンジン、ツールチェーン、テスト、ドキュメントの改善を送る；
- `specs/` にある意味論の仕様や Emuera ソースの行番号に基づく根拠を補足する；
- 新しいホスト統合や、Himera API を使った Mod の拡張を試す。

ゲームの意味論に関わる変更には一つだけ前提があります。**先に `specs/` に根拠（Emuera ソースの `ファイル:行号` 付き）を書き、それから実装を変更する**ことです。挙動の違いを疑っているだけで正しい意味がまだ確信できない場合は、自分で仕様を書く必要はありません。そのまま Issue を立てて相談してください。互換性の問題を報告する際は、できるだけ次の情報を添えてもらえると助かります。

1. 最小限の ERB 再現スクリプトまたは該当箇所；
2. PC 版 Emuera での実際の挙動；
3. Kotera での実際の挙動と、その違い；
4. 関連するエラーログや実行環境の情報。

コードを送る前に、変更したモジュールの対象テスト（例：`./gradlew :core-vm:test --tests "*該当テストクラス*"`）と `./gradlew detekt`（今回の差分の行だけを判定する増分静的検査）を実行してもらえると嬉しいです。Emuera との対拍に関わる変更では、コミットメッセージに根拠となる仕様箇所を添えていただけると確認が早く済みます。

セキュリティ上の問題の詳細は公開せず、[SECURITY.md](SECURITY.md) の手順で非公開にご報告ください。本リポジトリには自動トリアージ／レビューのボットはなく、Issue と PR はメンテナが手動で確認します（詳しくは [CONTRIBUTING.md](CONTRIBUTING.md) をご覧ください）。

## ゲームデータと著作権

Kotera は、スクリプト・画像・音声・セーブ・設定ファイルなどの ERA ゲーム本体や第三者のゲームリソースを一切**含まず、再配布もしません**。

`fixtures/` 内の `GOLDEN_*.ERB`、リプレイ軌跡、対拍データはすべて本プロジェクトが自前で書いたテスト用データであり、ゲーム本体のテキストは含みません。フルゲームの実行や実語料を必要とするテストの実行には、利用者ご自身が正規に入手したゲームデータを用意し、環境変数やコマンドライン引数で指定してください。

Emuera の帰属表示と改変に関する記載は [NOTICE.md](NOTICE.md) をご覧ください。

## 謝辞

このプロジェクトは、era コミュニティが長年にわたって積み重ねてきた成果の上に成り立っています。

- **MinorShift** と **妊）|дﾟ)の中の人**：Emuera の作者。本エンジンの互換性に関する判断は、すべてその作品を基準にしています。
- **まだ名前は無い人**：eraThe World（eraTW）の `GameBase.csv` に署名されている改変・制作者。そして eraTW の口上・イベント・データ・ドキュメントを書かれたすべての方々。
- **Era コミュニティの創作者とツール制作者の皆様**：スクリプトの執筆、コンテンツの制作、ツールの開発をしてくださったすべての方に感謝いたします。
- **すべてのテスターと貢献者の皆様**：利用し、テストし、問題を報告し、改善に関わってくださるすべての方に感謝いたします。

上記の謝辞は、いかなる第三者材料の著作権・ライセンス条件も変更するものではありません。使用・再配布の際は添付ファイルの記載に従ってください。

## ライセンス

本リポジトリのコードは [MIT ライセンス](LICENSE) の下で提供されています。内蔵フォントなどの第三者リソースにはそれぞれのオープンソースライセンスが適用されます。詳しくは [NOTICE.md](NOTICE.md) の内蔵フォントの項をご覧ください。
