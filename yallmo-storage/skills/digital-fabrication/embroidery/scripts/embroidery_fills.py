"""Column and area geometry. Each yielded run must be sewn without a jump."""

from dataclasses import dataclass
from math import ceil, cos, dist, hypot, isfinite, pi, sin, tau

Point = tuple[float, float]
Path = tuple[Point, ...]


@dataclass(frozen=True)
class Rails:
    """Two polylines with corresponding vertices, both ordered in sewing direction."""
    left: Path
    right: Path


@dataclass(frozen=True)
class Polygon:
    """Simple exterior and optional disjoint interior rings, implicitly closed."""
    exterior: Path
    holes: tuple[Path, ...] = ()


@dataclass(frozen=True)
class Disk:
    centre: Point
    radius_mm: float


def intervals(length, spacing):
    n = ceil(length / spacing)
    if not 1 <= n <= 10000:
        raise ValueError('Degenerate or oversized span; check dimensions and spacing')
    return n


def lerp(a, b, t):
    return a[0] + t * (b[0] - a[0]), a[1] + t * (b[1] - a[1])


def column(rails: Rails, spacing):
    """Advance along the longer edge of each section, alternating sides."""
    left, right = rails.left, rails.right
    if len(left) != len(right) or len(left) < 2:
        raise ValueError('Supply two rails with matching stations')
    drops = [left[0]]
    winding = None
    for a, b, c, d in zip(left, left[1:], right, right[1:]):
        if min(dist(a, b), dist(c, d), dist(a, c), dist(b, d)) == 0:
            raise ValueError('Collapsed rail or column')
        # Each quadrilateral between stations must have consistent winding.
        corners = (a, b, d, c, a, b)
        turns = [(q[0]-p[0])*(r[1]-q[1]) - (q[1]-p[1])*(r[0]-q[0])
                 for p, q, r in zip(corners, corners[1:], corners[2:])]
        if winding is None:
            winding = 1 if turns[0] > 0 else -1
        if any(turn * winding <= 0 for turn in turns):
            raise ValueError('Crossed or folded rails; check station order')
        n = intervals(max(dist(a, b), dist(c, d)), spacing)
        for j in range(1, n + 1):
            drops.append(lerp(c, d, j/n) if len(drops) % 2 else lerp(a, b, j/n))
    yield drops


def tatami(region: Polygon, spacing, length):
    """Horizontal even-odd scanlines. Connect rows only on the same boundary edge."""
    rings = (region.exterior, *region.holes)
    if any(len(set(ring)) < 3 for ring in rings):
        raise ValueError('A fill needs at least three distinct points per ring')
    edges = [(p, q) for ring in rings for p, q in zip(ring, ring[1:] + ring[:1])]
    ys = [p[1] for p in region.exterior]
    height = max(ys) - min(ys)
    rows = intervals(height, spacing)
    run = []
    last_edge = None
    for row in range(rows):
        y = min(ys) + (row + 0.5) * height / rows
        hits = []
        for i, ((x0, y0), (x1, y1)) in enumerate(edges):
            if (y0 <= y < y1) or (y1 <= y < y0):
                hits.append((x0 + (y-y0) * (x1-x0) / (y1-y0), i))
        hits.sort(reverse=bool(row % 2))
        for (x0, start_edge), (x1, end_edge) in zip(hits[::2], hits[1::2]):
            if x0 == x1:
                continue
            start = (x0, y)
            if run and (last_edge != start_edge or dist(run[-1], start) > length):
                yield run
                run = []
            run.append(start)
            n = intervals(abs(x1-x0), length)
            # Offset interior penetrations on alternate rows without tiny end stitches.
            if row % 2 and n > 1 and abs(x1-x0) / n >= 0.8:
                run.extend((x0 + (x1-x0)*(i+0.5)/n, y) for i in range(n))
            else:
                run.extend((x0 + (x1-x0)*i/n, y) for i in range(1, n))
            run.append((x1, y))
            last_edge = end_edge
    if run:
        yield run


def circular_fill(disk: Disk, spacing, length, *, spiral):
    """Concentric rings or one outward Archimedean spiral, for disks only."""
    radius = disk.radius_mm
    if not isfinite(radius) or radius <= 0:
        raise ValueError('Expected a positive disk radius')
    turns = intervals(radius, spacing)
    pitch = radius / turns
    cx, cy = disk.centre

    def point(r, theta):
        return cx + r * cos(theta), cy + r * sin(theta)

    if not spiral:
        for i in range(turns):
            r = (i + 1) * pitch
            n = max(6, intervals(tau*r, length))
            ring = [point(r, tau*j/n) for j in range(n)]
            yield ring + [ring[0]]
        return

    # Start half a pitch from the centre. Bound arc length using the maximum
    # speed over at most a sixth of a turn, instead of using a fixed angle.
    start = pitch / 2
    scale = pitch / tau
    theta = 0.0
    end = (radius-start) / scale
    drops = [point(start, 0)]
    while theta < end:
        r = start + theta * scale
        step = min(pi/3, length / hypot(r + pitch/6, scale))
        theta = min(end, theta + step)
        drops.append(point(start + theta * scale, theta))
        if len(drops) > 100000:
            raise ValueError('Spiral exceeds stitch budget')
    if len(drops) >= 3 and dist(*drops[-2:]) < 0.4:
        drops[-2] = lerp(drops[-3], drops[-1], 0.5)
    yield drops
