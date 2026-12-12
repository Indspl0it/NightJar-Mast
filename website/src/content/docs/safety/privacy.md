---
title: Privacy
description: The data NightJar Mast keeps on the phone, its one download path, the encrypted store, log and export masking, its Keystore keys and permissions.
---

NightJar Mast keeps everything it records on the phone and uploads nothing. Its one network path downloads map tiles.
The root bridge talks to the modem and the app over local sockets only, and its seccomp filter refuses every network
socket family.

## Network path

Only `net/downloader` may hold an HTTP client, and a custom lint rule fails the build if any other module does. The
allow-list holds one host, `tiles.openfreemap.org`, and one path form, the vector tile at a zoom, column and row. The
downloader fetches the tiles for the area around the phone, and Mast stores them for offline use. Mast downloads no
region files. **Clear map data** in Settings deletes the stored tiles.

Each request is an HTTPS GET with a fixed set of headers, no cookies and the same user agent on every phone. A leak
scanner blocks any request that carries an identifier, a cell identity or an area code. Mast makes no lookup of a
single tower on a server, and it bundles no analytics, crash reporting or telemetry library.
[Map data](/NightJar-Mast/features/map-data/) lists every request check.

## Data on the phone

- The history is a SQLCipher database whose key the Android Keystore wraps. A release build always encrypts it.
- A debug build that you make yourself uses a plain database unless you set `nightjar.debugDbEncryption=true`.
- Modem log captures are encrypted files with a separate key.
- SIM serial numbers and Wi-Fi names are stored only as HMAC-SHA256 values.
- Location fixes need the location permission, and Mast stores them on the phone only.
- Android backup is off for the app.

The Places rules read the precise location in the background, on the phone. [History](/NightJar-Mast/features/history/)
covers the store, the retention windows and **Remove history**.

## Logs

All app code logs through one redacting logger, and a lint rule rejects any other log call. With
**Mask identifiers in logs** on, the default, the logger masks the middle digits of each long digit run. That covers
IMSI, IMEI, ICCID and phone numbers, shown as `IMSI ***0001` in the setting. Turn it off only to debug your own phone.

## Exports

An export leaves the phone only through the Android share sheet, to an app that you pick. **Hide SIM and phone IDs**
is on by default, and it masks this phone's identifiers and rounds positions to about 1 km.
[Export](/NightJar-Mast/features/export/) describes the masking in full.

## Keystore keys

Mast owns three named Keystore keys: the store key wrap, the export signing key and the replay capture key. It deletes
a key only by its exact name, after a permanent key error or a full removal of its data. It never enumerates the
Keystore and never touches another app's keys, such as passkeys.

## Permissions

| Permission | Use |
|---|---|
| Location, fine and background | Places rules and location fixes |
| Phone state | Call state of each SIM, read only |
| Network state | Wi-Fi connection for the Wi-Fi rules |
| Notifications | Alerts and the ongoing notice |
| Foreground service | Monitoring, map tile downloads and replays |
| Query all packages | UIDs of the packages a profile lists |
| Internet | Declared by `net/downloader` only |

Mast asks for no SMS permission and no call permission, and it never reads a phone number. The package query serves
the telemetry firewall, which reads only the UID of each listed package.
