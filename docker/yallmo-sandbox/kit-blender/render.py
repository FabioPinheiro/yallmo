"""Run with blender --background --factory-startup --python-exit-code 1 --python render.py."""

from pathlib import Path

import bpy

scene = bpy.context.scene
scene.render.engine = "CYCLES"
scene.cycles.device = "CPU"
scene.cycles.samples = 2
scene.cycles.use_denoising = False
scene.render.resolution_x = 96
scene.render.resolution_y = 64
scene.render.resolution_percentage = 100
scene.render.fps = 2
scene.frame_start = 1
scene.frame_end = 10
scene.render.image_settings.file_format = "PNG"
scene.render.filepath = "//frame-"

cube = bpy.data.objects["Cube"]
for frame, x in [(scene.frame_start, -1.5), (scene.frame_end, 1.5)]:
    cube.location.x = x
    cube.keyframe_insert(data_path="location", frame=frame)

scene.frame_set(scene.frame_start)
bpy.ops.wm.save_as_mainfile(filepath=str(Path.cwd() / "scene.blend"))
bpy.ops.render.render(animation=True)
