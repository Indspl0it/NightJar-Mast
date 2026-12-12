---
title: Building
description: Build NightJar Mast from source with build.py, the pinned toolchain, the Gradle aggregate checks, the bridge checks, CI and the website.
---

NightJar Mast is one Gradle build plus the Rust workspace in `bridge/`. Gradle drives cargo, so one command builds the
app and the root bridge for each target ABI. `build.py` at the repository root wraps that command and checks the
toolchain first.

## Toolchain

| Tool | Version |
|---|---|
| JDK | 17 or later |
| Android SDK | Compile SDK 37.1, build tools 37.0.0 |
| Android NDK | 30.0.16248370 for release builds |
| Rust | 1.99.1 through rustup |
| Python | 3, standard library only |
| Gradle | 9.9.2 through the wrapper |

The app has minimum SDK 34 and target SDK 37. `bridge/rust-toolchain.toml` pins Rust with `rustfmt`, `clippy` and the
targets `aarch64-linux-android` and `x86_64-linux-android`. A debug build accepts any installed NDK.

`gradle/libs.versions.toml` holds exact versions only, and `verifyVersionCatalog` fails on a range or a dynamic
version. `build.py` finds the SDK through `ANDROID_HOME`, `ANDROID_SDK_ROOT`, `sdk.dir` in `local.properties` or the
default Android Studio location.

## build.py

```sh
python build.py
```

```mermaid
flowchart LR
    T[Tool checks] --> R[Pinned Rust toolchain]
    R --> F[cargo fetch --locked]
    F --> G[Gradle build]
    G --> C[Offline cargo per ABI]
    C --> A[APK]
```

The script installs the Rust toolchain on first use and fetches the crates once. The plain command writes a debug
APK to `app/build/outputs/apk/debug/`.

| Option | Effect |
|---|---|
| `--release` | Builds the release APK, always unsigned. [Release](/NightJar-Mast/dev/release/) covers signing. |
| `--test` | Adds the JVM unit tests and `cargo test` |
| `--abis arm64-v8a,x86_64` | Sets the bridge ABIs. The default is `arm64-v8a`. |
| `--jobs 4` | Caps Gradle workers and cargo jobs at 4 |
| `--low-memory` | For 8 to 16 GB of RAM: one Gradle worker, a 2 GB heap and two cargo jobs |

The bridge tests open Linux sockets, so `--test` runs them only on a Linux host such as CI or WSL. Elsewhere the script
reports that they didn't run.

## Build settings

| Gradle property | Effect |
|---|---|
| `nightjar.versionName`, `nightjar.versionCode` | The version of the app and the boot module, in `gradle.properties`. The version name is `0.5.1`. |
| `nightjar.bridge.abis` | The bridge ABIs in the APK. The default is `arm64-v8a`. |
| `nightjar.debugDbEncryption` | `true` encrypts the database of a debug build. The default is a plain SQLite file. |

A release build always encrypts the database. Mast moves a database file of the other mode aside at the next
start and keeps it.

## Gradle checks

`./gradlew check` runs the unit tests, Android Lint with the NightJar rules and the other checks of every module. The
aggregate tasks split it up:

| Task | Check |
|---|---|
| `nightjarUnit` | The unit tests of every module |
| `nightjarLint` | Android Lint with the custom rules |
| `checkModuleDependencies` | The allowed dependencies between modules |
| `nightjarStaticChecks` | ktlint |
| `nightjarReplay` | Every replay fixture through detection and correlation |
| `nightjarScreenshot` | The Roborazzi screenshots of every UI module. Run it on your own computer. CI does not run it. |
| `nightjarProfileLint` | Every device profile against its JSON Schema |

The custom lint rules reject network code outside `net/downloader` and colour literals outside the design module. They
also reject command execution outside the bridge starter, modem socket access outside the backends, and log calls that
bypass the redacting logger.

## Bridge checks

Run these from `bridge/`:

```sh
cargo fmt --check
cargo clippy --locked --workspace --all-targets -- -D warnings
cargo test --locked --workspace
cargo deny --locked check
cargo +nightly fuzz run <target> -- -max_total_time=60
```

Each decoder of modem data has a cargo-fuzz target. `quality/fuzz-corpus/TARGETS.txt` lists the required targets, and a
unit test fails when one is missing. A release build fails while a crash input waits in an `open/` folder.

## CI

| Workflow | Work |
|---|---|
| `android` | Debug and release builds, unit tests, lint, static checks, replay, profile lint, build logic and boot module tests |
| `rust` | Format, clippy, tests, `cargo deny`, an Android cross build with clippy for the `aarch64-linux-android` target, and the fuzz smoke test |
| `proto` | `buf lint` on the protobuf contract, plus a breaking-change check on pull requests |
| `contract-guard` | The label `contract-change` for frozen paths, and a commit scan for requirement IDs and internal Markdown |
| `nightly` | An hour of fuzzing for each target, the full replay, performance and the reproducible build checks |
| `release` | The draft release from a version tag |

## Website

The website lives in `website/` and needs Node.js 22 or newer.

```sh
npm ci
npm run build
```

The build fails on a broken internal link. Before a docs change, run `prose_check.py`, `label_check.py` and
`privacy_scan.py` from `website/scripts/`. They enforce the writing rules, match each bold label against the app
strings and scan for identifiers.
