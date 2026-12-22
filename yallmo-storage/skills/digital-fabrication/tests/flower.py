"""Create a 50 mm editable, continuous running-stitch design for embroider.py."""

from math import cos, sin, tau
from pathlib import Path

import bpy


bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
scene.unit_settings.system = "METRIC"
scene.unit_settings.scale_length = 0.001
scene.unit_settings.length_unit = "MILLIMETERS"
curve = bpy.data.curves.new("Daisy", "CURVE")
curve.dimensions = "2D"
curve.fill_mode = "NONE"
curve.resolution_u = 32
scene.collection.objects.link(bpy.data.objects.new("Embroidery", curve))


def rotate(x, y, angle):
    return (x * cos(angle) - y * sin(angle), x * sin(angle) + y * cos(angle), 0)


# Stitch the petals, then the inner ring, starting at their shared point.
step = tau / 8
for ring in (False, True):
    spline = curve.splines.new("BEZIER")
    spline.bezier_points.add(7)
    spline.use_cyclic_u = True
    for i, p in enumerate(spline.bezier_points):
        angle = (i - 0.5) * step
        p.co = rotate(6, 0, angle)
        if ring:
            p.handle_left = rotate(6, -1.59, angle)
            p.handle_right = rotate(6, 1.59, angle)
        else:
            # Set the cubic midpoint (petal tip) to a radius of 25 mm.
            x = (100 - 6 * cos(step / 2)) / 3
            p.handle_left = rotate(x, 10, angle - step / 2)
            p.handle_right = rotate(x, -10, angle + step / 2)

bpy.ops.wm.save_as_mainfile(filepath=str(Path("flower.blend").resolve()))
