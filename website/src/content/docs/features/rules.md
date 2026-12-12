---
title: Rules
description: Schedules, places, Wi-Fi calling, attack rules and untrusted towers change the protection of each SIM by time, position and events.
---

Rules change the protection of a SIM by time, position and events. A rule adds a value below your shields and an
active Lockdown, as the [merge order](/NightJar-Mast/features/verdicts-levels/#merge-order) shows. Open **Protect**,
then the **Rules** section.

| Rule | Start event | Effect |
|---|---|---|
| Schedule | An exact alarm | A level in a weekly window |
| Places | A system proximity alert | A level inside a place |
| Wi-Fi calling | A Wi-Fi link change | Wi-Fi calling on or off for each network |
| On attack | An open Threat alert | A 1-hour Lockdown, or airplane mode |
| Untrusted towers | Your mark, or Threat evidence on a tower | A block of that tower |

## Schedule

A schedule applies a level in a weekly window, for example Lockdown from Monday to Friday, 22:00 to 07:00. **Level by
day** shows the week. **Add window** opens the editor with **Days**, **Start**, **Stop** and **Level**, and the buttons
move a time in steps of 30 minutes.

A window with a stop before its start closes on the next day. Times follow local wall time across daylight saving
changes. In overlapping windows, each feature gets the stricter value, and for values that cannot be compared the
window that opened last wins. Mast keeps up to 32 windows.

An exact alarm opens and closes each window, also while the phone sleeps. The state comes from the current time only,
so a window that passed while the phone was off is never applied later.

## Places

A place applies a level while the phone is inside it. **Search a city** uses a **City boundary** from the city list
in the app. **Current location** and **Pick on map** make a point place with a **Radius** of 250 m, 500 m, 1 km or
5 km. Mast does not save a city that has no boundary, and shows a message that says so.

Mast registers one system proximity alert for each place that is on. Inside several places, each feature gets the
stricter value. After a restart, each place starts as outside, and the system reports the places that hold the
phone. Mast keeps up to 64 places, and no position leaves the phone.

Places need the location permission at all times. Without it, each place keeps its last state, and Mast reports
"NightJar cannot read the location. The places stay in their last state."

## Wi-Fi calling

This rule sets the shield of [Wi-Fi calling control](/NightJar-Mast/features/carrier-sim/) for
each SIM.

| Choice | Effect |
|---|---|
| **Use the level setting** | Follows the level. Prevent permits Wi-Fi calling only on familiar Wi-Fi. |
| **Only on familiar Wi-Fi** | Wi-Fi calling is off on other networks. |
| **On every network** | Wi-Fi calling stays as it is. |
| **Off on every network** | Wi-Fi calling is off. VoLTE stays as it is. |

A network is familiar after the phone used it on 3 or more separate days. Mast needs the location permission to read
the network name. Without it, every network counts as not familiar.

## On attack

Both switches react only to an open alert with the verdict Threat. Both are off until you turn them on.

| Switch | Effect | End |
|---|---|---|
| **Lock down on attack (1 hour)** | Starts a 1-hour Lockdown on each SIM of the alert. One alert starts its Lockdown one time. A SIM with an active Lockdown gets no second one. | After 1 hour |
| **Airplane mode on attack (in Lockdown)** | Sets airplane mode to on if a SIM of the alert is at Lockdown. | At the end of the alert, or after 24 hours at most |

Android sets airplane mode to off by itself for an emergency call.
[Protect actions](/NightJar-Mast/features/protect-actions/) describes the airplane mode action.

## Untrusted towers

An Untrusted tower is a tower that Mast blocks. The mark comes from you or from the app. **Untrusted towers** on Protect
lists the marked towers.

| | Your mark | App mark |
|---|---|---|
| Source | **Mark untrusted** on the [Alert](/NightJar-Mast/guide/alert/) or [Tower](/NightJar-Mast/guide/cell/) screen | Threat evidence on the tower: 2 strong signals, 1 strong and 1 medium, or 1 strong and 2 weak |
| Block | Always | Unless Mast removed the block of this tower in this area before |
| End | **Remove untrusted mark** only | **Remove untrusted mark**, Restore everything, or the automatic removal |

```mermaid
flowchart TD
    E[Threat evidence on tower] --> M[App marks Untrusted]
    M --> C{Call active}
    C -->|yes| W[Wait for call end]
    W --> A[Apply block]
    C -->|no| A
    A -->|failed| F[Report one time]
    A -->|applied| R{Other tower found}
    R -->|yes| K[Block stays]
    R -->|no| X[Remove block, notify]
    X --> N[No new block here]
```

- Mast applies the block through the same write path as each other change, with the old value saved.
- Your own Untrusted mark comes first. While you have a marked tower, the app block is not the active one.
- Restore everything removes each app block. Mast does not block those towers again in that area.

[Notifications](/NightJar-Mast/guide/notifications/#tower-block-notifications) lists the three messages.
[Protect actions](/NightJar-Mast/features/protect-actions/) describes the block itself.

[Modem hardening](/NightJar-Mast/features/modem-hardening/) lists the shields that are not on Protect.
