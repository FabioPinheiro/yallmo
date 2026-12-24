"""Run with plain Python; no Blender, PIL or pyembroidery required."""

from math import dist
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'scripts'))
from embroidery_digitizer import (Action, Cubic, EmbroideryDesign, EmbroideryObject,
                                  StitchStyle, digitize, running_stitch)
from embroidery_fills import Disk, Polygon, Rails
from embroidery_inspection import inspect_plan, validate_hoop


class RunningStitchTest(unittest.TestCase):
    def test_world_coordinates_and_shared_endpoint(self):
        segments = [Cubic((10, 4), (11, 4), (12, 4), (13, 4)),
                    Cubic((13, 4), (13, 5), (13, 6), (13, 7))]
        plan = running_stitch(segments)
        self.assertEqual(plan.drops_mm, ((10, 4), (11.5, 4), (13, 4), (13, 5.5), (13, 7)))

    def test_spacing_uses_distance_not_parameter(self):
        # The same straight line, but both handles are at its start.
        segment = Cubic((0, 0), (0, 0), (0, 0), (4, 0))
        plan = running_stitch([segment], max_stitch_mm=1)
        self.assertEqual(plan.drops_mm, ((0, 0), (1, 0), (2, 0), (3, 0), (4, 0)))

    def test_symmetric_petal_tip_and_closure(self):
        petal = Cubic((0, 0), (-4, 8), (4, 8), (0, 0))
        drops = running_stitch([petal]).drops_mm
        self.assertEqual(drops[0], drops[-1])
        x, y = drops[len(drops) // 2]
        self.assertAlmostEqual(x, 0)
        self.assertAlmostEqual(y, 6)

    def test_reject_invalid_geometry_or_spacing(self):
        segment = Cubic((0, 0), (1, 0), (2, 0), (3, 0))
        with self.assertRaisesRegex(ValueError, 'Disconnected'):
            running_stitch([segment, segment])
        with self.assertRaisesRegex(ValueError, 'Degenerate'):
            running_stitch([Cubic((0, 0), (0, 0), (0, 0), (0, 0))])
        with self.assertRaisesRegex(ValueError, 'at least one'):
            running_stitch([])
        with self.assertRaisesRegex(ValueError, 'positive'):
            running_stitch([segment], max_stitch_mm=0)


class StyleTest(unittest.TestCase):
    def plan(self, style, geometry, **options):
        obj = EmbroideryObject('test', geometry, style, **options)
        return digitize(EmbroideryDesign((obj,)))

    def test_return_and_bean_sequences(self):
        a, b, c = (0, 0), (1.5, 0), (3, 0)
        line = (Cubic(a, (1, 0), (2, 0), c),)
        self.assertEqual(self.plan(StitchStyle.DOUBLE, line).drops_mm, (a, b, c, b, a))
        self.assertEqual(self.plan(StitchStyle.BEAN, line).drops_mm, (a, b, a, b, c, b, c))

    def test_adaptive_refines_bend_but_not_straight_line(self):
        straight = Cubic((0, 0), (1, 0), (2, 0), (3, 0))
        bend = Cubic((0, 0), (0, 2), (3, 2), (3, 0))
        def sample(curve, tolerance):
            return self.plan(StitchStyle.ADAPTIVE, (curve,), max_stitch_mm=3, tolerance_mm=tolerance).drops_mm
        self.assertEqual(len(sample(straight, 0.05)), 2)
        fine = sample(bend, 0.05)
        self.assertGreater(len(fine), len(sample(bend, 0.5)))
        self.assertIn(bend.at(0.5), fine)
        self.assertTrue(all(dist(a, b) <= 3 for a, b in zip(fine, fine[1:])))

    def test_object_order_and_thread_transitions(self):
        def line(x, thread):
            geometry = (Cubic((x, 0), (x+1, 0), (x+2, 0), (x+3, 0)),)
            return EmbroideryObject(str(x), geometry, thread=thread)
        plan = digitize(EmbroideryDesign((line(0, '#ff0000'), line(9, '#ff0000'), line(20, '#00ff00'))))
        controls = [c.action for c in plan.commands if c.action != Action.STITCH]
        self.assertEqual(controls, [Action.JUMP, Action.TRIM, Action.JUMP, Action.TRIM,
                                    Action.CHANGE_THREAD, Action.JUMP, Action.END])
        self.assertEqual([c.point for c in plan.commands if c.action == Action.JUMP], [(0, 0), (9, 0), (20, 0)])

    def test_column_spacing_and_alternation(self):
        rails = Rails(((0, 0), (6, 0)), ((0, 3), (6, 3)))
        satin = self.plan(StitchStyle.SATIN, rails).drops_mm
        zigzag = self.plan(StitchStyle.ZIGZAG, rails).drops_mm
        self.assertGreater(len(satin), len(zigzag))
        self.assertTrue(all(y == 3*(i % 2) for i, (_, y) in enumerate(satin)))
        with self.assertRaisesRegex(ValueError, 'Crossed'):
            self.plan(StitchStyle.SATIN, Rails(rails.left, rails.right[::-1]))

    def test_tatami_jumps_across_hole(self):
        frame = Polygon(((0, 0), (10, 0), (10, 6), (0, 6)),
                        (((3, 1), (7, 1), (7, 5), (3, 5)),))
        plan = self.plan(StitchStyle.TATAMI, frame, spacing_mm=1)
        self.assertGreater(sum(c.action == Action.JUMP for c in plan.commands), 1)
        for a, b in zip(plan.commands, plan.commands[1:]):
            if a.action == b.action == Action.STITCH:
                x, y = a.point
                xx, yy = b.point
                self.assertFalse(1 < y < 5 and min(x, xx) < 7 and max(x, xx) > 3)
                self.assertLessEqual(dist((x, y), (xx, yy)), 1.60001)

    def test_rings_and_spiral(self):
        disk = Disk((1, 2), 5)
        rings = self.plan(StitchStyle.CONTOUR, disk, spacing_mm=1)
        spiral = self.plan(StitchStyle.SPIRAL, disk, spacing_mm=1)
        self.assertEqual(sum(c.action == Action.JUMP for c in rings.commands), 5)
        self.assertEqual(sum(c.action == Action.JUMP for c in spiral.commands), 1)
        self.assertAlmostEqual(dist(disk.centre, spiral.drops_mm[-1]), 5)
        with self.assertRaisesRegex(ValueError, 'Geometry'):
            self.plan(StitchStyle.SATIN, disk)


class InspectionTest(unittest.TestCase):
    def test_sewn_lengths_exclude_travel_and_repeats_count_rounded_hits(self):
        def line(x):
            end = x + 1
            return EmbroideryObject('line', (Cubic((x, 0), (x, 0), (end, 0), (end, 0)),))
        plan = digitize(EmbroideryDesign((line(0), line(0.02))))
        _, report = inspect_plan(plan)
        # The two runs round to the same three points: -0.5, 0 and 0.5 mm.
        self.assertIn('4 sewn spans: min 0.500 mm (command 2), mean 0.500 mm, max 0.500 mm', report)
        self.assertIn('Jump travel: 1.500 mm from hoop centre, longest 1.000 mm (command 5)', report)
        self.assertIn('Peak density: 4 drops/mm² in cell (0, 0) (command 8)', report)
        self.assertIn('Repeated penetrations: 3; peak 2 drops at (-0.5, 0) mm (command 6)', report)

    def test_adaptive_checks_interior_against_rounded_chord(self):
        def plan(bend):
            # The second segment moves the design centre to y=-0.04. Rounding
            # then shifts the first chord down by 0.04; its endpoints still pass.
            curves = (Cubic((0, 0), (0.3, bend), (0.7, bend), (1, 0)),
                      Cubic((1, 0), (1, 0), (2, -0.08), (2, -0.08)))
            obj = EmbroideryObject('arch', curves, StitchStyle.ADAPTIVE, tolerance_mm=0.08)
            return digitize(EmbroideryDesign((obj,)))
        # A handle exceeds tolerance, but the curve only deviates by 0.0775 mm.
        commands, report = inspect_plan(plan(0.05))
        self.assertEqual(len(commands), 5)
        self.assertIn('Adaptive deviation bound after rounding', report)
        with self.assertRaisesRegex(ValueError, 'Command 2: .*adaptive tolerance 0.08 mm'):
            inspect_plan(plan(0.07))

    def test_hoop_uses_rounded_positions_and_both_axes(self):
        line = Cubic((1, 1), (1, 1), (3.08, 5.08), (3.08, 5.08))
        commands, _ = inspect_plan(running_stitch((line,)))
        validate_hoop(commands, (2, 4))
        for hoop in ((1.99, 4), (2, 3.99), (0, 1), (1, float('inf')), (float('nan'), 4)):
            with self.subTest(hoop=hoop), self.assertRaisesRegex(ValueError, 'hoop'):
                validate_hoop(commands, hoop)


if __name__ == '__main__':
    unittest.main()
