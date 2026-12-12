---
title: Architecture
description: The processes of NightJar Mast, the trust boundaries between them, the event protocol and the write path.
---

NightJar Mast is split by privilege. A small Rust process runs as root and is the only part that talks to the modem.
The Android app runs in its normal sandbox and holds all detection, policy, storage and UI. An optional LSPosed hook
inside `com.android.phone` adds telephony events that no public API exposes. The app and the bridge share one Unix
socket, and every request that changes the modem crosses it as a typed protobuf message.

![System architecture of NightJar Mast: the app sandbox, com.android.phone with the LSPosed hook, the root domain with the bridge, the boot module and the exec helper, the Linux kernel, and the modem processor](../../../assets/diagrams/architecture.svg)

## Processes

**Root bridge.** `nightjar-mast-bridge` is a Rust workspace of 30 crates, one for each protocol or concern
(`nj-qrtr`, `nj-qmi`, `nj-diag`, `nj-efs2`, `nj-writer` and others). It opens QRTR to reach the modem's QMI services
and DIAG. It decodes frames into the `NormalizedEvent` messages of the `contract` module and serves them on the
abstract socket `@nightjar_mast_bridge`. A seccomp filter limits `socket()` on every thread to `AF_UNIX`,
`AF_QIPCRTR` and `AF_NETLINK` with the kernel device event protocol. Vendor records never leave the process.

**App.** `dev.nightjar.mast` runs the detection pipeline, the verdict engine, the enforcement runtime, the store
and every screen. It sees only normalized events and capability IDs. Chipset and OEM code sits behind the
device layer and is wired in by the app module alone.

**LSPosed hook.** The hook runs inside `com.android.phone`. You can add the eSIM assistant, the Qualcomm RIL tunnel
and the OEM radio service to its scope. It forwards telephony events to the app over binder. Without
LSPosed, Mast loses only the capabilities that depend on the hook.

**Boot module.** A Magisk, KernelSU or APatch module starts the bridge at boot. It keeps two firewall chains, the
entry chain `njmast_out` and the telemetry block chain `njmast_tel`. It also binds GNSS configuration overlays and runs Restore from the root manager's action button. Without it, the
app starts the bridge itself after the first unlock.

**Exec helper.** `iptables`, `cmd phone` and `diag_mdlog` need rights that the seccomp filter removes, so the bridge
starts a helper before it installs the filter. The helper runs a fixed list of commands with typed arguments, no
shell and a 10-second limit.

**Downloader.** `net/downloader` is the only module that may hold an HTTP client, and a lint rule fails the build
otherwise. It fetches map tiles for the area around the phone from the allow-listed OpenFreeMap tile host and stores them for
offline use. Every other part of Mast stays off the network.

## Event protocol

The app and the bridge speak length-prefixed protobuf frames over the Unix socket. The protocol has no heartbeat. A
process that exits closes the socket and the peer sees it at once. Each request carries its own time limit.

```mermaid
sequenceDiagram
    participant M as Modem
    participant R as Reader
    participant D as Decoder
    participant S as Event ring · IPC server
    participant C as Bridge client
    participant P as Event bus · analyzers

    rect rgba(166, 200, 255, 0.06)
    Note over S,C: Connect
    C->>S: Hello (API level)
    S-->>C: HelloAck (ring_last_seq)
    C->>S: Configure (profile, app UID, cert pin)
    C->>S: Subscribe (streams, mask set, from_seq)
    end

    Note over M,P: Steady state
    M->>R: QMI indication or DIAG frame
    R->>D: frame, one decode thread per transport
    D->>S: NormalizedEvent with the next seq
    S-->>C: EventBatch, every 50 ms or 256 events
    C->>C: keep last_seq
    C->>P: events in order, per SIM

    rect rgba(166, 200, 255, 0.06)
    Note over S,C: After a reconnect
    C->>S: Subscribe (from_seq = last_seq + 1)
    S-->>C: MonitoringGap first, if the ring dropped events
    end
```

The bridge checks a new connection before it reads the first byte. The `SO_PEERCRED` UID must equal the app UID, and
the APK's signing certificate must match the pin. `Configure` then hands over the device profile. The bridge validates the schema and refuses an empty
profile or one over 1 MiB.

Each modem transport has its own reader thread. All frames of one transport go to the same decode thread, so events
keep their modem order. Every queue on the path is bounded. A full queue drops the item and counts it in
Health, so a slow consumer can never stall a modem reader. The ring keeps recent events with sequence numbers. After
a reconnect the app asks for the next number it hasn't seen, and a `MonitoringGap` marks any range the ring no
longer holds.

In the app, the event bus delivers events in order for each SIM. A context stage attaches the SIM's current
security state before any analyzer runs. Analyzers emit findings, correlation groups them into one alert, and the
verdict engine gives the alert its level. See [Detection pipeline](/NightJar-Mast/internals/detection-pipeline/).

