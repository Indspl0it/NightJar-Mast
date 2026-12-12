---
title: Detection pipeline
description: The event bus, the context stage, the analyzer lanes, correlation, gates and the verdict table of NightJar Mast, with the tables each stage keeps.
---

The detection pipeline runs in the app and turns normalized events into alerts with one verdict each. It sees only
`NormalizedEvent` messages and capability IDs, never a vendor record, so the same code runs on every phone and in
[Replay](/NightJar-Mast/research/replay/). Every stage keeps its state in the [store](/NightJar-Mast/internals/architecture/#store).

![Stages of the detection pipeline: four sources feed the event bus, the recorder writes the events table, the context stage feeds the SIM lanes, the analyzers keep analyzer_state and baselines, signals and grouping feed the alert manager, which reads the gates and stores the alert tables, and the alerts module keeps notifications](../../../assets/diagrams/pipeline.svg)

## Sources and bus

Each source translates its data into a `NormalizedEvent` before it publishes. An event has one envelope (sequence
number, elapsed time, SIM, source, confidence, backend) and one body, such as `CellObserved`, `SecurityModeObserved`
or `IdentityRequested`. Identifiers leave a source only as a keyed hash or as masked text.

The bus has at most 8 lanes: one for each SIM and one for the whole device. Each subscriber queue holds 4,096 events.
Live, the bus delivers events in arrival order and marks an event that breaks the order as late, without dropping it.
An event for a malformed SIM index goes to a shared overflow lane and is counted.

The recorder subscribes to every lane. It stamps each event with the serving tower of its SIM and writes it to the
`events` table. The write never suspends, so it never slows the bus.

## Context stage

The context stage keeps one security state for each SIM: `NONE`, `AUTH_IN_PROGRESS`, `NAS_SECURE` or `AS_SECURE`. A
security mode command with a real integrity algorithm moves the state forward. A null algorithm (EIA0 or NIA0) leaves
it unchanged. The state is unknown at start and after a monitoring gap. LTE and NR share one security family, so a
2G cipher never counts as protection for an LTE message.

Analyzers ask the stage `seen()` and `count()` over the recent events of the SIM. A window with lost history answers
"unknown", never "false".

## Analyzers

Each SIM lane runs on its own thread and takes up to 64 events per batch. Most analyzers are YAML descriptors in
`core/detection/src/main/assets/analyzers/`. The kind is `signature` (one event matches a predicate), `sequence` (a state
machine) or `rate` (a count against a learned baseline). Analyzers that need more state, such as the cloned tower
check, are Kotlin code. The descriptor fields are on [Add a detector](/NightJar-Mast/dev/add-detector/).

A device-wide event goes to the device lane first. The event type decides which SIM lanes also get it:

| Device-wide event | SIM lanes |
|---|---|
| Context event: SIM change, network type, registration, enforcement, radio power, monitoring gap | Every open SIM lane |
| Modem restart | Every open SIM lane, as a state-only copy on all but one |
| Any other event | The open SIM lane with the lowest index |

A SIM lane that opens later starts with the device state unknown.

The scheduler bounds every analyzer:

- One batch may use at most 10 ms of thread CPU. Three overruns within 60 seconds move the analyzer to a throttled
  lane with a queue of 1,024 events.
- After 5 failed steps the analyzer is disabled on that SIM.
- A rate analyzer fires at most once an hour on one SIM.
- One finding lists at most 16 evidence events.

Each finding records the analyzer ID, its version and the SHA-256 of its descriptor.

## Analyzer memory

An analyzer keeps two kinds of state:

| State | Table | Content | Life |
|---|---|---|---|
| Machine state | `analyzer_state` | Windows, open visits and elapsed-clock times of a step in progress | Dropped after a phone restart, after 10 minutes, or after a lane overflow |
| History | `analyzer_history` | Facts learned over days, such as the places of the phone or the modem build | Stays across lane resets, app restarts and phone restarts |

A lane that drops events resets only the analyzers that read a dropped event type. An analyzer whose machine state
is dropped starts again from its saved history.

## Learning

The baseline learns rate bins in `baselines`, keyed by SIM, network, metric and area. A rate signal counts only
after 3 learning days. The baseline keeps 28 days of history.

Area learning counts the distinct days that a SIM spent in an area, in `area_learning`. An area is learned after
3 distinct days. A signal whose baseline still learns never counts toward a verdict.

## Correlation

1. **Class:** each finding is strong, medium, weak or corroboration. Rule files can raise a class.
2. **Merge:** findings of one phenomenon merge into one signal. A drop to 2G merges for 10 minutes.
3. **Grouping:** signals group by SIM, tower cluster and time. A finding joins within 10 minutes of the last activity,
   and a group closes after 15 minutes without a signal.
4. **Opening:** a group with a medium or strong signal opens an alert. A group with weak signals alone opens an Info
   row only. A group of corroboration signals alone opens nothing.
5. **Folding:** a new group folds into an alert of the last 30 minutes on the same SIM and cluster. A fold that doesn't
   raise the verdict sends no notification.
6. **Verdict:** the rule table counts the distinct strong (S), medium (M) and weak (W) signals.

| Verdict | Rule |
|---|---|
| Threat | S 2+, or S 1 and M 1+, or S 1 with W 2+ on its tower |
| Suspicious | S 1, or M 2+, or M 1 with W 1+ on its tower |
| Info | Every other case, including weak signals alone |

An Info row never rises above Info, sends no notification and leaves the status unchanged. A weak-only group folds
into the Info row of the same SIM and type from the same local day. A later medium or strong signal on the same SIM
and tower takes over that Info row, so the weak evidence counts with it.

Inside an open alert the verdict only rises. The alert manager stores every change before it publishes it. Each
stage holds its own lock, so no store call runs under the state lock.

## Gates

A gate is a normal cause that can explain a finding. A fired gate lowers the verdict exactly one step, and a gate in
an unknown state never fires. The gates read the place history (`two_g_presence`, `wifi_familiar`), the travel record
and the findings of the other SIM.

| Gate | Fires when |
|---|---|
| `attach_window` | The phone attached a short time ago |
| `roaming_foreign_plmn` | The SIM roams on a foreign network |
| `two_g_normal_here` | 2G is normal at this place |
| `coverage_hole` | The place is a known coverage hole |
| `second_sim_witness` | The other SIM saw the same thing |
| `arrival` | The phone arrived in a new region |
| `inflight_maritime` | Aircraft or ship network |
| `home_network` | The SIM is on its home network |
| `not_recent_long_disconnect` | A long disconnection is not recent |
| `familiar_area` | The phone knows this area |
