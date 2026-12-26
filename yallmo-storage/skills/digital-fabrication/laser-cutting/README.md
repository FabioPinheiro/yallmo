# Laser cutting and engraving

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

## Engrave first, cut last

The S9 uses the same diode for marking and cutting. There is **no fixed engraving percentage**: the mark depends on power, travel speed, focus, wood and, for raster work, the spacing between scan lines. Use separate CAM operations, not manual power changes during the job. A colour or layer name is an instruction for the operator, not a power setting.

| Intent | Artwork | LightBurn operation |
| --- | --- | --- |
| Fine line engraving (score) | Separate paths, e.g. blue | Line, one tested light pass; open lines are OK in CAM |
| Solid graphic | Closed vector regions | Fill, check holes and scan interval |
| Photo | Grayscale PNG | Image → Jarvis for dots at one tested mark setting; Grayscale for variable power only after a tonal test |
| Pre-screened or binary art | Black/white PNG at final resolution | Image → Pass-Through at native size, or Threshold for two colours; do not dither again |
| Through-cut | Separate closed outlines, e.g. red | Line, independently tested speed/power/passes; holes first, perimeter last |

Keep `Cut` **cut-only**. The Blender exporter above does not export image textures, open scores, CAM modes or power. For a photo, supply `engrave.png` and `cut.svg` plus dimensions, registration instructions and a separate proof. An optional combined SVG can embed the raster; verify that both it and the vector survive import. Use **either** the combined file **or** the separate pair, never both.

1. Isolate the subject before adjusting contrast. Check the mask around ears, paws, gaps and cropped edges. Keep an archival transparent image; use white for unmarked background in the engraving PNG, black for dark marks. Inspect the preview for accidental inversion or a burned rectangle. Never engrave the wood mock-up.
2. Smooth and simplify the cut silhouette; keep whiskers and fragile details in the engraving, not the cut. Leave a small clear rim (e.g. 2–3 mm on a hand-sized piece), check narrow bridges against the stock and grain, and check for duplicate or intersecting paths. Use a common millimetre canvas. If the PNG bounds equal the vector bounds, explicitly size and centre-align them; otherwise preserve the shared origin/offsets. Group before moving. Do not rely on blank SVG margins surviving import.
3. For GRBL 1.1h, verify the controller settings (`$$`) with emission disabled. Confirm laser mode `$32=1` and match LightBurn **S-Value Max** to `$30`. With `$31=0`, commanded `S` is approximately `power % × $30 / 100`: e.g. 20% means `S200` **only** if `$30=1000`. This is a scale example, not a burn recipe. Prefer dynamic `M4` for engraving: it reduces output during deceleration. `M3` constant power can scorch slow corners. A single mark level does not require `M3`.
4. On matching laser-safe scrap, focus at the surface and start with a small, fast, low-power, single-pass test. Use LightBurn **Material Test** to vary speed and power (record **mm/min**, not mm/s), then **Interval Test** for raster spacing. Example exploratory grid, not a validated S9 preset: 10/15/20% at 3000/2400/1800 mm/min, if the machine can reach those speeds. Check the lightest cell first. Stop for charring or flame. Compare a representative crop at actual size; select the lightest setting that resolves the detail. For grayscale, test a ramp with white off, preserving both highlights and dark steps. Keep focus, material, air assist and scan direction consistent.
5. `DPI = 25.4 / interval_mm`; e.g. 0.10 mm means 254 DPI, not a guaranteed spot size. Wider spacing may leave gaps; excessive overlap darkens wood. Reprocess pre-screened art if the chosen interval changes. Record the stock, thickness, mode, speed, power, interval and passes. Test cutting separately on scrap; the workshop's 5–6 mm stock is **not** a verified S9 through-cut.
6. Check actual operation order in Preview including overscan clearance. Frame with emission disabled, secure the work, engrave before any through-cut can shift it, then cut. Use a suitable enclosure, wavelength-rated protection, extraction and local supervision with a physical power cutoff. Never leave a running laser unattended.

References: [GRBL laser mode](https://github.com/gnea/grbl/blob/master/doc/markdown/laser_mode.md), LightBurn [GRBL setup](https://docs.lightburnsoftware.com/latest/Guides/GRBLConfiguration/), [Image modes](https://docs.lightburnsoftware.com/latest/Reference/CutSettingsEditor/ImageMode/), [Material Test](https://docs.lightburnsoftware.com/latest/Reference/MaterialTest/) and [Interval Test](https://docs.lightburnsoftware.com/latest/Reference/IntervalTest/).

## Headless control — requirement, not implemented

The host should not need a graphical desktop. The operator needs an interface accessible from another device to preview the toolpath, start a job, monitor progress, pause, resume and stop. A command-line sender alone is not sufficient.

- **CNCjs** is a candidate to test once the cutter is connected. Compatibility with this controller and the required laser controls has not been verified.
- **A custom Python GRBL sender** is another option if paired with a visual control interface. LaserGRBL is a useful reference for the controls. LaserWeb4 was tried in Docker and was not preferred.

Verify preview and control behaviour with laser emission disabled. A software stop is not a physical emergency stop. Keep the machine supervised locally with an accessible power cutoff, appropriate eye protection and fire precautions.
