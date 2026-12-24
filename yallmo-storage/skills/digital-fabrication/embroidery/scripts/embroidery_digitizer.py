"""Turn ordered design objects into explicit sewing commands, in millimetres.

No Blender, file format or machine coordinate conventions here. Positive Y is up.
"""

from dataclasses import dataclass
from enum import Enum
from math import ceil, dist, isfinite
from re import fullmatch
from typing import Iterable, Iterator

from embroidery_fills import Disk, Point, Polygon, Rails, circular_fill, column, lerp, tatami


@dataclass(frozen=True)
class Cubic:
    start: Point
    control1: Point
    control2: Point
    end: Point

    def at(self, t: float) -> Point:
        u = 1 - t
        a, b, c, d = self.start, self.control1, self.control2, self.end
        p, q, r, s = u**3, 3 * u * u * t, 3 * u * t * t, t**3
        return (p * a[0] + q * b[0] + r * c[0] + s * d[0],
                p * a[1] + q * b[1] + r * c[1] + s * d[1])

    def halves(self):
        a, b, c, d = self.start, self.control1, self.control2, self.end
        ab, bc, cd = lerp(a, b, 0.5), lerp(b, c, 0.5), lerp(c, d, 0.5)
        abc, bcd = lerp(ab, bc, 0.5), lerp(bc, cd, 0.5)
        mid = lerp(abc, bcd, 0.5)
        return Cubic(a, ab, abc, mid), Cubic(mid, bcd, cd, d)

    def deviation_bound(self, a, b):
        """The control hull bounds distance to the finite stitch, even if its ends moved."""
        dx, dy = b[0] - a[0], b[1] - a[1]
        squared = dx*dx + dy*dy

        def error(p):
            t = ((p[0]-a[0])*dx + (p[1]-a[1])*dy) / squared
            return dist(p, lerp(a, b, min(1, max(0, t))))

        return max(map(error, (self.start, self.control1, self.control2, self.end)))


class StitchStyle(Enum):
    RUNNING = 'running'
    ADAPTIVE = 'adaptive'
    DOUBLE = 'double'
    BEAN = 'bean'
    SATIN = 'satin'
    ZIGZAG = 'zigzag'
    TATAMI = 'tatami'
    CONTOUR = 'contour'
    SPIRAL = 'spiral'


@dataclass(frozen=True)
class EmbroideryObject:
    name: str
    geometry: tuple[Cubic, ...] | Rails | Polygon | Disk
    style: StitchStyle = StitchStyle.RUNNING
    thread: str = '#6946a6'
    max_stitch_mm: float = 1.6
    spacing_mm: float | None = None
    tolerance_mm: float = 0.1


@dataclass(frozen=True)
class EmbroideryDesign:
    objects: tuple[EmbroideryObject, ...]


class Action(Enum):
    JUMP = 'jump'
    STITCH = 'stitch'
    TRIM = 'trim'
    CHANGE_THREAD = 'change_thread'
    END = 'end'


@dataclass(frozen=True)
class AdaptiveSpan:
    curve: Cubic
    tolerance_mm: float


@dataclass(frozen=True)
class Command:
    action: Action
    point: Point
    thread: str
    adaptive: AdaptiveSpan | None = None  # Source of the stitch ending here.


@dataclass(frozen=True)
class StitchPlan:
    commands: tuple[Command, ...]

    @property
    def drops_mm(self):
        return tuple(cmd.point for cmd in self.commands if cmd.action is Action.STITCH)


def _sample(segment: Cubic, max_stitch_mm: float) -> Iterator[Point]:
    # The caller already has the start. Use an even interval count to include
    # the half-length point (e.g. the tip of a symmetrical petal) and the end.
    points = [segment.at(i / 128) for i in range(129)]
    lengths = [0.0]
    for p, q in zip(points, points[1:]):
        lengths.append(lengths[-1] + dist(p, q))
    count = 2 * ceil(lengths[-1] / (2 * max_stitch_mm))
    if not 0 < count <= 10000:
        raise ValueError("Degenerate or oversized Bézier segment; check the scene scale")
    j = 1
    for k in range(1, count):
        distance = lengths[-1] * k / count
        while lengths[j] < distance:
            j += 1
        ratio = (distance - lengths[j - 1]) / (lengths[j] - lengths[j - 1])
        x, y = points[j - 1]
        nx, ny = points[j]
        yield x + ratio * (nx - x), y + ratio * (ny - y)
    yield segment.end


