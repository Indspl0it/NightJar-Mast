---
title: Add a detector
description: The files of a NightJar Mast detector, the analyzer descriptor, rule and Kotlin analyzers, strings, and the positive and negative replay fixtures.
---

A NightJar Mast detector is an analyzer in `core/detection`. It consumes normalized contract events, sees only
capability IDs, and emits findings that the correlator groups into alerts. It never reads a chipset backend or an OEM
module. The [detection pipeline](/NightJar-Mast/internals/detection-pipeline/) shows the position of the analyzers.

An analyzer is one of two kinds. A rule analyzer keeps its logic in a guard expression in the descriptor. The rule compiler
turns the expression into code at app start, so the analyzer needs no Kotlin. A Kotlin analyzer names a class that keeps state,
for example for each SIM slot. The app discovers descriptors in the assets folder, and Kotlin analyzers join a Hilt
map, so no central list changes.

## Files

All paths are under `core/detection/src/`. The file names of the two asset files use dashes, such as
`null-cipher.yaml`. Folders and string files use the descriptor ID with underscores, such as `null_cipher`.

| Path | Content |
|---|---|
| `main/assets/analyzers/<name>.yaml` | The descriptor |
| `main/assets/features/<name>.yaml` | The feature entry for the screens: title, summary, needs, tiers, cost, level presets, limit text and `analyzer_ids` |
| `main/res/values/strings_<id>.xml` | Every string of the detector |
| `main/kotlin/dev/nightjar/mast/detection/analyzers/<id>/` | A Kotlin analyzer |
| `test/resources/fixtures/<id>/` | The replay fixtures |
| `test/kotlin/dev/nightjar/mast/detection/analyzers/<id>/` | The tests that replay them |

Two descriptors can share one feature entry. The descriptor field `feature_id` names the entry, and the entry lists
the descriptors in `analyzer_ids`.

## Descriptor

```yaml
# One comment block: what the detector watches, what it ignores and why.
id: example_check
version: 1
feature_id: example_check
kind: signature
requires:
  any: [obs.rrc.security_mode, obs.nas.security_mode]
min_install_level: L1
tiers: [T1, T2, T3, T4]
consumes: [SecurityModeObserved]
min_confidence: MEDIUM
default_enabled: true
quiet_during_emergency_call: true
severity_out: [HIGH]
signals:
  - { key: example_reason, raw: HIGH, class: STRONG, incident_type: ENCRYPTION_OFF }
predicate: "event.enc_alg == EEA0"
emit: { reason: example_reason, severity: HIGH }
gates: [attach_window]
strings:
  title: "@string/example_check_title"
  summary: "@string/example_check_summary"
  innocentCauses:
    - "@string/example_check_innocent_1"
  whatToDo:
    - "@string/example_check_todo_1"
unavailable:
  - { state: unavailable, reason: "@string/example_check_unavailable_logs" }
sources:
  - ref: "3GPP TS 33.401, LTE security mode command"
changelog:
  - { version: 1, date: "2026-12-04", change: "First version." }
```

| Field | Meaning |
|---|---|
| `version` | Raised with a `changelog` line for each logic change. A lint test checks both. |
| `kind` | `signature`, `sequence`, `consistency`, `rate` or `health` |
| `implementation` | `kotlin:` and the class, Kotlin analyzers only |
| `requires`, `optional` | Capability IDs, as `any` or `all` |
| `min_install_level`, `tiers` | Lowest install level, and the tiers on which the analyzer works |
| `consumes` | Contract event types read |
| `min_confidence` | Lowest event confidence accepted |
| `signals` | Each reason with raw severity, signal class and alert type. A signal can carry its own `gates`, `strings` and `quiet_during_call`. |
| `predicate`, `emit` | Guard and finding of a signature rule |
| `states`, `transitions` | State machine of a sequence rule: `from`, `on`, `if`, `after`, `emit`, `to` |
| `gates` | Context checks: `attach_window`, `roaming_foreign_plmn`, `two_g_normal_here`, `coverage_hole`, `second_sim_witness` |
| `unavailable` | Reason shown for each state: `unavailable`, `needs_install`, `needs_permission`, `unverified`, `degraded` |

The signal class is `STRONG`, `MEDIUM`, `WEAK` or `CORROBORATION`. An alert needs a medium or strong signal. A weak
signal alone gives an Info row. Use `STRONG` only for protocol proof.

A guard reads event fields as `event.<field>`. `seen(Type, 60s)` looks back at earlier events, and `homeNetwork()` and
`securityState()` read the SIM context. Test parsed values only, never a token in a log line. A test on an unknown
value is unknown and gives no finding. A time in `after` is judged by event time at the next event, never by a timer.

A signal that the second-SIM witness must compare also needs a rule in
`main/assets/analyzer-config/second-sim-witness.yaml`. A signal without a rule there is recorded only.

## Kotlin analyzer

A Kotlin analyzer has its own folder. For `cloned_cell` the files are `ClonedCellAnalyzer.kt`, `ClonedCellModule.kt`
and `ClonedCellState.kt`. The descriptor names the class in `implementation`. The module adds the analyzer to the map
under its descriptor ID:

```kotlin
@Module
@InstallIn(SingletonComponent::class)
object ClonedCellModule {
    @Provides
    @IntoMap
    @StringKey(ClonedCellAnalyzer.ID)
    fun analyzer(): Analyzer = ClonedCellAnalyzer()
}
```

Every string goes into `strings_<id>.xml`, named from the descriptor with `@string/`. The
[writing rules](/NightJar-Mast/dev/contributing/#writing-rules) apply, and the normal causes sit next to the trigger.

## Replay fixtures

A fixture is a pair of files. `<case>.events.jsonl` holds one contract event on each line, in the JSON form of the
contract with `seq`, times, SIM slot, source and confidence. `<case>.expected.yaml` lists the findings that the replay
must give:

```yaml
findings:
  - analyzer: example_check
    version: 1
    reason: example_reason
    severity: HIGH
    evidence_seqs: [3]
```

A negative fixture expects `findings: []`. Write one for each normal cause, such as a SIM that you inserted, a modem
restart, travel or an emergency call.

A line such as `{"context":{"attach_window":true}}` sets the context. The keys are `attach_window`, `home_network`,
`roaming`, `familiar_area`, `two_g_normal_here` and `self_induced_net_type_change`, and an unset key means unknown.
`in_emergency` set to true keeps the full replay inside an emergency call. Fixtures use synthetic values only, such as
network `001-01` and IMSI `001010000000001`.

The test replays the fixtures through the shipped descriptor. The argument is the descriptor file name:

```kotlin
internal val Replay: FixtureReplay = FixtureReplay("example-check")
```

## Tests

```sh
./gradlew :core:detection:testDebugUnitTest --tests "dev.nightjar.mast.detection.*"
./gradlew :replay:test
```

`:replay:test` sends full event streams through detection and correlation. It must stay green on the fixtures of every
detector, not only the new one.
