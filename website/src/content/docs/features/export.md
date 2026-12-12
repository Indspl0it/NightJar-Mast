---
title: Export
description: The export sheet of NightJar Mast, its ranges and three formats, identifier masking, the signed evidence bundle and where the file goes.
---

NightJar Mast exports a range of its [history](/NightJar-Mast/features/history/) as one file: a PDF summary, a PCAP of
radio messages or a text log. Every file is made from a signed evidence bundle of masked records. The file leaves the
phone only through the Android share sheet, and Mast never sends it anywhere by itself.

## Export sheet

The sheet opens from three places, each with its own default range:

- **Export** on an alert opens with **This alert**. The range starts 10 minutes before the first activity of the alert.
- **Export** on the Timeline opens with **Shown range**, the range on screen at that moment.
- **Export a report** in **Settings** opens with **7 days**.

**Day** is the fourth range. The sheet estimates the size of the file before you make it, as **About** or **Up to** a
size.

| Format | File | Content |
|---|---|---|
| **Summary** | PDF | Alerts with charts, evidence and normal causes |
| **Evidence pack** | PCAP | LTE RRC and plain LTE NAS messages |
| **Full log** | TXT | Every record in the range |

The PCAP is classic pcap with one GSMTAP version 2 frame over UDP port 4729 for each message. Wireshark decodes it.
The same input gives the same bytes. Mast counts 5G NR messages and security-protected NAS messages but does not
write them. GSMTAP has no NR type, and protected NAS content can be encrypted.

The **Full log** has one line for each record: the UTC time, the record type and the record as canonical JSON,
separated by tabs.

The sheet offers the **Evidence pack** only if the modem log holds plain radio messages. If not, it shows **Messages
are encrypted in this phone's logs**, **Modem log absent on this phone** or **Modem log type not known**.

## Bundle and formats

```mermaid
flowchart TD
    A[Export sheet] -->|IDs hidden| R[Default redaction]
    A -->|IDs shown| U[Fresh authentication]
    R --> B[Signed evidence bundle]
    U --> B
    B --> P[Summary PDF]
    B -->|plain modem log only| C[Evidence pack PCAP]
    B --> T[Full log TXT]
    P --> S[Documents copy and share sheet]
    C --> S
    T --> S
```

Mast collects the records of the range, masks them, links them in a SHA-256 chain, signs the result and compresses
it. Each record holds the hash of the record before it, and record 0 links to a nonce. `manifest.json` holds the
record count, the chain head and an ECDSA P-256 signature over its canonical RFC 8785 form. The signing key stays in
the Android Keystore.

Mast makes the selected file from the bundle and then deletes the bundle. The **Summary** PDF prints the record count
and the chain head. Mast writes the bundle to a temporary name and renames it on completion, so a failed export
leaves no partial file.

## Identifier masking

**Hide SIM and phone IDs** is on by default and marked **Recommended**. With it on:

- The SIM, subscriber and device numbers of this phone are masked, and only their last 2 digits stay.
- Coordinates are rounded to 0.01 degree, about 1 km.
- Free text and unknown fields go through a scrubber. Mast does not treat an unknown field as safe.
- In the PCAP, every IMSI, IMEI and IMEISV digit is set to 0, and the message still decodes.
- Paging messages are removed from the PCAP, because a paging record can name any phone in the tower.
- Captures lose their SIM card and SIM manager frames.

With the switch off, the sheet shows **The file shows your full SIM ID and phone ID.** With App lock on, Mast first
asks for a fresh fingerprint or screen lock check. A failed check writes nothing. Records of SIM manager data are
left out in both modes.

**Include tower area** is off by default. On, it adds the position fixes and the learned place of each alert. Masking
still rounds the positions while **Hide SIM and phone IDs** is on.

## Saved file

The progress line shows **Making the file…**, the count of records read, then **Saving to Documents/NightJar/Mast…**.
**Share** opens the Android share sheet.

- A copy of each file goes to `Documents/NightJar/Mast`, with no storage permission.
- The share copy stays in the app cache for 24 hours. The next export or the next cold start deletes it after that.
- **Recent exports** lists earlier files. A file that is gone shows **File removed**.

An empty range shows **Nothing to export in this range.** A failed export shows **Could not make the file.** A failed
Documents copy shows **Save to Documents failed**, and the file is still ready to share.
