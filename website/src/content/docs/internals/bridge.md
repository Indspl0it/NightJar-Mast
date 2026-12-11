---
title: Root bridge
description: Threads, queues, sinks, the read service, the guarded writer and decoder rules of the NightJar Mast root bridge.
---

The root bridge is `nightjar-mast-bridge`, a Rust daemon that runs as root and is the only part of NightJar Mast that
talks to the modem. It reads the modem through one reader thread for each transport, decodes the frames into `NormalizedEvent` messages and
serves them to the app. Every change to the modem passes its guarded writer. The socket, the handshake and the
seccomp filter are on [Architecture](/NightJar-Mast/internals/architecture/).

![Internals of the root bridge: five reader threads above two frame queues, a decode pool of two threads that feeds the raw data ring and the event queue, the writer thread with five sinks, the event ring and IPC server, the read service, the guarded writer with mutations.jsonl, and the exec helper outside the seccomp filter](../../../assets/diagrams/bridge.svg)

## Data path

Each transport has its own reader thread.

| Transport | Reads |
|---|---|
| `mdlog` | The files of a `diag_mdlog` session |
| `qmi-nas-sub0`, `qmi-nas-sub1` | One QMI NAS client for each SIM |
| `qmi-uim-sub0`, `qmi-uim-sub1` | One QMI UIM client for each SIM, for the SUCI read |
| `remoteproc` | The modem state, from kernel device events |
| `sockaudit` | The processes that hold a modem channel, from `/proc` |
| `mtk`, `shannon` | Slots for other chipsets, with no events |

The bridge opens three socket families: `AF_UNIX` for the app, `AF_QIPCRTR` for the modem and `AF_NETLINK` for
kernel device events. The seccomp filter refuses every other family and every other netlink protocol.

The decode pool has 2 threads. All frames of one transport go to the same thread, so events keep their modem order.
Each thread keeps its own decoders, normalizers and clock fit. The four stages each have one trait in `nj-core`:
`Transport`, `ProtocolCodec`, `Decoder` and `Normalize`. Internal records never cross the app socket.

Every queue is bounded: 1,024 frames for each decode thread and 4,096 events for the writer thread. A full queue drops
the item and counts it, and the writer tells every sink how many items were lost. A modem reader never waits for a
slow consumer.

The writer thread hands each event, in order, to every sink:

| Sink | Work |
|---|---|
| `ipc` | Writes the event ring file in the state directory, which the IPC server reads for `EventBatch` frames |
| `health` | Updates the health board that the app reads |
| `crash` | Keeps the last 60 seconds of events and writes a crash snapshot after a modem crash report |
| `qrtr` | Keeps a lookup of every QRTR service, so no port outlives a modem restart |
| `restarts` | Keeps the modem restart record, so the app sees each restart once |

The decode threads also fill the raw data ring: DIAG frames, F3 text and QMI indications. It holds at most 131,072
entries and 16 MiB, and drops the oldest entries first. The IPC server streams it to the
[Research tools](/NightJar-Mast/research/overview/) only while research mode is on.

Components register through one file each in `src/wiring/`, which the build finds. A component with a bad entry is
left out and logged, and the other components still start.

## Reads

The read service answers the read commands of the app: the modem build, EFS2 stat, list and read, and QMI requests.
It sends only QMI messages on its read list. It reads file contents only inside `/nv/item_files`, and lists `/`,
`/nv` and the folders inside `/nv/item_files`. One read runs at a time, with a payload cap and a time limit. The
partition backup is a separate command: it copies the partitions on the profile's backup list, read-only, with a
SHA-256 for each file.

## SUCI read

On 5G standalone, the phone can send the subscriber identity in a concealed form (SUCI). Each `qmi-uim` transport
reads the USIM service table of its SIM. If the table lists a SUCI service, the transport also reads the SUCI
settings file. The normalizer turns a complete answer into one `SuciProvisioning` event.

