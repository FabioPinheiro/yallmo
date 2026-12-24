# Embroidery evolution plan

**Next: simulate sewing in command order.** The [technique illustrations](stitch-technique.md) explain how stitches work. The [static SVG preview](README.md#inspect-before-sewing) shows where the needle lands and where the hoop moves without sewing. Use the same rounded commands for playback.

## Working today

- [x] Separate [Blender geometry](scripts/embroider.py), [Python digitization](scripts/embroidery_digitizer.py) and [machine output](scripts/embroidery_export.py). `EmbroideryDesign` holds the editable objects and styles. `StitchPlan` holds ordered stitch, jump, trim, thread-change and end commands.
- [x] Generate running, adaptive, double and bean stitches, paired-rail satin and zigzag, horizontal tatami with holes, and circular contours and spirals. The last two accept disks through Python only.
- [x] Export multiple thread blocks to JEF, experimental JEF+ and DST, plus a PNG preview. DST needs a separate colour reference. Software checks do **not** establish machine compatibility or fabric quality.

## 1. Inspect before sewing

- [x] **SVG preview:** [render](scripts/embroidery_svg.py) needle drops and thread colours at machine coordinates, with dashed jumps, trims and thread changes on a separate layer. [Export checks](tests/check_exports.py) verify 504 [sampler](tests/stitch_sampler.py) drops and no sewn line across the frame hole.
- [x] **Diagnostics:** [report](scripts/embroidery_inspection.py) stitch lengths, local density, travel distance and repeated penetrations with command indices. Bound adaptive curve error after rounding to the 0.1 mm grid.
- [x] **Hoop fit:** check every rounded move against the selected usable rectangle independently of the JEF writer's size limit. Tests reject a 160 mm design in a 150 mm hoop and confirm exact fit at 160 mm without scaling.
- [ ] **Sewing simulation:** step through commands in order, pause at colour changes and distinguish travel from sewing. The final sewn paths must match the static preview.

## 2. Validate on the Elna eXpressive 830L

- [ ] Confirm the [actual hoop](../machines.md), import standard JEF first, then compare JEF+ placement, scale, orientation and editing. Check colour changes, trims and securing stitches separately.
- [ ] Sew small samples on matching stabilized scrap. Record fabric, stabilizer, thread, settings, intended and measured dimensions, puckering and reverse-side comfort. Keep the results with the design, not in the skill.
- [ ] Use those measurements to test centre-run, edge-run and zigzag underlay, then pull compensation. Compare each change with an untreated sample before recommending defaults.

## 3. Extend fills and routing

- [ ] Add angled tatami and general polygon contours. Test concave outlines, holes and narrow regions that split into multiple islands. Never bridge excluded areas with sewn stitches.
- [ ] Reduce jumps and trims while preserving required layer order, underlay before cover and thread blocks. Compare travel and trim counts with the original plan.
- [ ] Add an SVG **importer** for editable geometry, separate from the stitch preview. Preserve physical units and holes; assign styles explicitly. Consider raster tracing only after vector input works reliably.

## Development and regression checks

Stay with Python for rapid iteration. Keep the digitizer independent of Blender and machine writers. A future language port is optional: first compare its output with the Python reference rather than replacing the working engine.

With `skill` set to the [digital-fabrication root](../SKILL.md), run `python3 "$skill/embroidery/tests/test_embroidery_digitizer.py"` for geometry and command tests, then `python3 "$skill/embroidery/tests/check_exports.py"` for export checks. Preserve the 50 × 50 mm flower's 257 drops and compare sampler drops and run boundaries across JEF, JEF+ and DST. Review and explain intentional baseline changes.
