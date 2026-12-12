---
title: Map data
description: The base map of NightJar Mast, the tile host, the download run, and the map data that stays on the phone.
---

The Map screen of NightJar Mast draws vector tiles from OpenFreeMap. Mast downloads the tiles for the area around
the phone and stores them, so the map also works offline. `net/downloader` does the work, and it is the only module
of Mast with network access.

## Tile host

The bundled allow-list names one host and one path.

| Item | Value |
|---|---|
| Host | `tiles.openfreemap.org` |
| Path | `/planet/latest/{zoom}/{x}/{y}.pbf` |
| Zoom levels | 0 to 14 |
| Largest tile | 4 MiB |

A request to another host or path is blocked before it leaves the phone.

## Download events

Mast has no map prompt and no map setting. Three events plan a download.

| Event | Area that Mast plans |
|---|---|
| A new position from the location history, with an accuracy of 2 km or better | A circle of 50 km around the position, zoom 0 to 14 |
| The position that the Map screen shows | The same circle |
| The Map screen camera stops on an area without stored tiles | Blocks of 4 x 4 tiles at the zoom on screen and the two zoom levels below it |

Mast never asks the phone for a position for the map. An area that is stored or planned is not planned again. The
app start continues each download that did not finish.

The centre of the circle moves to a grid of 0.0625 degrees before the plan. The plan and the requests show the
grid point and whole tile blocks, never the position.

## Download run

Each event queues one unique job. The job needs a connection of any type, on home or roaming networks. Android Data
Saver, the background data restriction and the system roaming setting can hold it.

```mermaid
flowchart LR
    P[Position or map camera] --> A[Area plan]
    A -->|area already stored| M[Map screen]
    A -->|new area| J[Download job]
    J --> R[Paced tile requests]
    R --> H[tiles.openfreemap.org]
    H --> F[Offline tile file]
    F --> M
```

The job splits a circle into downloads of at most 3,000 tiles and 50 MB each, lowest zoom first. It runs as
foreground work with the notification **Downloading the map** on the channel **Map download**. The notification
shows the progress, for example "150 of 3000 tiles".

A failed download keeps its area pending. The next position, camera stop or app start continues it. Mast uses no
timer and no retry loop for it.

## Request pacing

| Setting | Value |
|---|---|
| Gap between two requests | Random, 50 ms to 250 ms |
| Requests that start in one second | 4 at most |
| Tile order | Random in each download |

## Request checks

Each request passes the request auditor before it leaves the phone.

- HTTPS only, with the system certificate store. Cleartext traffic is off.
- The host matches the allow-list exactly, and the path matches the tile path.
- Headers only from this set: `Host`, `User-Agent`, `Accept`, `Accept-Encoding`, `Range`.
- The `User-Agent` is the same fixed text on each phone.
- A tile request must be in the area of a download that is active.

The leak scanner blocks a request that holds a device identifier, a SIM identifier, a cell identity or a recent
position. A blocked request fails its download. The download log keeps each request with its outcome for 90 days.

## Storage

Each downloaded area is one MBTiles file in the private storage of the app. Android backups do not include these
files. The map reads its tiles only from these files.

| Rule | Value |
|---|---|
| Cap for all automatic areas | 1 GB |
| Above the cap | Mast removes the automatic area with the oldest use first |
| Area without use for 180 days | Removed at the start of the next download job |
| Short storage | The map reads "Map data needs 40 MB of free storage." with the estimated amount |

## Map messages

| Message | Condition |
|---|---|
| **Map for this area: downloading.** | A download for the area is active |
| **Map for this area: not downloaded.** | The area has no tiles yet |
| **Offline. Towers only.** | The area has no tiles and the phone has no connection |
| **Map source unavailable. Towers only.** | The tile host does not serve the tile path |
| **Map download: not available.** | The build has no tile host in its allow-list |

Towers, the path, alerts and places stay visible in each of these conditions.

## Map data in Settings

Open **Settings**, then **Map data**.

| Part | Shows | Actions |
|---|---|---|
| Summary | The count of **Regions** and their size **On this phone** | |
| **Regions** | Each stored area with its update date and size, or **Nothing downloaded** | |
| **Clear map data** | The result: **Clearing…**, then **Map data is cleared.** | Removes all stored map data |
| **Download log** | Each request as **downloaded**, **no change**, **failed** or **Blocked** | |

**Clear map data** applies immediately. It stops the active download and removes each stored and planned area with
its file. If a file stays, the sheet reads "1 region could not be removed. Clear the map data again." The Map
screen plans new tiles the next time that you open it.

## Attribution

The app bundles the map credits OpenFreeMap, © OpenMapTiles and © OpenStreetMap contributors (ODbL 1.0). Their
licence texts are in the app assets under `attribution/`. The [license page](/NightJar-Mast/license/) lists all
bundled data.
