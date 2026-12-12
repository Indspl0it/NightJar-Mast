---
title: History
description: The radio history that NightJar Mast records on the phone, the encrypted store, retention windows, alert pins, size caps and removal.
---

NightJar Mast keeps the radio history of each SIM in one encrypted database on the phone. The Timeline, the Map,
alert evidence and each export read from it. The history leaves the phone only in an
[export](/NightJar-Mast/features/export/) that you share.

## Data and storage time

Each recorder writes a row on a change of its input. **Keep events for** in Settings sets the raw row time and the
rollup time. All other times are fixed.

| Data | Content | Kept |
|---|---|---|
| Serving tower and signal | One sample for each SIM on each change of tower or signal | Raw row time |
| Neighbour towers | The measurement reports of each SIM | Raw row time |
| Detector events | Each event that a detector recorded | Raw row time |
| Modem message rates | The rates for each minute | Raw row time |
| Location fixes | Satellite fixes, only with the location permission | Raw row time |
| Minute rollups | Signal and modem rates for each minute | Rollup time |
| Raw frames | The modem frames behind alert evidence | 7 days |
| Detail of an Info row | The findings of one Info row | 7 days after its last activity |
| Daily Info counts | The count for each alert type, set of SIMs and day | 365 days |
| Towers | Each tower that a SIM saw, with its first and last time | 90 days after the last sighting |
| Calendar days of each tower | The days on which the phone saw the tower | 365 days |
| Network type spans | 5G, 4G, 3G, 2G or none, the 5G mode and the cipher state | 90 days |
| Modem restarts | Each restart of the modem | 90 days |
| Captures | Encrypted parts of the raw modem log, on Qualcomm phones only | Until the 500 MiB cap |
| Alerts | Each Suspicious or Threat alert with its findings and evidence | Until you remove them |
| Area learning | The days on which each SIM was in an area, up to three | Until you remove the app data |
| Tower states | The Untrusted marks, from you and from the app | Until you remove the app data |
| Baselines | The usual rates that the rate signals compare with | Until you remove the app data |

A tower that an alert names stays past its 90 days. After 7 days, an Info row in the Timeline shows only its daily
count.

Single location fixes come from the `gps` provider. Mast also takes passive satellite fixes that other apps cause,
at most one each 30 seconds and each 25 metres. Mast discards mock fixes.

## Keep events for

Open **Settings**, then **Keep history**. The sheet shows the size of each part of the store.

| Keep events for | Raw row time | Rollup time |
|---|---|---|
| 7 days | 7 days | 30 days |
| 30 days | 30 days | 30 days |
| 90 days | 30 days | 90 days |
| 365 days | 30 days | 365 days |

A new install keeps raw rows for 7 days and rollups for 90 days, and the sheet shows this as 90 days.

The retention job starts one time each day. Mast does not repeat a failed job. The next daily job deletes the data
that is still due.

## Alert pins

A pin keeps the data around an alert past the storage times.

| Alert | Pinned data |
|---|---|
| Each alert | Its evidence events |
| Suspicious or Threat | All rows from 10 minutes before its first activity to 10 minutes after its last |
| Open Suspicious or Threat, Qualcomm phones | A capture part of 5 minutes on each side |

While a Suspicious or Threat alert is open, Mast samples the serving tower at 1 Hz.

**Pinned data** in **Settings** lists the pinned windows. **Free** releases one and **Free all** releases every pin.

## Size caps

Each part has a cap. At the cap, Mast deletes the oldest unpinned rows of that part first.

| Part | Cap |
|---|---|
| Events | 300 MB |
| Signal and neighbour reports | 120 MB |
| Location, rates and network spans | 50 MB |
| Minute rollups | 60 MB |
| Unpinned captures | 500 MiB |
| All app data | 5 GB |

The all-data trim starts at 95 % of 5 GB and stops at 90 %.

## Remove history

**Remove history** in the **Keep history** sheet deletes events and signal samples up to now. The evidence of each
alert stays. If one part fails, Mast still removes the other parts. Select **Remove history** again to complete the
removal.

## Encrypted store

The history is the SQLCipher database `nightjar.db`. A random 256-bit key opens it. An AES-256-GCM key in the Android
Keystore wraps that key, in StrongBox if the phone has one and in the TEE if not. The Keystore key is not bound to
the screen lock, so recording continues while the phone is locked. A release build always encrypts the database. A
debug build can use a plain database through a build setting.

| Item | Protection |
|---|---|
| Capture files | Encrypted, authenticated segments with a separate file key |
| SIM serial numbers, Wi-Fi names and addresses | Stored only as HMAC-SHA256 values |
| Cloud backup | Off: the manifest sets `allowBackup` to false |

If the Keystore key is lost, Mast cannot read the old database. Monitoring then shows **Stored data cannot be read**
with **Start fresh**. **Start fresh** deletes the old data and opens a new store.
