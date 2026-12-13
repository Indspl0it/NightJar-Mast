---
title: Compatibility
description: The device profiles of NightJar Mast on main, what each support level gives, the data-source tiers, install levels and how to report a phone.
---

NightJar Mast describes each phone with a device profile, a JSON data file. The profile names the chipset
backend, the modem log transport and map, the NV items the bridge writer may change, and the OEM extension. A phone
without its own profile falls back to the generic profile of its chipset family, or to `generic-aosp`.

## Profiles on main, December 2026

| Profile | Backend and modem data | NV writes |
|---|---|---|
| `oneplus13-cph2649` (reference) | Qualcomm, DIAG over QRTR | 14 verified items |
| `generic-qualcomm` | Qualcomm, DIAG over QRTR | None |
| `generic-mediatek` | Android radio data only | None |
| `generic-shannon` | Android radio data only | None |
| `generic-aosp` | Android radio data only | None |

The reference profile adds the Oplus OEM extension. Its modem logs radio messages encrypted, and its modem doesn't
support **Require encryption** or the switch for radio security notices.

`generic-qualcomm` reads the modem through DIAG with the F3 map of its build family. It makes no NV write, because no
item is verified on an unknown phone. The Shannon family covers Exynos phones, and Google Tensor phones map to it too,
unverified on a device. The MediaTek and Samsung backends are extension slots on `main`. They advertise no capability
and send no event, so those phones run on the `aosp` backend.

## Capabilities by profile

Every profile reads tower, signal and network type from Android, and applies Protect changes through Android settings.
Every profile also gets the Android radio security notices through the LSPosed hook, on phones that have them.

The Qualcomm profiles add the modem log checks, captures, the live log and the modem partition backup. Only the
reference profile adds NV hardening and OEM signals. The **Evidence pack** export needs plain radio messages in the
modem log, so it works only on a generic Qualcomm phone that logs them.

## Data-source tiers

At first run, Mast probes the phone and assigns a tier. The tier decides which checks can run.

| Tier | Condition |
|---|---|
| T1 | Root, diagnostic port, encrypted logs, reference profile |
| T2 | Root, diagnostic port, plain radio messages |
| T3 | Root, diagnostic port, no reference profile |
| T4 | Android radio security notices work |
| T5 | Public Android interfaces only |

A probe check counts only when its result is supported. An unknown or partial result never raises the tier.

## Install levels

- **L1:** the app with root.
- **L2:** L1 plus the boot module, so the bridge starts at boot and the two firewall chains persist.
- **L3:** L2 plus the LSPosed module, which adds telephony events from inside `com.android.phone`.

Some detectors need L3. The modem's fake 2G tower report, for example, arrives only through the radio hook.

Some OEM builds freeze background apps while the screen is off. On OxygenOS the OEM app freezer then pauses NightJar,
and monitoring stops while the phone is locked. With root, NightJar sets its own row in the OEM battery settings at
app start, and sets it again after a pause. At L3, an LSPosed hook in the system server also keeps NightJar out of the
freezer. The hook takes effect after a phone restart. Without the hook, the Monitoring screen states the limit, counts
the pauses since app start and opens the Android app details page of NightJar. There, the OEM setting **Allow
background activity** can be checked by hand. The Android battery setting **Unrestricted** does not stop the freezer. The
device profile names the freezer, so a phone without one shows no limit.

## Report a phone

1. Install Mast and complete the first run.
2. Open Research, then **Probe this phone**, and share the report.
3. Open an issue with the device report template on [GitHub](https://github.com/Indspl0it/NightJar-Mast/issues).

Give the phone model, the Android build, the chipset and the install level, and remove every real identifier first. To
write the profile yourself, see [add a phone](/NightJar-Mast/dev/add-phone/).
