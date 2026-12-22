---
name: digital-fabrication
description: "Design and export physical objects and embroidery from Blender. Use for 3D printing (Bambu Lab A1, AMS Lite, 3MF, STL), laser cutting (SCULPFUN S9, SVG) and embroidery digitization (Elna eXpressive 830L, JEF, DST), including workshop equipment, material choices and fit checks."
---

# Digital fabrication

Read [Workshop machines](machines.md) for the owner's equipment and defaults. Use the user's current specifications if they differ. Load the relevant workflow before designing:

- [3D printing](3d-printing.md): closed solids, named filament parts, 3MF and STL.
- [Laser cutting](laser-cutting.md): planar profiles, holes, material thickness, kerf and SVG.
- [Embroidery](embroidery.md): continuous running stitches, garment and hoop fit, JEF, DST and PNG.

## Working conventions

- Establish real dimensions, material and intended use. For fitted parts, ask for missing critical measurements rather than guessing them. Use millimetres. With Blender Unit Scale `0.001`, one Blender unit is 1 mm; with `1.0`, it is 1000 mm.
- Keep the editable `.blend`, design script and generated files in the user's project, outside the skill. Work in a new directory for the examples. Do not overwrite an existing design without permission.
- Run scripts importing `bpy` inside Blender, not system Python. Use trusted project files. Set `skill` to the absolute skill directory **before** changing to the project directory. In SBX use `skill="$HOME/.agents/skills/digital-fabrication"` when mounted; from the Yallmo checkout root use `skill="$PWD/yallmo-storage/skills/digital-fabrication"`.
- Verify exported dimensions, geometry or stitch order and report the output paths and any limits. Distinguish software checks from a successful import or physical test. Do not send jobs to hardware as part of design export.

## Dependencies and checks

The optional `kit-blender` supplies Blender, Pillow, NumPy and pyembroidery. The skill owns the exporters and examples. Editing them does not require rebuilding the image unless dependencies change.

Run `python3 "$skill/tests/check_exports.py"` to check the exporters with temporary 40 mm tag and 50 mm flower designs. This verifies 3MF, STL, SVG, JEF, DST and PNG without a connected machine. It does not slice, cut or sew.
