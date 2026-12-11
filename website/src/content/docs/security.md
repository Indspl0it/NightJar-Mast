---
title: Security policy
description: Report a NightJar Mast vulnerability in private through GitHub, the scope of the policy, and the security properties the code commits to.
---

NightJar Mast runs a root process that parses untrusted modem data, so its security bugs matter more than most apps'.
Report them in private, and give enough detail to reproduce the problem on a test phone.

## Report a vulnerability

Use the private vulnerability reporting of GitHub on the
[NightJar Mast repository](https://github.com/Indspl0it/NightJar-Mast/security/advisories/new), never a public issue.
Include:

- the NightJar Mast version from **Settings** > **About NightJar**,
- the phone model and build fingerprint, from `adb shell getprop ro.build.fingerprint`,
- the root manager and, if used, the LSPosed version,
- the impact, and what an attacker needs: a radio signal, an installed app or physical access,
- a minimal reproduction, if you have one.

Use synthetic values only, such as the test network `001-01` and IMSI `001010000000001`.

## Scope

In scope:

- the root bridge in `bridge/`: its modem decoders, its IPC socket and its writer,
- the app in `app/`, `core/`, `ui/`, `backend/` and `oem/`, with its exported components and notification actions,
- the downloader in `net/downloader/` and its request checks,
- the boot module in `module/` and the LSPosed hook in `hook/`,
- the release workflow and data file signing.

Out of scope:

- the modem firmware and the Android telephony stack, which go to the OEM or to Google,
- the mobile network itself,
- findings that need a modified APK or a debug build,
- missing hardening without a shown impact.

## Security properties

The [architecture](/NightJar-Mast/internals/architecture/) describes each trust boundary. A report that breaks one of
these properties is in scope:

- The bridge parses modem data without panics, checks every length against a hard cap, and fuzzes each decoder.
- The bridge opens no network socket and runs no command that a caller supplies.
- The bridge accepts one peer, the app UID with the pinned signing certificate.
- The bridge never writes the IMEI, in any mode.
- Every persistent radio write goes through the bridge writer and the change journal, with a read-back check.
- Only `net/downloader` makes requests, as HTTPS GET to the allow-listed map tile host behind a leak scanner.
- A release build always encrypts the history store with a Keystore-wrapped key, and Android backup is off.
- Mast deletes only its own named Keystore keys and never enumerates the Keystore.
- Logs mask identifiers, and exports hide this phone's identifiers by default.
- CI never holds the APK key, and the release APK is reproducible.
