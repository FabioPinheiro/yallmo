# 3D printing

Use the [printer profile](machines.md) unless the user specifies another nozzle or filament. Design for the installed 0.4 mm nozzle and PLA by default. Allow clearance for moving parts and test fitted features on a small sample before committing to a large print.

## Blender to Bambu Studio

Put one closed, outward-facing solid per independently coloured part in the `Print` collection. Use meaningful object names. `scripts/fabricate.py` evaluates modifiers, world transforms and scene Unit Scale. It processes the entire collection and its children, not just selected objects. Keep unrelated objects and helper geometry out of it.

With `skill` set as in [the main instructions](SKILL.md), export both files:

```sh
blender --background --factory-startup design.blend --python-exit-code 1 \
  --python "$skill/scripts/fabricate.py" -- design.3mf design.stl
```

- **3MF** is the preferred design exchange format. It preserves millimetres and named parts in one assembly, not slicer settings or AMS Lite slot assignments.
- **STL** is the compatibility copy. Import it in millimetres. It stores all parts as separate shells in the same positions, not a Boolean union. It has no units, part names or filament assignments.

Use `--collection MyParts` after `--` to change the source collection. For a combined print and laser project, add `design.svg` to the default command to also export the [Cut collection](laser-cutting.md).

In Bambu Studio, import as geometry, keep the parts together and verify the dimensions. Select the A1, installed nozzle and actual filament. Check for overlaps and fit on the plate. Assign filament by part, slice, inspect the layer preview and confirm the AMS Lite mapping before sending.

## Example: two-colour tag

Run in an empty directory to create `tag.blend` and export both print formats plus a cutting template:

```sh
blender --background --factory-startup --python-exit-code 1 \
  --python "$skill/tests/tag.py" --python "$skill/scripts/fabricate.py" -- tag.3mf tag.stl tag.svg
```

Check for a 40 mm diameter, 2 mm base, 5 mm hanging hole and 0.6 mm raised star. The base and star should be independently selectable parts in the 3MF.