def _adaptive(segment, length, tolerance, depth=0):
    a, d = segment.start, segment.end
    if 0 < dist(a, d) <= length and segment.deviation_bound(a, d) <= tolerance:
        yield segment
        return
    if depth >= 18 or a == segment.control1 == segment.control2 == d:
        raise ValueError('Degenerate curve or excessive adaptive subdivision')
    for half in segment.halves():
        yield from _adaptive(half, length, tolerance, depth+1)


def _line(obj):
    # Adaptive runs keep the source subcurves instead of just their endpoints.
    drops = []
    previous = None
    for segment in obj.geometry:
        if not isinstance(segment, Cubic):
            raise ValueError('Expected cubic segments')
        if not drops:
            drops.append(segment.start)
        elif dist(previous, segment.start) > 0.01:
            raise ValueError("Disconnected splines would sew a stray line; join the paths first")
        previous = segment.end
        if obj.style is StitchStyle.ADAPTIVE:
            drops.extend(_adaptive(segment, obj.max_stitch_mm, obj.tolerance_mm))
        else:
            drops.extend(_sample(segment, obj.max_stitch_mm))
    if not drops:
        raise ValueError('Expected at least one Bézier segment')
    if obj.style is StitchStyle.DOUBLE:
        return drops + drops[-2::-1]
    if obj.style is StitchStyle.BEAN:
        return drops[:1] + [p for a, b in zip(drops, drops[1:]) for p in (b, a, b)]
    return drops


def _runs(obj):
    style, geometry = obj.style, obj.geometry
    spacing = obj.spacing_mm
    if spacing is None:
        spacing = {StitchStyle.SATIN: 0.25, StitchStyle.ZIGZAG: 1.5}.get(style, 0.8)
    if not all(isfinite(x) and x > 0 for x in (obj.max_stitch_mm, spacing, obj.tolerance_mm)):
        raise ValueError('Stitch length, spacing and tolerance must be finite and positive')
    if style in (StitchStyle.RUNNING, StitchStyle.DOUBLE, StitchStyle.BEAN, StitchStyle.ADAPTIVE) and isinstance(geometry, tuple):
        yield _line(obj)
    elif style in (StitchStyle.SATIN, StitchStyle.ZIGZAG) and isinstance(geometry, Rails):
        yield from column(geometry, spacing)
    elif style is StitchStyle.TATAMI and isinstance(geometry, Polygon):
        yield from tatami(geometry, spacing, obj.max_stitch_mm)
    elif style in (StitchStyle.CONTOUR, StitchStyle.SPIRAL) and isinstance(geometry, Disk):
        yield from circular_fill(geometry, spacing, obj.max_stitch_mm, spiral=style is StitchStyle.SPIRAL)
    else:
        raise ValueError('Geometry does not match the stitch style')


def digitize(design: EmbroideryDesign) -> StitchPlan:
    """Respect object order. Every independent run starts with unstitched travel."""
    commands = []
    for obj in design.objects:
        thread = obj.thread.lower()
        if not fullmatch(r'#[0-9a-f]{6}', thread):
            raise ValueError(f'{obj.name}: expected a #RRGGBB thread colour')
        before = len(commands)
        try:
            for run in _runs(obj):
                if len(commands) + len(run) > 250000:
                    raise ValueError('Design exceeds stitch budget')
                if commands:
                    prev = commands[-1]
                    commands.append(Command(Action.TRIM, prev.point, prev.thread))
                    if thread != prev.thread:
                        commands.append(Command(Action.CHANGE_THREAD, prev.point, thread))
                commands.append(Command(Action.JUMP, run[0], thread))
                for point in run:
                    if isinstance(point, Cubic):
                        span = AdaptiveSpan(point, obj.tolerance_mm)
                        commands.append(Command(Action.STITCH, point.end, thread, span))
                    else:
                        commands.append(Command(Action.STITCH, point, thread))
            if len(commands) == before:
                raise ValueError('Geometry produced no stitches')
        except ValueError as exc:
            raise ValueError(f'{obj.name}: {exc}') from exc
    if not commands:
        raise ValueError('Design has no objects')
    last = commands[-1]
    commands.append(Command(Action.END, last.point, last.thread))
    return StitchPlan(tuple(commands))


def running_stitch(segments: Iterable[Cubic], *, max_stitch_mm: float = 1.6) -> StitchPlan:
    """Convenience API for a single continuous path, including the Blender flower."""
    obj = EmbroideryObject('Embroidery', tuple(segments), max_stitch_mm=max_stitch_mm)
    return digitize(EmbroideryDesign((obj,)))
