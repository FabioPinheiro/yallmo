---
name: digital-fabrication
description: "Design and export physical objects and embroidery from Blender. Use for 3D printing (Bambu Lab A1, with or without AMS Lite, colour-separated plates, glued and mechanical joints, 3MF, STL), laser cutting and engraving (SCULPFUN S9, GRBL, SVG, photo PNG) and embroidery digitization (Elna eXpressive 830L, JEF+, JEF, DST), including workshop equipment, material choices and fit checks."
---

# Digital fabrication

Read [Workshop machines](machines.md) for the owner's equipment and defaults. Use the user's current specifications if they differ. Load the relevant workflow before designing:

- [3D printing](3d-printing/README.md): choose AMS Lite or separate single-colour plates, design named solids and export 3MF and STL. A single Bambu Studio `.3mf` project can hold multiple plates.
- [Printed part assembly](3d-printing/printed-assembly.md): load when printing parts separately. Covers PLA glue, friction fits, sliding dovetails, kit-card joints and snap-fits.
- [Laser cutting and engraving](laser-cutting/README.md): planar profiles, holes, material thickness, kerf, SVG, photo engraving, power tests and operation order.
- [Embroidery](embroidery/README.md): line, column and fill styles, ordered multi-colour designs, garment and hoop fit, stitch diagnostics, SVG and PNG previews, experimental JEF+, JEF and DST. Include the required PDF sewing guide with design, part and thread-colour statistics for every finished design.
- [Stitch generation techniques](embroidery/stitch-technique.md): illustrated reference, exporter support and the difference between design geometry and machine stitches.
- [Embroidery evolution plan](embroidery/evolution-plan.md): current capabilities, next development steps and physical validation still needed.
- [Elna direct USB connection plan](embroidery/elna-direct-connect-plan.md): research and staged validation for Linux/Raspberry Pi Direct PC-Link, including official JSMC864 driver evidence. Not an implemented transfer capability.

Each workflow owns its guide, exporters and dedicated examples. Keep shared resources at the skill root: `machines.md`, `scripts/` for the combined print/cut CLI and Blender geometry, and `tests/` for the combined tag example and suite runner. `skill` always points to this root.

## Working conventions

- Establish real dimensions, material and intended use. For fitted parts, ask for missing critical measurements rather than guessing them. Use millimetres. With Blender Unit Scale `0.001`, one Blender unit is 1 mm; with `1.0`, it is 1000 mm.
- By default, create a dedicated folder for each design under `./blender/` in the user's project (e.g. `./blender/two-colour-tag/`). Keep the editable `.blend`, design script and generated files together there, outside the skill. Use another location if the user specifies one. Run examples in a fresh folder and never overwrite an existing design without permission.
- Run scripts importing `bpy` inside Blender, not system Python. Use trusted project files. Set `skill` to the absolute skill directory **before** changing to the project directory. In SBX use `skill="$HOME/.agents/skills/digital-fabrication"` when mounted; from the Yallmo checkout root use `skill="$PWD/yallmo-storage/skills/digital-fabrication"`.
- Verify exported dimensions, geometry or stitch order and report the output paths and any limits. Distinguish software checks from a successful import or physical test. Do not send jobs to hardware as part of design export.

## Dependencies and checks

The optional `kit-blender` supplies Blender, Pillow, NumPy and pyembroidery. The skill owns the exporters and examples. Editing them does not require rebuilding the image unless dependencies change.

Run `python3 "$skill/tests/check_exports.py"` for the full suite, including the pure Python stitch tests and temporary tag, flower, multi-object collection and nine-style sampler designs. This verifies 3MF, STL, SVG, JEF+, JEF, DST and PNG without a connected machine. It does not slice, cut or sew.
