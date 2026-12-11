# NightJar Mast website

The documentation website for NightJar Mast, built with [Astro](https://astro.build/) and
[Starlight](https://starlight.astro.build/). GitHub Pages publishes it at https://indspl0it.github.io/NightJar-Mast/.

## Requirements

- Node.js 22 or newer

## Commands

Run these commands in this folder:

| Command | Action |
|---|---|
| `npm ci` | Installs the dependencies |
| `npm run dev` | Starts a local server at `http://localhost:4321/NightJar-Mast/` |
| `npm run build` | Builds the site to `dist/`. The build stops when a page has a broken internal link. |
| `npm run preview` | Serves the built site |

## Checks

Run these scripts from the repository root before each change:

| Script | Check |
|---|---|
| `python website/scripts/prose_check.py` | Writing rules: no question marks, no banned openers, no filler words |
| `python website/scripts/label_check.py` | Each bold label matches a string of the app |
| `python website/scripts/privacy_scan.py` | No identifiers, internal paths or tracking IDs |

## Content

- Pages: `src/content/docs/`. The sidebar is in `astro.config.mjs`.
- Structure diagrams: one Python script per diagram in `diagrams/`, built on `diagrams/njdiagram.py`. Run
  `python <name>.py` in that folder. It writes `src/assets/diagrams/<name>.svg`.
- Flow diagrams: Mermaid code blocks in the pages, drawn in the browser by `astro-mermaid`.
- Screenshots: `src/assets/screens/`, made by `scripts/copy_screenshots.py`.
