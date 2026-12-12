---
title: Troubleshooting
description: The recovery ladder for NightJar Mast radio changes, the Monitoring states, and the cause and fix of each problem row.
---

Radio changes come first, because a stuck change can cost service. Each step of the recovery ladder puts back the stock
values that NightJar Mast saved in the change journal. Every other problem shows as a row on the **Monitoring** screen,
with its cause, its effect and one action.

## Recovery ladder

Use the first step that works.

1. **Restore everything** in the app. Open the Protect tab, select **Restore everything**, check each **Now → stock**
   row and select **Restore**. During a call this step restores nothing, so repeat it after the call.
2. The action button of the boot module. In your root manager, tap the action button of the NightJar Mast module. The
   bridge restores without the app, prints one line for each item, and runs even during a call.
3. Remove the boot module in your root manager. Its uninstall step removes the firewall rules at once. After the next
   start, once the modem is up, it runs the same restore as the action button.
4. Safe mode of your root manager, if the phone doesn't finish its start. Safe mode disables all modules, so the boot
   module stays off. Then remove the module as in step 3.
5. Uninstall the app.
6. The partition restore with `fastboot`, if the modem still doesn't work. The
   [offline restore guide](/NightJar-Mast/features/restore/) gives the steps for the partition backup.

Steps 2 and 3 restore each modem and network setting from the journal, and remove the tower blocks that Mast made. They
also reset the module overlay flags, the `njmast_out` and `njmast_tel` firewall chains and the
`persist.nightjar.mast.*` properties. They touch no other chain or property. A
value that you changed after Mast stays as you set it, and a missing SIM is skipped and reported.

:::caution
A phone with a stopped modem can't make emergency calls. Keep a second phone near you until the restore is complete.
:::

Research writes have no restore, and the ladder excludes them.

## Monitoring states

Open **Monitoring** from a part row on the Status screen, or from **Settings**. A problem row appears only on proof of
a fault in a part that should run. Encrypted modem logs, a part this phone lacks and an optional part you didn't
install are never problems.

| State | Meaning |
|---|---|
| **Live** | Every part that should run is running |
| **Starting** | Waiting for data sources |
| **Limited** | A part that should run has a fault |
| **NA** | The state has no reading yet |
| **Unavailable** | This build has no health source |

## Problem rows

**Root.** The row shows "Ungranted since" and a time, and Mast can't read the modem or apply changes. Select
**Grant root**, which opens the Access step, and grant root in your root manager.

**Root bridge.** The row shows "Did not start at", "Stopped at" or "Partly failing since". The Monitoring header shows
**Root bridge off**. Select **Restart**, and restart the phone if the row stays.

**Modem link.** Requests to the modem fail. Select **Restart modem**, and both SIMs lose service for a short time. The
restart is skipped during a call, without root, on a phone with no modem restart entry, or while another restart runs.
After **The modem did not report back in time.**, open Monitoring again for the current state.

**Modem logs.** Mast reads fewer modem events. Select **Restart**. A log stream that another tool of yours holds isn't
a fault.

**Correlator.** Mast still records towers and signal, but gives no verdict. Select **Restart**.

**Store.** New events can't be saved. The row has no action, so restart the phone.

**Checks.** Some checks give no verdict. Select **Restart**. A check that fails too often turns itself off while the
others keep running.

**Protection.** Rules may not apply. Select **Restart**.

**Monitoring service.** Android stopped the service in the background. Select **Restart**. A service that you switched
off yourself shows no problem.

**Boot module.** The Access part shows **Missing**, and monitoring starts only after the first unlock. Select
**Install boot module**, then **Restart now**. Without a root manager that Mast recognises, flash the module zip by hand.

**LSPosed hook.** The Access part shows **Inactive** or **Partly active**. Select **Install guide** and follow
**Install LSPosed**, **Enable NightJar**, **Set the scope** and **Restart the phone**.

## Other states

**Modem updated. Message decoding is paused until NightJar has a matching table.** The modem firmware changed, and Mast
has no message table for the new build. Select **Extract from this phone's modem** or **Restart monitoring**.

**NA** on a Status check. This phone does not show the data of that check to Mast. NA is a normal state and needs no
action. A phone that encrypts its modem logs shows NA on the checks that need modem log messages.

**Learning this area.** The banner shows the day count while Mast learns an area on three distinct days. Rate signals
wait for that period. The banner goes after the third day with data in that area.

**Tower blocked on SIM 1.** Mast blocked a tower with Threat evidence. Select **Remove untrusted mark** on the tower
screen to end the block.

**Block lifted on SIM 1.** The blocked tower was the only tower in range, so Mast lifted the block to keep service. Mast
leaves that tower unblocked in that area from then on.

**Stored data cannot be read**. The store key is lost. **Start fresh** deletes the old data and opens a new store. A
failed App lock check shows **Unlock NightJar to start fresh.**

**Restore everything** reports the changes that didn't go back. Open it again once the bridge is connected. A setting
without a saved stock value shows **Stock value not saved** and stays as it is.

**Paused** with **The phone changed it back** on Protect. The phone, the carrier or OEM software reset the setting two
times in a row, and Mast stopped setting it. A reload after a restart, a SIM change or a radio power-on never causes
this state. Select **Resume** to apply the value again at once. A phone restart is not necessary. While the feature is
paused, your own change in the phone settings works.

**Replay** shows **0 events of the needed type in this range** for a detector. The recorder holds no event that this
detector reads in the selected range, so its 0 findings say nothing. Select **All recorded** or a wider range.

**Map data for this area: none. The phone is offline.** The map has no stored tiles for this area. Mast downloads the
tiles when a connection exists. **Clear map data** in Settings deletes all stored tiles.

## Report a problem

Open an issue with the bug report template on [GitHub](https://github.com/Indspl0it/NightJar-Mast/issues). Give the
phone model, the Android build and the install level, and remove every real identifier from logs first. Security
problems go through the [security policy](/NightJar-Mast/security/).
