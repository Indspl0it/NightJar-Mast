---
title: Release
description: The NightJar Mast version, the tag-driven release workflow and its checks, the release files and offline APK signing.
---

A NightJar Mast release starts with a version tag on `main`. The `release` workflow builds and checks everything, then
leaves a draft release with an unsigned APK. The maintainer signs the APK offline and publishes the draft by hand. CI
never holds the APK key and never publishes.

```mermaid
flowchart LR
    T[Version tag on main] --> C[Tag and secret checks]
    C --> B[Unsigned APK build]
    B --> R[Second build, SHA-256 compare]
    R --> M[Boot module zip]
    M --> D[Draft release]
    D --> S[Offline APK signing]
    S --> P[Manual publish]
```

## Version

`gradle.properties` holds one version for the app and the boot module:

```properties
nightjar.versionName=0.5.1
nightjar.versionCode=2
```

Raise `nightjar.versionCode` for every release. The tag `vX.Y.Z` must equal `nightjar.versionName`.

## Workflow

A tag that starts with `v` starts the workflow. Each step stops the release when it fails.

1. Check that the tag has the form `vMAJOR.MINOR.PATCH`, with an optional suffix such as `-rc.1`.
2. Check that the tagged commit is on `main` and that the tag has no release yet.
3. Check that no APK signing value is set.
4. Run the release helper tests.
5. Fix the build time to the commit time with `SOURCE_DATE_EPOCH`.
6. Build the unsigned release APK.
7. Check that the APK holds no stub class, is unsigned, and has the tag version as its `versionName`.
8. Build the APK again with `verifyReproducible` and compare the SHA-256.
9. Build the release boot module zip with the same bridge as the APK.
10. Write and check `SHA256SUMS`, then create the draft.

A tag with a suffix makes a pre-release. If a step fails after the draft exists, the workflow deletes the draft and
keeps the tag.

If a release for the tag exists when the workflow starts, the workflow checks the tag, makes no draft and passes.
This is the case when the maintainer creates the tag and the release with the signed APK in one step.

## Release files

| File | Content |
|---|---|
| `app-release-unsigned.apk` | The unsigned release APK |
| `nightjar-mast-boot-module.zip` | The boot module for Magisk, KernelSU or APatch |
| `SHA256SUMS` | The SHA-256 of each file, checked with `sha256sum --check SHA256SUMS` |

The release notes give the tag, the commit and the build time.

## Bundled data

The bundled data files, such as the device profiles, have no signature of their own. The APK signature protects them.
Downloaded files keep their SHA-256 check.

## APK signing

The maintainer runs `./gradlew signRelease` on their own computer. The task reads `NJ_KEYSTORE`, `NJ_KEY_ALIAS`,
`NJ_KEYSTORE_PASSWORD` and `NJ_KEY_PASSWORD` from the environment or `local.properties`. It signs with APK Signature
Scheme v2 and v3 through `apksigner`, checks the signer against the pinned certificate and adds the signed APK to
`SHA256SUMS`. Passwords reach `apksigner` through its environment, never its arguments.

The release key is the NightJar suite key, which also signs NightJar Postmark. Its certificate SHA-256:

```text
BA:4C:89:90:1C:27:D3:FB:D6:B1:24:84:2E:B8:0C:BA:A3:E8:D3:AB:E5:F2:A3:B0:69:25:AC:47:8F:1B:13:8A
```

`apksigner verify --print-certs <signed APK file>` prints the signer of a downloaded APK, and its SHA-256 digest must
match this value.
