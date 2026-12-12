---
title: Verdicts and levels
description: The four verdict words, the three protection levels with the value of each feature, the merge order of the policy, and Lockdown.
---

NightJar Mast gives each alert one verdict and each SIM one protection level. The policy merges the level with your
shields, the rules and an active Lockdown into one value for each feature. Mast then applies those values through
the [write path](/NightJar-Mast/internals/architecture/#write-path).

## Verdicts

| Verdict | Meaning | Shown as |
|---|---|---|
| Secure | Status has no open alert | The Status verdict |
| Info | A recorded event with a common normal cause | A folded row in the Timeline, without a notification |
| Suspicious | A sign that a real network can also cause | An alert |
| Threat | The strongest sign. Only an open Threat starts the attack rules. | An alert with sound and a pop-up |

A verdict is a sign, not proof. Each detector section lists the normal causes of its trigger.

## Signal strength and verdict

Each detector finding is a signal with a weight: strong, medium or weak. Mast groups related signals into one alert
and counts each distinct signal one time.

```mermaid
flowchart TD
    S[Detector signal] --> L{Rate signal in learning}
    L -->|yes| I[Info row]
    L -->|no| C[Count distinct signals]
    C --> W{Medium or strong present}
    W -->|no| I
    W -->|yes| T[Rule table]
    T --> G{Normal-cause condition}
    G -->|yes| D[One step lower]
    G -->|no| V[Suspicious or Threat]
    D --> V2[Info or Suspicious]
```

| Verdict | Counted signals |
|---|---|
| Threat | 2 strong, or 1 strong and 1 medium, or 1 strong with 2 weak on the same tower |
| Suspicious | 1 strong, or 2 medium, or 1 medium with 1 weak on the same tower |
| Info | All other cases |

- An alert needs a medium or strong signal. Weak signals alone open an Info row only, and they never lift it.
- A normal-cause condition, for example roaming or weak coverage at this place, lowers the verdict by one step.
- The verdict of an open alert only rises.
- The same table gives the state of a tower. Threat evidence makes a tower Untrusted, and Suspicious evidence makes it
  Suspect.

## Learning

An area is learned after the phone was there on three distinct calendar days. A signal that compares a rate with the
usual rate stays at Info until its baseline has three learning days. It does not count in the table until then.
A signal from one event sequence is not affected. Status shows "Learning this area" with the day count during
learning.

## Alert categories

Each alert type belongs to one of seven categories. The Timeline has one chip for each.

| Category | Alert types |
|---|---|
| Encryption | Encryption off |
| Identity | Identity requests, Identity sent in clear |
| Towers | Untrusted tower |
| Network | Forced to 2G, Network type, Network reject, Service dropped |
| Location | Location requests |
| SIM and calls | SIM command, Call forwarding |
| Phone | Modem restart, Phone integrity |

## Info rows

The Timeline folds Info findings into one row for each alert type, set of SIMs and day. Mast keeps the detail of an
Info row for 7 days. After that only the daily count stays, for 365 days.

Only Suspicious and Threat are alerts. The Timeline alert tile, the day counts, the day marks, the Timeline tab
badge and the **Last 7 days** count on Status count only these two verdicts. An Info row is in the list under **All** and never in the **Alerts** chip.

## Levels

The levels are **Detect**, **Prevent** and **Lockdown**. Change the level on the level card of
[Protect](/NightJar-Mast/guide/protect/). Each level gives every feature a value.

| Feature | Detect | Prevent | Lockdown |
|---|---|---|---|
| Modem security reports | On | On | On |
| Block 2G | Off | On | On |
| Block 3G | Off | Off | On |
| Require encryption | Off | On | On |
| Retired network types | Off | On | On |
| Prefer 5G standalone | Off | On, with a concealment key | On |
| Modem fake 2G tower barring | Off | On | On |
| Stop drive test reports | Off | On | On |
| Hide SIM ID from location servers | Off | SIM ID only | Off |
| Do not answer network location requests | Off | Off | Detects only |
| Wi-Fi calling control | Off | Familiar Wi-Fi only | Wi-Fi calling off |
| Avoid suspect towers | Suggest | Off | Off |
| Telemetry firewall | Off | Off | On |
| Stop log upload | Off | Off | On |
| Airplane mode on attack | Off | Off | Opt-in, on a Threat |

Detect changes no radio setting. Modem security reports is on at Detect because it only requests more reports from
the radio. Two Lockdown values need a proof condition that the app does not set. Thus Do not answer network location
requests stays off, and VoLTE stays as it is at Lockdown. [Protect actions](/NightJar-Mast/features/protect-actions/)
describes each feature.

## Merge order

The policy decides each feature for each SIM. The first layer that has a value wins:

1. Unavailable: a missing install part, a hold, or a capability that this phone does not have.
2. An active Lockdown: the Lockdown preset value.
3. Your shield setting. See [Shields](/NightJar-Mast/features/shields/).
4. A rule overlay: a schedule window, a place, an untrusted mark or an attack rule. The newest overlay wins.
5. The level preset.

After a layer changes, the policy merges again and Mast applies only the differences. Mast changes nothing during a
call and applies the level after the call.

## Lockdown

Lockdown applies the Lockdown preset to one SIM until an end condition. Open the Lockdown sheet from Protect, an
alert, the Quick Settings tile or the persistent notification. The sheet lists the changes under **Keeps working**
and **Stops**. Select a **Duration** and tap **Lock down**.

- **1 hour** ends at a fixed time.
- **Until I leave here** ends after the phone leaves a 250 m circle around the current position.
- **Until I stop** ends only with **End lockdown** or Restore everything.

**Until I leave here** asks the satellite provider for one fix, with a limit of 30 seconds. The fix must have an
accuracy of 100 m or better, and no app may have made it up. Mast never uses the network location provider. While the
Lockdown runs, Mast holds one system proximity alert and does nothing else. Without the location permission, the
Lockdown stays on until you end it.

The session is part of the stored policy state, so it survives an app restart and a reboot. A start during a call
shows **Lockdown held**, and the change lands after the call. Your shield settings stay saved and apply again after
Lockdown ends.
