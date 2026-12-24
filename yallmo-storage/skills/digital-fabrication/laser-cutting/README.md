# Laser cutting

Check the [SCULPFUN profile](../machines.md) and measure the actual stock thickness. For fitted joints, test the kerf on matching stock and account for it once, either in the design or in CAM.

## Blender to SVG

Put closed, flat XY outlines or flat faces in the `Cut` collection. The [shared Blender command](../scripts/fabricate.py) passes all meshes and curves in the collection and its children to the [SVG exporter](scripts/laser_export.py). Modifiers, curve resolution, world transforms and scene Unit Scale apply. It traces wire loops and face boundaries, not interior face edges or a projection of a solid. Make a separate flat profile for a 3D part.

With `skill` set as in [the main instructions](../SKILL.md), export:

```sh
blender --background --factory-startup design.blend --python-exit-code 1 \
  --python "$skill/scripts/fabricate.py" -- design.svg
```

Use `--collection MyOutlines` after `--` for a different source. The [tag example](../3d-printing/README.md#example-two-colour-tag) should have exactly two cut contours: a 40 mm blank and a 5 mm hole, no star.

SVG is geometry, not GRBL commands. In laser CAM software such as LightBurn, check the imported size, use line mode, inspect for overlapping cuts, put internal holes first and preview and frame the job. Set speed, power and passes for the specific laser and tested stock. Do not assume the S9 can cut a sheet just because it is available. Use only known laser-safe sheets and adhesives with suitable extraction. Validate on scrap.

## Headless control — requirement, not implemented

The host should not need a graphical desktop. The operator needs an interface accessible from another device to preview the toolpath, start a job, monitor progress, pause, resume and stop. A command-line sender alone is not sufficient.

- **CNCjs** is a candidate to test once the cutter is connected. Compatibility with this controller and the required laser controls has not been verified.
- **A custom Python GRBL sender** is another option if paired with a visual control interface. LaserGRBL is a useful reference for the controls. LaserWeb4 was tried in Docker and was not preferred.

Verify preview and control behaviour with laser emission disabled. A software stop is not a physical emergency stop. Keep the machine supervised locally with an accessible power cutoff, appropriate eye protection and fire precautions.