- Every request is a read. The SIM, the modem and the settings stay unchanged.
- The read runs at set-up and after a card status indication that makes a USIM ready.
- An incomplete answer gives no event, and the app shows the state as unknown.

## Guarded writer

The gate in `nj-writer` decides each `WriteRequest` before any executor runs. The first refusal is the result:

1. **Shape.** Exactly one target, a consistent remove flag, and a network type mask that is valid.
2. **Ban.** A write that reaches the IMEI gives `REFUSED_NEVER_TOUCH`. Research mode doesn't change this.
3. **Transaction.** A request without a journal transaction gives `REFUSED_NO_TXN`.
4. **Size and allow table.** A value or an expected previous value over 65,536 bytes is refused. Any EFS path passes.
   A QMI message must be NAS `SetSysSelPref` or PDC `SetSelectedConfig`, with valid TLVs.

The EFS2 executor then reads the current value and compares it with `expect_prev`, which gives `REFUSED_PREV_MISMATCH`
on a difference. It appends a `pending` line to `journal/mutations.jsonl`, writes the file, and reads it back. A match
appends `verified`. A mismatch answers `IO_ERROR` with the value it read, and nothing is written back. The executor
never follows a symbolic link on the modem file system.

Each log line holds `txn`, `ts`, `kind`, `target`, `prev`, `new` and `state`, and each append is synced to disk. A
line cut short by a power loss is ignored, and its change never started. `restore-all` replays the open entries,
newest first, and needs no gate.

Commands that change device state, such as `cmd phone` or `iptables`, run through the exec helper only with the
writer key that the guarded writer holds. A modem reset sends only the DMS operating mode RESET.

A research write carries the research action ID. The gate refuses it while research mode is off on the bridge. It
isn't recorded in the mutation log, so it has no restore.

## Decoder rules

All modem bytes are untrusted input to a root process.

- The workspace lints deny `unwrap_used`, `expect_used`, `panic`, `indexing_slicing` and `arithmetic_side_effects`.
- The release build keeps `overflow-checks = true`.
- Each length field is checked against the remaining bytes and a hard cap before any allocation.
- Only `nj-qrtr` may hold `unsafe` code, and `bridge/ci/ban-scan.sh` fails on any other.
- 41 cargo-fuzz targets cover 20 crates.
- The panic hook writes a crash report and exits with code 101 before any destructor runs.

| Item | Hard cap |
|---|---|
| IPC frame | 1 MiB |
| One event | 64 KiB |
| Transport frame | 64 KiB |
| HDLC frame body | 16 KiB, at most 1 MiB |
| EFS2 file read | 64 KiB |
| QMI TLV area | 65,529 bytes |
| QMI transactions in flight | 64 |

## Crates

The workspace in `bridge/crates` has 30 crates.

| Crates | Part |
|---|---|
| `nj-bridge` | The daemon binary: command line, wiring and threads |
| `nj-core`, `nj-proto` | Shared traits and records, and the generated contract code |
| `nj-qrtr`, `nj-qmi`, `nj-diag`, `nj-hdlc`, `nj-mdlog` | Modem transports, QMI client, DIAG commands and HDLC framing |
| `nj-f3`, `nj-logpkt`, `nj-meta`, `nj-ota`, `nj-mcfg` | Decoders for F3 messages, log packets, the `0x9E` header, RRC and NAS, and MCFG images |
| `nj-efs2`, `nj-backup`, `nj-probe` | EFS2 reads, the partition backup and the read-only probe |
| `nj-writer`, `nj-restore`, `nj-netfilter`, `nj-exec` | The guarded writer, the restore, the firewall chain commands and the fixed command runner |
| `nj-ipc`, `nj-ringbuf`, `nj-peerauth`, `nj-profile` | The IPC server, the event ring, the peer check and the signed profile cache |
| `nj-sandbox`, `nj-health`, `nj-remoteproc`, `nj-sockaudit` | The seccomp filter, the health board, the modem state watcher and the socket audit |
| `nj-mtk`, `nj-shannon` | Transport and codec slots for MediaTek and Samsung Shannon |
