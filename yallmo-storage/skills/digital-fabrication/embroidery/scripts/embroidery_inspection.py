"""Inspect the centred, rounded sewing plan without Blender or a file writer."""

from collections import Counter
from math import dist, isfinite

from embroidery_digitizer import Action, StitchPlan


DEFAULT_HOOP_MM = (140, 140)


def validate_hoop(commands, hoop_mm):
    """Check every move in the centred usable rectangle, including unsewn travel."""
    width, height = hoop_mm
    if not all(isfinite(d) and d > 0 for d in (width, height)):
        raise ValueError('Usable hoop width and height must be finite and positive')
    for i, (cmd, (x, y)) in enumerate(commands):
        if abs(x) > width * 5 or abs(y) > height * 5:
            raise ValueError(f'Command {i}: {cmd.action.value} at ({x/10:g}, {y/10:g}) mm '
                             f'outside the usable {width:g} × {height:g} mm hoop')


def _adaptive_bound(curve, a, b, tolerance, index, depth=0):
    # Refine the *bound*, not the stitches. The original handles can lie outside
    # tolerance after rounding even when the entire curve is still inside it.
    bound = curve.deviation_bound(a, b)
    if bound <= tolerance + 1e-10:
        return bound
    if depth >= 12:
        raise ValueError(f'Command {index}: cannot certify adaptive tolerance {tolerance:g} mm '
                         f'after rounding to 0.1 mm (deviation bound {bound:.5g} mm)')
    return max(_adaptive_bound(half, a, b, tolerance, index, depth+1) for half in curve.halves())


def _penetration_report(commands):
    hits, cells = Counter(), Counter()
    peak = repeats = None
    for i, (cmd, point) in enumerate(commands):
        if cmd.action is not Action.STITCH:
            continue
        hits[point] += 1
        cell = point[0] // 10, point[1] // 10
        cells[cell] += 1
        if peak is None or cells[cell] > peak[0]:
            peak = cells[cell], i, cell
        if hits[point] > 1 and (repeats is None or hits[point] > repeats[0]):
            repeats = hits[point], i, point

    count, index, cell = peak
    density = f'Peak density: {count} drops/mm² in cell {cell} (command {index})'
    repeated = f'Repeated penetrations: {sum(hits.values()) - len(hits)}'
    if repeats:
        count, index, (x, y) = repeats
        repeated += f'; peak {count} drops at ({x/10:g}, {y/10:g}) mm (command {index})'
    return density, repeated


def inspect_plan(plan: StitchPlan):
    """Return (command, point) pairs in 0.1 mm, Y down, and a diagnostic report."""
    xs, ys = zip(*plan.drops_mm)
    cx, cy = (max(xs) + min(xs)) / 2, (max(ys) + min(ys)) / 2

    def original_xy(point):
        return cx + point[0]/10, cy - point[1]/10

    commands = []
    adaptive = None
    travel = sewn = spans = 0
    shortest = longest = longest_jump = None
    previous = (0, 0)
    sewing = False
    for i, cmd in enumerate(plan.commands):
        x, y = round((cmd.point[0] - cx) * 10), round((cy - cmd.point[1]) * 10)
        point = x, y
        commands.append((cmd, point))
        length = dist(previous, point) / 10
        if cmd.action is Action.JUMP:
            travel += length
            if longest_jump is None or length > longest_jump[0]:
                longest_jump = length, i
        elif cmd.action is Action.STITCH and sewing:
            if length < 0.3:
                raise ValueError(f'Command {i}: stitch shorter than 0.3 mm; simplify the curve')
            if length > 12.1:
                raise ValueError(f'Command {i}: stitch longer than 12.1 mm; subdivide it')
            sewn += length
            spans += 1
            if shortest is None or length < shortest[0]:
                shortest = length, i
            if longest is None or length > longest[0]:
                longest = length, i
            if cmd.adaptive:
                bound = _adaptive_bound(cmd.adaptive.curve, original_xy(previous), original_xy(point),
                                        cmd.adaptive.tolerance_mm, i)
                if adaptive is None or bound > adaptive[0]:
                    adaptive = bound, i
        sewing = cmd.action is Action.STITCH
        previous = point

    lines = []
    if spans:
        lines.append(f'{spans} sewn spans: min {shortest[0]:.3f} mm (command {shortest[1]}), '
                     f'mean {sewn/spans:.3f} mm, max {longest[0]:.3f} mm (command {longest[1]})')
    if longest_jump:
        lines.append(f'Jump travel: {travel:.3f} mm from hoop centre, '
                     f'longest {longest_jump[0]:.3f} mm (command {longest_jump[1]})')
    lines.extend(_penetration_report(commands))
    if adaptive:
        lines.append(f'Adaptive deviation bound after rounding: {adaptive[0]:.6g} mm (command {adaptive[1]})')
    return commands, '\n'.join(lines)
