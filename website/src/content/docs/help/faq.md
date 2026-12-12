---
title: FAQ
description: Short answers about root, network use, battery, two SIMs, alerts, calls, phones without a Qualcomm modem and where the documentation is.
---

## Root use

NightJar Mast needs root to start its Rust root bridge, the only part that talks to the modem. The first run asks for
root on the Access step, and **Continue** stays off until root is granted. [Architecture](/NightJar-Mast/internals/architecture/)
describes the bridge.

## Data sent to servers

Mast uploads nothing. Its only requests download map tiles for the area around the phone from `tiles.openfreemap.org`.
[Privacy](/NightJar-Mast/safety/privacy/) covers the details.

## Battery use

Mast is event-driven and writes a row only when a tower, a signal or a state changes. Its two periodic jobs are the
daily retention job and the hourly rollup, which waits while the battery is low. The **Cost** part of the Monitoring
screen shows the daily battery cost.

## Two SIMs

Each SIM has its own checks, learning period and alerts. If the other SIM saw the same event, the alert says so,
which points to the network rather than a fake tower.

## Area learning

Mast learns an area on three distinct days. During that period the banner **Learning this area** shows the day count,
and rate signals wait. Other checks work from the first day.

## NA on a Status check

**NA** means that this phone does not show the data of that check to Mast. It is a normal state, and Status can still
read Secure. A phone that encrypts its modem logs shows NA on the checks that need modem log messages.

## Weak signals and alerts

An alert needs a medium or strong signal. A weak signal alone opens an Info row only. Info rows fold by day on the
Timeline, and Info detail stays for 7 days. Only Suspicious and Threat alerts count in the Timeline alert tile, the
day counts, the Timeline tab badge and the **Last 7 days** count on Status. Info rows are in the list under **All**.

## After an alert

Compare the evidence and normal causes of the alert with your activity at that time, such as travel or a new SIM.
**Lock down** applies the Lockdown level now, **Mark untrusted** blocks that tower while the mark stays, and **Export**
keeps a copy.

## Automatic tower block

Threat evidence marks a tower Untrusted, and Mast blocks it. Mast applies the block only outside a call. If no other
tower is in range, Mast lifts the block, notifies you, and leaves that tower unblocked in that area from then on. A tower
that you mark yourself stays blocked until you remove the mark. **Restore everything** removes the blocks that Mast
made.

## Settings after a restart

After a phone start, a modem restart, a SIM change or a radio power-on, the phone can load its stock settings again.
Mast puts its values back without a phone restart, and these reloads never pause a feature. Only two resets by the
phone in a row pause it. Protect then shows **Paused** and **Resume**.

## Mast and calls

During an active call Mast changes nothing, and pending changes apply when the call ends. Mast never blocks, holds or
rejects a call or a text message. [Radio change cautions](/NightJar-Mast/safety/radio-cautions/) covers emergency calls.

## Phones without a Qualcomm modem

A MediaTek, Samsung Shannon or unknown phone uses a generic profile with Android radio data only. Checks that need
modem data show NA. [Compatibility](/NightJar-Mast/help/compatibility/) lists the profiles.

## Documentation

The website is the documentation for Mast. The app shows short texts on each screen. Its guide in Settings holds the
**Legend**, the **Limits** page and the **How it works** page.
