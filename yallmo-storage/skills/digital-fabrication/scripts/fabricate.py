"""Export Blender collections as a 3MF assembly, binary STL or closed SVG cut paths."""

import argparse
from pathlib import Path
import sys

import bpy

# Blender's --python doesn't put the script directory on the import path.
ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT / subdir / 'scripts') for subdir in ('.', '3d-printing', 'laser-cutting')]

from laser_export import cut_paths
from print_export import binary_stl, print_model


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, nargs="+")
    parser.add_argument("--collection", help="override the default Print or Cut collection")
    if "--" not in sys.argv:
        parser.error("pass output paths after Blender's -- separator")
    args = parser.parse_args(sys.argv[sys.argv.index("--") + 1:])
    graph = bpy.context.evaluated_depsgraph_get()
    for path in args.output:
        if path.suffix.lower() == ".3mf":
            export, default = print_model, "Print"
        elif path.suffix.lower() == ".stl":
            export, default = binary_stl, "Print"
        elif path.suffix.lower() == ".svg":
            export, default = cut_paths, "Cut"
        else:
            parser.error("expected a .3mf, .stl or .svg output")
        name = args.collection or default
        collections = bpy.context.scene.collection.children_recursive
        group = next((c for c in collections if c.name == name), None)
        if not group or not group.all_objects:
            parser.error(f"expected a nonempty collection named {name!r}")
        export(path, group.all_objects, graph)
        print(f"Exported {name} to {path}")


if __name__ == "__main__":
    main()
