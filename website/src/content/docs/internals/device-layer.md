---
title: Device layer
description: Signed device profiles, the registry, chipset backends, the OPLUS OEM extension and the capability merge that decide what NightJar Mast can do on a phone.
---

The device layer keeps chipset code, OEM code and facts about one phone out of the detectors, policy and screens.
Chipset code lives in `backend/<chipset>`, OEM extras in `oem/<oem>`, and phone facts in signed JSON profiles. The
registry in `dal/registry` picks a profile, wires the providers of the `dal/api` interfaces, and merges what each
provider offers into capability IDs. Only the app module wires this layer into the rest.

![Device layer: the profile folders feed the data signature check, the profile matcher and the generic fallback in the registry, the registry picks backends and activates the OPLUS extension, their claims and the runtime probes go to the capability merger, and the capability IDs feed the feature resolver, the detectors, policy and screens, and the compatibility matrix](../../../assets/diagrams/devicelayer.svg)

## Profiles

Profiles live in `profiles/src/main/assets/` and are checked against a JSON schema. `devices/` holds one profile for
each verified phone and four generic profiles. The verified profile on main is `oneplus13-cph2649` for the OnePlus 13.
`chipsets/` holds one file for each chipset family, including the EFS folders that the probe must never open.
`f3maps/` holds one F3 map for each modem firmware line, and `nvfeatures/` the modem settings that each feature may
change.

A device profile holds the `match` block, the chipset, backend and OEM extension, and the DIAG transport and QRTR
services. It names the `minimal`, `standard` and `research` log mask sets. It also holds the `nv_allowlist` of writable
modem files and the partitions that the modem backup copies.

The build signs each profile with an Ed25519 key, and the app and the bridge check the signature with a compiled-in
key. A bad signature keeps the previous profile. A bad value gives the generic profile with writes disabled. A profile
imported in Research mode never enables writes.

## Profile choice

1. A profile matches when the manufacturer, the model and a fingerprint prefix match. The longest prefix wins.
2. Without a match, the chipset family decides: first the diagnostic QRTR service, then `ro.soc.manufacturer`.
3. A known family gets its generic profile, such as `generic-qualcomm`. Any other phone gets `generic-aosp`.

A generic profile allows no NV writes, because it has no verified NV paths. F3 events stay off until the modem
message database matches a known F3 map by build prefix and SHA-256.

## Backends

| Backend | Work |
|---|---|
| `qualcomm` | Forwards the events that the root bridge decodes, unchanged and in order |
| `aosp` | Reads cells, signal, network type, SIM changes, location and carrier configuration from the framework |
| `iradio3` | Probes the Android radio security APIs and owns the controls for required encryption, transparency reports and 5G standalone. Its reports arrive through the LSPosed hook. |
| `bridgeclient` | The shared client of the root bridge for every backend that needs root |
| `mediatek`, `samsung` | Stubs with no capability and no event. `MediatekContract` and `ShannonContract` describe the duties of a real backend. |

## OPLUS extension

`oem/oplus` serves OnePlus and OPPO phones and is active only when the profile names `oplus` as its `oem_extension`.
Most of its parts run through the LSPosed hook, and every type number, service name and scene number comes from the
profile.

- `keylog` turns OEM key-log payloads into events, such as `FakeBsBlocked` for a fake cell that the modem blocked.
- `ril` calls the `ISubsysRadio` methods that the profile names, for cell bar and cell lock.
- `samode` sets the 5G mode of each SIM through the OEM 5G mode service.
- `scene` enters the modem scene that ignores redirections to 2G and 3G.
- `pseudocell` sets the pseudo cell mode and the fake base station weight of the OEM radio layer.
- `power` keeps the OEM app freezer from freezing NightJar, through the per-app battery setting.

## Capability merge

A capability ID starts with its kind: `sys`, `obs`, `ctl`, `ctx`, `oem`, `data` or `future`. The merger turns
backend claims, extension claims, the profile, runtime probes and the install level into one status. It is a pure
function, so the provider order never changes the result.

1. A failed runtime probe makes the capability unavailable.
2. Otherwise the usable claim with the highest confidence supplies it, and the other usable claims are fallbacks.
3. Restrictions then only lower the status. They are a degraded probe, the profile, a low install level, and an
   LSPosed hook that isn't loaded for an L3 capability.

The statuses, from least to most restrictive, are available, degraded, unverified, needs permission, needs install
and unavailable. The probes run again when the build fingerprint, the extended modem build or the app API level
changes. The registry keeps only SHA-256 digests of the fingerprint and the modem build.

| Tier | Data source |
|---|---|
| T1 | Diagnostic port, encrypted logs, reference profile |
| T2 | Diagnostic port, plaintext radio messages |
| T3 | Diagnostic port, encrypted logs, no reference profile |
| T4 | Radio interface security APIs only |
| T5 | Framework and public APIs only |

T1 to T3 need root. [Compatibility](/NightJar-Mast/help/compatibility/) lists what works at each tier, and
[Add a phone](/NightJar-Mast/dev/add-phone/) covers a new profile.
