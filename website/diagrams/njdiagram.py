"""Small SVG drawing kit for the structural diagrams of the NightJar Mast website.

Each diagram is a Python script next to this file. It places zones, boxes and connectors by hand on a fixed
canvas, so the layout stays deliberate and stable. Run a script to write its SVG into src/assets/diagrams/.

The palette comes from the app theme. Every diagram is a dark card, in the light and the dark page.
"""
from __future__ import annotations

from pathlib import Path
from xml.sax.saxutils import escape

BG = "#111318"
ZONE_FILL = "#16191e"
ZONE_STROKE = "#4a515c"
BOX_FILL = "#1e2228"
NJ_STROKE = "#a6c8ff"
SYS_STROKE = "#5b626e"
TEXT = "#e2e6ee"
MUTED = "#9aa1ad"
LINE = "#808794"
FONT = "Roboto, 'Segoe UI', system-ui, sans-serif"

ASSETS = Path(__file__).resolve().parent.parent / "src" / "assets" / "diagrams"


class Diagram:
    """One SVG canvas. Coordinates are in pixels from the top left corner."""

    def __init__(self, width: int, height: int, title: str) -> None:
        self.width = width
        self.height = height
        self.title = title
        self.parts: list[str] = []

    # Containers -------------------------------------------------------------------------------------------

    def frame(self, x: float, y: float, w: float, h: float, caption: str) -> None:
        """A solid outer frame, for example the phone. The caption sits at the top right."""
        self.parts.append(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="18" fill="none" '
                          f'stroke="{ZONE_STROKE}" stroke-width="1.5"/>')
        self.label(x + w - 14, y + 22, caption.upper(), anchor="end", size=12, weight=600)

    def zone(self, x: float, y: float, w: float, h: float, caption: str, accent: bool = False) -> None:
        """A dashed process or trust boundary with an upper-case caption at the top left."""
        stroke = NJ_STROKE if accent else ZONE_STROKE
        self.parts.append(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="10" fill="{ZONE_FILL}" '
                          f'stroke="{stroke}" stroke-width="1.2" stroke-dasharray="6 4"/>')
        self.label(x + 12, y + 19, caption.upper(), size=12, weight=600, spacing="0.04em")

    # Components -------------------------------------------------------------------------------------------

    def box(self, x: float, y: float, w: float, h: float, title: str, sub: str | None = None,
            nj: bool = True, cylinder: bool = False) -> None:
        """A component. nj=True draws the accent border of a NightJar Mast part; False draws a system part."""
        stroke = NJ_STROKE if nj else SYS_STROKE
        if cylinder:
            ry = 6
            self.parts.append(
                f'<path d="M{x},{y + ry} a{w / 2},{ry} 0 0 0 {w},0 v{h - 2 * ry} a{w / 2},{ry} 0 0 1 {-w},0 z" '
                f'fill="{BOX_FILL}" stroke="{stroke}" stroke-width="1.2"/>')
            self.parts.append(f'<ellipse cx="{x + w / 2}" cy="{y + ry}" rx="{w / 2}" ry="{ry}" fill="{BOX_FILL}" '
                              f'stroke="{stroke}" stroke-width="1.2"/>')
            y += 5
        else:
            self.parts.append(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="6" fill="{BOX_FILL}" '
                              f'stroke="{stroke}" stroke-width="1.2"/>')
        cx = x + w / 2
        if sub:
            self.label(cx, y + h / 2 - 3, title, anchor="middle", size=14, weight=600, color=TEXT)
            self.label(cx, y + h / 2 + 13, sub, anchor="middle", size=11)
        else:
            self.label(cx, y + h / 2 + 5, title, anchor="middle", size=14, weight=600, color=TEXT)

    # Connectors and text ----------------------------------------------------------------------------------

    def arrow(self, points: list[tuple[float, float]], both: bool = False, dashed: bool = False) -> None:
        """An orthogonal connector through the given points, with an arrow head at the end (and the start)."""
        d = "M" + " L".join(f"{px},{py}" for px, py in points)
        start = ' marker-start="url(#a)"' if both else ""
        dash = ' stroke-dasharray="4 3"' if dashed else ""
        self.parts.append(f'<path d="{d}" fill="none" stroke="{LINE}" stroke-width="1.3"{dash} '
                          f'marker-end="url(#a)"{start}/>')

    def label(self, x: float, y: float, text: str, anchor: str = "start", size: float = 12,
              color: str = MUTED, weight: int = 400, spacing: str | None = None) -> None:
        attrs = f' font-weight="{weight}"' if weight != 400 else ""
        if spacing:
            attrs += f' letter-spacing="{spacing}"'
        self.parts.append(f'<text x="{x}" y="{y}" text-anchor="{anchor}" fill="{color}" font-size="{size}"{attrs}>'
                          f'{escape(text)}</text>')

    def legend(self, x: float, y: float) -> None:
        """The three-item key: NightJar Mast part, system part, boundary."""
        self.parts.append(f'<rect x="{x}" y="{y}" width="16" height="12" rx="3" fill="{BOX_FILL}" stroke="{NJ_STROKE}"/>')
        self.label(x + 24, y + 10, "NightJar Mast part")
        self.parts.append(f'<rect x="{x + 150}" y="{y}" width="16" height="12" rx="3" fill="{BOX_FILL}" '
                          f'stroke="{SYS_STROKE}"/>')
        self.label(x + 174, y + 10, "System part")
        self.parts.append(f'<rect x="{x + 270}" y="{y}" width="16" height="12" rx="3" fill="none" '
                          f'stroke="{ZONE_STROKE}" stroke-dasharray="4 3"/>')
        self.label(x + 294, y + 10, "Process or trust boundary")

    # Output -----------------------------------------------------------------------------------------------

    def svg(self) -> str:
        return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {self.width} {self.height}" '
                f'width="{self.width}" height="{self.height}" font-family="{FONT}" role="img" '
                f'aria-label="{escape(self.title)}">'
                f'<defs><marker id="a" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" '
                f'orient="auto-start-reverse"><path d="M0,0 L10,5 L0,10 z" fill="{LINE}"/></marker></defs>'
                f'<rect width="{self.width}" height="{self.height}" rx="14" fill="{BG}"/>'
                + "".join(self.parts) + "</svg>")

    def write(self, name: str) -> Path:
        ASSETS.mkdir(parents=True, exist_ok=True)
        path = ASSETS / f"{name}.svg"
        path.write_text(self.svg(), encoding="utf-8")
        return path
