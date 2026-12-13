---
title: Add a phone
description: Add a Qualcomm phone to NightJar Mast with data files only, from the probe draft to the profile, NV allow-list and F3 map.
---

A new phone in NightJar Mast is data, not code. Detectors, policy and screens see only capability IDs, so a phone joins
through files under `profiles/` and nothing else changes. These steps cover Qualcomm phones. A phone of another
chipset family needs a chipset backend first, as the [device layer](/NightJar-Mast/internals/device-layer/) describes.

```mermaid
flowchart LR
    P[Probe draft] --> D[Device profile]
    D --> N[NV allow-list]
    N --> F[F3 map]
    F --> L[Lint and replay]
    L --> R[Pull request]
```

## Data files

All files live under `profiles/src/main/assets/`.

| File | Content |
|---|---|
| `devices/<name>.json` | The device profile |
| `f3maps/<map>.json` | The F3 map of one modem build family, shared by every phone of that family |
| `nvfeatures/<name>.json` | The NV items and values of each modem hardening feature |
| `chipsets/<family>.json` | The fallback profile and the modem services of a chipset family |
| `schema/*.schema.json` | The JSON Schemas of these files |

A data file has no signature of its own. The APK signature protects the bundled files, and the bridge checks the schema
of a profile before it loads it.

A phone without its own profile gets `generic-qualcomm`, `generic-mediatek` or `generic-shannon`, and an unknown
family gets `generic-aosp`. Generic profiles have an empty NV allow-list, so Mast makes no protective NV write there.

## Ground rules

- Run every write test on a phone you can reset, never on the phone you use each day.
- Back up the modem partitions before a write test, and keep the backup off the phone.
- The probe only reads. Never write EFS2 or NV with it.
- Never change the IMEI, the RF calibration items or the modem configuration files.
- Commit no real identifier. Use the test network `001-01` and IMSI `001010000000001`.
- Confirm that the phone makes calls before and after each test.

## Draft profile

The probe CLI starts the app's probe service as root and writes a draft profile. Root the phone, install the app and
connect it over adb, then run:

```sh
./gradlew :dal:registry:probeCliJar
java -jar dal/registry/build/libs/nightjar-probe.jar --out draft.json
```

Add `--serial <serial>` when more phones are connected, and accept the root prompt on the phone. **Probe this phone**
on the Research screen produces the same report without a computer.

A usable draft has `match`, `chipset`, `backend`, `qrtr_services`, `transports`, `ota_logs` and the qdb identity, an
empty `nv_allowlist` and lint warnings only. Turn it into a profile:

1. Copy it to `devices/<oem><model>-<model number>.json`, such as `oneplus13-cph2649.json`.
2. Set `profile` to the file name without `.json`, and `version` to 1.
3. Set `ota_rats` when one network type differs from `ota_logs`, such as `"lte": "plaintext"` on a phone that
   encrypts 5G logs only.
4. Put the exact model names in `match`. The block must not overlap an existing profile.
5. Resolve each draft warning.
6. Leave `nv_allowlist` empty for now.

| Warning | Action |
|---|---|
| `match_unknown` | Write the manufacturer and model names |
| `chipset_unsupported` | Stop, a chipset backend is needed |
| `qrtr_unknown` | Probe again unlocked with radio on |
| `qdb_identity_unknown` | Probe again, else leave `qdb.f3_map` empty |
| `f3_map_missing` | Reuse or add an F3 map |
| `efs_tree_unread` | Probe again as root |
| `efs_tree_partial` | Ignore, the walk hit a limit |
| `oem_ril_unread` | Add the vendor radio services by hand |
| `nv_allowlist_empty` | Verify NV items on a test phone |
| `bridge_not_trusted` | Use a release build or a debug pair |

## NV allow-list

`nv_allowlist` lists the EFS paths that protective changes may write on the phone, and an empty list is a valid end
state. Research writes don't use it. Add a path only after it passes every check:

1. Write it as an absolute EFS path, with no `..`, no double slash and no trailing slash.
2. Read it, reboot, and read it again. Record the value and its length.
3. Establish its meaning and valid values from a public source or a test capture. Set `encoding` and `max_bytes`.
4. On a test phone with a modem backup, write one valid value through the bridge writer and read it back.
5. Record when it takes effect in `applies`: `live`, `on_modem_restart` or `unknown`.
6. Revert it and read it again. Record `restore_prev` or `unlink_if_absent` in `revert`.
7. Confirm that the phone registers, calls and sends a message.
8. Add the entry with `writable` set to false, and set it to true once every check passed.

```json
{
  "path": "/nv/item_files/modem/geran/grr/fake_bs_detection_enabled",
  "encoding": "u8_bool",
  "max_bytes": 1,
  "writable": true,
  "applies": "on_modem_restart",
  "revert": "unlink_if_absent"
}
```

`nvfeatures/<name>.json` names the items each hardening feature changes and their values while the feature is on.
Every path there must also be a writable allow-list entry, or the app and the bridge refuse the change. A feature the
file doesn't name is unsupported on the phone, and the `generic-qualcomm` file is reference data only.

## F3 map

The F3 map turns modem debug messages into normalized events. A map serves the builds whose build ID starts with its
`build_prefix` and whose qdb digest is in its `qdb_sha256` list. Without a map, the detectors that need modem messages
don't run.

To reuse a map of the same family, add the phone's qdb digest to `qdb_sha256`, raise the map `version` and set
`qdb.f3_map` in the profile. Decode a capture with the map and confirm that each `proven` rule still matches. If one
doesn't, start a new map for the family, because a proven rule that other phones use never changes.

To add a map, create `f3maps/<map id>.json` named after the build family, such as `mpss-de-7.0`, with `schemaVersion`
and `version` set to 1. Copy the rules of the nearest family and mark each `pending`. Point `file` and `pattern` at the
text of this build and keep the format specifiers. A rule becomes `proven` only after a capture shows it matching and
emitting the correct event. A rule never marks a field as protected without proof from the message.

```json
{
  "id": "nr_page_dlm",
  "file": "nr5g_rrc_paging.c",
  "pattern": "Received NR5G_RRC_PAGING_DLM in state - %d ",
  "emit": { "type": "PagingObserved", "fields": { "net_type": "NET_TYPE_NR_SA" } },
  "verified": "proven"
}
```

## OEM extension

Some OEMs expose radio signals beyond Android. Their plug-in lives in its own OEM module, as `oem/oplus/` does, and the
profile names it in `oem_extension`. The app must behave the same without the plug-in.

## Lint and replay

```sh
./gradlew :dal:registry:testDebugUnitTest
./gradlew nightjarProfileLint
./gradlew :replay:test
./gradlew check
```

The linter validates each profile against its schema and checks across files for overlapping `match` blocks and a
missing F3 map. Warnings may stay. Every replay fixture must pass with its expected results unchanged, and the pull
request holds data files only.
