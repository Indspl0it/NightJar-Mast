---
title: Captures, live log and log masks
description: The live modem log, saved QMDL slices, the developer export and the DIAG log mask sets in the Research tab of NightJar Mast.
---

NightJar Mast reads the modem log through the root bridge, which keeps recent frames, F3 text and QMI indications in
its raw data ring. The **Live log** shows that ring as it fills, **Captures** keeps saved slices of it, and
**Log masks** decides which logs the modem sends at all. All three need **Research mode** and the root bridge.

```mermaid
flowchart LR
    M[Modem log] --> R[Raw data ring]
    R --> L[Live log]
    L -->|Save last 5 minutes| C[Captures]
    A[Open alert] -->|slice| C
    C --> P[Replay]
    C --> S[Share]
    C --> E[Developer export]
```

## Live log

Open **Research**, then **Live log**. Each line has a source tag:

| Tag | Line |
|---|---|
| **F3** | A decoded modem debug message |
| **META** | The plaintext header of an encrypted log frame (`0x9E`) |
| **QMI** | A QMI indication |
| **Event** | A normalized event, with its type, backend and sequence number |

| Control | Effect |
|---|---|
| **Pause**, **Continue** | Freezes and resumes the view. The buffer keeps filling. |
| **Filters** | Filters by SIM, **Text**, **Log code or SSID** (hex or decimal) and **Regular expression** |
| **Show identifiers** | Shows masked digits for this visit only |
| **Save last 5 minutes** | Stores a slice in **Captures** |

The view keeps the last 10,000 lines and shows a repeated line once with a count. Each run of 10 or more digits has
its middle 5 digits replaced by `•`. A regular expression that is invalid, or takes more than 10 ms on one line, is
dropped.

## Captures

**Captures** lists the saved slices, newest first. A slice is labelled **Live log** when it came from
**Save last 5 minutes**, and **Imported** when it came from a file in **Replay** or **Rule test**.

- **Open** sends the capture to [Replay](/NightJar-Mast/research/replay/).
- **Share** decrypts the capture for the Android share sheet.
- **Delete** removes the capture and its file at once.

A slice is a QMDL file of HDLC-framed DIAG packets, encrypted on the phone. Mast also saves a slice for each open
alert with the verdict Suspicious or higher. It runs from 5 minutes before the first activity to 5 minutes after the last. The
[evidence pack](/NightJar-Mast/features/export/) uses those slices.

## Developer export

In **Captures**, tap **Export** for one zip of the **Last 24 hours**:

| File | Content |
|---|---|
| `recorder.sqlite` | Redacted copy of the recorder tables |
| `slices/<name>.qmdl` | Decrypted slices without SIM card frames |
| `manifest.json` | Versions, profile, range and file hashes |

By default the export masks IMSI, IMEI, MSISDN and ICCID values and removes the SIM manager rows. A scan then looks
for values that still look like an identifier and stops the export on a hit. An export without masking needs your
confirmation, and the app lock when it is on. The plaintext database is deleted afterwards, also after a failure.
The [replay command line](/NightJar-Mast/research/replay/#replay-command-line) reads this zip directly.

## Log masks

The device profile holds three mask sets, `minimal`, `standard` and `research`, and the bridge applies only an
unchanged set of the profile.

1. Open **Research**, then **Log masks**.
2. In **Start from**, pick a profile mask set or an OEM template file.
3. Check the counts and the estimate of messages a second.
4. Tap **Apply this mask**. The bridge ends the running `diag_mdlog` session, so the new set takes effect.
5. Tap **Put the original mask back** when you are done.

A mask stays on until you put the original back or the bridge session ends. The bridge clears its masks with
`diag_mdlog -k` as it stops. **Add a range** edits a draft with a log code, an F3 SSID or an event, and warns above
1,500 messages a second. An edited draft is for study only, because the bridge never applies it.
