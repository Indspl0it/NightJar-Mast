---
title: Shields
description: A shield is your own On or Off for one protective feature, stored as an override above the level and the rules.
---

A shield is your own setting for one protective feature. `ShieldService` stores it as an override, per SIM or for the
whole phone, depending on the feature descriptor. An override wins over the level and the rules, and an active
Lockdown wins over the override until it ends. See the
[merge order](/NightJar-Mast/features/verdicts-levels/#merge-order).

## Shield lists

The **Shields** list on [Protect](/NightJar-Mast/guide/protect/) shows six common shields. In descriptor order they
are Block 2G, Block 3G, Require encryption, Modem fake 2G tower barring, Wi-Fi calling control and Telemetry firewall.
Rules > **Modem hardening** lists every other visible shield. Before the descriptor list loads, Protect shows a
built-in list of six shields as **NA** and never as on.

Each row shows one value:

| Value | Meaning |
|---|---|
| **Level default** | No override |
| **On**, **Off** | Your override |
| **Custom** | Override differs from the level |
| **NA** | State unknown |
| **Absent on this phone** | No path on this phone |
| **Needs LSPosed** | Needs the LSPosed hook |

A shield that can't work now accepts only Off, and an unknown availability counts as unavailable. Turning a feature
off or removing an override is always allowed. **Reset to level** removes every override of the SIM.

## Shield sheet

Tap a shield to open its sheet.

| Part | Shows |
|---|---|
| **Setting** | Your choice and the level value |
| **Applies to** | **Per SIM** or the whole phone |
| **Now** | The state on each SIM: **Applied**, **After modem restart**, **Waiting**, **Paused** or **Failed** |
| **Stock** | The value from before the first NightJar change, or **Unsaved** |
| **Last changes** | The newest journal entries. **Change log** opens the rest. |

A change waits for one of three events: the end of a call, the LSPosed hook linking, or a modem restart. For the
last one, tap **Restart modem**. Both SIMs lose service for approximately 30 to 40 seconds.

## Settings that the phone changes back

The reconciler reads every setting back. A setting that differs from the NightJar value gets the NightJar value
back. A pass runs after each of these events:

- The phone starts, or the app starts.
- The modem restarts.
- The SIM changes.
- The radio comes on again, for example when airplane mode goes off.
- The phone installs a system update.
- A SIM registers on a network again.

After these events the phone can load its stock settings again. Mast puts its value back, and this reload never
counts as a reset by the phone. The same applies to a value that a feature changes itself, for example Wi-Fi calling
when the phone moves between familiar and other Wi-Fi.

Mast pauses a feature only after two resets by the phone in a row, with none of these events between them. The
feature then shows **Paused** with **The phone changed it back**, and the sheet shows **Paused. The phone changed
this setting back two times.** A paused feature:

- Gets no automatic change from a level, a rule or a pass.
- Holds nothing in the phone process. Your own change in the phone settings, for example the Wi-Fi calling switch,
  works.
- Applies again at once when you tap **Resume** or change the shield. A phone restart is not necessary.

## Avoid suspect towers and marks

The Avoid suspect towers shield follows the Untrusted marks. A mark by you always blocks the tower and stays until you
remove it. A mark by NightJar blocks the tower automatically, and Mast lifts that block if the SIM finds no other
tower. The shield **Off** stops the avoidance at once. The rules are on
[Protect actions](/NightJar-Mast/features/protect-actions/#avoid-suspect-towers).

## Block 2G and voice

Without 2G, calls need IMS voice. Before Block 2G removes 2G on a SIM, `VoiceGuard` checks the IMS registration of
that SIM:

| IMS voice state | Result |
|---|---|
| Registered | 2G goes off. |
| VoLTE off | Mast turns VoLTE on in its own journal record and waits for the registration event. |
| Registration fails after that | Mast puts VoLTE back, and 2G stays on. |
| Your Wi-Fi calling control setting keeps VoLTE off | 2G stays on. |

The sheet shows one line for the case that applies. If VoLTE is off and 2G is blocked, the sheet warns that calls
work only where 3G exists.
