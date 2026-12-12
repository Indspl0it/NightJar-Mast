---
title: Research tools
description: Research mode, its auto-off, the bridge copy of the switch, the tools of the Research tab and why research writes have no restore.
---

The **Research** tab holds the modem research tools of NightJar Mast: logs, captures, replay, direct QMI and NV
access, tower lock and the phone probe. Every tool sits behind one switch, **Research mode**. The tools that write
bypass the protection journal's restore, so use them on a test phone.

:::caution
Some research tools change the modem at once and keep no old value. Read
[Research use](/NightJar-Mast/safety/research-use/) before you turn on **Research mode**.
:::

## Research mode

```mermaid
stateDiagram-v2
    state "On in the app, off on the bridge" as AppOnly
    state "On in the app and the bridge" as On
    [*] --> Off
    Off --> AppOnly: switch on
    AppOnly --> On: bridge accepts the push
    On --> On: press on a Research screen
    On --> AppOnly: new bridge connection
    On --> Off: switch off or 20 min idle
    AppOnly --> Off: switch off or 20 min idle
```

The switch shows its end time, for example "On · ends at 14:20". Each press or release on a Research screen moves the
end time to 20 minutes later. The deadline uses the elapsed clock, so a wall clock change or deep sleep can't stretch
it. Research mode that is already on when the app starts counts as a use. While it is off, no tool opens, and turning
it off closes the open tools.

The root bridge keeps its own copy in memory only. The app pushes `KIND_RESEARCH_MODE` after each connect and each
change, and the push holds until that connection ends. The bridge reads research mode as off after its own restart,
when a connection starts or ends, and after a push it can't verify. While its copy is off, the bridge refuses every
research write and sends no raw research stream. A refused push waits for the next bridge state change or for the app
to come to the foreground.

## Tools

The tools sit in four groups: **Observe**, **Capture**, **Analyse** and **Modem**. A tool that the build lacks shows
**Absent from this build**.

| Tool | Modem change |
|---|---|
| **Live log**, **Captures**, **Developer export** | None |
| **Replay**, **Rule test**, **Plug-ins** | None |
| **Probe this phone** | Read only |
| **Log masks** | Logging only |
| **NV explorer** | **Write the new value** |
| **QMI console** | Messages marked "Changes the modem" |
| **Tower and band lock** | Lock and removal |

- [Captures, live log and log masks](/NightJar-Mast/research/captures/)
- [Replay and rule test](/NightJar-Mast/research/replay/), with plug-ins
- [QMI console and NV explorer](/NightJar-Mast/research/qmi-nv/)
- [Tower and band lock](/NightJar-Mast/research/cell-lock/)
- [Probe this phone](/NightJar-Mast/research/probe/)

## Research writes

A research write is an NV write, a QMI message that changes the modem, or a tower and band lock. The app writes a
`research_audit` row, checks research mode again, and sends the write as a journal transaction with the trigger
`research`. A second audit row records the result.

Research writes are not NightJar features. The old value isn't saved for a restore, and the bridge doesn't record
them in its mutation log. **Restore everything**, the module action button and the start-up check leave them as they
are, and nothing reverts them. Write down the old value first, and write it back yourself to undo a change.

Research mode never writes the IMEI.
