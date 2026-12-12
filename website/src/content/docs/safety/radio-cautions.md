---
title: Radio change cautions
description: The effect of NightJar Mast radio changes on voice and coverage for each SIM, the call rule, emergency calls and modem restarts.
---

NightJar Mast changes network types, modem settings and call settings for each SIM. A change can remove coverage or
a feature, and in some places it removes the voice path. Read these effects before you select a level above Detect or
turn on a shield.

:::caution
Install Mast on a phone that you can recover, and make the modem partition backup before the first radio change. The
steps are in [backups and Restore everything](/NightJar-Mast/features/restore/).
:::

## Voice on each SIM

A call needs a network type that carries voice. With 2G off, that means voice over LTE (VoLTE), or 3G where the
network still has it. Before **Block 2G** turns 2G off on a SIM, Mast checks the IMS voice registration of that SIM:

- **VoLTE registered:** 2G goes off.
- **VoLTE unregistered:** Mast turns VoLTE on through the phone's own switch. 2G stays on until the network confirms
  voice.
- **VoLTE off by your setting:** 2G stays on, and Mast leaves your setting alone.
- **VoLTE unreadable or unchangeable:** 2G stays on.
- **Call active:** 2G stays on, and VoLTE goes on after the call.

If voice is still unregistered after VoLTE went on, Mast puts VoLTE back and keeps 2G on. The VoLTE change is in the
change journal, so Restore everything reverts it too. Protect shows one line for the SIM in each case, for example
**2G stays on for now. NightJar turned VoLTE on for this SIM. 2G goes off when the network confirms that voice calls work.**

## Coverage

- **Block 2G** leaves you without service where only 2G exists.
- **Block 3G** leaves you without service where only 3G exists.
- **Wi-Fi calling control** stops Wi-Fi calling at Lockdown. It stops VoLTE only where calls can fall back to an older
  network.
- **Airplane mode on attack** cuts calls, SMS and mobile data until you restore the radio. It runs only after you set
  it to On.
- **Prefer 5G standalone** works only where the carrier offers standalone 5G and the SIM holds the key that conceals
  its permanent ID.

## Tower blocks

Mast marks a tower Untrusted from Threat evidence and blocks it on that SIM. The signal can be weaker on the next tower.

- The block applies after a call ends, never during a call.
- If the SIM finds no other tower, Mast lifts the block at once and notifies you. The SIM keeps its service.
- Mast does not block that tower again in that area.
- A tower that you marked Untrusted stays blocked, also where no other tower exists. Remove the mark to end the block.
- **Restore everything** removes each automatic block.

## Call rule

During an active call, Mast changes nothing. A call that rings, dials, is active or is on hold on any SIM counts. A
change that arrives during a call waits, and the reconciler applies all waiting changes once, at the call-ended event.
The Status screen shows the banner **Call active** while it lasts.

**Restore everything** restores nothing during a call and says so. **Apply now** is skipped during a call. The action
button of the boot module is the one exception, because it runs in the root manager without the app. It restores at
once, even during a call. Mast never blocks, holds or rejects a call or a text message.

## Emergency calls

Mast reads the emergency call state from the Android call service through the root helper. Android applies the
emergency number lists of the SIM, the network and the country, so Mast keeps no number list of its own.

- Android still permits 2G and 3G for an emergency call with **Block 2G** or **Block 3G** on.
- With **Require encryption** on, the modem still permits an unencrypted connection for an emergency call.
- Emergency calls still work with **Airplane mode on attack**.
- The encryption, identity, location and downgrade detectors, among others, stay quiet during an emergency call. The
  standards permit null encryption for emergency calls only.

If the root helper can't answer, a call counts as a normal call. Mast still changes nothing during it. Only the
quiet-during-emergency detectors lose their quiet.

:::caution
A phone with a stopped modem can't make emergency calls. If the modem stops after a change, keep a second phone near
you until the restore is complete.
:::

## Modem restarts

Some modem settings take effect only at the next modem start. **Apply now** restarts the modem so that they apply
without a phone restart. Both SIMs lose service for about 30 to 40 seconds.

## Settings the phone resets

Some phones and carrier services reset a setting that Mast applied. Mast applies it again. After a phone start, a
modem restart, a SIM change or a radio power-on, the phone can load its stock settings again. Mast puts its value
back, and this reload never counts as a reset. Two resets of the same setting in a row, with no such event between
them, pause the feature. Mast keeps the value the phone chose and shows **Paused** with **Resume**. A paused feature holds
nothing in the phone process. Your own taps always apply at once.

## Old values

Before each change, Mast saves the old value in the change journal, and after it, Mast reads the new value back. A
read-back mismatch is reported as a failed change, with no retry. An unreadable old value doesn't stop the change, and
Mast shows **Change applied. Restore everything cannot restore the old setting.**
