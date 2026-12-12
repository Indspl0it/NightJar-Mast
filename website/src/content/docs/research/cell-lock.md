---
title: Tower and band lock
description: The research lock of one SIM to one LTE or NR tower and band, with its ranges, results and removal.
---

**Tower and band lock** holds one SIM on one LTE or NR tower and band, for tests on a known tower. It is in the **Modem**
group of the **Research** tab. It needs the LSPosed module and an OEM radio service that the device profile names. On
the reference profile that is the OPLUS `ISubsysRadio` service, called through the `ril` part of the
[OEM extension](/NightJar-Mast/internals/device-layer/#oplus-extension).

:::caution
A lock limits the SIM to one tower and band for data and calls. NightJar never removes a lock by itself. Tap
**Remove lock** when the test ends.
:::

## Lock a tower

1. Open **Research**, then **Tower and band lock**.
2. Pick the **SIM** and the **Network type**: **LTE** or **NR**.
3. Type the **ARFCN** and the **PCI**. **Band** is optional.
4. Open **Advanced** for **SCS code**, **Lock mode**, **Enforce** and **GSM 1900 band** if the test needs them.
5. Tap **Lock**.

| Field | LTE | NR |
|---|---|---|
| **ARFCN** | 0 to 262,143 | 0 to 3,279,165 |
| **PCI** | 0 to 503 | 0 to 1,007 |
| **Band** | 0 to 1,023 | 0 to 1,023 |
| **SCS code** | 0 | 0 to 255 |
| **Lock mode** | 0 to 255 | 0 to 255 |

A 0 in an optional field means "not set". The exact meaning of the band, SCS code and lock mode values is not verified
on a phone.

## Lock path

```mermaid
flowchart TD
    A[Audit row] --> J[Journal record begins]
    J --> H[Hook checks again]
    H -->|check fails| R[Refused]
    H --> O[OEM radio service]
    O -->|call fails| U[Unsent]
    O --> M[Modem answer]
    M -->|0| C[Record committed]
    M -->|other value| F[Record failed]
    M -->|none| N[Unanswered]
```

The journal record has the trigger `research`. It holds the lock values and no previous value. The hook checks
every range, the SIM slot and the capability before it calls the OEM service.

## Results

NightJar can't read a lock back, so the result is the modem's answer.

| Result text | Cause |
|---|---|
| "The modem accepted the lock. NightJar cannot read the lock back." | The modem answered 0 |
| "Refused. NightJar sent nothing." | A check failed before the call |
| "Unsent. The modem state did not change." | The call never reached the modem |
| "Unanswered. The result is not known." | The modem gave no answer. Check the SIM service and remove the lock if needed. |

## Remove the lock

Pick the **SIM** and the **Network type** of the lock, then tap **Remove lock**. A removal needs no capability check.
