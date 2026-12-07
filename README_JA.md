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

Kotera は、ごくありふれた願いから始まりました：エミュレータを介さず、Android で
EraTW をネイティブに遊びたい。[eratw-pocket](https://github.com/Poboking/eratw-pocket)
はその答えで、本エンジンを使って作った最初の Android ネイティブ版 EraTW
（上流：画蛇添足版 4.981）です。一部のローエンド端末ではエミュレータより快適に
動きます。エンジン自体はゲームデータを一切含まず、デスクトップ・サーバー・CI の
いずれでも独立してビルド・実行できます。

</div>

---

## これは何か

- **セマンティクス層であり、フロントエンドではありません。** Kotera が持つのは
  ゲームのルールそのもの：ERB バイトコード実行、変数・キャラクターシステム、
  セーブ、組み込み関数です。描画はディスプレイリストとして出力し、見た目は各
  フロントエンドに任せます。
- **互換性の基準は Emuera。** エンジンの挙動の基準は Emuera の実際の動作で、
  すべての結論は `specs/` の差分検証仕様として文章化し、Emuera ソースの
  `ファイル:行号` を添える必要があります。
- **現代的な ERA ランタイム機能。** 基本 VM に加え、リンク可能なパッチ / Mod、
  エンティティと仮想キャラクター、SQL セッション、更新マニフェスト署名、
  サイドカーセーブとクラッシュ復旧、メモリ階層などを備えます。
- **Android に依存しない。** 純 JVM 実装で、グラフィックのない環境でもテストが
  できます。これが CI での継続的な差分検証を可能にしています。
- **自己完結。** ゲームデータがなくても、ビルド・テスト・再現がすべて可能です。

`specs/` は本プロジェクトの意味論的な権威で、ISA・組み込み関数・変数・ロード・
セーブ形式・RNG・パッチコンテナ・エラーメッセージを扱います。

## リポジトリ構成

| パス | 概要 |
|---|---|
| `core-vm` | ERA セマンティック VM：ERB バイトコード実行、変数・キャラクター、セーブ I/O、組み込み関数、SFMT 乱数、パッチ / Mod ランタイム |
| `render` | 純 JVM レンダリング：グリフキャッシュ、テキストグリッド、ボタン当たり判定、ディスプレイリスト、グラフィックレイヤー |
| `render-api` | レンダリング公開面：純 JVM のフラグメント値型と画面宣言ワイヤ形式（RT2SCREENS/1）。`core-vm` / `himera-api` / `render` の共通上流で JDK のみに依存 |
| `sqlite-adapter` | `SqlDriver` ポートの AndroidX SQLite アダプタ：同梱 seed DB を書き込み可能なコピーに落とし、原子リフレッシュ（SQLite 実エンジンのプラットフォーム接続） |
| `core-async` | エンジン非同期基盤：フレームポンプ / JobSystem / VmMailbox / TimerQueue（純 JVM、Android 非依存） |
| `himera-api` | Himera Mod SDK の API 面：エンティティ / イベント / 関数 / Hook などの宣言とホストコンテキスト（HIMERA-W1 で `mod-api` から改名、パッケージと公開座標は不変） |
| `samples/family` / `samples/memory` / `samples/livingworld` | 内蔵公式 Mod サンプル：家族系譜・記憶・生界（同梱 manifest の真のソース） |
| `samples/template` / `himera-testing` | Mod 作者向けツールチェーン：そのまま写して使える最小キャリヤテンプレートと、エンジンを起動せずに業務ロジックを検証できる単体テストベンチ |
| `desktop` | 窓なし JVM デスクトップホスト：同一の `erbc.v1` を実ロードし、boot と最低 1 ターンまで進めた検証可能な読みを stdout に出す |
| `tools/erbcc` | ERB / ERH → `erbc.v1` バイトコードコンテナコンパイラ。コーパスコンパイル・シンボル監査・Rust 対拍接続を含む |
| `tools/freshness-parity` | erbc 成果物の鮮度判定カーネル：コンパイラ指紋・パッチ面・期待値の単一ソース（`buildSrc` と `vmdbg` が同一ソースを compile） |
| `tools/erbcc-rs` | erbcc の Rust 側実装（Cargo プロジェクト）。Kotlin コンパイラとのバイト単位対拍用 |
| `tools/modgen` | RT2 モジュール / manifest ジェネレータ（内蔵 Mod とデモモジュールのビルド入口） |
| `tools/modgen-accessors` | modgen 宣言 → 型安全アクセサのコード生成 |
| `tools/vmdbg` | エージェント向け非対話デバッグ CLI：call / trace / where / var / disasm / sweep / ledger |
| `tools/uipreview` | デスクトップ描画プレビュー：実物の core-vm + render を駆動し、ブラウザで画面を確認 |
| `tools/fontsubset` | フォントサブセット再生成スクリプト（Python）。`render/src/main/resources/fonts` の保守用 |
| `specs/` | 意味論仕様と差分検証の根拠（ISA・組み込み・変数・ロード・セーブ・RNG・パッチ・エラー文言） |
| `fixtures/` | 自己完結したテストフィクスチャ：golden ERB、リプレイ軌跡、Rust 対拍データ |
| `buildSrc/` | ビルド時タスクと純関数（コーパスパッチ、erbc 鮮度、アセット staging） |
| `devtools/` | コーパス内容パッチと erbcc-rs 対拍ドライバ |
| `gradle/libs.versions.toml` | 依存座標と JVM / ツールチェーンのバージョンの単一ソース |

## ビルドとテスト

JDK 17 以上が必要です。コマンドはすべてリポジトリのルートで実行します。

```bash
./gradlew :core-vm:test             # モジュール単位のテスト
./gradlew :render:test
./gradlew :tools:erbcc:installDist  # コンパイラ CLI
./gradlew :tools:vmdbg:installDist  # デバッグ CLI
```

CI と同等のコマンド（全モジュールをまとめて実行）：

```bash
./gradlew --no-daemon \
  :core-vm:test :core-async:test :render:test :sqlite-adapter:test \
  :himera-api:test :himera-testing:test \
  :samples:family:test :samples:memory:test :samples:livingworld:test :samples:template:test \
  :desktop:test \
  :tools:erbcc:test :tools:modgen:test :tools:modgen-accessors:test \
  :tools:vmdbg:test :tools:uipreview:test
```

一部のテストは実コーパス・実産物・実セーブ・逆コンパイル参照ツリー・
姉妹リポジトリのソースに依存し、環境変数でゲートされています。未設定の場合、
公開プロファイルではそれらのテストクラスを**丸ごと生成しません**
（一覧はルート `build.gradle.kts` の `externalInputTestClasses`）。それ以外は
自己完結しており、公開 CI が回すのはこの範囲です。`ERATW_*` を 1 つでも
エクスポートする（または `-PeratwFullTests`）と全量に戻ります。

| 環境変数 / プロパティ | 役割 |
|---|---|
| `ERATW_CORPUS` | ゲームの `ERB/` ディレクトリ。実コーパスコンパイルとコーパス監査 |
| `ERATW_GAMEDIR` | ゲームルート（`CSV/`・`resources/`・`emuera.config`）。XML / 設定 / 画像の実測 |
| `ERATW_ERBC_DIR` | コンパイル済み `erbc.v1` 産物ディレクトリ。ロード / サイドカー / mmap |
| `ERATW_SAVE_SAMPLES` / `-PsaveSamples` | 実 `.sav` サンプルディレクトリ。セーブ往復・変異書き込み |
| `ERATW_ANDROID_JAR` | Android `android.jar`。未設定時は `ANDROID_HOME` / `ANDROID_SDK_ROOT` を自動探索し、見つからない場合のみ `AndroidApiCompatTest` をスキップ |
| `ERATW_ROOT` | 任意の共有チェックアウトルート。少数の内部リプレイ用例のみ使用し、公開リポジトリに既定値はありません |

`ERATW_CORPUS` が未設定の場合、`compileCorpus` などのコーパス依存タスクは
空パッケージを黙って作らず、明確なエラーで停止します。

### erbcc-rs 対拍

Rust 側には Cargo が必要です。ビルド後、Gradle 接続を使います：

```bash
cargo build --release --manifest-path tools/erbcc-rs/Cargo.toml
./gradlew :tools/erbcc:erbccClasspathFile
./gradlew :tools:erbcc:rsParity -Pcorpus=<ERBディレクトリ>
./gradlew :tools/erbcc:regenRsBaselines -Plane=all
```

## リポジトリ関係

```
Kotera（本リポジトリ、MIT）  eratw-pocket（GPL-3.0）
├── core-vm        ←──────┬── render-canvas
├── render         ←──────┼── platform
├── core-async     ←──────┤
├── sqlite-adapter        ├── himera-runtime（キャリヤ登録表を含む）
├── himera-api / samples/* │
└── tools/erbcc           └── app（Compose シェル）
```

eratw-pocket がゲームの意味論を一切知らないのは、意図的な設計です。スクリプトの
挙動・組み込み関数・セーブ形式の権威ある定義はすべて本リポジトリの `core-vm` と
`specs/` にあり、シェルの変更がゲームの挙動を変えることも許されていません。そのため、
「挙動がおかしい」系の問題は、現象がスマホ上で起きたものでも、
[eratw-pocket](https://github.com/Poboking/eratw-pocket) ではなく本リポジトリへ
お願いします。

## アーキテクチャと設計判断

**仕様先行の差分検証開発。** `specs/` の仕様はいずれも実装に先立って執筆され、
全結論に Emuera 逆コンパイルソースの `ファイル:行号` を根拠として付けます。
ドキュメントだけでは見落とす細部を差分検証で拾えます。たとえばデフォルトの RNG は
`System.Random` ではなく自前実装の SFMT19937（周期 2^19937−1）であり、これを
そのまま再現しています。プロジェクト内のルールは単純です：仕様と実装が食い違ったら
仕様を優先する。実装によって仕様の誤りが判明した場合は、先に仕様を直し、それから
実装を直す——この順序だけは変えません。

**AOT バイトコード + mmap ゼロ解析ロード。** ERB/ERH はビルド時に erbcc が
`.erbc` コンテナ（リトルエンディアン、i64 値、文字列インターニング、命令固定長
4×u32、セクションテーブル）へコンパイルし、実行時は mmap で直接参照して解析なしで
実行します。Android での高速ロードの直接の源です。ロード層には
`FlatPoolBudget` によるヒープ予算の事前検査、命令ページキャッシュ、ホットパスの
融合命令もあり、それぞれ `core-vm` 内に専用テストと反証があります。

**リンク可能なパッチと Mod。** パッチコンテナは完全で正当な `.erbc` を内包し、
ロード時に `ModuleLinker` / `CallRelocation` / `ExternalImportTable` がモジュール
リンク・呼び出し再配置・外部インポート解決を行います。`PatchCompiler` はパッチを
リンク可能モジュールへコンパイルします。形式の権威は
`specs/patch-format.yaml` です。

**コンパイルの決定性はテスト対象であり、前提ではない。** 産物はバイト単位で
再現可能（`ErbcDeterminismTest`）に加え、ロード順序の監査もあります。同名定義
ファイルの相対順序がファイルシステムの列挙順に左右される場合、監査カウンタが
非ゼロで失敗とします。マシンやプラットフォームをまたいで産物は一致します。

**純 JVM レイヤリング。** `core-vm` は Android API と `kotlin.random` を禁止し、
静的ミュータブルグローバルも持ちません（状態は store の aux スロットへ）。
そのためデスクトップと CI で全量テストができます。`render` も純 JVM の
ディスプレイリストモデルで、フロントエンド（Compose、デスクトッププレビュー）は
すべてその消費者にすぎません。

**バージョン突合はビルド時に。** erbcc のバージョンの単一ソースは `core-vm` の
`Version.kt` です。下流ビルドはバイトコード産物のコンパイラバージョンとソース
フィンガープリントを検証し、逸脱があればビルド失敗。古い産物と新しいエンジンの
取り違えは出荷されません。

**三段階の状態ハッシュ回帰。** テスト側の L3 ハーネスは `VariableStore` の公開
読み書き面だけを通じて VM 状態全体（変数・XML・スプライトプール・インターン
テーブル）を観察し、クラスタ単位でハッシュチェーンに要約して、PC 基準の全量実行と
バイト単位で比較します。エンジンコードには一切手を入れません：内部レイアウトの
リファクタは指標に影響せず、意味論の変化はチェーン値にそのまま反映されます。

## コーパスと著作権

本リポジトリは era ゲームのデータ（スクリプト・画像・音声・セーブ・設定）を一切
配布しません。`fixtures/` の `GOLDEN_*.ERB`、リプレイ軌跡、Rust 対拍データは
本プロジェクトが書いたテストフィクスチャで、ゲームテキストは含みません。正規に
入手したゲームデータをご自身でご用意のうえ、環境変数で指定してください。

Emuera に関する帰属表示と改変の明示は [NOTICE.md](NOTICE.md) をご覧ください。

## 貢献について

開発は進行中で、Emuera との差分検証は未完了です。既知の問題は issue トラッカーに
あります。issue と PR はどちらも歓迎します。意味論に関する変更には一つだけ前提が
あります：先に `specs/` に根拠（`ファイル:行号` 付き）を書き、それから実装に手を
入れること。挙動の差分を疑っているだけで確信が持てないなら、仕様を書く前に
issue を立てて相談するだけで十分です。

## 謝辞

このプロジェクトは、era コミュニティが長年積み重ねてきた成果の上にあります。

- **MinorShift** と **妊）|дﾟ)の中の人**——Emuera の著作者。本エンジンの互換性に
  関する判断は、すべてその作品を基準にしています。
- **まだ名前は無い人**——eraThe World（eraTW）の `GameBase.csv` に署名されている
  改変・制作者。そして eraTW の口上・イベント・データ・ドキュメントを書かれた
  すべての方々。
- era コミュニティのスクリプト作者、コンテンツ作者、ツール保守者の皆さま。

上記の謝辞は、いかなる第三者材料の著作権・ライセンス条件も変更するものでは
ありません。使用・再配布の際は添付ファイルの記載に従ってください。

## ライセンス

[MIT](LICENSE)。同梱フォントはそれぞれオープンソースライセンスに従います。
フォント一覧は [NOTICE.md](NOTICE.md) をご覧ください。
