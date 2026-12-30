# Embroidery

Use the [Elna profile](../machines.md). The usual hoop is probably 140 × 140 mm; confirm it before stitching. Size illustrations to the garment and placement, not just the hoop. For children's clothing prefer light, flexible stitching and check the reverse for comfort against the skin. Test on matching stabilized scrap, especially for puckering or distortion on stretchy knits.

See [Stitch generation techniques](stitch-technique.md) for illustrated sewing sequences, what JEF and JEF+ store, and which techniques the exporter implements.

For development priorities and machine checks, follow the [embroidery evolution plan](evolution-plan.md). The next milestone is sewing simulation.

For Linux/Raspberry Pi transfer through the machine's computer USB port, follow the [Elna direct USB connection plan](elna-direct-connect-plan.md). This is a separate research track, not implemented support or USB flash-drive emulation. Hardware sessions require explicit approval; design export must not send files to the machine automatically.

## Hoops Sizer

- 140 x 140 mm
- 200 x 200 mm

## Required PDF sewing guide

Deliver `<design>-guide.pdf` alongside the machine files for every finished design or revision. Generate it in the design workflow; the stock `embroider.py` export alone does not produce a PDF. Use the same versioned basename and the same centred, rounded machine coordinates as the export. Keep the design's part names, object IDs and intended thread IDs attached to the runs before converting to machine formats.

The PDF **must include** these sections. Use additional pages for long tables rather than omitting parts or shrinking the type.

| Section | Required information |
|---|---|
| Design summary | Design name and version, sewn width and height (mm), rectangular design area (cm²), needle drops, total jump count, average stitch length (mm), sewn path length (m), number of colour blocks, number of distinct thread colours and usable hoop width × height (mm). |
| Parts | One row per named design part: part name, needle drops, jump count, average stitch length (mm) and sewn path length (m). Combine its runs across all colours. Distinguish different parts with the same label, e.g. left and right eye. |
| Objects | Show the jump count for every source object, including zero. Use its unique ID and name. If each part is one object, use the parts table; otherwise list each object's count under its part. Sum all runs for that object. |
| Thread colours | One row per distinct intended thread: swatch and name or code, block numbers, needle drops, jump count, average stitch length (mm), sewn path length (m) and estimated sewing time when available. Combine repeated uses of one thread, not different threads mapped to the same machine palette entry. |
| Sewing order | Numbered blocks in actual stitch order, with thread and parts sewn. A thread used in blocks 4 and 10 appears twice here but only once in the colour totals. Never colour-sort the design to make the report. |

### Counting and checking

- Use the bounds of needle drops, not the hoop, preview margins or travel moves. **Design area = width (mm) × height (mm) / 100**. Label this as bounding-box area, not filled fabric area.
- Count every `STITCH` as a needle drop, including first drops, repeats and programmed ties. Exclude jumps, trims, colour changes and end commands. Sum the distances between consecutive drops **within each uninterrupted sewn run**. Never connect runs across travel. This sewn path is not a thread-consumption estimate.
- Count one **jump** per nonzero unsewn move to the next sewn run in the rounded plan, including the initial move from hoop centre if needed. Assign it once to the **destination** object, part and thread, even across colour changes. Count moves between runs of the same object too. A long jump split into multiple machine commands still counts once. Do not count stationary moves, trim codes, colour changes or a final return after sewing. Report trims separately. Verify that object, part and colour jump totals each match the design total.
- Average stitch length = total sewn distance in mm / number of sewn spans, not number of drops. Use the group's summed distances and span counts, not an average of run averages. Show `N/A` for no spans. Assign each drop and span to one part and one thread. Before rounding for display, check that each table independently sums to the design's drops, spans and path length. Check the exported stitch sequence and block order against readback.
- For a known constant sewing speed, estimate **minutes = needle drops / stitches per minute**. Print the speed and label this as sewing-only time; it excludes acceleration, jumps, trims, stops and manual thread changes. For a machine or simulator estimate, identify the source and what it includes. If no speed or estimate is available for a colour, show `N/A` rather than guessing or using the machine's maximum speed.

### Recommended additions

- A placement preview at actual size with a 50 mm scale bar, print-at-100% instructions and minimum hoop clearance. Label any reduced preview with its scale.
- Tatami row pitch and rows/mm by region, shortest and longest sewn spans, peak needle drops in a 1 mm² cell, trim count and longest jump. Keep fill-row density distinct from local needle concentration.
- For revisions, show changes in dimensions, needle drops, row density and sewn path versus the previous version. Include space for fabric, stabiliser, needle, actual sewing time and test-sew notes.

## Blender to stitches

For a single outline, use a flat XY Bézier curve object named `Embroidery`, without modifiers. The default is still a continuous purple running stitch. For separate motifs add `--collection Parts` after the output basename. This selects **all direct objects** of the named collection instead, in alphabetical order. Prefix names with `01`, `02`, etc. Keep unrelated objects out of the collection. See [the Blender fixture](tests/embroidery_collection.py).

Set custom properties **on each curve object**. `thread` is a `#RRGGBB` string; `stitch_style` is one of the lowercase names below. Numeric settings are in millimetres. The defaults are examples, not calibrated garment settings.

