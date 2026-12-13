---
title: Modem hardening
description: Modem hardening sets Qualcomm modem setting files from device profile data, with a saved old value and a read-back for each file.
---

Modem hardening changes the behaviour of the Qualcomm modem through its setting files in EFS. Each feature is a set of
files and values in the device profile, so the code names no path and no value. NightJar Mast writes the files
through the guarded writer of the bridge, on the [write path](/NightJar-Mast/internals/architecture/#write-path). The
features are on [Protect actions](/NightJar-Mast/features/protect-actions/) and
[Location privacy](/NightJar-Mast/features/location-privacy/).

:::caution
Modem setting files change the radio. Make a modem backup before the first change. See
[Backups](/NightJar-Mast/features/restore/#modem-backup).
:::

## Feature data

Each profile has one file in `profiles/src/main/assets/nvfeatures/`. A feature lists 1 to 16 setting files, each with
a value of 1 to 4,096 bytes in hex. The decoder accepts schema version 1 only, and the profile name must match. One
error refuses the whole file, and the features become unavailable on that phone.

The device profile also holds the `nv_allowlist`. Each entry gives three fields:

| Field | Values |
|---|---|
| `writable` | `true` or `false` |
| `applies` | `live`, `on_modem_restart`, `unknown` |
| `revert` | `restore_prev`, `unlink_if_absent` |

An `unknown` value of `applies` counts as a modem restart. `unlink_if_absent` deletes a file on revert if it didn't
exist before the first change. The capability `ctl.nv.write` needs at least one writable entry.

## Write and revert

Mast reads each file, saves the old value, and sends the new value with the expected old value to the writer. The
writer reads the file back, and the journal record commits only on a match. A feature counts as on when every file
holds its value, partial when some do, and off when none do.

A device-wide feature writes the file of every SIM in one transaction. Off puts back the values from before the first
NightJar change. If Mast changed nothing, off writes nothing.

## Features on the OnePlus 13

| Feature | Files | Value |
|---|---|---|
| Modem fake 2G tower barring | `fake_bs_detection_enabled`, `fake_bts_cell_barring_enabled` | `01` |
| Stop carrier drive tests | `mdt_r10_feature_disable`, per SIM | `01` |
| Retry after false rejects | `dos_mitigation_feature_config`, `mm5g_dos_mitigation_feature_config` | `01040a` |

Block network location requests (`gnss_lpp_enable`) and Block old location methods (`gnss_lppe_cp_config`,
`gnss_lppe_up_config`) are absent on the OnePlus 13. On build 16.0.10.501 the modem writes its own values into these
files at each modem start, so a value from Mast never takes effect. Their rows show **Absent on this phone**. The
generic Qualcomm profile still names them for other phones.

The Retry after false rejects value turns on timer T3247, with 4 counts and 10 entries. Each feature in this table
applies at the next modem start. Its shield sheet shows **After modem restart** until the modem starts again, and
offers **Restart modem**.

## Modem hardening screen

Rules > **Modem hardening** lists each feature under **Modem settings** with its current value: **On now on this
phone**, **Off now (stock value)**, **Another value is set now** or **Current value not known**. A feature whose files
apply at the next modem start shows **Needs modem restart**. **More shields** lists the shields that Protect doesn't
show.

A failed change keeps its cause on the row, for example "Last change not applied: the modem did not keep the new
value". A reload of the stock value after a modem restart or a phone start is put back and never counts. Two resets
in a row with no such event between them stop the change. The row then shows "The phone keeps changing this back.
NightJar stopped setting it."

A feature that applies at the next modem start can have files that the modem itself sets back at that start. On any
phone, when such a file reads back at another value right after a modem restart, Mast does not write it again. The
row shows **Modem restores its value at start** and the change stays failed. Mast writes again only when you turn the
shield on again, or after a phone update. The [Modem settings explorer](/NightJar-Mast/research/qmi-nv/) reads and writes other files in
research mode.
