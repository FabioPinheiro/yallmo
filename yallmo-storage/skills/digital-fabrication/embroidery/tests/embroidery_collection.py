"""Blender fixture: a satin band and a tatami frame, sewn in name order."""

import bpy

bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
scene.unit_settings.system = 'METRIC'
scene.unit_settings.scale_length = 0.001
parts = bpy.data.collections.new('Parts')
scene.collection.children.link(parts)


def add(name, style, thread, paths):
    curve = bpy.data.curves.new(name, 'CURVE')
    curve.dimensions = '2D'
    obj = bpy.data.objects.new(name, curve)
    parts.objects.link(obj)
    obj['stitch_style'] = style
    obj['thread'] = thread
    for path in paths:
        spline = curve.splines.new('POLY')
        spline.points.add(len(path)-1)
        for p, (x, y) in zip(spline.points, path):
            p.co = x, y, 0, 1
        spline.use_cyclic_u = style == 'tatami'
    return obj


# Deliberately create the second object first. Its position comes from a transform.
frame = add('02 Frame', 'tatami', '#007868', [
    [(0, 0), (12, 0), (12, 8), (0, 8)], [(4, 2), (8, 2), (8, 6), (4, 6)]])
frame.location.x = 16
band = add('01 Band', 'satin', '#6946a6', [[(0, 0), (10, 0)], [(0, 3), (10, 3)]])
band['spacing_mm'] = 0.5
