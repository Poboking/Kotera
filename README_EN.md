> **Boundary update (2026-12-28):** Active development of the Rust engine, compiler, native bindings, and wgpu/canvas presentation layer now lives in the MIT-licensed [Rusera](https://github.com/Poboking/Rusera) repository. Kotera continues as the Kotlin/JVM compatibility engine, differential oracle, and transitional facade. The Rust crates and native bridge under `render-wgpu` are frozen legacy copies for existing host migration only; new native features are developed in Rusera. Kotlin packages now use `com.kotera.port`; the former namespace is no longer a public API.

<div align="center">

# Kotera

[简体中文](README.md) | **English** | [日本語](README_JA.md)

[![License: MIT](https://img.shields.io/badge/license-MIT-263146?style=flat-square)](LICENSE)
[![CI](https://github.com/Poboking/Kotera/actions/workflows/ci.yml/badge.svg)](https://github.com/Poboking/Kotera/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.0.20-7F52FF?style=flat-square)
![JDK](https://img.shields.io/badge/JDK-17-263146?style=flat-square)
![Platform](https://img.shields.io/badge/platform-JVM-6a737d?style=flat-square)
![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen?style=flat-square)

**A pure-JVM ERA engine, implemented in Kotlin.**

</div>

Kotera is a pure-JVM ERA game runtime written in Kotlin. Using Emuera's actual runtime behavior as its compatibility baseline, it handles ERB script compilation, bytecode execution, game state management, save I/O, and render-data output.

Kotera is responsible for game logic, not the user interface. Script execution, variable and character state, and save I/O are handled by the engine; the engine organizes frames into data such as display lists and hands them to the host application for rendering. Kotera therefore does not depend on Android or Compose, and hosts can use their own UI and graphics stacks.

Kotera was originally developed for the Android port of EraTW. [EraTW Pocket](https://github.com/Poboking/eratw-pocket) (upstream: 画蛇添足版 4.981) was the first project to integrate Kotera. The engine contains no game data and does not depend on Android, so it can be built and tested standalone on desktops, servers, and CI.

## Core Features

- **Standalone ERA runtime**: implements ERB bytecode execution, variables and character systems, built-in functions, RNG (including SFMT19937), save I/O, and a patch runtime.
- **Emuera compatibility**: compatibility conclusions are recorded in [`specs/`](specs/) with Emuera source file and line citations wherever possible, and differential tests check whether the implementation matches them.
- **AOT bytecode compilation**: the `tools/erbcc` compiler turns ERB / ERH scripts into `.erbc` containers at build time; the runtime memory-maps them directly instead of re-parsing scripts.
- **Decoupled engine and frontend**: the core runtime uses no Android APIs and emits display lists, allowing the same engine to be embedded in Android apps, desktop previews, or headless test hosts.
- **Extensible runtime**: supports linkable ERB patches (`.erbc` module linking) and the Himera Kotlin Mod API, with sample Mods, a template, generators, and unit-test benches that run without booting the engine.
- **Cross-platform execution and testing**: core modules are pure JVM and run in desktop environments and headless CI. SQL sessions connect to a real database via a port and `sqlite-adapter`.
- **Verifiable build outputs**: compiler outputs are byte-for-byte reproducible, and builds check compiler version and source fingerprints to prevent stale bytecode from running on a newer engine.

## Real-World Adoption

[EraTW Pocket](https://github.com/Poboking/eratw-pocket) is the first native Android EraTW application built on Kotera. It combines Kotera's game runtime, rendering model, and Android platform capabilities to provide an emulator-free mobile EraTW experience, and is currently released as a real gameplay application.

The two projects are maintained independently with a clear split of responsibilities:

| Project | Responsibility |
|---|---|
| [Kotera](https://github.com/Poboking/Kotera) (MIT) | Game semantics, virtual machine, script compiler, rendering model, and Mod extension interfaces |
| [EraTW Pocket](https://github.com/Poboking/eratw-pocket) (GPL-3.0) | Android platform adaptation, UI and interaction, asset management, Mod host wiring, and app lifecycle |

Kotera and EraTW Pocket are maintained separately. Other ERA projects or host applications can also integrate Kotera without depending on EraTW Pocket's Android implementation.

## Architecture Overview

Kotera places game semantics, async scheduling, rendering models, and host platforms in separate modules. Downstream hosts currently use this repository's modules directly via Gradle composite builds (`composite build`):

```text
Kotera (this repo, MIT) — Game runtime and semantics
  ├── core-vm                  Bytecode execution, variables/characters, built-ins, saves, patch runtime
  ├── core-async               Frame pump, job scheduling, and runtime messaging
  ├── render / render-api      Pure-JVM display lists, text grid, hit regions, and declaration interfaces
  ├── render-ir / render-wgpu  Frame IR and wgpu render facade (backed by Rust crates in crates/)
  ├── himera-api               Mod API contract (zero core-vm dependency)
  └── tools/erbcc              ERB / ERH → erbc.v1 bytecode compiler
              ▲
              │  Consumed from source via Git submodule + Gradle includeBuild
              ▼
EraTW Pocket (GPL-3.0) — Android host shell
  ├── platform-android / platform-common   Asset extraction, audio, saves, and platform capabilities
  ├── render-canvas / ui-contract          Screen presentation, touch hit-testing, and UI contracts
  ├── mod-runtime                          Mod host wiring and built-in carrier registry
  └── app                                  Jetpack Compose UI and app lifecycle
```

Script behavior, built-in functions, variable semantics, and save formats are defined by `core-vm` and `specs/` in this repository, and Android hosts should not alter these rules themselves. If you encounter a game behavior that differs from the original, file it in the Kotera repository even if you found it on a phone. Issues with installation packages, asset unpacking, UI interaction, or Android platform adaptation belong in [EraTW Pocket](https://github.com/Poboking/eratw-pocket).

## Build and Test

Requirements:

- **JDK 17 or later**. The Gradle Wrapper is included, so you do not need to install Gradle separately.
- **Git LFS**: bundled fonts are stored with Git LFS. If LFS is not enabled locally, run `git lfs install` and `git lfs pull` first — otherwise font tests read LFS pointer text instead of real font files.
- An Android SDK is required for Android compatibility tests (GitHub-hosted CI runners include one).

```bash
git clone https://github.com/Poboking/Kotera.git
cd Kotera
```

Common commands (run from the repository root):

```bash
./gradlew :core-vm:test             # Core VM module tests
./gradlew :render:test              # Rendering module tests
./gradlew :tools:erbcc:installDist   # Build the erbcc compiler CLI
./gradlew :tools:vmdbg:installDist   # Build the VM debug CLI
```

Compile a game corpus (you must supply your own legally obtained game `ERB/` directory):

```bash
./gradlew :tools:erbcc:compileCorpus -Pcorpus=<ERB dir> -Pout=<output dir>
```

The output is written to `<output dir>/erbc.v1/` (containing `program.erbc`, `program.meta`, `program.stmt.idx`, and `manifest.txt`). You can also call the CLI produced by `installDist` directly:

```bash
tools/erbcc/build/install/erbcc/bin/erbcc compile --corpus <ERB dir> --out <output dir> --mode strict
```

(On Windows, use `tools\erbcc\build\install\erbcc\bin\erbcc.bat`.)

The CI-equivalent test command (matching `.github/workflows/ci.yml`):

```bash
./gradlew --no-daemon \
  :core-vm:test :core-async:test :render:test :render-ir:test :render-jvm:test :render-wgpu:test :sqlite-adapter:test \
  :himera-api:test :himera-testing:test \
  :samples:family:test :samples:memory:test :samples:livingworld:test :samples:template:test \
  :desktop:test \
  :tools:erbcc:test :tools:modgen:test :tools:modgen-accessors:test \
  :tools:vmdbg:test :tools:uipreview:test :tools:wgpu-parity:test
```

Some tests depend on a real game corpus, compiled artifacts, save samples, decompiled reference code, or sources from other repositories. When these external inputs are not configured, the relevant tests are filtered out by `build.gradle.kts` in the repository root (see `externalInputTestClasses`); the remaining tests can run independently. Public CI runs this self-contained set.

<details>
<summary>External test inputs and full-suite configuration</summary>

| Environment variable / property | Purpose |
|---|---|
| `KOTERA_CORPUS` | Game `ERB/` directory; real-corpus compilation and corpus-audit cases |
| `KOTERA_GAMEDIR` | Game root (containing `CSV/`, `resources/`, `emuera.config`); XML / config / image cases |
| `KOTERA_ERBC_DIR` | Compiled `erbc.v1` artifact directory; loading / sidecar / mmap cases |
| `KOTERA_SAVE_SAMPLES` / `-PsaveSamples` | Real `.sav` sample directory; save round-trip and mutated-write cases |
| `KOTERA_ANDROID_JAR` | Android `android.jar`; when unset, `ANDROID_HOME` / `ANDROID_SDK_ROOT` are probed, and `AndroidApiCompatTest` is excluded only if none is found |
| `KOTERA_ROOT` | Optional shared checkout root used by a few internal replay cases; no public default |

Exporting any of `KOTERA_GAMEDIR` / `KOTERA_CORPUS` / `KOTERA_ERBC_DIR` / `KOTERA_SAVE_SAMPLES`, placing `reference/emuera-cs` next to the repo at `../reference/`, or explicitly passing `-PkoteraFullTests` enables the external-input test profile.

</details>

### erbcc-rs compiler parity

The repository also includes a Rust implementation of `erbcc` (`tools/erbcc-rs`) for byte-for-byte verification against the Kotlin compiler. It requires Cargo and Python (defaults to `python3`, or `python` on Windows; override with `-PparityPython=<path>`):

```bash
cargo build --release --manifest-path tools/erbcc-rs/Cargo.toml --bin erbcc
./gradlew :tools:erbcc:erbccClasspathFile
./gradlew :tools:erbcc:rsParity
```

By default, `rsParity` runs both compilers on the bundled small corpus `tools/erbcc-rs/tests/data/rust-manifest/corpus` and compares the SHA-256 of all four artifacts. Pass `-Pcorpus=<ERB dir>` to test a real corpus. Only run `./gradlew :tools:erbcc:regenRsBaselines -Plane=all` when you intentionally want to regenerate baseline files.

## How to Use Kotera

Kotera has not yet published stable binary SDKs to Maven Central or similar public repositories. At this stage, integrate the source via Git submodule + Gradle composite build. Below are the integration paths for hosts and Mods respectively.

### 1. Embed Kotera in Your Own ERA Host

Suppose your host project keeps this repository in a `Kotera/` subdirectory (or submodule). Include it as a composite build in the host's `settings.gradle.kts` with module substitution:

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

Then declare the dependencies you need in the host module's `build.gradle.kts` (no version needed once substituted):

```kotlin
dependencies {
    implementation("com.kotera.port:core-vm")
    implementation("com.kotera.port:render")
    implementation("com.kotera.port:sqlite-adapter")
}
```

Key public surfaces for host authors:

- **Loading and execution**: `ProgramLoader` (`core/loader/ProgramLoader.kt` in `core-vm`) handles heap preflight and `loadMapped`; `BootMetadata` reads the metadata sidecar; `GameSession` (`core/proc/GameSession.kt`) assembles the session and drives `BEGIN` flows and turns.
- **Input and console**: submit player input through the session's input sink and read the `console` buffer or frame snapshots.
- **Graphics and display lists**: hosts needing `GRAPH_*` layer support can implement `core-vm`'s pure-JVM `GraphicsSink` interface; for text-grid rendering, consume `ConsoleScreen`, `FragmentExtractor`, and `DisplayList` (plus `GraphicsSinkBridge`) from `render`.
- **Minimal complete reference implementations**: read the `desktop` module in this repo directly:
  - `desktop/src/main/kotlin/com/kotera/port/desktop/DesktopBootMain.kt`: a headless host that uses only `core-vm` public APIs to load, boot (`BEGIN TITLE`), and advance turns;
  - `tools/uipreview`: a desktop preview host that runs real `core-vm` + `render` and displays the result in a browser.

With an `erbc.v1` directory produced above, you can run the desktop host directly to verify the full loop (requires a legally obtained game root):

```bash
./gradlew :desktop:run \
  -Pdesktop.erbcDir=<output dir>/erbc.v1 \
  -Pdesktop.gameDir=<game root dir>
```

See [`desktop/README.md`](desktop/README.md) for extra arguments (such as `--turns`, `--input`, `--work`). For a production host's Mod registry and runtime wiring, refer to the `mod-runtime` module in the downstream `EraTW Pocket` repository.

### 2. Develop Himera Mods

Kotera's Kotlin Mod interfaces live in `himera-api` (package `com.kotera.port.modapi`). This module **has no dependency on `:core-vm`**: Mod authors program against interfaces and value types rather than internal engine classes.

- **Starting point**: copy [`samples/template`](samples/template) and modify it. [`samples/family`](samples/family), [`samples/memory`](samples/memory), and [`samples/livingworld`](samples/livingworld) are three complete built-in reference Mods.
- **Entry contracts**: implement `EraMod` (`onLoad` / `onEnable` / `onDisable` / `onUnload` lifecycle plus optional callbacks such as `onNewGame` / `onSaveLoaded` / `onTurnBoundary`), and access entities, events, hooks, jobs, storage, RNG, localized strings, settings, and UI extensions via `ModContext`. Declare assets with DSL builders such as `modDeclarations`.
- **Unit tests without booting the engine**: use the in-memory test bench in `himera-testing` (`runMod` assembly) to test Mod business logic without launching a full VM.
- **Local SDK coordinate**: `himera-api` configures `maven-publish`. Running `./gradlew :himera-api:publishToMavenLocal` publishes to your local `~/.m2` as `com.kotera.port:mod-api:1.0.0-api35` (the `mod-api` artifact ID is intentionally kept; check `publishing` in `himera-api/build.gradle.kts` for the exact version string). When integrated via composite build, this coordinate is substituted with the `:himera-api` project automatically.
- **Scaffolding and checking tools**: `tools/modgen` includes a `new-mod` scaffold generator (`NewModScaffold.kt`) and a `check-mod` consistency checker (`ModCheck.kt`); see `tools/modgen/src/main/kotlin/com/kotera/port/modgen/ManifestBuild.kt` for the CLI entry point.

**Current limitations**: Kotlin Mods are currently compiled and packaged together with the host as JVM classes; dynamically loading external dex files on device is not supported. Loading checks `apiVersion`: if a Mod declares a version higher than the engine's `ModApi.VERSION`, only that Mod is rejected, leaving the base game unaffected. The current version is 37 — see [`ModApi.kt`](himera-api/src/main/kotlin/com/kotera/port/modapi/ModApi.kt). If you need to extend game script logic without recompiling the host, use linkable ERB patches. Format and rules are specified in `specs/patch-format.yaml`.

## Core Modules

Commonly used modules:

| Module | Responsibility |
|---|---|
| `core-vm` | ERA semantic VM: ERB bytecode execution, variables & characters, saves, built-in functions, patch and Mod runtime |
| `core-platform` | Cross-platform port contracts (clock, compression, filesystem, hashing, codecs, etc.; pure-JVM ports and JVM implementation) |
| `core-async` | Engine async substrate: frame pump, job scheduling, mailbox, and timer queue (pure JVM) |
| `render` / `render-api` | Pure-JVM display lists, text grid, and hit-region models, plus shared declaration interfaces for frontends and Mods |
| `himera-api` / `himera-testing` | Himera Mod SDK contract module and the unit-test bench that runs Mods without the engine |
| `samples/*` | Official Mod samples (family, memory, livingworld) and author template (template) |
| `desktop` | JVM desktop host: loads real `erbc.v1` and runs boot and turns, with an optional `wgpu` desktop render task |
| `tools/erbcc` | ERB / ERH → `erbc.v1` bytecode container compiler |
| `tools/vmdbg` / `tools/uipreview` | Non-interactive VM debug CLI and browser-viewable render preview |
| `specs/` / `fixtures/` | Semantic specs with source citations, self-contained fixtures, and differential test data |

<details>
<summary>Full module, tool, and build directory reference</summary>

| Path | Description |
|---|---|
| `core-vm` | ERA semantic VM: ERB bytecode execution, variables & characters, save I/O, built-ins, SFMT RNG, patch / Mod runtime |
| `core-platform` | Cross-platform port contracts (Byte / Clock / Compression / FileSystem / Hashing / Log / TextCodec ports and JVM implementations; currently an early port skeleton) |
| `core-async` | Engine async substrate: frame pump / JobSystem / VmMailbox / TimerQueue (pure JVM, no Android) |
| `sqlite-adapter` | AndroidX SQLite adapter for the `SqlDriver` port: seeds databases into writable copies with atomic refresh; desktop tests use the bundled-jvm driver for real SQLite |
| `render` | Pure-JVM rendering: glyph cache, text grid, button hit regions, display list, graphics layers |
| `render-api` | Rendering open surface: pure-JVM fragment value types and screen declaration wire format (RT2SCREENS/1); upstream of `core-vm` / `himera-api` / `render`, JDK-only |
| `render-ir` | Frame graph IR (FrameIR): scene assembly and byte encoding |
| `render-jvm` | Pure-JVM rendering helpers shared by desktop and tools: AWT font rasterization, image loading, GraphicsSink, and text post-processing |
| `render-wgpu` | JVM facade for wgpu rendering (JNI exports and facade semantics; Android SurfaceView binding lives in the downstream shell repo) |
| `crates/` | Rust workspace: `frame-ir` (frame encoding), `canvas` (wgpu canvas and text rendering), `host-ffi`, `android-jni`, `vm-native` (native flat-statement decoding), and `kotera-tools` |
| `himera-api` | Himera Mod SDK contracts: entity / event / function / hook declarations and host context (directory renamed from `mod-api`; package `com.kotera.port.modapi` and coordinate `mod-api` unchanged) |
| `himera-testing` | Mod unit-test bench: in-memory capabilities and `runMod` assembly, validating logic without booting the engine |
| `samples/family` / `samples/memory` / `samples/livingworld` | Official built-in Mod reference implementations: lineage, memory, living world |
| `samples/template` | Minimal Mod skeleton ready to copy and edit (excluded from production registries) |
| `desktop` | JVM desktop host: headless boot/turn loop (`:desktop:run`) and desktop wgpu render shell (`:desktop:wgpu`) |
| `tools/erbcc` | ERB / ERH → `erbc.v1` bytecode compiler; corpus compilation, symbol audit, and Rust parity wiring |
| `tools/erbcc-rs` | Rust implementation of `erbcc` (Cargo project) and Gradle parity scripts for byte-for-byte comparison with Kotlin |
| `tools/freshness-parity` | erbc freshness kernel: compiler digest, patch surface, and expectations (shared source between `buildSrc` and `vmdbg`) |
| `tools/modgen` | Mod manifest generation, module packaging, and author tools (includes `new-mod` scaffold and `check-mod` entry points) |
| `tools/modgen-accessors` | Generates type-safe accessors from Mod schema declarations |
| `tools/vmdbg` | Non-interactive debug CLI: call / trace / where / var / disasm / sweep / ledger |
| `tools/uipreview` | Desktop render preview: drives real `core-vm` + `render` in a browser |
| `tools/wgpu-parity` | wgpu rendering parity tool (compares Java2D reference images against FrameIR geometry/rendering) |
| `tools/fontsubset` | Font subsetting scripts (Python, not a Gradle module) maintaining bundled fonts |
| `tools/kotera-render` | Early wgpu window initialization demo crate (minimal clear-screen probe, not the main render entry) |
| `tools/apkpack` | Bundled-asset and APK layout inspection script (used by the downstream Android packaging pipeline) |
| `specs/` | Semantic specs and differential evidence (ISA, built-ins, variables, loading, saves, RNG, patch containers, engine profiles, error texts) |
| `fixtures/` | Self-contained test fixtures: golden ERB, replay traces, Rust parity data |
| `buildSrc/` | Build-time tasks and pure helpers (corpus patches, erbc freshness, asset staging) |
| `devtools/` | Corpus content patches, engine profile generators, performance baselines, and `erbcc-rs` parity drivers |
| `config/detekt/` | detekt static analysis configuration |
| `gradle/libs.versions.toml` | Single source for dependency coordinates and JVM / toolchain versions |

</details>

## Architecture and Design Principles

The following principles shape the overall engine design. Implementation details can be checked in the docs and code referenced in the table:

| Principle | Problem it solves | Authoritative reference |
|---|---|---|
| **Spec-first, verifiable behavior** | Game semantics should not rely on folklore; every behavior needs checkable evidence | [`specs/`](specs/) (ISA, built-ins, variables, loading, saves, RNG), citing Emuera C# `file:line` |
| **Compile-time AOT, bytecode loading at runtime** | Compile ERB text at build time and load bytecode directly at runtime, reducing text-parsing work on startup | [`specs/erbc-format.md`](specs/erbc-format.md), `tools/erbcc` and `ProgramLoader.loadMapped` |
| **Linkable patches and layered Mods** | Extend game content and logic without editing base scripts, isolating module failures | [`specs/patch-format.yaml`](specs/patch-format.yaml), [`specs/mod-save.yaml`](specs/mod-save.yaml), `himera-api` |
| **Deterministic compilation** | Check that builds on different machines and filesystems produce byte-identical results, reducing environment-induced differences | `ErbcDeterminismTest` and load-order audit (in `core-vm` tests) |
| **Pure-JVM layering** | Run the engine off Android on desktop and CI, and share one render model across frontends | `core-vm` and `render` (no Android APIs, no static mutable globals) |
| **Build-time version checks** | Verify compiler versions and bytecode artifacts to prevent older outputs from being mistakenly loaded by a newer engine | `Version.kt` in `core-vm` and `tools/freshness-parity` |

Specs and implementation are maintained in the following order:

> When the specs and the implementation disagree, the specs win. If the implementation proves a spec wrong, fix the spec first and the implementation second — never the other way around.

<details>
<summary>Implementation deep dive (differential testing, loading, and Mod linking)</summary>

- **Why not Java's default RNG**: Emuera's default RNG is not `java.util.Random` / `System.Random`, but SFMT19937 with period 2^19937−1. We reproduce it exactly (see `specs/rng.md`). Details like this rarely show up in general documentation — differential reading is what catches them.
- **AOT bytecode and mmap zero-parse loading**: ERB / ERH sources are compiled by `erbcc` into little-endian `.erbc` containers (i64 values, string interning, fixed `4×u32` instructions, section-table addressing). At runtime they are memory-mapped and executed directly without text parsing — the direct source of fast cold loads on Android. The loader also has `FlatPoolBudget` heap preflight, an instruction-page cache, and fused hot-path instructions (each covered by dedicated tests and negative controls in `core-vm`).
- **Linking patch containers**: a patch container embeds a complete, valid `.erbc`. At load time `ModuleLinker` / `CallRelocation` / `ExternalImportTable` perform module linking, call relocation, and external-import resolution, while `PatchCompiler` compiles patch sources into linkable modules.
- **Determinism is tested, not assumed**: `ErbcDeterminismTest` asserts byte-for-byte reproducibility. The load-order audit checks whether duplicate definitions depend on filesystem enumeration order, and fails on any non-zero audit count.
- **Three-tier state-hash regression (L3)**: the L3 harness observes the entire VM state (variables, XML, sprite pools, intern tables) exclusively through `VariableStore`'s public read/write surface, summarizes it cluster by cluster into a hash chain, and compares it against a full PC-baseline (Emuera) run. It changes zero lines of engine code: internal layout refactors leave the metric unchanged, while real semantic drift shows up in the chain values.

</details>

## Compatibility and Project Status

**Kotera is an ERA game runtime benchmarked against Emuera and currently focused on EraTW — not yet a general-purpose drop-in replacement for every Emuera behavior or every third-party ERA title.** It already has the core runtime needed to run a full ERA game, proven through real-world use in EraTW Pocket, but different games, DLCs, and third-party scripts rely on different Emuera features, and the differential audit is ongoing.

Current capability status:

| Capability | Status | Notes |
|---|---|---|
| ERB VM, variables/characters, built-ins, saves | Used in production | Daily gameplay path in EraTW Pocket; Emuera differential audit continuing |
| `erbcc` AOT compiler and mmap bytecode loading | Used in production | Determinism, artifact freshness, and fingerprint checks in place |
| Pure-JVM display list rendering and Android presentation | Used in production | `render` / `render-api` model rendered by the host's Canvas path |
| SQL sessions and database initialization | Used in production | Real SQLite via `sqlite-adapter` (bundled-jvm on desktop, AndroidX on Android) |
| wgpu rendering stack (`render-wgpu` + `crates/`) | Integrated downstream, maturing | Available in the downstream app with automatic Canvas fallback; parity tooling in `tools/wgpu-parity` |
| Himera Kotlin Mod API | Versioned contract, ecosystem maturing | Runs built-in Mod samples; in-package compilation and `himera-testing` unit tests supported; standalone external distribution tooling still evolving |
| Linkable ERB patches | Implemented, maturing | Load-time linking and relocation landed; format authority is `specs/patch-format.yaml` |
| Cross-platform port contracts `core-platform` | Skeleton stage | Interfaces defined and consumed by some downstream modules; non-Android targets (e.g. native iOS) are still early |

The following files and records also document current scope and limitations:

- **Engine profiles and corpus versions are checked separately**: target engine dialects are expressed by profile archives (see the three tables below), while corpus roots and active/retired status live in the `corpora` section of [`specs/engine-profiles.input.yaml`](specs/engine-profiles.input.yaml). The only non-retired corpus root today is `V4_981` (the `261116` snapshot); `V4_980`, `261111`, and `261017` are all marked `retired: true` reference corpora.
- **Unadapted and restricted paths are explicit**: some special scripts or DLC paths are disabled or handled by native plugins before adaptation completes. Pending-adaptation paths live in [`specs/erb-disable.list`](specs/erb-disable.list) (inactive by default, opt-in via flag); native-plugin ownership and derived disable rules live in [`specs/native-plugins.yaml`](specs/native-plugins.yaml) (such as ERB paths handled by the native AI-chat plugin). The permanent disable list `specs/erb-disable-permanent.list` currently has no active rules.
- **Versioned Mod contract discipline**: `ModApi.VERSION` (currently 37) only ever increases — never reused or rolled back — and any addition or semantic change to author-facing APIs bumps it, rejecting incompatible Mods at load time rather than failing silently.

### Engine Profiles and Capability Surfaces

Engine profiles and compatibility capabilities are governed by [`specs/engine-profiles.input.yaml`](specs/engine-profiles.input.yaml). At build time, `devtools/gen_engine_profiles.py` generates `EngineProfileData.kt` from it, containing the function tables, command tables, dialect settings, and target profiles. At runtime these configurations are read through [`EngineProfiles.kt`](core-vm/src/main/kotlin/com/kotera/port/core/proc/EngineProfiles.kt). Three targets are currently supported:

| Target `profileId` | Stamp `engine` / `version` | Corresponding PC engine line | Function and statement surface traits |
|---|---|---|---|
| `snake_4981` (default) | `snake` / `4.981` | eraTW 4.981 / Skia line | Checked against `SNAKE_*` function/command tables; declares `full_statement_coverage: true` (covers all statement enums), includes `PLAYBGM` / `STOPBGM` |
| `em_ee_1824_v22` | `em_ee` / `1824+v22+EMv18+EEv57` | EM + EE line (`1824+v22` base) | Checked against `EM_EE_*` tables; includes `PLAYBGM` / `STOPBGM`, excludes snake-specific statements |
| `v24_1824` | `v24` / `1824+v24` | Emuera 1.824 / `1824+vN` / `1.824cn` line | Checked against `V24_*` tables; **lacks** `PLAYBGM` / `STOPBGM` — out-of-profile statement heads fail audit up front |

How gating connects to runtime and compile time:

- **Runtime assembly**: the host passes `compatProfile` and `engineSurface` via `SessionIdentity` to `GameSession` (pure JVM — `core-vm` itself never reads Android resources). Downstream Android hosts conventionally write a four-field stamp into APK `assets/engine-profile.json`, such as `{"schema":1,"profile":"snake_4981","engine":"snake","version":"4.981"}`, parsed strictly by [`EngineStamp`](core-vm/src/main/kotlin/com/kotera/port/core/proc/EngineStamp.kt): **missing stamp** (`Missing`) means `LEGACY_KOTERA_4981` with **no function filter surface** (zero interference with eraTW); **malformed or inconsistent stamp** (`Malformed`) is rejected outright rather than silently falling back to defaults (preventing a misconfigured package from quietly running another engine's rules).
- **Function visibility**: [`EngineSurface`](core-vm/src/main/kotlin/com/kotera/port/core/fn/EngineSurface.kt) restricts visible built-in functions to `profile functions ∪ PORT_EXTENSIONS ∩ registered builtins`. Cut names take the exact same "undefined function" path as the original engine (compile-time undefined error, runtime `CodeEE`) without inventing a second error message.
- **Statement-head audit and compile-time filtering**: legal statement heads = commands ∪ functions ∪ `PORT_EXTENSIONS` ∪ structural codes (`__NULL__` / `SET` / `METHOD`). When an explicit `engineSurface` is present, `GameSession` scans at load time via `CompatCommandAudit` and throws `CompatProfileMismatchException` on out-of-profile statements (`snake_4981` short-circuits because it declares full coverage). At compile time, `erbcc --engine-profile <profile_id>` (shared by `scan` / `compile` / `audit`) applies statement-head filtering from the same table; without the flag there is zero filtering and output bytes are unchanged.

### Verified Engine Dialect Differences

Different Emuera branches behave differently on a few expression and variable-lookup rules. Kotera manages these differences in one place in [`RuntimeCompatibilityProfile.kt`](core-vm/src/main/kotlin/com/kotera/port/core/proc/RuntimeCompatibilityProfile.kt) rather than checking engine families at each call site. All three items are wired into the runtime, with values supplied by the generated `DIALECT` configuration:

| Runtime facet | `v24_1824` | `em_ee_1824_v22` | `snake_4981` (default) |
|---|---|---|---|
| String `>=` / `<=` (`stringCompare`) | `LEGACY_BOTH_LT` (both degrade to `<`) | `FIXED` (true `>=` / `<=`) | `FIXED` (true `>=` / `<=`) |
| `GETNUM` nickname keywords (`nicknameKeywords`) | `WITH_NICKNAME_MASTERNAME` (all four name keys resolve) | `NAME_CALLNAME_ONLY` (only `NAME`/`CALLNAME`; `NICKNAME`/`MASTERNAME` yield `-1`) | `NAME_CALLNAME_ONLY` (same as em_ee) |
| `MASTERNAME` in `RELATION` reverse map (`relationMastername`) | `INCLUDED` (`RELATION:1:"主人称呼"` resolves) | `INCLUDED` (resolves) | `EXCLUDED` (does not resolve) |

The last two facets are **not redundant**: the EM+EE line stores `MASTERNAME` in `relationDic` (so `RELATION` reverse lookup finds it), yet its `GetKeywordDictionary` has no `MASTERNAME` case (so `GETNUM(MASTERNAME, …)` still returns `-1`).

- **C# fork anchors** (relative to each upstream engine tree root): string comparison at v24 `GameData/Expression/OperatorMethod.cs:487`/`:518`, em same-method file `Runtime/Script/Statements/Expression/OperatorMethod.cs:478`/`:509`, and snake same path `:547`/`:578`; `GETNUM` keyword table at v24 `GameData/ConstantData.cs:874-878`, em `ConstantData.cs:1075-1080`, snake `ConstantData.cs:1454-1459`; `RELATION` reverse-map construction at v24 `ConstantData.cs:634-641`, em `ConstantData.cs:705-712`, snake `ConstantData.cs:858-863`.
- **Differential run evidence**: all three were verified by running the original PC engines and comparing `SAVETEXT` outputs (2026-11-10 differential runs; results recorded in `dialect.*.evidence` of `specs/engine-profiles.input.yaml`), and pinned by targeted tests such as `StrCompareDialectTest` and `EngineProfileDataTest`.

### Common Runtime Behavior and Known Limits

Beyond the dialect differences above, `RuntimeCompatibilityProfile` also records runtime behaviors shared across profiles. The enum values describe the current implementation status and do not imply that every capability is implemented; unsupported parts are listed explicitly in the table:

| Area (facet) | Current policy | Meaning and boundaries |
|---|---|---|
| Identifier folding (`identifierFolding`) | `ORDINAL_IGNORE_CASE` | Matches upstream `StringComparer.OrdinalIgnoreCase` (`Config.cs:33`); implemented as trim + uppercase on the port side. CSV keyword case-sensitivity is a data-layer rule, separate from this |
| Function name resolution (`functionResolution`) | `LEGACY_LAST_WINS` for engine profiles; `MODERN` available | All three engine targets use last-wins registration. `MODERN` (unique symbols unless explicitly overridden) is opted into by callers via `RuntimeCompatibilityProfile.modern(...)` or `ResolverPolicy` passed to `ModuleLinker.link` |
| Event dispatch order (`eventRegistration`) | `FOUR_BUCKET` | Fixed four-bucket order `ONLY → PRI → NORMAL → LATER`, link order within a bucket (`LabelDictionary.cs:90-105`); the player-editable `CompatiCallEvent` is a Config key, not a profile facet |
| Save loading / script reload (`saveLoad` / `reload`) | `RESET_THEN_PARSE` / `RE_REGISTER` | Loading resets defaults before parsing character blocks (`VariableEvaluator.cs:2626-2627`); `ReloadErb` re-registers into the existing label dictionary, allowing winners to change (`Process.cs:350-358`) |
| Corpus version label (`corpusVersion`) | `V4_981` / `V4_980` | `LEGACY_KOTERA_4981` and `LEGACY_KOTERA_4980` are currently **field-for-field identical except `corpusVersion`** — no hidden version-branching code paths |
| Lazy loading (`lazyLoading`) | `EAGER_ONLY` (`UseLazyLoading` not implemented) | **Upstream lazy script loading is not yet implemented**; scripts are loaded eagerly (only a config key exists in the repo, with no consumer code — see `RuntimeCompatibilityProfile.kt:60-67`) |
| Capability query surface `capabilities` (schema v2) | Read-only queries ready; consumption gating not wired | Query APIs such as `EngineProfiles.capabilitiesOf` for `LOCALF`/`ARGF`/`RESULTF` reservations and `LOCALFSIZE` syntax support exist, but **the compiler and runtime do not yet accept/reject based on them** (`EngineProfiles.kt:120-124`, `EngineProfileCapabilityTest.kt:27-31`) |

### Downstream Verification Matrix (EraPorter)

In addition to this repository's own tests, the downstream packaging project [EraPorter](https://github.com/Poboking/EraPorter) (based on a frozen `eratw-pocket` fork and integrating Kotera as a submodule) has also tested a number of third-party ERA games. The table below is compiled from its `ports/<id>/compat.yaml`, `batch/games.tsv`, and `MANIFEST.tsv`. The data corresponds to EraPorter commit `7b64a2c` and Kotera submodule `1543e29`, as of 2026-12-13:

| Port (game) | Engine profile (shipped stamp) | Degraded allowlist entries | Corpus patches | ERB/ERH overlays | Recorded status |
|---|---|---:|---:|---|---|
| `akumamaid` (eraAkumaMaid) | `v24_1824` | 11 | 0 | 1 (`COMPAT_TR.ERB`) | `MANIFEST.tsv` PASS |
| `eraav` (eraAV) | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eraawt` (eraAWT) | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erafgok` (eraFGOK) | `v24_1824` | 4 | 0 | 1 (`VARIABLE_DAILY.ERH`) | `MANIFEST.tsv` PASS |
| `erafl` (eraFL) | `em_ee_1824_v22` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erainschool` (eraInSchool) | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erakancolle` (eraKanColle) | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eramaouex` (eraMaouEx) | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eramegaten` (eraMegaten) | `em_ee_1824_v22` | 5 | 1 | — | `MANIFEST.tsv` PASS |
| `eraocg2` (eraOCG2) | `em_ee_1824_v22` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eraqueenaplus` (eraQueenA+ extended) | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erasqc` (eraSQC) | `em_ee_1824_v22` | 11 | 0 | — | `MANIFEST.tsv` PASS |
| `eratk` (eratk modded) | `em_ee_1824_v22` | 0 | 1 | — | `MANIFEST.tsv` PASS |
| `eratohoreverse` (eratohoReverse) | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eratohoreverse-r9a` (eratohoReverse R9A) | `em_ee_1824_v22` | 0 | 0 | — | `games.tsv` PASS (not in `MANIFEST.tsv`) |
| `eratohoymaem` (eratohoYMAEM) | `em_ee_1824_v22` | 0 | 8 | — | `MANIFEST.tsv` PASS |
| `eratwmaou` (eratw Maou mod) | `snake_4981` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eratwt4` (eratw 4.980 extended) | `snake_4981` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `rorona` (Rorona) | `em_ee_1824_v22` | 0 | 1 | — | `MANIFEST.tsv` PASS |

A few conventions should be stated up front when reading this downstream test record:

- **Counting scope**: EraPorter's root `MANIFEST.tsv` lists the **18 released packages** whose APKs exist in the packager's `out/` (profile split `v24_1824` 9 / `em_ee_1824_v22` 7 / `snake_4981` 2). `batch/games.tsv` and `ports/` already register **19 entries** (adding `eratohoreverse-r9a`, making the split `9 / 8 / 2`), all marked `PASS`.
- **Zero-shim rate**: **12 of the 19 ports** (**11 of the 18 released**) build and run with **zero degraded slices, zero patches, and zero ERB overlays** — just the right engine profile and the runtime itself.
- **Most of the 31 degraded slices are code the original engine also rejects**: 4 games account for 31 degraded entries (`akumamaid` 11, `erasqc` 11, `erafgok` 4, `eramegaten` 5). Of those, 26 sit in hidden debug code (`#DIMS VARS` colliding with the debug command in `SYSTEM_DEBUG.ERB`, and `@CSTR_DEBUG` placing strings inside `{}` in `DEBUG.ERB`), which stock Emuera likewise rejects (`IdentifierDictionary.cs:389-394`, `StrForm.cs:310-315`); the remaining 5 are `eramegaten`'s `ArgSubscriptOnlyConst` cases (rejected by all four upstream trees). Degraded functions become "throw on entry" stubs with the original error rather than silently returning fake values, and normal gameplay paths do not hit them. The 11 corpus patches are spread across 4 games (`eratohoymaem` 8, `eramegaten` 1, `eratk` 1, `rorona` 1) and mostly fix typos in the corpus. One exception is `eramegaten`'s patch for a label starting with `@` followed by a space — accepted by the original lexer, missed by Kotera's label prescan; the patch's `reason` records a `TODO(verify)` so it can be retired once fixed in the engine prescan. The two ERB/ERH overlays are `akumamaid` reimplementing a third-party native function `TR_NAME` in pure ERB and `erafgok` supplying one missing shared constant declaration.
- **Verification scope and snapshot boundary**: per EraPorter's README, all 18 released packages pass **first-event smoke tests on an Android emulator** (AVD `eratw_api34`, x86_64 + `libndk_translation`: installs, cold-starts, reaches gameplay, advances, no script red text, no FATAL in the tested process) plus desktop `vmdbg` checks. **Physical device differences are not yet covered**, and smoke tests do not prove bug-free full playthroughs. These numbers come from a pinned downstream snapshot — they are a verified baseline, not a blanket guarantee for arbitrary games or future revisions.

Compatibility gaps and known limits are updated as differential work proceeds. Check [`specs/`](specs/) or open a discussion in [Issues](https://github.com/Poboking/Kotera/issues).

## Contributing

Contributions are welcome — whether fixing a bug, improving a tool, or writing a Mod example. You can help by: For detailed conventions and local test rules, see [CONTRIBUTING.md](CONTRIBUTING.md).

- Opening an [Issue](https://github.com/Poboking/Kotera/issues) for compatibility gaps, bugs, or feature suggestions;
- Submitting a [Pull Request](https://github.com/Poboking/Kotera/pulls) for the engine, toolchain, tests, or docs;
- Expanding semantic specs and Emuera `file:line` evidence under `specs/`;
- Exploring new host integrations and Mods built on the Himera API.

Changes to game semantics carry one prerequisite: **write the evidence down in `specs/` first (with Emuera source `file:line` citations), then change the implementation.** If you merely suspect a behavior difference and are not sure of the correct semantics, you do not need to draft a spec — just open an Issue to discuss it. When reporting compatibility issues, please try to include:

1. A minimal ERB repro script or trigger snippet;
2. The actual behavior in PC Emuera;
3. The actual behavior and difference in Kotera;
4. Relevant error logs or environment details.

Before submitting code, run targeted tests for the modules you touched (e.g. `./gradlew :core-vm:test --tests "*RelevantTest*"` and `./gradlew detekt`, whose incremental gate only flags changed lines). For changes tied to Emuera parity, referencing the relevant spec section in the commit message is appreciated.

Please do not post vulnerability details publicly — report them privately as described in [SECURITY.md](SECURITY.md). This repository has no automated triage or review bot; issues and pull requests are read manually, and contribution/help guidelines are in [CONTRIBUTING.md](CONTRIBUTING.md).

## Game Data and Copyright

Kotera does **not** contain or distribute any ERA game data or third-party game assets — including scripts, images, audio, saves, or configuration files.

The `GOLDEN_*.ERB` files, replay traces, and parity data under `fixtures/` are test fixtures written by this project and contain no game text. Running a full game or executing corpus-dependent tests requires you to supply your own legally obtained game data via environment variables or command-line arguments.

See [NOTICE.md](NOTICE.md) for Emuera attribution and modification statements.

## Acknowledgments

This project stands on work the era community has accumulated over the years.

- **MinorShift** and **妊）|дﾟ)の中の人**: authors of Emuera — every compatibility judgment in this engine defers to their work.
- **まだ名前は無い人**: the modifier/creator credited in eraThe World (eraTW)'s `GameBase.csv`, along with everyone who has written eraTW dialogues, events, data, and documentation.
- **Era community creators and tool maintainers**: thank you to all script authors, content creators, and tool developers.
- **All testers and contributors**: thank you to everyone who uses, tests, reports issues, and helps improve the project.

These acknowledgments do not alter the copyright or license terms of any third-party material; when using or redistributing such material, defer to the files that accompany it.

## License

Code in this repository is licensed under the [MIT License](LICENSE). Third-party resources such as bundled fonts are covered by their own open-source licenses — see the bundled fonts section of [NOTICE.md](NOTICE.md).
