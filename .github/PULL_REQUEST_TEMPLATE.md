## What this changes and why

Describe the change in a few short sentences. Say why you need it.

## What must be true

Write each requirement the change meets in words. Show the proof next to it.

| Criterion (in words) | Proof (test name, command output, screenshot or device log) |
|---|---|
| | |

## Checks I ran

List each command and its result.

- [ ] `./gradlew check`
- [ ] Bridge checks, if the bridge changed: `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo test`

## What I did not test

Say what you did not test and why. For example: "The device step needs a lab phone."

## Safety

- [ ] No change touches emergency calls.
- [ ] Modem writes go through the guarded writer only.
- [ ] No real IMSI, IMEI, phone number or cell ID is in the change.
- [ ] If this branch contains commits from another branch, I named that branch here:
