# Research use

NightJar Mast has a Research screen for people who want a closer look at their own phone's modem. It shows raw
modem data, and some of its tools can affect calls.

## Live networks need permission

Testing against a live mobile network needs the carrier's permission. Without it, tests can disrupt other people's
service and may be illegal where you are. If you do not have permission, do not run them.

## Use a lab for experiments

Experiments that go beyond watching normal traffic belong in a lab. Use srsRAN and Open5GS in a shielded setup, so
that nothing you send reaches a public network. Use a lab phone, not your daily phone.

## What the app does

A raw modem write can affect calls. NightJar does not restore research writes for you. The bridge writes any modem file, so an unsigned modem configuration goes in as a file write; it has no PDC load request, and the IMEI item is never written.

In Research mode, NightJar refuses only one write: the IMEI. All other research writes are your choice. See the [guardrails](guardrails.md) page.
