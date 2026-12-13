---
title: Changelog
description: The changes in each NightJar Mast release.
---

## v0.5.2

### Added

- The bridge reads the neighbour lists that LTE and 2G towers broadcast, on phones that log these messages in plain
  form. The checks "Tower with no neighbours" and the legacy priority check get data from them. On 5G the messages
  stay encrypted.
- A device profile states for each network type if the modem logs are plain or encrypted.

### Changed

- "Tower with no neighbours" counts neighbours of other network types. A tower is reported only when it lists no
  neighbour of any type. The area code reason is removed.

### Fixed

- A tower row far down the map list opens its card in view.
- A time range that ends on a later day names the day at both ends.
- The signal charts hold the last reading while the phone reports no change, such as with the screen off. Only a
  time with no service or no monitoring is shown as empty.
- The root bridge starts in less than one second with a full event store. The app no longer shows it as stopped
  after an app update.
- "Hide SIM ID from location servers" is applied when you set it to on. The value of the switch was not a value
  of the action.
- A revert to a state that NightJar can read but cannot write puts back the free state and closes. It no longer
  stays as failed with a read-back error.
- "Tower with no neighbours" reports only the serving tower that Android reports. The blocks of a neighbour tower
  never count. On 2G the SI2 chain joins the serving tower through the SI3 of that tower from the same camp. The
  SI3 of a neighbour tower changes nothing. The check runs again when Android reports the serving tower after the
  blocks.

## v0.5.1

### Changed

- All screens, alerts and notifications use the word tower. The alert category Cells is now Towers.
- Bundled device profiles load without a separate data signature. The APK signature protects them. A release holds
  the APK, the boot module zip and `SHA256SUMS`.
- The release APK is smaller: R8 shrinks it and it holds English resources only.
- Bridge libraries updated for new security advisories.

### Removed

- The in-app help pages. The documentation is on the website.

### Fixed

- The capability probe frees its slot before its report goes out, so a second probe can start at once.
- The modem logger folder is not unmounted when it is not a mount point.
- A plugin import that is too large is reported as too large.

## v0.5.0

### Monitoring and detectors

- 37 detectors on each SIM, in seven alert categories: Encryption, Identity, Cells, Network, Location, SIM and calls,
  and Phone.
- Null cipher and null integrity (EEA0, EIA0, A5/0, GEA0), a weaker 2G cipher, calls without encryption and a
  security mode command without AKA.
- Forced drops to 2G and 3G, redirects before security, and jamming with service loss at good signal.
- IMSI and IMEI requests, an IMEI request before security, and a check that the SIM conceals its identity (SUCI) on
  5G.
- Fake cell signs: cloned cell IDs, cells without neighbours, short-lived cells and invalid cell identity. Also
  malformed network names, network time jumps and a cell that does not fit where the phone is.
- Location requests from the network: RRLP outside an emergency call, LPP measurement requests and
  network-initiated SUPL.
- SIM swaps, SIM and eUICC trust checks, SIM lockout by the network, call forwarding changes and carrier remote management.
- Modem crash tracking, and an audit of the processes that open a channel to the modem.
- Verdicts Info, Suspicious and Threat from strong, medium and weak signals, with context checks and a second-SIM
  witness.
- Area learning over three distinct days.

### Protect

- The levels Detect, Prevent and Lockdown, a shield for each feature, and rules by schedule, place, Wi-Fi and
  attack.
- 2G and 3G blocks, preference for 5G standalone on SIMs with a concealment key, and null-cipher refusal on radios
  that support it.
- Fake 2G cell barring in a Qualcomm modem, a stop on MDT drive-test reports and NV hardening on the reference
  profile.
- A telemetry firewall in its own iptables chains, a stop on log upload apps and SUPL location privacy settings.
- Automatic block of a cell with Threat evidence. The block lifts, with a notification, when no other cell is in
  range. A cell that you mark Untrusted stays blocked.
- A journal of stock values, a modem partition backup before the first modem setting change, and
  **Restore everything**.
- Mast changes nothing during a call and applies the level when the call ends.

### Timeline and alerts

- Status with the verdict, one row for each SIM and the **Last 7 days** alert count.
- An alert screen with the category, the signals, the context checks and the network chart.
- A Timeline with category chips, Info rows folded by day, and rows for new cells, network type changes, lost
  service, modem restarts and NightJar changes.
- Notifications for Suspicious and Threat alerts.
- **Evidence pack** and **Developer export**, signed with an ECDSA P-256 key.
- Home screen widgets and quick settings tiles.

### Map

- A cell map on live vector tiles from OpenFreeMap. Tiles around the phone stay on the phone for offline use.
- **Clear map data** in Settings.

### Research

- **QMI console**, **NV explorer**, **Log masks**, **Live log** with decoded F3 messages, **Captures** and
  **Cell and band lock**.
- **Probe this phone**, a read-only report of the modem and radio interfaces.
- **Replay** of recorded events through the detectors, with event counts and a history of runs.
- **Rule test** and **Plug-ins** for your own detector files.
- Research writes skip the journal, so **Restore everything** leaves them in place.

### Install and device support

- One APK with the app, the Rust root bridge and the LSPosed module, for Android 14 or later on arm64-v8a.
- Root through Magisk, KernelSU or APatch, and an optional boot module for each of them.
- Device profiles for the OnePlus 13 (CPH2649), generic Qualcomm, MediaTek, Samsung Exynos and AOSP phones.
