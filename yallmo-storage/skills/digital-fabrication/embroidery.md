# Embroidery

Use the [Elna profile](machines.md). The usual hoop is probably 140 × 140 mm; confirm it before stitching. Size illustrations to the garment and placement, not just the hoop. For children's clothing prefer light, flexible stitching and check the reverse for comfort against the skin. Test on matching stabilized scrap, especially for puckering or distortion on stretchy knits.

## Blender to stitches

Embroidery requires digitization: planning individual needle positions and sewing order. `scripts/embroider.py` supports **one continuous, single-colour running stitch**, not automatic fills, satin stitches, trims between disconnected paths or colour changes.

Use a flat XY Bézier curve object named `Embroidery`, without modifiers. Splines must connect end to start in sewing order. The exporter applies world transforms and scene Unit Scale, centres the design and samples the curve at intervals up to approximately 1.6 mm, preserving the points on the path. It rejects stitches below 0.3 mm. Keep both dimensions **under 200 mm** for this JEF writer even with a larger hoop, and within the usable area of the actual hoop.

With `skill` set as in [the main instructions](SKILL.md), supply the output basename without an extension:

```sh
blender --background --factory-startup design.blend --python-exit-code 1 \
  --python "$skill/scripts/embroider.py" -- design --jef-plus
```

`--jef-plus` adds `design.jef+` to the usual `design.jef` (standard JEF, the Elna fallback), `design.dst` (no thread colours) and `design.png` (stitch preview, not a physical-scale template). Omit the flag for the original three outputs.

**JEF+ is experimental.** The writer follows the [EmbroidePy `-me.jef+` samples](https://github.com/EmbroidePy/samples) and stores one centred design at 100% scale, not separate editable petals or Bézier curves. Keep the `.blend` for editing. Import and editing on the Elna 830L are not yet verified. Check size, orientation, colour and placement on the machine and sew a test on scrap before using the garment.

## Example: flower

Run in an empty directory to create `flower.blend` and export the example:

```sh
blender --background --factory-startup --python-exit-code 1 \
  --python "$skill/tests/flower.py" --python "$skill/scripts/embroider.py" -- flower --jef-plus
```

The exporter test checks the JEF+ header and embedded design, and verifies that JEF+, JEF and DST contain the same 257 needle drops across 50 × 50 mm. The flower has not been sewn on the 830L.
