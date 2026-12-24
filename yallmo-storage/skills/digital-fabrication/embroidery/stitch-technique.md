# Embroidery stitch generation

## Do JEF and JEF+ need every stitch?

**Yes. Generate the needle drops before export.** JEF normally stores each stitch as a relative X/Y movement in 0.1 mm units, not an absolute point list. It also encodes commands such as jumps, colour changes and end. For example, from the origin, two stitches of `(+15, 0)` land at 1.5 mm and 3.0 mm along X. A jump moves the hoop without making a stitch.

**JEF+ adds layout information, not a replacement for digitizing.** A design component can have placement information while still containing stitches. Our [experimental writer](scripts/embroidery_export.py) stores a flattened JEF stitch stream and one embedded copy of the stitched design, centred at 100% scale. It does not preserve separate petals, Bézier handles or a recipe such as “fill this leaf at 45°”. The [format test](tests/check_exports.py) checks both copies and the placement record, not editing on the Elna 830L.

Keep the `.blend` and design script as the editable source. If a leaf gets wider, **regenerate** the rows from its new boundary and the desired spacing. Scaling the same needle positions would spread the rows farther apart. See [Embroidery](README.md) for export commands and machine limits.

## Technique index

Status refers to this project's exporter and examples, not what the machine or other software can do. See the [nine-style sampler](tests/stitch_sampler.py) for tested geometry and settings. The table separates **how to sew** from **how to prepare and order the design**.

