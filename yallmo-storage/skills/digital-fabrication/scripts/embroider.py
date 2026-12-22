"""Export a continuous Blender Bézier path as single-colour running stitches."""

import argparse
from math import ceil, dist
from pathlib import Path
import sys

import bpy
from mathutils import Matrix
from mathutils.geometry import interpolate_bezier
from PIL import Image, ImageDraw
from pyembroidery import EmbPattern, JUMP, STITCH, write_dst, write_jef


def sample(segment):
    # Use arc length rather than uniform Bézier parameter steps. Include the
    # midpoint and both endpoints to preserve the tips and corners of petals.
    points = interpolate_bezier(*segment, 129)
    lengths = [0.0]
    for p, q in zip(points, points[1:]):
        lengths.append(lengths[-1] + (q - p).length)
    count = 2 * ceil(lengths[-1] / (2 * 1.6))  # aim for at most 1.6 mm
    if not 0 < count <= 10000:
        raise ValueError("Degenerate or oversized Bézier segment; check the scene scale")
    j = 1
    for k in range(1, count):
        distance = lengths[-1] * k / count
        while lengths[j] < distance:
            j += 1
        ratio = (distance - lengths[j - 1]) / (lengths[j] - lengths[j - 1])
        yield points[j - 1].lerp(points[j], ratio)
    yield points[-1]


def needle_drops(scene):
    obj = scene.objects.get("Embroidery")
    if not obj or obj.type != "CURVE" or not obj.data.splines or obj.modifiers:
        raise ValueError("Expected an unmodified curve object named Embroidery")
    transform = Matrix.Scale(scene.unit_settings.scale_length * 1000, 4) @ obj.matrix_world
    points = []
    for spline in obj.data.splines:
        nodes = list(spline.bezier_points)
        if len(nodes) < 2:
            raise ValueError("Use Bézier splines with at least two points")
        start = transform @ nodes[0].co
        if not points:
            points.append(start)
        if (points[-1] - start).length > 0.01:
            raise ValueError("Disconnected splines would sew a stray line; join the paths first")
        if spline.use_cyclic_u:
            nodes.append(nodes[0])
        for a, b in zip(nodes, nodes[1:]):
            segment = [transform @ v for v in (a.co, a.handle_right, b.handle_left, b.co)]
            if any(abs(v.z - points[0].z) > 0.001 for v in segment):
                raise ValueError("Embroidery paths must be flat in XY")
            points.extend(sample(segment))

    # pyembroidery uses tenths of a millimetre, positive Y down, hoop centre at 0.
    xs, ys = zip(*[(p.x, p.y) for p in points])
    cx, cy = (max(xs) + min(xs)) / 2, (max(ys) + min(ys)) / 2
    drops = [(round((p.x - cx) * 10), round((cy - p.y) * 10)) for p in points]
    if any(max(abs(x), abs(y)) >= 1000 for x, y in drops):
        raise ValueError("Keep both dimensions under 200 mm for the JEF writer's hoop range")
    if any(dist(a, b) < 3 for a, b in zip(drops, drops[1:])):
        raise ValueError("Stitches shorter than 0.3 mm; simplify the curve")
    return drops


def export(base, drops):
    pattern = EmbPattern()
    pattern.add_thread("#6946a6")
    pattern.add_stitch_absolute(JUMP, *drops[0])
    for x, y in drops:
        pattern.add_stitch_absolute(STITCH, x, y)
    pattern.end()
    write_jef(pattern, str(base) + ".jef")
    write_dst(pattern, str(base) + ".dst")

    radius = max(max(abs(x), abs(y)) for x, y in drops)
    scale = 1080 / radius
    image = Image.new("RGB", (2400, 2400), "#faf7f0")
    draw = ImageDraw.Draw(image)
    coords = [(1200 + x * scale, 1200 + y * scale) for x, y in drops]
    draw.line(coords, fill="#6946a6", width=10, joint="curve")
    for x, y in coords:
        draw.ellipse((x - 6, y - 6, x + 6, y + 6), fill="#452671")
    image.resize((800, 800), Image.Resampling.LANCZOS).save(str(base) + ".png")
    print(f"Exported {base}.jef, .dst and .png: {len(drops)} needle drops")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", type=Path, help="output path without extension")
    args = parser.parse_args(sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else [])
    bpy.context.view_layer.update()  # Apply pending transforms from preceding Blender scripts.
    export(args.base, needle_drops(bpy.context.scene))
