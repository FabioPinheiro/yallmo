# Assembling separately printed parts

Use with the [3D printing workflow](3d-printing.md). Choose a joint **for each seam** before separating the colours. For example, glue a thin emblem to a lid but use a sliding dovetail between the lid and the box.

| Need | Joint | What holds it together |
| --- | --- | --- |
| Permanent decoration or matching curved surfaces | PLA-compatible glue | Adhesion over the shared face |
| Push a piece straight in | Friction fit (press fit) | Contact pressure and friction |
| Resist pull-off across a seam, with access from one end | Sliding dovetail | Interlocking flared sides; add retention along the slide if needed |
| Assemble flat pieces into a 3D shape | Kit-card tab and slot or crossed slots | Intersecting panels locate each other; friction or a lock keeps them seated |
| Click into place behind a lip | Cantilever snap-fit | A flexible hook springs back behind a shoulder |

Only the last one needs to flex and snap back. **Glue-free does not necessarily mean removable.** Check the release path as well as the insertion path.

## Design the split in Blender

1. Keep an editable assembled master. Put seams at colour changes, existing edges or hidden faces. For a solid cut, use a closed cutter with Boolean **Intersect** on one copy and **Difference** on the other. For an inlay, subtract its pocket from the host; do not leave the original material inside it.
2. Apply object scale before dimensioning joints. Model a peg, rail or tab in its seated position. Boolean **Union** it into the first piece with some overlap at its root. Use a separate, dimensioned cutter for **Difference** on the second piece. Extend cutters past open faces. Keep cutters outside `Print` and plate collections.
3. Check a section through the joint. Leave enough material around sockets for several continuous extrusion lines. Move the mating piece along the entire assembly path, including past pieces installed earlier. Record insertion directions and order. Check that the plate orientation will not bury contact faces in support scars.

## Calibrate the fit first

**Clearance** is the designed gap; **tolerance** is the permitted variation in a dimension. Use `C = opening − mating size` for **total** width or diameter difference. A centred 6.00 mm peg in a 6.20 mm bore has `C = +0.20 mm`, **0.10 mm per side**. Negative `C` is nominal interference. For sloped faces, specify the offset **normal to each face** instead of using a diameter rule.

- Print a small labelled test piece (coupon) with the actual peg and several sockets. For example, try a 6.00 mm peg and 6.00, 6.10, 6.20, 6.30 and 6.40 mm bores. These are **trial dimensions**, not calibrated A1 settings. For other joints, test the actual cross-section and engagement length, not a round hole as a substitute.
- Use the intended filament colours, nozzle, layer height, orientation, wall settings and first-layer compensation. Let the parts cool. Remove burrs and check for a flared first layer (elephant foot) before changing the whole fit.
- Start with the loosest sample. For sliding, pick one that travels freely without excessive play. For friction, pick one that seats by hand and holds under the expected load. If all are loose, reduce `C` in small steps or add shallow ribs; if tight, increase `C`. Stop if PLA whitens, cracks or needs forcing. Record the chosen dimensions and profile. Retest after scaling or changing material.

## Permanent: glue PLA faces

1. Give the parts matching surfaces with real contact area. Flat, curved and stepped faces can all work; a point or edge touching is not a bond area. For a narrow seam, add a hidden ledge to increase overlap. A shallow recess or loose locating pins can register the colours without a press fit.
2. Dry-fit and rehearse alignment. Remove support residue, flatten high spots, clean off dust and grease, and let both faces dry. Mask visible areas if needed.
3. Use a PLA-compatible adhesive. For close-fitting rigid faces, apply a thin film of cyanoacrylate (CA/superglue) away from visible edges to limit squeeze-out and white frosting. For small gaps or more alignment time, choose a suitable two-part epoxy. Ventilate, protect eyes and skin, and follow the product’s mixing, clamping and full cure instructions. Do not load the joint just because it has grabbed.

## Glue-free: friction-fit peg and socket

