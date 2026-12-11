---
title: Research use
description: Permission for tests on live networks, lab setups, research writes, and the rules that NightJar Mast keeps on itself in every mode.
---

NightJar Mast has a Research screen for a close look at the modem of your own phone. Its tools show raw modem data, and
some of them write to the modem. The [research tools overview](/NightJar-Mast/research/overview/) lists each tool and
marks the ones that write.

## Live networks and labs

A test against a live mobile network needs the carrier's permission. Without it, a test can disrupt other people's
service and may break the law where you are.

Experiments beyond watching normal traffic belong in a shielded lab. [srsRAN](https://www.srsran.com/) and
[Open5GS](https://open5gs.org/) give a private network that nothing reaches from outside. Use a separate test phone
for them.

## Research writes

The bridge writer accepts a research write to any modem file. An unsigned modem configuration goes in as a plain file
write, with no PDC load request. The one write the bridge refuses in every mode is the IMEI.

Research writes aren't permanent features. They have no restore, no automatic revert, and **Restore everything**
doesn't list them. A raw modem write can affect calls.

## Rules Mast keeps

- **Refuse, don't forge.** Mast never sends invented location, a malformed message or a spoofed identity to a network.
  Every message it causes the phone to send stays valid under the 3GPP standards.
- **Stock radio only.** Mast uses no software-defined radio and no transmitter of its own, and never changes the IMEI.
- **Calls.** Mast never blocks, holds or delays a call or a text message, and changes nothing during an active call.
- **Optional data.** You can withhold optional data that the network asks for. The Shield sheet states the cost next
  to each switch, since some networks then drop calls or refuse service.

A change of device identity is illegal in many places, for example under the UK Mobile Telephones (Re-programming) Act
2002.

:::caution
These rules describe how Mast behaves. They aren't legal advice. Laws on radio, privacy and device modification differ
by country, so check your local rules first.
:::
