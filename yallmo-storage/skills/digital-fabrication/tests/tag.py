"""Make an editable 40 mm tag: two printable parts and a flat cutting template."""

from math import cos, sin, tau
from pathlib import Path

import bpy


bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
scene.unit_settings.system = "METRIC"
scene.unit_settings.scale_length = 0.001
scene.unit_settings.length_unit = "MILLIMETERS"


def collection(name):
    group = bpy.data.collections.new(name)
    scene.collection.children.link(group)
    return group


def solid(group, name, mesh, thickness):
    obj = bpy.data.objects.new(name, mesh)
    group.objects.link(obj)
    modifier = obj.modifiers.new("Thickness", "SOLIDIFY")
    modifier.offset = 1
    modifier.thickness = thickness
    return obj


# Shared planar mesh: moving a vertex updates both the blank and the template.
count = 96
rim = [(radius * cos(tau * i / count), y + radius * sin(tau * i / count), 0)
       for radius, y in [(20, 0), (2.5, 15)] for i in range(count)]
faces = [(i, (i + 1) % count, count + (i + 1) % count, count + i) for i in range(count)]
blank = bpy.data.meshes.new("Tag profile")
blank.from_pydata(rim, [], faces)
parts = collection("Print")
solid(parts, "Base", blank, 2)

star = bpy.data.meshes.new("Star profile")
points = [(-r * sin(tau * i / 10), r * cos(tau * i / 10), 0)
          for i, r in enumerate([12, 5] * 5)]
star.from_pydata(points, [], [list(range(10))])
solid(parts, "Star", star, 0.6).location = (0, -2, 2)

template = bpy.data.objects.new("Outline and hole", blank)
collection("Cut").objects.link(template)
template.location.x = 50
bpy.ops.wm.save_as_mainfile(filepath=str(Path("tag.blend").resolve()))
