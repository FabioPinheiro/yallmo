# 3D printing

Use the [printer profile](../machines.md) unless the user specifies another nozzle or filament. Design for the installed 0.4 mm nozzle and PLA by default. Allow clearance for moving parts and test fitted features on a small sample before committing to a large print.

## Choose the print method before splitting

For a multicolour design, ask whether to use the **AMS Lite (Automatic Material System)** or **separate single-colour plates** if unspecified. Availability is not a preference. For separate pieces, ask whether PLA glue is acceptable or the joint must be glue-free, and whether it needs to come apart. Load [Printed part assembly](printed-assembly.md) before designing the seams.

- **AMS Lite:** keep colour volumes in their assembled positions, sharing boundaries without gaps or overlapping material. No mechanical joint is needed across a fused colour boundary. The workshop AMS Lite holds up to four spools.
- **Without AMS:** split at colour boundaries into independently printable pieces. Give surface colours real thickness as overlays or inlays; painted triangles alone do not make detachable parts. Group by filament and colour, using additional plates as needed for size or orientation.

## Blender to Bambu Studio

Put one closed, outward-facing solid per physical piece or AMS colour volume in the `Print` collection. Use meaningful object names. The [shared Blender command](../scripts/fabricate.py) passes objects to the [3MF/STL exporter](scripts/print_export.py), which evaluates modifiers, world transforms and scene Unit Scale. It processes the entire collection and its children, not just selected objects. Keep unrelated objects and helper geometry out of it.

With `skill` set as in [the main instructions](../SKILL.md), export both files:

```sh
blender --background --factory-startup design.blend --python-exit-code 1 \
  --python "$skill/scripts/fabricate.py" -- design.3mf design.stl
```

- **3MF** is the preferred design exchange format. A Bambu Studio project can store **multiple build plates in one `.3mf` file**, including their layouts and slicer settings. The skill’s Blender exporter writes geometry only: one assembly with millimetres and named parts, without plate layouts, slicer settings or AMS Lite slot assignments.
- **STL** is the compatibility copy. Import it in millimetres. It stores all parts as separate shells in the same positions, not a Boolean union. It has no units, part names or filament assignments.

Use `--collection MyParts` after `--` to change the source collection. For a combined print and laser project, add `design.svg` to the default command to also export the [Cut collection](../laser-cutting/README.md).

In Bambu Studio, import as geometry, verify dimensions and select the A1, installed nozzle and actual filament.

### With AMS Lite

Keep the assembly together. If starting with disconnected shells in one mesh, use **Split to Parts** to retain registration. Assign filament by part, check for overlaps, slice, inspect the layer preview and verify the AMS Lite mapping.

### Without AMS: separate plates

1. Keep the assembled 3MF for reference. On a working copy, use **Split to Objects** for independent shells, not **Split to Parts**. Check the piece count. If the model is one fused solid, split it in Blender or use Bambu Studio’s **Cut** tool (`C`) to cut to objects, optionally adding connectors. Splitting shells cannot create seams in a continuous mesh.
2. Create and name one plate per colour/material group, e.g. `01_Black_PLA`. Move the matching objects there, orient each on a suitable bed face and arrange with room for brims and supports. Keep supports off mating faces where possible. Check plate bounds and collisions.
3. Slice each plate with **one filament**, including supports. Inspect first layers, joint walls and gaps, and verify there are no filament changes. Use **File → Save Project As** to save all plates together as `design-plates.3mf`, keeping the assembled `design.3mf` as a reference. Provide a plate list with part names, quantities and filament, plus assembly order. For manual printing, load the matching spool between jobs and leave AMS use off.

To deliver separate geometry files directly from Blender, create sibling collections **outside** `Print` with oriented copies of the pieces, spaced apart with their lowest points at Z = 0. Keep `Print` assembled. Export once per plate, substituting the collection and file names:

```sh
blender --background --factory-startup design.blend --python-exit-code 1 \
  --python "$skill/scripts/fabricate.py" -- --collection Plate_Black 01_black.3mf 01_black.stl
```

See Bambu Lab’s [Split to Objects/Parts](https://wiki.bambulab.com/en/software/bambu-studio/split-to-objects-parts) and [Cut tool](https://wiki.bambulab.com/en/software/bambu-studio/cut-tool) for the controls.

## Example: two-colour tag

Run in an empty directory to create `tag.blend` and export both print formats plus a cutting template:

```sh
blender --background --factory-startup --python-exit-code 1 \
  --python "$skill/tests/tag.py" --python "$skill/scripts/fabricate.py" -- tag.3mf tag.stl tag.svg
```

Check for a 40 mm diameter, 2 mm base, 5 mm hanging hole and 0.6 mm raised star. The base and star should be independently selectable parts in the 3MF.

- **AMS:** assign `Base` and `Star` different filaments in place.
- **No AMS, glued:** plate 1: one black PLA `Base`; plate 2: one white PLA `Star`, flat underside on the bed. Dry-fit with one tip pointing towards the hole and the star centre 2 mm below the disc centre. Glue the flat faces. For a glue-free version, redesign the joint first: the thin star has no built-in retention.