## Write path

Every change that NightJar Mast makes to the modem, the firewall, an overlay or a system property is one
write-ahead transaction in the protection journal.

1. The enforcement runtime skips the change while a call is active and applies it once the call ends.
2. It reads the current value and writes a `begun` record with the old and the new value.
3. It sends a `WriteRequest` to the bridge. The guarded writer in `nj-writer` refuses these requests:
   - a malformed request, or a request without a journal transaction,
   - a value over 65,536 bytes, or a QMI message outside its allow table,
   - any write that reaches the IMEI.
4. The writer applies the change, logs it in `mutations.jsonl` before and after, and reads the target back.
5. A matching read-back commits the record. A mismatch marks it failed. Mast reports the failure and doesn't retry
   or roll back on its own.

A crash leaves the record open, and the next start reads the setting and settles it. **Restore everything** walks
the journal newest first and puts each setting back to its value before the first NightJar change. The bridge runs
the same restore from the boot module's action button without the app. See
[Backups and Restore everything](/NightJar-Mast/features/restore/).

## Start-up order

1. Android starts the app after the first unlock, and the app starts its bridge keeper.
2. With the boot module, the root manager has already started the bridge at boot. Without it, the app starts the
   bridge through a fixed root script.
3. The bridge drops the Linux capabilities it doesn't need, starts the exec helper, installs the seccomp filter
   and opens `@nightjar_mast_bridge`.
4. The app connects and runs the handshake above.

A lost bridge gets one restart. Any further restart waits for an event that can change the outcome, such as screen
on, unlock or power connected. This path has no polling.

## Store

The app keeps its state in one Room database with schema version 9. A release build always encrypts the database
with SQLCipher. A debug build keeps a plain SQLite file unless the Gradle property `nightjar.debugDbEncryption` is
`true`.

| Table | Content |
|---|---|
| `events`, `findings`, `incidents` | Recorded events, analyzer findings and alerts |
| `info_daily_counts` | The Info rows of each day as one count |
| `area_learning` | The distinct days that area learning counted for each area |
| `tower_states` | The state of each tower, such as Untrusted |
| `baselines`, `baseline_held` | Learned rate bins and the samples held back from them |
| `analyzer_state`, `analyzer_history` | Analyzer checkpoints and long-lived analyzer memory |
| `journal`, `backups` | The protection journal and the modem backups |

## Trust boundaries

| Boundary | Control |
|---|---|
| Modem to bridge | All modem bytes are untrusted. Decoders deny panics, unchecked indexing and unchecked arithmetic, check every length against a hard cap, and have fuzz targets. |
| Other apps to bridge | The bridge accepts one peer: the app UID with the pinned signing certificate. |
| Bridge to app | The app checks that the process on the socket runs as UID 0. |
| Device profile to bridge | The bridge validates the schema and refuses an empty profile or one over 1 MiB. The APK signature protects the bundled profiles. |
| Hook to app | The app accepts hook calls only from known system peers, and the hook talks only to an app signed with the module certificates. |
| Bridge to network | The seccomp filter refuses every socket family except Unix, QRTR and netlink device events. |
| App to internet | Only `net/downloader` may hold an HTTP client, and only for allow-listed hosts. |

## Source layout

The repository is one Gradle build plus the Rust workspace in `bridge/`. Dependencies point toward a set of frozen
interfaces: `contract` (protobuf), `core/api` and `dal/api`. The `core/*` runtime modules never depend on each other, and
the `ui/*` modules never see a core implementation. Only `app` wires the device layer (`backend/*`, `oem/*`,
`profiles`) into the rest. A custom lint rule enforces the dependency direction.

| Folder | Modules |
|---|---|
| `app` | The app shell |
| `contract`, `core/api`, `core/api/ui`, `dal/api` | Frozen protobuf contract and interfaces |
| `core/` | `context`, `detection`, `baseline`, `correlation`, `policy`, `enforcement`, `alerts`, `recorder`, `store` |
| `dal/registry` | Profile choice and capability merge |
| `backend/` | `qualcomm`, `aosp`, `iradio3`, `samsung`, `mediatek`, `bridgeclient` |
| `oem/oplus` | The OPLUS OEM extension |
| `bridge` | The bridge launcher and the Rust workspace |
| `hook`, `hook/ksp`, `hook/lint` | The LSPosed module and its build checks |
| `module` | The boot module |
| `net/downloader` | The only HTTP client |
| `profiles`, `replay` | Device profiles and the replay harness |
| `ui/` | `design`, `surface` and the `feature-*` modules: onboarding, status, timeline, map, protect, alert detail, health, settings, research |
| `quality`, `quality/tests`, `quality/static` | Debug tooling, the shared test harness and static checks |
| `hiddenapi-stubs`, `xposed-stubs` | Compile-only stubs |
| `build-logic/lint-rules` | The custom Android Lint rules |
