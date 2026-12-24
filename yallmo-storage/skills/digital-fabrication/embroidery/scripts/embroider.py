"""Export the Embroidery curve or a named collection of ordered embroidery objects."""

import argparse
from pathlib import Path
import sys

import bpy
from mathutils import Matrix

# Blender's --python does not add the script's directory to the import path.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from embroidery_digitizer import Cubic, EmbroideryDesign, EmbroideryObject, StitchStyle, digitize
from embroidery_fills import Polygon, Rails
from embroidery_export import export
from embroidery_inspection import DEFAULT_HOOP_MM


def design_object(scene, obj):
    if obj.type != 'CURVE' or not obj.data.splines or obj.modifiers:
        raise ValueError(f'{obj.name}: expected an unmodified curve')
    transform = Matrix.Scale(scene.unit_settings.scale_length * 1000, 4) @ obj.matrix_world
    plane_z = None

    def xy(point):
        nonlocal plane_z
        v = transform @ point.to_3d()
        if plane_z is None:
            plane_z = v.z
        if abs(v.z - plane_z) > 0.001:
            raise ValueError(f'{obj.name}: embroidery paths must be flat in XY')
        return v.x, v.y

    style = StitchStyle(obj.get('stitch_style', 'running'))
    splines = obj.data.splines
    if style in (StitchStyle.SATIN, StitchStyle.ZIGZAG, StitchStyle.TATAMI):
        fill = style is StitchStyle.TATAMI
        if any(s.type != 'POLY' or s.use_cyclic_u != fill for s in splines):
            raise ValueError(f'{obj.name}: use closed POLY rings for tatami or open POLY rails for columns')
        paths = tuple(tuple(xy(p.co) for p in s.points) for s in splines)
        if fill:
            geometry = Polygon(paths[0], paths[1:])
        elif len(paths) == 2:
            geometry = Rails(*paths)
        else:
            raise ValueError(f'{obj.name}: expected two rails')
    elif style in (StitchStyle.CONTOUR, StitchStyle.SPIRAL):
        raise ValueError(f'{obj.name}: circular fills require Disk geometry in the Python API')
    else:
        segments = []
        for spline in splines:
            nodes = list(spline.bezier_points)
            if len(nodes) < 2:
                raise ValueError(f'{obj.name}: use Bézier splines with at least two points')
            if spline.use_cyclic_u:
                nodes.append(nodes[0])
            for a, b in zip(nodes, nodes[1:]):
                segments.append(Cubic(xy(a.co), xy(a.handle_right), xy(b.handle_left), xy(b.co)))
        geometry = tuple(segments)
    return EmbroideryObject(obj.name, geometry, style, thread=obj.get('thread', '#6946a6'),
                            max_stitch_mm=obj.get('max_stitch_mm', 1.6), spacing_mm=obj.get('spacing_mm'),
                            tolerance_mm=obj.get('tolerance_mm', 0.1))


def design(scene, collection=None):
    if collection is None:
        obj = scene.objects.get('Embroidery')
        if obj is None:
            raise ValueError('Expected a curve object named Embroidery')
        objects = [obj]
    else:
        group = next((c for c in scene.collection.children_recursive if c.name == collection), None)
        if group is None:
            raise ValueError(f'No embroidery collection named {collection}')
        objects = sorted(group.objects, key=lambda o: o.name)
    return EmbroideryDesign(tuple(design_object(scene, obj) for obj in objects))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base', type=Path, help='output path without extension')
    parser.add_argument('--collection', help='sew direct members of this collection in name order')
    parser.add_argument('--jef-plus', action='store_true', help='also export experimental single-design JEF+')
    parser.add_argument('--hoop-mm', nargs=2, type=float, metavar=('WIDTH', 'HEIGHT'), default=DEFAULT_HOOP_MM,
                        help='centred usable hoop dimensions in mm (default: %(default)s)')
    args = parser.parse_args(sys.argv[sys.argv.index('--') + 1:] if '--' in sys.argv else [])
    bpy.context.view_layer.update()
    plan = digitize(design(bpy.context.scene, args.collection))
    export(args.base, plan, jef_plus=args.jef_plus, hoop_mm=args.hoop_mm)
