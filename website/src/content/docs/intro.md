---
title: About Mast
description: NightJar Mast is a cellular security toolkit for rooted Android phones. It monitors the modem, hardens the radio configuration and gives direct access to the modem's diagnostic and control interfaces.
---

NightJar Mast instruments the cellular modem of a rooted Android phone. A Rust daemon runs as root, opens QRTR
sockets to the modem, subscribes to QMI indications and collects DIAG log packets. An optional LSPosed hook in
`com.android.phone` supplies RIL events. Detectors are declared in YAML and cover ciphering, identity and positioning
requests, tower parameters, SIM state and modem faults. Findings that belong together become one alert with a verdict
of Info, Suspicious or Threat. The research tools work on the same transport: a QMI console, an NV explorer, DIAG log
masks, and replay of recorded events through any detector.

## Monitor

Mast watches each SIM and raises an alert on signalling that matches a known attack. Examples are a connection with
encryption off, an IMSI request before security starts and a silent positioning request.

Each alert has a verdict: **Info**, **Suspicious** or **Threat**. Mast notifies from Suspicious. The alert lists the
findings behind the verdict, with the tower, the SIM and the time, so you can judge it yourself. **Status** shows the
current state, and **Timeline** keeps the history.

See [Monitoring](/NightJar-Mast/features/monitoring/) and [Verdicts and levels](/NightJar-Mast/features/verdicts-levels/).

## Harden

**Protect** changes modem and radio settings, many of which have no switch in Android. Three levels set them
together.

| Level | Effect |
|---|---|
| **Detect** | Mast changes nothing. Alerts only. |
| **Prevent** | Blocks 2G, bars fake 2G towers in a Qualcomm modem and stops MDT drive-test reports |
| **Lockdown** | Prevent, plus a 3G block, the telemetry firewall and a stop on log upload apps |

A shield sets one feature apart from the level. Mast records the stock value before each change, and
**Restore everything** puts all of them back. Mast changes nothing during a call.

See [Protection features](/NightJar-Mast/features/protect-actions/) and
[Backups and Restore everything](/NightJar-Mast/features/restore/).

## Research

**Research** holds the tools for work on the modem itself. They are a live modem log, captures, a QMI console,
an NV explorer, DIAG log masks, and tower and band lock. Replay runs any detector again on recorded events.

These tools write to the modem without a backup. Read [Research use](/NightJar-Mast/safety/research-use/) first.

## Requirements

- Android 14 or later on an arm64 phone
- Root through Magisk, KernelSU or APatch
- A Qualcomm modem for the modem checks. Other phones get the checks that Android telephony supports.

The boot module and the LSPosed module are optional. [Requirements](/NightJar-Mast/requirements/) lists the features
each one adds.

## Parts

![Parts of NightJar Mast: the app, the root bridge, the modem, the optional boot module and the optional LSPosed hook, with the paths for events and for writes between them](../../assets/diagrams/architecture.svg)

| Part | Role |
|---|---|
| App, `dev.nightjar.mast` | Detectors, alerts, levels and the screens |
| Root bridge, `nightjar-mast-bridge` | Rust daemon with root. Reads the modem and does every modem write. |
| Boot module, optional | Starts the bridge at boot and installs Mast as a privileged app |
| LSPosed module, optional | Reports RIL events from inside `com.android.phone` |

[Architecture](/NightJar-Mast/internals/architecture/) covers each part.

## Start

1. [Requirements](/NightJar-Mast/requirements/)
2. [Install](/NightJar-Mast/install/)
3. [First run](/NightJar-Mast/first-run/)
