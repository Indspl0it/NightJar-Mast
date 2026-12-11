---
title: License
description: NightJar Mast is licensed under the GNU General Public License, version 3, and bundles third-party data under their own licences.
---

NightJar Mast is licensed under the [GNU General Public License, version 3](https://www.gnu.org/licenses/gpl-3.0.html).
The full text is in `LICENSE` at the repository root, and the app shows it in **Settings** > **About NightJar** >
**Licence**. Copyright the NightJar Mast contributors. A change that you send is licensed the same way.

## Third-party data

`NOTICE` lists the third-party data that the app bundles, and each release updates it before the tag.

| Data | Licence | Source |
|---|---|---|
| OpenStreetMap | ODbL 1.0 | [openstreetmap.org](https://www.openstreetmap.org/copyright) |
| Noto Sans glyphs | SIL OFL 1.1 | [protomaps/basemaps-assets](https://github.com/protomaps/basemaps-assets) |
| GeoNames cities | CC BY 4.0 | [geonames.org](https://www.geonames.org) |
| Carrier names by MCC and MNC | MIT | [pbakondy/mcc-mnc-list](https://github.com/pbakondy/mcc-mnc-list) |

## Map tiles

The map downloads vector tiles from OpenFreeMap. The tiles hold OpenStreetMap data in the OpenMapTiles schema. The map
shows three credits: "© OpenStreetMap contributors", "© OpenMapTiles" and "Tiles: OpenFreeMap". The app bundles no
map region files.

The Noto Sans glyphs draw map labels in Latin, Greek, Cyrillic, Armenian, Hebrew, Arabic, Indic, Thai, Myanmar, Ethiopic
and Khmer scripts. The MapLibre font-maker built them from Noto Sans, copyright 2022 The Noto Project Authors. The
GeoNames list holds the cities of 15,000 people or more for the offline Places search. The carrier list, copyright 2016
Peter Bakondy, names network codes on the map.

The licence texts for OpenStreetMap, OpenMapTiles and OpenFreeMap are in the app assets under `attribution/`.
The Noto Sans licence is `OFL.txt` next to the glyph folder.
