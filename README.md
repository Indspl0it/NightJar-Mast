<p align="center">
  <img src="https://raw.githubusercontent.com/Indspl0it/NightJar-Mast/main/website/public/favicon.svg" width="96" alt="NightJar Mast logo">
</p>

<h1 align="center">NightJar Mast</h1>

<p align="center">A cellular security toolkit for rooted Android phones.</p>

NightJar Mast monitors the modem for interception and tracking attempts and hardens the radio configuration. It gives
researchers direct access to the modem's diagnostic and control interfaces.

A Rust daemon runs as root, opens QRTR sockets to the modem, subscribes to QMI indications and collects DIAG log
packets. An optional LSPosed hook in `com.android.phone` supplies RIL events. Detectors are declared in YAML and cover
ciphering, identity and positioning requests, cell parameters, SIM state and modem faults. Findings that belong
together become one alert with a verdict of Info, Suspicious or Threat. The research tools work on the same transport:
a QMI console, an NV explorer, DIAG log masks, and replay of recorded events through any detector.

The version on `main` is 0.5.1. Install it only on a phone that you can recover.

## Requirements

- Android 14 or later, rooted with Magisk, KernelSU or APatch.
- A Qualcomm modem for the modem checks. Other phones run on Android radio data only.
- Optional: the boot module, to start monitoring at boot.
- Optional: LSPosed, for telephony events that no public API exposes.

## Install

1. Install the APK and open NightJar Mast.
2. Grant root on the Access step of the first run.
3. Optionally flash the boot module zip in your root manager.
4. Optionally enable the LSPosed module and set its scope.

The [install guide](https://indspl0it.github.io/NightJar-Mast/install/) covers each step, updates and removal. Read the
[radio change cautions](https://indspl0it.github.io/NightJar-Mast/safety/radio-cautions/) before you turn on Protect.

## Documentation

- [Introduction](https://indspl0it.github.io/NightJar-Mast/intro/)
- [Architecture](https://indspl0it.github.io/NightJar-Mast/internals/architecture/)
- [Compatibility](https://indspl0it.github.io/NightJar-Mast/help/compatibility/)
- [Troubleshooting](https://indspl0it.github.io/NightJar-Mast/help/troubleshooting/)
- [Privacy](https://indspl0it.github.io/NightJar-Mast/safety/privacy/)
- [Building from source](https://indspl0it.github.io/NightJar-Mast/dev/building/)

## Project

- [Contributing](CONTRIBUTING.md)
- [Security policy](SECURITY.md)
- [Changelog](CHANGELOG.md)

NightJar Mast is licensed under the GNU General Public License, version 3. See [LICENSE](LICENSE), and
[NOTICE](NOTICE) for bundled third-party data.