| Stitch generation technique | Português (Portugal) | Role | Status |
|---|---|---|---|
| [Running stitch](#running-stitch-ponto-corrido) | Ponto corrido | Line | Implemented |
| [Continuous paths](#continuous-paths-percursos-contínuos) | Percursos contínuos | Routing | Implemented: user supplies order |
| [Procedural Bézier geometry](#procedural-bézier-geometry-geração-procedimental-de-curvas-de-bézier) | Geração procedimental de curvas de Bézier | Geometry | Implemented in flower example |
| [Double running stitch](#double-running-stitch-ponto-corrido-duplo) | Ponto corrido duplo | Line | Implemented: `double` |
| [Triple / bean stitch](#triple-running-stitch-bean-stitch-ponto-corrido-triplo) | Ponto corrido triplo | Line | Implemented: `bean` |
| [Satin stitch](#satin-stitch-ponto-de-cetim) | Ponto de cetim | Column | Implemented: paired rails |
| [Zigzag stitch](#zigzag-stitch-ponto-em-ziguezague) | Ponto em ziguezague | Column | Implemented: paired rails |
| [Tatami fill](#tatami-fill-preenchimento-tatami) | Preenchimento tatami | Area | Horizontal rows, polygons with holes |
| [Contour fill](#contour-fill-preenchimento-por-contornos) | Preenchimento por contornos | Area | Disks only, Python API |
| [Spiral fill](#spiral-fill-preenchimento-em-espiral) | Preenchimento em espiral | Area | Disks only, Python API |
| [Automatic path ordering](#automatic-path-ordering-ordenação-automática-dos-percursos) | Ordenação automática dos percursos | Routing | Not implemented |
| [Multiple thread colours](#multiple-thread-colours-várias-cores-de-linha) | Várias cores de linha | Sequencing | Implemented: per object |
| [Automatic jumps and trims](#automatic-jumps-and-trims-saltos-e-cortes-de-linha-automáticos) | Saltos e cortes de linha automáticos | Travel | Between runs; trims machine-dependent |
| [Underlay stitches](#underlay-stitches-pontos-de-base) | Pontos de base | Support | Not implemented |
| [Pull compensation](#pull-compensation-compensação-da-contração) | Compensação da contração | Geometry correction | Not implemented |
| [Image to embroidery](#image-to-embroidery-conversão-de-imagem-em-bordado) | Conversão de imagem em bordado | Input | Not implemented |
| [Adaptive running stitch](#adaptive-running-stitch-ponto-corrido-adaptativo) | Ponto corrido adaptativo | Curve sampling | Implemented: `adaptive` |

**Reading the diagrams:** dark dots mark needle drops, solid coloured segments show thread, grey dashes show construction guides and orange dashes show unstitched travel. Arrows indicate direction or the next step. These are schematics, not sewable files or density recommendations.

## Running stitch (Ponto corrido)

Follow an outline once. Each straight thread segment joins two consecutive needle drops. [`_sample()`](scripts/embroidery_digitizer.py) estimates each cubic's length from 129 samples, then uses an even number of intervals targeting at most 1.6 mm along the curve. This preserves the endpoints and half-length point, which need not be the Bézier parameter midpoint. [`machine_commands()`](scripts/embroidery_export.py) rejects stitches below 0.3 mm after rounding to the machine grid.

![A single wave sewn from left to right with a dot at each needle drop.](illustrations/stitch-technique-running-stitch.svg)

## Continuous paths (Percursos contínuos)

Arrange adjacent splines so one ends where the next begins. Here both loops start and finish at the same point, so no connecting line crosses the design. The exporter checks the supplied order within 0.01 mm; it does not search for a route.

![Two loops meet at one shared point. Sew loop 1 and then loop 2.](illustrations/stitch-technique-continuous-paths.svg)

## Procedural Bézier geometry (Geração procedimental de curvas de Bézier)

Define a cubic Bézier segment with endpoints and two handles, then sample the curve, not the handles. [The flower example](tests/flower.py) rotates a petal around the centre eight times and adds an inner ring. Changing the petal radius changes the source geometry before digitizing.

![Two handles shape a curved petal on the left; straight stitches approximate it on the right.](illustrations/stitch-technique-bezier-geometry.svg)

## Double running stitch (Ponto corrido duplo)

Sew the full line out, then retrace it in reverse. For positions A, B and C, the order is **A → B → C → B → A**. This reinforces an outline and returns the thread to the start. The two passes below are separated only for visibility.

![One complete forward pass followed by one complete reverse pass over the same wave.](illustrations/stitch-technique-double-running-stitch.svg)

## Triple running stitch, bean stitch (Ponto corrido triplo)

For this triple-running variant, sew **each interval** forward, backward and forward before advancing: **A → B → A → B → C → B → C**. Unlike double running, this finishes at the far end. The numbered passes overlap on fabric; test repeated penetrations on delicate knits.

![Passes 1 to 3 traverse A–B, then passes 4 to 6 traverse B–C.](illustrations/stitch-technique-bean-stitch.svg)

## Satin stitch (Ponto de cetim)

Pair points on two edges, called rails, and alternate needle drops between them. Closely spaced crossings form a smooth band for lettering or narrow petals. Control the distance **along** the rails separately from the length **across** them. Check for crowding on inside bends and excessively long spans.

![Dense stitches cross a curved column, with needle drops only on the two rails.](illustrations/stitch-technique-satin-stitch.svg)

## Zigzag stitch (Ponto em ziguezague)

Use the same alternating rails but advance farther along the column between crossings. The more open result works as decoration or as support under another layer. Keep the two rails aligned so stitches do not twist across a bend.

![The same curved rails with widely separated crossings and open space between them.](illustrations/stitch-technique-zigzag-stitch.svg)

## Tatami fill (Preenchimento tatami)

Clip parallel rows to a closed region, subdivide long rows into stitches and stagger the interior drops to avoid conspicuous seams. Alternate row direction where the ends can be connected inside the region. A hole can split a row: do not sew straight through it.

![Eight alternating rows with staggered interior needle drops and short edge connections.](illustrations/stitch-technique-tatami-fill.svg)

## Contour fill (Preenchimento por contornos)

Offset the outline inward repeatedly and sample each closed loop. The stitches follow the silhouette, like growth rings. Decide where to join successive loops; narrow necks can split one loop into several. The diagram omits those connections. The current generator uses separate concentric circles with trim and jump requests, not arbitrary polygon offsets.

![Four nested closed ovals following the outside boundary.](illustrations/stitch-technique-contour-fill.svg)

## Spiral fill (Preenchimento em espiral)

Wind a single continuous path inward or outward instead of closing each ring. For a round shape, the radial change per revolution controls row spacing. Avoid piling drops into the centre. Irregular regions may need to be divided before winding.

![One continuous spiral expands from the centre to the outer edge.](illustrations/stitch-technique-spiral-fill.svg)

## Automatic path ordering (Ordenação automática dos percursos)

Choose the next path and, when allowed, its direction to shorten travel. First respect constraints such as underlay before cover and background before foreground. In this example, simply visiting neighbouring segments in order avoids backtracking.

![The same three segments in two orders, with much shorter dashed jumps on the right.](illustrations/stitch-technique-path-ordering.svg)

## Multiple thread colours (Várias cores de linha)

Group stitches into ordered thread blocks and insert a colour-change command between them. Combine same-colour blocks only if the layering still works. JEF can carry thread palette information; DST needs a separate colour reference. The planner changes thread when the next object requests a different colour. The PNG shows requested colours before JEF palette matching.

![A purple wave, a colour change and a second wave in teal.](illustrations/stitch-technique-thread-colours.svg)

## Automatic jumps and trims (Saltos e cortes de linha automáticos)

A **jump** moves without piercing the fabric; it can leave a connecting thread. A **trim** cuts that thread. Use separate objects for disconnected motifs; the planner requests a trim, optional colour change and jump between runs. It does not add tie-off stitches. Verify how the writer and machine interpret trim requests.

![Two stitched waves separated by an orange dashed jump, with a possible trim at the end of the first wave.](illustrations/stitch-technique-jumps-and-trims.svg)

## Underlay stitches (Pontos de base)

Sew a foundation before the visible layer. A centre run can support a narrow satin column; an inset edge run or open zigzag may suit wider shapes. Check that the cover hides the underlay and that the garment stays flexible.

![A teal centre run shown alone and then beneath purple satin crossings.](illustrations/stitch-technique-underlay.svg)

## Pull compensation (Compensação da contração)

Thread tension can pull opposite edges together. For a satin column, extend the stitch endpoints slightly beyond the target edges in the direction of pull. Set the offset using a measured test on matching fabric and stabilizer, not a universal scale factor.

![The planned stitches on the right extend beyond the dashed target edges.](illustrations/stitch-technique-pull-compensation.svg)

## Image to embroidery (Conversão de imagem em bordado)

Separate the image into meaningful shapes, simplify boundaries at the intended size and decide which regions are outlines, columns or fills. Assign thread, direction and sewing order before generating points. Tracing pixels alone does not make those decisions.

![A pixel diamond becomes a closed outline and then connected rows of fill stitches.](illustrations/stitch-technique-image-to-embroidery.svg)

## Adaptive running stitch (Ponto corrido adaptativo)

A short stitch can still cut across a tight bend. Limit both stitch length and the distance between the intended curve and each straight stitch. Add drops where the error is too large, then check the rounded result. If the minimum stitch length prevents a good fit, identify the bend for editing.

![A coarse straight stitch cuts a corner; extra drops on the right follow the dashed curve.](illustrations/stitch-technique-adaptive-running-stitch.svg)

## Development roadmap

See the [embroidery evolution plan](evolution-plan.md) for completed milestones, sewing simulation, fabric tests and planned improvements to fills and routing.
