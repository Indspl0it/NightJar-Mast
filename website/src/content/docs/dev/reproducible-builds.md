---
title: Reproducible builds
description: Rebuild a NightJar Mast release APK from a clean checkout, compare it by SHA-256, and the inputs, checks and signing keys involved.
---

Two builds of the same NightJar Mast commit give the same unsigned release APK, byte for byte. The build uses only the
files in the repository, and signing keys come from environment variables, never from git. CI proves it on every
release, and you can prove it on your own computer.

## Verify a release

1. Clone the repository and check out the release tag:

   ```sh
   git clone https://github.com/Indspl0it/NightJar-Mast.git
   cd NightJar-Mast
   git checkout v<version>
   ```

2. Build the release APK with `python build.py --release`. The tools are on the
   [building](/NightJar-Mast/dev/building/) page.
3. Hash the result:

   ```sh
   sha256sum app/build/outputs/apk/release/app-release-unsigned.apk
   ```

4. Compare the hash with the `app-release-unsigned.apk` line of `SHA256SUMS` in the release.
5. Check the signed APK with `apksigner verify --print-certs`. It differs from the unsigned APK only by its signing
   block, and its certificate SHA-256 is on the [release](/NightJar-Mast/dev/release/) page.

A release build signs the bundled data files with the release data key. Each file gets a `.sig`, and the APK carries
`assets/security/data-signing.pub`. A build without `NJ_DATA_SIGNING_KEY` leaves those files out and warns, so its
SHA-256 differs. Compare the ZIP entries in that case, because every entry both APKs hold must match.

## Fixed inputs

- `SOURCE_DATE_EPOCH` fixes the build time, and defaults to the commit time of `HEAD`.
- Every jar, zip and AAR has no file timestamps and a fixed entry order.
- The APK holds no version control information and no dependency metadata.
- The version catalog holds exact versions only. The bridge pins its Rust toolchain, `Cargo.lock` and the release NDK.

## Local checks

| Check | Builds | Result |
|---|---|---|
| `./gradlew verifyReproducible` | The release APK twice, in separate output folders with separate project caches | A difference fails the task and names the first archive entries that differ |
| `python quality/host/repro/run.py --ref <commit>` | Two fresh exports of the commit, each with its own Gradle user home | `<out>/report.txt` and `<out>/report.json`. Exit code 0 identical, 1 different, 2 check failed to start. |
| `bridge/ci/repro-check.sh` | The bridge twice for both Android targets, in the checkout and in a fresh clone | Two clean bridge builds to compare |

The two builds of `run.py` differ on purpose in source path, time zone, locale and umask, and share one
`SOURCE_DATE_EPOCH`. The report includes diffoscope output when diffoscope is installed. CI runs all three checks
each week, and the release workflow runs `verifyReproducible` before the draft.

## Signing keys

| Variable | Holds |
|---|---|
| `NJ_KEYSTORE` | Path of the offline keystore |
| `NJ_KEY_ALIAS` | Key alias in that keystore |
| `NJ_KEYSTORE_PASSWORD` | Keystore password |
| `NJ_KEY_PASSWORD` | Key password |
| `NJ_DATA_SIGNING_KEY` | Ed25519 key for bundled data files |

The four APK values may also come from `local.properties`. Only their names ever reach a log. The release workflow
fails if any APK value is set in CI, because the APK key stays offline.

A debug build signs data files with a debug key that each checkout generates once. Debug APKs therefore differ between
checkouts, so compare release builds only.
