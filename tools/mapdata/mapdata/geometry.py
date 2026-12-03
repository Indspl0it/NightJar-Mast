"""Plain polygon geometry for region outlines: simplify, bounds, area, point in polygon.

A region outline is a list of outer rings. A ring is a list of `(lon, lat)` points that starts and
ends at the same point. Holes are dropped: an enclave of one region inside another still belongs to
the file of the region that holds it, so the map has no gap there.
"""

from __future__ import annotations

import math
from typing import Iterable, Sequence

Point = tuple[float, float]
Ring = list[Point]

EARTH_RADIUS_KM = 6371.0088
# About 1 km. One degree of latitude is 111 km, so 0.009 degrees is 1 km.
DEFAULT_TOLERANCE_DEG = 0.009
COORDINATE_DECIMALS = 3


def bounds(rings: Iterable[Sequence[Point]]) -> tuple[float, float, float, float]:
    """The bounding box `(west, south, east, north)` of the rings."""
    west = south = math.inf
    east = north = -math.inf
    count = 0
    for ring in rings:
        for lon, lat in ring:
            count += 1
            west = min(west, lon)
            east = max(east, lon)
            south = min(south, lat)
            north = max(north, lat)
    if count == 0:
        raise ValueError("A region outline has no point")
    return west, south, east, north


def ring_area_km2(ring: Sequence[Point]) -> float:
    """The area of a ring in square kilometres (equirectangular approximation, good for sizing)."""
    if len(ring) < 4:
        return 0.0
    mean_lat = math.radians(sum(lat for _, lat in ring) / len(ring))
    kx = math.radians(1.0) * EARTH_RADIUS_KM * math.cos(mean_lat)
    ky = math.radians(1.0) * EARTH_RADIUS_KM
    total = 0.0
    for (x1, y1), (x2, y2) in zip(ring, ring[1:]):
        total += (x1 * kx) * (y2 * ky) - (x2 * kx) * (y1 * ky)
    return abs(total) / 2.0


def area_km2(rings: Iterable[Sequence[Point]]) -> float:
    """The summed area of the outer rings in square kilometres."""
    return sum(ring_area_km2(r) for r in rings)


def _distance_to_segment(p: Point, a: Point, b: Point) -> float:
    ax, ay = a
    bx, by = b
    dx, dy = bx - ax, by - ay
    if dx == 0.0 and dy == 0.0:
        return math.hypot(p[0] - ax, p[1] - ay)
    t = ((p[0] - ax) * dx + (p[1] - ay) * dy) / (dx * dx + dy * dy)
    t = max(0.0, min(1.0, t))
    return math.hypot(p[0] - (ax + t * dx), p[1] - (ay + t * dy))


def simplify_line(points: Sequence[Point], tolerance: float) -> list[Point]:
    """Douglas-Peucker without recursion. Keeps the first and the last point."""
    if len(points) < 3:
        return list(points)
    keep = [False] * len(points)
    keep[0] = keep[-1] = True
    stack = [(0, len(points) - 1)]
    while stack:
        first, last = stack.pop()
        far_index = -1
        far = tolerance
        for i in range(first + 1, last):
            d = _distance_to_segment(points[i], points[first], points[last])
            if d > far:
                far = d
                far_index = i
        if far_index >= 0:
            keep[far_index] = True
            stack.append((first, far_index))
            stack.append((far_index, last))
    return [p for p, k in zip(points, keep) if k]


def simplify_ring(ring: Sequence[Point], tolerance: float = DEFAULT_TOLERANCE_DEG) -> Ring | None:
    """A simplified closed ring with at least 4 points, or None when the ring collapses.

    Coordinates are rounded to [COORDINATE_DECIMALS] decimals (about 100 m), so the same input
    always gives the same text.
    """
    if len(ring) < 4:
        return None
    # Split the ring at its two farthest-apart anchor points so the closing point is not special.
    start = ring[0]
    far_i = max(range(len(ring)), key=lambda i: (ring[i][0] - start[0]) ** 2 + (ring[i][1] - start[1]) ** 2)
    first = simplify_line(ring[: far_i + 1], tolerance)
    second = simplify_line(ring[far_i:], tolerance)
    merged = first + second[1:]
    rounded: Ring = []
    for lon, lat in merged:
        point = (round(lon, COORDINATE_DECIMALS), round(lat, COORDINATE_DECIMALS))
        if not rounded or rounded[-1] != point:
            rounded.append(point)
    if rounded[0] != rounded[-1]:
        rounded.append(rounded[0])
    if len(rounded) < 4 or ring_area_km2(rounded) == 0.0:
        return None
    return rounded


def simplify_outline(
    rings: Iterable[Sequence[Point]],
    tolerance: float = DEFAULT_TOLERANCE_DEG,
    min_ring_km2: float = 1.0,
) -> list[Ring]:
    """Simplified outer rings, largest first. Rings under [min_ring_km2] are dropped (islets)."""
    out: list[Ring] = []
    for ring in rings:
        simple = simplify_ring(ring, tolerance)
        if simple is not None and ring_area_km2(simple) >= min_ring_km2:
            out.append(simple)
    out.sort(key=lambda r: (-ring_area_km2(r), r[0]))
    return out


def point_in_ring(lon: float, lat: float, ring: Sequence[Point]) -> bool:
    """Ray casting. A point on the edge may count either way."""
    inside = False
    for (x1, y1), (x2, y2) in zip(ring, ring[1:]):
        if (y1 > lat) != (y2 > lat):
            x_cross = x1 + (lat - y1) * (x2 - x1) / (y2 - y1)
            if lon < x_cross:
                inside = not inside
    return inside


def point_in_outline(lon: float, lat: float, rings: Iterable[Sequence[Point]]) -> bool:
    return any(point_in_ring(lon, lat, ring) for ring in rings)


def outer_rings_of_geometry(geometry: dict) -> list[Ring]:
    """The outer rings of a GeoJSON Polygon or MultiPolygon geometry. Other types give no ring."""
    kind = geometry.get("type")
    coordinates = geometry.get("coordinates") or []
    polygons = [coordinates] if kind == "Polygon" else coordinates if kind == "MultiPolygon" else []
    rings: list[Ring] = []
    for polygon in polygons:
        if not polygon:
            continue
        outer = polygon[0]
        rings.append([(float(c[0]), float(c[1])) for c in outer])
    return rings
