---
title: Contributing
description: The code rules, writing rules, tests, screenshot workflow, git hooks and pull request expectations for changes to NightJar Mast.
---

NightJar Mast runs as root and writes to the modem, so a wrong change can cut voice calls or leave a radio setting
changed. These rules hold for every pull request. Most are enforced by lint, the git hooks or the `contract-guard`
workflow. [Architecture](/NightJar-Mast/internals/architecture/) explains the boundaries that they protect.

## Code rules

**Radio writes.** Every modem, NV, EFS2 or network-policy write goes through the bridge writer inside a change journal
transaction. The old value is saved first and the new value is read back. Tests and scripts use the same path, and
nothing else writes to the modem.

**IMEI.** The bridge never writes the IMEI. It is the one hard ban, with no override.

**Network.** Only `net/downloader` makes network requests, and only to allow-listed hosts.

**Bridge decoders.** Modem input never causes a panic. The decoder crates deny `unwrap`, unchecked indexing and slicing,
and unchecked arithmetic. Every length field is checked against the remaining bytes and a hard cap before allocation.
Each decoder has golden-frame tests and a cargo-fuzz target.

**Bridge sockets.** The bridge opens no network socket and runs no command that a caller supplies. Only the socket crate
holds `unsafe`, and each block carries a `SAFETY` comment.

**Events.** The code is event-driven. A failure waits for the next event that can change the outcome. Polling, retry
loops, backoff and periodic timers don't pass review.

**Layers.** Detectors, policy and screens see only normalized events and capability IDs. They never import a chipset
backend or an OEM module.

**Device facts.** Models, firmware builds, OEM names, modem log strings, NV items and EFS paths go into profile data
files. Kotlin and Rust logic never holds them.

**Registration.** A new part joins through Hilt `@IntoSet` or `@IntoMap`, or through asset discovery, never through a
shared list.

**Identifiers.** Logs, tests, fixtures, commits and issues hold synthetic values only, such as PLMN `001-01` and IMSI
`001010000000001`.

`.github/frozen-paths.txt` lists the contract paths, among them `settings.gradle.kts`, the version catalog and the
protobuf contract. A pull request that edits one needs the label `contract-change`.

## Writing rules

These rules cover every user-visible string and the website.

- Follow ASD-STE100: active voice, at most 20 words in an instruction and 25 in a description.
- Write plain technical statements, with no chatty text and no text about the text.
- Use no question marks. Headings are noun phrases.
- Open no sentence or heading with What, How, Why, When, Where, Who, Not or No.
- Use the app terms: Secure, Info, Suspicious and Threat, Detect, Prevent and Lockdown, "alert" and "OEM".
- Keep status calm. Encrypted modem logs and unknown states are neutral, never a fault.
- Give the normal causes next to each trigger.
- Put English strings in the resources of the module that owns them.

## Tests

| Change | Required test |
|---|---|
| Kotlin code | Unit test on the `:core:api` fakes |
| Detector | Positive and negative replay fixtures |
| Bridge decoder | Golden frames and a fuzz target |
| Device profile | Profile lint and the replay tests |

Coroutine tests use `runTest` and Turbine, with no mocking library. Never disable, skip or ignore a failing test or lint
rule.

UI modules have Roborazzi screenshot tests on fake state. After a screen change, record that module with
`./gradlew :ui:feature-protect:recordRoborazziDebug`, inspect every image and commit the images with the change. CI
does not run the screenshot tests. Run `nightjarScreenshot` on your own computer before you send the change, so any
pixel change gets a reviewed re-record.

## Git hooks

Enable the hooks once for each clone:

```sh
git config core.hooksPath .githooks
```

| Hook | Refuses |
|---|---|
| `pre-commit` | A commit on `main`, and a staged Markdown file outside `docs/`, `website/`, `.github/` and the four root files |
| `commit-msg` | A requirement ID |
| `pre-merge-commit` | A merge commit on `main` |
| `pre-push` | A push that updates or deletes `main` on a remote |

Work on a branch named `dev-<short-description>`. Keep each commit small and buildable, with an imperative subject and
the reason in the body. Commits carry the author identity only.

## Pull requests and issues

The pull request template asks for the change and its reason, each criterion with its proof, and the checks you ran.
It also asks for the parts you didn't test. Run at least `./gradlew check`, plus the
[bridge checks](/NightJar-Mast/dev/building/) for a bridge change.

The issue templates are bug report, device report and feature request. Report a security problem through the
[security policy](/NightJar-Mast/security/), never in an issue.

NightJar Mast is licensed under the GNU General Public License, version 3, and every change you send is licensed the
same way.
