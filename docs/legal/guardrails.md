# Guardrails

NightJar Mast is a defensive app. It watches what your phone's modem reports and can react to what it sees. This page
states the limits NightJar keeps on itself. It gives the legal and ethical reasons for them. It names the part of the app that
enforces each one.

## Refuse, don't forge

NightJar never sends invented data to a network. It does not send a made-up location, a malformed message or a
spoofed identity. When a request would need any of these, NightJar refuses it. The same applies in Research mode:
no setting can disable this.

Every message that NightJar causes the phone to send stays valid under the 3GPP standards. NightJar does not craft, inject or change
signalling in ways a normal phone would not.

Enforced by: the bridge writer. It refuses every IMEI write in every mode.

## No radio transmitters, no jamming, no identity changes

- NightJar does not use software-defined radio or any transmitter of its own. The phone transmits only as a normal
  phone would, through its own modem.
- NightJar does not interfere with or block other people's radio signals.
- NightJar never changes the phone's IMEI. To change a device identity is illegal in many places. The UK Mobile
  Telephones (Re-programming) Act 2002 is one example.

Enforced by: the bridge writer. It refuses every IMEI write, whatever the app asks for.

## NightJar stops when the phone fights back

Some phones or carrier services reset a setting that NightJar applied. NightJar applies it again once. If the phone resets the same setting a second time in a row, NightJar stops, keeps the value that the phone chose, and tells you the count. Your own taps always apply at once.

Enforced by: the drift ledger of the reconciler.

## Calls are never blocked

NightJar never blocks, holds or delays a call or a text message. During an active call NightJar changes nothing. It never
withholds or falsifies the location or identity of the phone.

Enforced by: NightJar has no code that blocks, holds or rejects calls or text messages. It reports them and does nothing more.

## Withholding optional data is your choice, with a cost

You can choose to withhold optional data that the network asks for, such as extra identity or location details. That
is your decision. It has a cost: some networks may drop calls, refuse service or work less well. NightJar says
this in plain words before you set it to On. You can restore the old setting at any time. During a call, NightJar changes nothing.

Enforced by: the wording on the Shield sheet. It states the cost next to the switch.

## Raw modem writes are your responsibility

Research mode can show low-level modem settings. A write to them can affect calls. The Research screen tells you this
in plain words. See the [research use](research-use.md) page.

Enforced by: the warning on the Research screen.

## What these limits do not cover

These limits describe NightJar's own behaviour. They are not legal advice. Laws about radio, privacy and device
modification differ by country. Check your local rules before you test anything beyond normal use.
