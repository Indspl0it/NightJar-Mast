---
title: Probe this phone
description: The read-only probe that finds what a phone supports and drafts a device profile, from the app, the phone shell or a PC.
---

**Probe this phone** reads the modem surface of a phone and drafts a device profile, the first step to support a new
phone in NightJar Mast. It never writes to the modem, NV items or EFS. The draft feeds the profile work on
[Add a phone](/NightJar-Mast/dev/add-phone/).

| Place | Start | Over-the-air sample |
|---|---|---|
| App | **Research**, then **Probe this phone** | Skipped |
| Phone shell | `nightjar-mast-probe` as root | With `--ota-seconds`, while the bridge is stopped |
| PC | `nightjar-probe.jar` over adb, which starts the app's probe | Skipped |

## In the app

1. Open **Research**, then **Probe this phone**.
2. Tap **Start the probe**. **Stop the probe** ends a run.
3. Read the capabilities, then the **Draft profile** and its **Checks**.
4. Tap **Save to a file** or **Share**.

| Part | Items | Values |
|---|---|---|
| Steps | **QRTR service map**, **DIAG access**, **Encryption of over-the-air logs**, **IRadio version**, **EFS file tree**, **OEM radio interface** | **Found**, **Missing** or **Unanswered** |
| Capabilities | **QMI console**, **Raw modem log**, **Modem build number**, **Readable over-the-air messages**, **Modem file read** | **Yes** or **No**, with a reason |

Inside the bridge, one probe runs at a time, with a limit of 60 seconds by default and 600 seconds at most. It leaves
the log mask alone and skips the over-the-air sample, so the plaintext flag stays "not known". The checks fail a draft
that has NV write rules, lacks a phone model, or lacks a capability.

## Phone shell

The APK carries the probe as `lib/<abi>/libnjprobe.so`. Run it as root under the name `nightjar-mast-probe`:

```sh
nightjar-mast-probe --out <file> [--ota-seconds <0..600>] [--no-modem]
```

It writes the JSON report with mode 0600. `--ota-seconds` samples over-the-air logs through one `diag_mdlog` session
and counts encrypted and plain frames. The sample is refused while the bridge runs, so stop the bridge first. Exit
codes: 0 written, 1 write failed, 2 bad arguments, 3 stopped by a signal.

## PC

Build the PC tool with the `probeCliJar` task of `dal/registry`:

```sh
java -jar nightjar-probe.jar --out <draft.json> [--serial <id>] [--timeout <s>]
```

It starts the app's probe over adb, pulls the draft, and lints it. The full evidence goes to `<file>.probe.json`. The
default wait is 180 seconds, and exit code 1 means lint errors.

## Draft

The draft uses the key names of the device profile schema. Required fields that no probe can know, such as the modem
database and the mask sets, are left out. Fields with a safe empty value, such as the writable NV list, are present
and empty. The `unprobed` list names both kinds, so the linter fails until a person fills them.

The EFS walk lists the folders that the chipset file marks as do-not-open, such as RF calibration, and never opens
them. The report holds the modem build and the device model, so check it before you share it.

The probe crate can't reach the guarded writer, and `bridge/ci/probe-deps-check.sh` fails the build if it could. The
only command it can start is the fixed `diag_mdlog` logger command.
