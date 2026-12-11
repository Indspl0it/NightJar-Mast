---
title: QMI console and NV explorer
description: Direct QMI requests to the modem and the modem file browser of NightJar Mast, with their time-outs and results.
---

The **QMI console** sends single QMI requests to the modem, and the **NV explorer** browses and writes modem files
over EFS2. Both are in the **Modem** group of the **Research** tab. Reads go to the read service of the
[root bridge](/NightJar-Mast/internals/bridge/#reads). Changes go to its guarded writer as research writes, with no
restore.

:::caution
A QMI message marked "Changes the modem" and an NV write apply at once. Write down the old value first. See
[Research use](/NightJar-Mast/safety/research-use/).
:::

## QMI console

1. Open **Research**, then **QMI console**.
2. Select a message in **Message**. Each row shows the message ID and "Read" or "Changes the modem".
3. Fill the required TLVs. Tap **Add a TLV** for an optional one. Type the type as `0x10` or `16` and the value in
   hex.
4. Tap **Send**.

A request holds at most 16 TLVs and 4,096 TLV bytes. A read answer must arrive within 5 seconds. For a write, the
bridge waits 5 seconds for the modem. The catalogue covers the DMS, NAS, UIM, PDC and VOICE services, with message
IDs from the public libqmi definitions.

| Service | Messages that change the modem |
|---|---|
| DMS (2) | Set Operating Mode |
| NAS (3) | Network Scan, Set System Selection Preference |
| VOICE (9) | Dial Call, End Call, Answer Call |
| UIM (11) | Write Transparent |
| PDC (36) | Set Selected Config, Delete Config, Load Config, Activate Config |

Every other message is a read, for example Get Serving System, Get Signal Info or List Configs. For **Load Config**,
the bridge sends the last chunk of an image only after the whole image passes the IMEI check.

The answer shows decoded TLVs with "Result: success" or the QMI error name, and **Raw answer** shows the bytes.
Identifiers are masked. **Show identifiers** shows them for this visit only. A refusal names its cause, for example
the IMEI ban, research mode off on the bridge, or another read still running. "Bridge unanswered. The modem possibly
applied the message." means the modem state is not known.

## NV explorer

1. Open **Research**, then **NV explorer**.
2. Open a folder and tap a file. **Read again** reads it once more.
3. **Value** shows the item in the format of the device profile, and **Raw bytes** shows the bytes.

An item that the profile names shows **In the device profile**. The bridge reads at most 64 KiB of one file.

To change an item, type the new value in hex in the **Write** section, for example `01 00 ff`, and tap
**Write the new value**. The value must fit one write of at most 65,536 bytes.

```mermaid
flowchart TD
    R[Item read in full] --> W[Write the new value]
    W --> G[Guarded writer checks]
    G -->|link or IMEI item| X[Refused]
    G --> M[Modem file written]
    M --> B[Read back]
    B -->|match| D[Done]
    B -->|mismatch| F[Failed]
```

"Done. The modem has the new value." means the read-back matched. A failed write leaves the item as the modem holds
it, and nothing is written back. Some modem settings apply only after a modem restart.