| `stitch_style` | Geometry in Blender | Settings |
|---|---|---|
| `running`, `double`, `bean` | Bézier splines connected end to start | `max_stitch_mm` (1.6) before repetitions |
| `adaptive` | Same; refines tight bends | `max_stitch_mm` (1.6), `tolerance_mm` (0.1, checked again after rounding) |
| `satin`, `zigzag` | Two open POLY splines with corresponding vertices in the same direction | `spacing_mm` along the rails (0.25 or 1.5 respectively); rail separation determines stitch length |
| `tatami` | Closed POLY splines: simple outer ring first, then disjoint holes strictly inside it | Horizontal rows, `spacing_mm` (0.8), `max_stitch_mm` (1.6) |

Use simple, non-intersecting geometry. The planner requests a trim and a jump between runs and changes thread when needed. It does not optimize object order or add tie-in/out stitches. The previews show requested thread colours, not the nearest machine palette colours. Verify palette substitutions, securing stitches and actual trim behaviour on the machine.

World transforms and scene Unit Scale are applied before digitizing. Supply the **usable** width and height in millimetres with `--hoop-mm WIDTH HEIGHT` (Python: `export(base, plan, hoop_mm=(width, height))`). The default is 140 × 140 mm, not a detected hoop. The exporter centres the design and checks every rounded position, including jumps, against this rectangle before writing files. It never scales the design to fit. The JEF writer separately requires both dimensions **under 200 mm**, even with a larger hoop.

With `skill` set as in [the main instructions](../SKILL.md), supply the output basename without an extension:

```sh
blender --background --factory-startup design.blend --python-exit-code 1 \
  --python "$skill/embroidery/scripts/embroider.py" -- design --hoop-mm 140 140 --jef-plus
```

`--jef-plus` adds `design.jef+` to the usual `design.jef` (standard JEF, the Elna fallback), `design.dst` (no thread colours), `design.png` and `design.svg`.

**JEF+ is experimental.** The writer follows the [EmbroidePy `-me.jef+` samples](https://github.com/EmbroidePy/samples) and stores one centred design at 100% scale, not separate editable petals or Bézier curves. Keep the `.blend` for editing. Import and editing on the Elna 830L are not yet verified. Check size, orientation, colour and placement on the machine and sew a test on scrap before using the garment.

## Inspect before sewing

- **PNG:** sewn paths only. **SVG:** each dot is a needle drop and each solid line is a sewn run. The separate `travel` layer shows dashed jumps, red crosses for trims and squares in the next thread colour for changes. Hide it in Inkscape to check holes and gaps. One SVG unit is 0.1 mm, with the hoop centre at `(0, 0)` and Y increasing downwards.
- **Diagnostics:** read the export log or the SVG `<desc>`. Command indices start at zero and match `data-command` on SVG dots and travel markers. Stitch statistics exclude jumps and the first drop of each run. Travel includes the initial jump from hoop centre.
- **Density and repeats:** the peak counts all drops in a fixed 1 × 1 mm grid cell, labelled by its minimum X and Y in mm. Repeats count extra penetrations at the same rounded coordinate across all runs. These are inspection aids, not fabric safety thresholds. Repeats are expected for bean and double stitches.
- **Validation:** sewn spans must be 0.3–12.1 mm after rounding. For adaptive stitches, the exporter bounds the deviation of each source Bézier section from its rounded stitch, refining the bound by subdivision. If it cannot verify `tolerance_mm`, export stops and identifies the command.

## Where to make changes

- **Design:** [embroider.py](scripts/embroider.py) translates Blender geometry and custom properties into an `EmbroideryDesign` of ordered `EmbroideryObject` values. Each has geometry, a `StitchStyle`, thread and settings.
- **Digitization:** [embroidery_digitizer.py](scripts/embroidery_digitizer.py) converts a design to a `StitchPlan` with jump, stitch, trim, change-thread and end commands in absolute XY millimetres, Y up. [embroidery_fills.py](scripts/embroidery_fills.py) handles rails, polygons and disks. Test without Blender or third-party packages: `python3 "$skill/embroidery/tests/test_embroidery_digitizer.py"`.
- **Inspection:** [embroidery_inspection.py](scripts/embroidery_inspection.py) centres the plan, flips Y, rounds to tenths of a millimetre and provides the diagnostics and hoop check without Blender or third-party packages.
- **Output:** [embroidery_export.py](scripts/embroidery_export.py) uses the same rounded commands for JEF, optional JEF+, DST, PNG and the [layered SVG](scripts/embroidery_svg.py).

## Example: nine styles without Blender

In a fresh directory, run `python3 "$skill/embroidery/tests/stitch_sampler.py"` with Pillow and pyembroidery installed. [The sampler](tests/stitch_sampler.py) builds the design directly in Python, including `contour` and `spiral` on `Disk` geometry (Python only). It exports `sampler.jef`, `sampler.jef+`, `sampler.dst`, `sampler.png` and `sampler.svg`. Use it for software checks, not as a tested garment design. The export tests compare all 504 drops and run boundaries across the machine formats and SVG, including the unsewn frame hole.

## Example: flower

Run in an empty directory to create `flower.blend` and export the example:

```sh
blender --background --factory-startup --python-exit-code 1 \
  --python "$skill/embroidery/tests/flower.py" --python "$skill/embroidery/scripts/embroider.py" -- flower --jef-plus
```

Run `python3 "$skill/embroidery/tests/check_exports.py"` for the embroidery export tests only. The flower test checks the JEF+ header and embedded design, and verifies that JEF+, JEF and DST contain the same 257 needle drops across 50 × 50 mm. The flower has not been sewn on the 830L.
