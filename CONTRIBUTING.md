# Contributing

NightJar Mast runs as root and writes to the modem, so a wrong change can cut voice calls or leave a radio setting
changed. Read the [contributing guide](https://indspl0it.github.io/NightJar-Mast/dev/contributing/) before you open a
pull request.

## Key rules

- Every modem write goes through the bridge writer and the change journal.
- The bridge never writes the IMEI.
- Only `net/downloader` makes network requests.
- Bridge decoders never panic on modem input, and each has a fuzz target.
- The code is event-driven, with no polling, retry loops or periodic timers.
- Logs, tests and commits use synthetic identifiers only, such as PLMN `001-01` and IMSI `001010000000001`.

## Before a pull request

```sh
git config core.hooksPath .githooks
python build.py --test
./gradlew check
```

A bridge change also needs the [bridge checks](https://indspl0it.github.io/NightJar-Mast/dev/building/). Never disable a
failing test or lint rule.

## Guides

- [Building](https://indspl0it.github.io/NightJar-Mast/dev/building/)
- [Add a detector](https://indspl0it.github.io/NightJar-Mast/dev/add-detector/)
- [Add a phone](https://indspl0it.github.io/NightJar-Mast/dev/add-phone/)
- [Security policy](SECURITY.md)

Every change you send is licensed under the GNU General Public License, version 3.
