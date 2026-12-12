---
title: Requirements
description: NightJar Mast needs Android 14 or later, root through Magisk, KernelSU or APatch, and an arm64 phone. A Qualcomm modem enables the modem checks. The boot module and the LSPosed module are optional.
---

## Required

1. Android 14 or later. The app sets `minSdk` 34.
2. Root through Magisk, KernelSU or APatch. The app starts the Rust bridge with `su`, and the first run keeps
   **Continue** off until the root manager grants access.
3. An arm64-v8a phone. The release APK carries the bridge for arm64-v8a only. Build with
   `python build.py --abis arm64-v8a,x86_64` to add an x86_64 bridge.

Mast runs on any chipset, but only a Qualcomm modem gives the modem log checks.

## Chipset support

| Phone | Device profile | Modem data | What runs |
|---|---|---|---|
| OnePlus 13 (CPH2649) | `oneplus13-cph2649`, the reference profile | DIAG and QMI over QRTR | All checks, NV hardening, Oplus OEM signals |
| Other Qualcomm phones | `generic-qualcomm` | DIAG and QMI over QRTR | Modem log checks, captures, the live log, modem backup |
| MediaTek, Samsung Exynos, Google Tensor (unverified) | `generic-mediatek`, `generic-shannon` | None | Android telephony checks and Protect changes through Android |
| Any other phone | `generic-aosp` | None | Android telephony checks and Protect changes through Android |

Mast matches the phone to a profile by manufacturer, model and build fingerprint. An unlisted phone gets the generic
profile of its SoC manufacturer, so an unlisted Qualcomm phone gets `generic-qualcomm`. That profile reads the modem log, but makes no NV write, because no NV item is verified on an
unknown phone. A check that needs data the phone lacks shows NA.

The OnePlus 13 modem encrypts its radio messages in the log and lacks the null-cipher switch, so
**Require encryption** is unavailable there. The Access step of the first run reports the result as
"Full protection available", "Partial protection" or "Basic protection".
[Compatibility](/NightJar-Mast/help/compatibility/) lists the probe tiers behind each headline.

## Boot module

The boot module is a zip for Magisk, KernelSU or APatch. Install it from the device check of the first run, or by
hand in the root manager. Then restart the phone. It adds:

- The bridge start at boot. Without the module, the app starts the bridge after the first unlock.
- A privileged app copy of Mast. Android then grants `MODIFY_PHONE_STATE`, `READ_PRIVILEGED_PHONE_STATE` and
  `READ_PRECISE_PHONE_STATE`.
- The `njmast_out` and `njmast_tel` iptables chains that the telemetry firewall writes to.
- Bind mounts of GNSS configuration files for the location privacy features.
- An action button in the root manager that runs **Restore everything** without the app.

## LSPosed module

The LSPosed module ships inside the APK. It needs LSPosed with Xposed API 93 or later. In LSPosed, enable NightJar
and tick System Framework and Phone services, then restart the phone. [Install](/NightJar-Mast/install/#lsposed-module)
lists the optional scope entries for eSIM and OEM services.

The module reads telephony events inside `com.android.phone`. It adds **Unknown RIL caller**, which names apps that
call the radio interface, and **Confirm eSIM changes**. It also delivers the Android radio security notices on
phones that send them. Without the module, those checks show NA.

## Permissions

- `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`: place rules, the map and the GPS fix of each recorded tower.
- `ACCESS_BACKGROUND_LOCATION`: place rules while the app is closed.
- `READ_PHONE_STATE`: call state, call forwarding and the subscription of each SIM.
- `POST_NOTIFICATIONS`: alerts and the ongoing monitoring notice.
- `FOREGROUND_SERVICE_SPECIAL_USE`: the monitoring service and the phone probe.
- `FOREGROUND_SERVICE_DATA_SYNC`: replay of recorded events and map tile downloads.
- `RECEIVE_BOOT_COMPLETED`: monitoring after the first unlock.
- `QUERY_ALL_PACKAGES`: the UIDs of the apps that the telemetry firewall blocks.
- `ACCESS_NETWORK_STATE`: Wi-Fi rules and the connection state of the map.
- `INTERNET`: map tiles from `tiles.openfreemap.org`. Only the `net/downloader` module declares it.
- `READ_PRECISE_PHONE_STATE`, `READ_PRIVILEGED_PHONE_STATE`: IMS registration, allowed network types, tower and SIM
  identity. Android grants these to a privileged app only, so they need the boot module.