1. Add a short round peg with a chamfered tip and a rounded root. Use a D-shaped peg or a second locator if rotation matters. For a separate dowel, make sockets in both parts and print the pin separately.
2. Cut the socket to the tested diameter. Chamfer the mouth to clear the root and guide entry. Make a blind socket deeper than the projection so the shoulders seat first, e.g. a 4 mm projection into a 4.5 mm deep socket if the wall allows it.
3. Press straight in. A loose alignment pin alone will not retain a part. For a tighter hold, test small longitudinal crush ribs on the peg rather than forcing an oversized solid peg into thin PLA walls.

## Glue-free: sliding dovetail

1. Draw a trapezoid on the end of the joint, narrow at the attachment and wide at the free end. For a trial rail, use a 6 mm neck, 8 mm head and 3 mm height. Extrude it 15 mm **along the slide direction**.
2. Cut a matching channel with clearance on both angled flanks and above the head. For a coupon, compare 0.10, 0.15 and 0.20 mm offsets per flank. Keep the groove mouth narrower than the head. Open one end completely, bevel the entry and leave a stop at the far end.
3. Slide in from the open end, not through the narrow mouth. The flanks resist lifting, not sliding back out. Use an end cap, removable pin or detent if needed. If feasible, print with the slide axis vertical to avoid bridging the undercut; check stability and layer strength. For a simple slicing-plane joint, Bambu Studio also offers **Cut → Dovetail**.

## Glue-free: kit-card joints

A **kit card** is a flat set of parts, sometimes attached to a throwaway frame by thin breakaway links (sprues). It is a packaging format, not a single joint type. Print one card per colour or omit the frame and print the panels loose.

- **Tab and slot:** extend a rectangular tongue from panel A. For a perpendicular joint, cut a through-slot in B sized to the tongue’s width and A’s **printed thickness**, allowing for the tested fit on each dimension. For an 8 × 2 mm tongue and `C = +0.20 mm` on each dimension, the trial opening is 8.20 × 2.20 mm. Make the projection as long as B is thick for a flush end. Chamfer the entry and push until the shoulders seat. Test a snug fit or add a locking wedge through a longer projecting tab if the panels pull apart.
- **Crossed slots (half-lap):** for two 20 mm tall panels crossing at right angles, notch one 10 mm down from the top and the other 10 mm up from the bottom. Size each slot to the other panel’s thickness plus the tested `C`. Slide the notches together until the top and bottom edges line up. Check that the slot ends do not bottom out early.
- **Breakaway frame:** print flat, place narrow links on hidden non-fitting edges and check the slicer actually produces them. Test that they survive handling but clip off cleanly. Trim the stubs before assembly; do not twist delicate tabs off the frame.

## Glue-free: true snap-fit

Cut relief slots to free a cantilever arm on three sides. Add a ramped hook at the tip and a matching window or ledge in the other piece. Leave space behind the arm for the hook to clear the lip during insertion. At full depth the arm should relax with the hook caught behind the lip. Provide finger or tool access to depress it for removal.

Taper the arm towards the tip, round the root (start with a radius at least half the root thickness) and print with the arm length in the bed plane so bending does not peel layers apart at the root. Test the actual latch for the intended number of cycles. PLA can crack under repeated flexing; prefer a sliding joint or consider a separate PETG clip for frequent release.

## Design references

- [Prusa: modelling for printing](https://help.prusa3d.com/article/modeling-with-3d-printing-in-mind_164135) and [Formlabs: engineering fits](https://formlabs.com/blog/understanding-accuracy-precision-tolerance-in-3d-printing/) — fit terminology and why to test.
- [Prusa: gluing and assembling prints](https://blog.prusa3d.com/the-great-guide-to-gluing-and-assembling-3d-prints_44908/) — surface preparation, CA and epoxy.
- [Bambu Lab: Cut tool](https://wiki.bambulab.com/en/software/bambu-studio/cut-tool) — dovetail settings and connectors.
- [Hackaday: kit-card example](https://hackaday.com/2024/03/07/micro-jeep-model-kit-is-both-business-card-and-portfolio/) and [Fab Academy: press-fit construction](https://fabacademy.org/archives/2015/doc/press_fit.html) — flat kits, adjustable slot widths and test notches. Use printed coupons, not laser kerf values, for FDM.
- [Protolabs Network: snap-fit design](https://www.hubs.com/knowledge-base/how-design-snap-fit-joints-3d-printing/) — cantilever geometry, print orientation and material selection.
