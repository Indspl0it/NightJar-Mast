---
title: Replay and rule test
description: Replay recorded data or a capture through the detectors, read the input counts per detector, score analyzers on labelled traces, and import plug-ins.
---

**Replay**, **Rule test** and **Plug-ins** run stored data through the same
[detection pipeline](/NightJar-Mast/internals/detection-pipeline/) that runs live. All three are in the **Analyse** group of the **Research** tab, and the `:replay` module runs the
same code on a PC.

```mermaid
flowchart LR
    R[Recorder events] --> P[Detection pipeline]
    F[QMDL or PCAP file] --> D[Bridge decoder]
    D --> P
    P --> V[Findings per detector]
    V --> C[Results]
```

## Replay

1. Open **Research**, then **Replay**.
2. In **Data**, pick **Recorder** with a range: **Last hour**, **Last 24 hours**, **Last 7 days**, **All recorded**
   or **Select dates**. **All recorded** is the default. Or pick **File** with **Open a QMDL or PCAP file**.
3. Pick **All SIMs** or one SIM.
4. In **Detectors**, select 1 to 4 detectors. Each row shows the detector name and **In the app**.
5. Tap **Start the replay**.

The run replays each selected detector over the recorded events in the range, or over the events in the file. The
import takes a QMDL, PCAP or PCAPNG file of up to 512 MB. The app copies and encrypts the file before the bridge
decodes it. The run continues when you leave the screen, and only **Cancel** stops it. A failed run or a bad decode
keeps no findings.

At the end of the run, the screen moves to **Results**. Results show:

- The events read and the events replayed, for example "Events read: 1200 · replayed: 1180".
- The range of the run. A run over all recorded data shows **All recorded**.
- The records with no readable event, when there are some.
- For each detector, its findings by verdict, for example "Threat 2 · Suspicious 1 · Info 4".
- For each detector, the number of events of the types it reads. A detector with no input shows
  **0 events of the needed type in this range**. Its 0 findings then say nothing about the detector.

A range with no recorded event shows **The recorder holds no events in this range. Select a wider range.**

Each finished recorder run goes to the replay history with its findings, and the result shows
**Saved to the replay history**. Replay findings stay in the Research tab. They never become alerts or
notifications, and they never change the Status verdict.

A diff compares two results of one detector only. It lists the findings only in the first, only in the second, and
those whose verdict changed. Results of two different detectors have no diff.

## Rule test

Open **Research**, **Rule test**, then the **Corpus** tab. Tap **Import trace**, then **Run corpus**. **Results**
shows **Analyzer**, **Precision**, **Recall** and the true positive, false positive and false negative counts.
**Export report** shares the table.

A trace is a zip with exactly one capture (`.qmdl` or `.pcap`) and exactly one `labels.json`:

```json
{
  "origin": "srsran",
  "labels": [
    { "from_ms": 120000, "to_ms": 180000, "attack": true, "signal_ids": ["null_cipher.null_security"] },
    { "from_ms": 0, "to_ms": 100000, "attack": false, "signal_ids": [] }
  ]
}
```

A file holds at most 10,000 labels, and an attack label names at least one signal ID. The origin is `srsran`,
`open5gs`, `devilray`, `snoopsnitch`, `rayhunter` or `other`. Unknown fields are refused.

A true positive is an attack label whose named signal the analyzer found inside the label interval, with 5 seconds of
slack on each side. A finding that matches no attack label is a false positive. Precision and recall show **None**
when their denominator is zero.

## Plug-ins

A plug-in is a declarative analyzer in YAML: the events it reads, one condition and the finding it makes. It can't run
code.

- **Import YAML** takes a file of at most 256 KB and lists each problem with its line number.
- **New from template** saves a starter file that explains each field.
- An import with the same `id` replaces the stored plug-in only when its `version` is higher.
- Each row shows the capabilities the plug-in needs and whether this phone has them.

```yaml
id: my_null_cipher_check
version: 1
kind: signature
consumes: [SecurityModeObserved]
default_enabled: false
signals:
  - { key: my_null_security, raw: HIGH, class: STRONG, incident_type: ENCRYPTION_OFF }
predicate: "event.enc_alg == EEA0 || event.int_alg == EIA0"
emit: { reason: my_null_security, severity: HIGH }
```

## Replay command line

```sh
./gradlew :replay:replayCli --args="run --in events.jsonl --profile generic-qualcomm --out report.json"
```

| Item | Values |
|---|---|
| Commands | `run` replays one input into a report. `diff` compares two reports. `suite` replays and scores a folder. |
| Inputs | `.jsonl` or `.ndjson` events, `.pb` length-delimited events, a recorder export zip, a developer export zip or its `recorder.sqlite` |
| Options | `--expected`, `--analyzers id@version`, `--sims 0,1`, `--allow-info`, `--baseline-days 0` |
| Exit codes | 0 success, 1 failed check, 2 bad input |

Decode a QMDL file with the bridge host decoder first. CI runs the `replayTest` task on the reference capture
corpus.
