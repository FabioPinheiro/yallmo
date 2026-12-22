"""Export Blender collections as a 3MF assembly, binary STL or closed SVG cut paths."""

import argparse
from contextlib import contextmanager
from pathlib import Path
import struct
import sys
import xml.etree.ElementTree as ET
from zipfile import ZIP_DEFLATED, ZipFile

import bmesh
import bpy
from mathutils import Matrix


def mm(value):
    return f"{value:.6f}".rstrip("0").rstrip(".")


@contextmanager
def geometry(obj, graph):
    if obj.type not in {"MESH", "CURVE"}:
        raise ValueError(f"{obj.name}: expected a mesh or curve")
    evaluated = obj.evaluated_get(graph)
    mesh = bmesh.new()
    try:
        mesh.from_mesh(evaluated.to_mesh())
        scale = bpy.context.scene.unit_settings.scale_length * 1000
        transform = Matrix.Scale(scale, 4) @ evaluated.matrix_world
        mesh.transform(transform)
        if transform.is_negative:
            bmesh.ops.reverse_faces(mesh, faces=list(mesh.faces))
        yield mesh
    finally:
        mesh.free()
        evaluated.to_mesh_clear()


@contextmanager
def print_mesh(obj, graph):
    with geometry(obj, graph) as mesh:
        if not mesh.faces or any(not v.is_manifold for v in mesh.verts) or any(
            not e.is_contiguous for e in mesh.edges
        ):
            raise ValueError(f"{obj.name}: expected a closed, consistently wound solid")
        bmesh.ops.triangulate(mesh, faces=list(mesh.faces))
        if mesh.calc_volume(signed=True) <= 0 or any(f.calc_area() == 0 for f in mesh.faces):
            raise ValueError(f"{obj.name}: check outward normals and degenerate faces")
        yield mesh


def binary_stl(path, objects, graph):
    # STL has no part names or units. Keep all shells in the same mm coordinates.
    data = bytearray(84)  # 80-byte header followed by the triangle count
    triangle = struct.Struct("<12fH")
    count = 0
    for obj in objects:
        with print_mesh(obj, graph) as mesh:
            mesh.normal_update()
            for face in mesh.faces:
                a, b, c = face.verts
                data.extend(triangle.pack(*face.normal, *a.co, *b.co, *c.co, 0))
            count += len(mesh.faces)
    struct.pack_into("<I", data, 80, count)
    path.write_bytes(data)


def add_part(resources, obj, graph, part_id):
    with print_mesh(obj, graph) as mesh:
        part = ET.SubElement(resources, "object", id=part_id, name=obj.name, type="model")
        shape = ET.SubElement(part, "mesh")
        vertices = ET.SubElement(shape, "vertices")
        mesh.verts.index_update()
        for v in mesh.verts:
            x, y, z = map(mm, v.co)
            ET.SubElement(vertices, "vertex", x=x, y=y, z=z)
        triangles = ET.SubElement(shape, "triangles")
        for face in mesh.faces:
            a, b, c = (str(v.index) for v in face.verts)
            ET.SubElement(triangles, "triangle", v1=a, v2=b, v3=c)


def print_model(path, objects, graph):
    model = ET.Element("model", unit="millimeter", xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02")
    resources = ET.SubElement(model, "resources")
    for i, obj in enumerate(objects, 1):
        add_part(resources, obj, graph, str(i))
    # One build item keeps the parts registered when the slicer arranges the plate.
    assembly_id = str(len(objects) + 1)
    assembly = ET.SubElement(resources, "object", id=assembly_id, name=path.stem, type="model")
    components = ET.SubElement(assembly, "components")
    for i in range(1, len(objects) + 1):
        ET.SubElement(components, "component", objectid=str(i))
    ET.SubElement(ET.SubElement(model, "build"), "item", objectid=assembly_id)
    with ZipFile(path, "w", ZIP_DEFLATED) as archive:
        archive.writestr("[Content_Types].xml", '''<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
<Default Extension="model" ContentType="application/vnd.ms-package.3dmanufacturing-3dmodel+xml"/>
</Types>''')
        archive.writestr("_rels/.rels", '''<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rel0" Target="/3D/3dmodel.model" Type="http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel"/>
</Relationships>''')
        archive.writestr("3D/3dmodel.model", ET.tostring(model, encoding="utf-8", xml_declaration=True))


def outlines(obj, graph):
    with geometry(obj, graph) as mesh:
        heights = [v.co.z for v in mesh.verts]
        if not heights or max(heights) - min(heights) > 0.0001:
            raise ValueError(f"{obj.name}: use a flat XY profile, not a 3D projection")
        # Trace wire loops and face boundaries only. Never cut internal triangulation.
        neighbors = {}
        for edge in mesh.edges:
            if edge.is_wire or edge.is_boundary:
                a, b = edge.verts
                neighbors.setdefault(a, []).append(b)
                neighbors.setdefault(b, []).append(a)
        if not neighbors or any(len(adj) != 2 for adj in neighbors.values()):
            raise ValueError(f"{obj.name}: cut contours must be closed, without branches")
        while neighbors:
            current = next(iter(neighbors))
            loop = []
            while current in neighbors:
                loop.append((current.co.x, current.co.y))
                a, b = neighbors.pop(current)
                current = a if a in neighbors else b
            yield loop


def cut_paths(path, objects, graph):
    loops = [loop for obj in objects for loop in outlines(obj, graph)]
    xs, ys = zip(*(point for loop in loops for point in loop))
    left, top = min(xs), max(ys)
    width, height = mm(max(xs) - left), mm(top - min(ys))
    svg = ET.Element("svg", xmlns="http://www.w3.org/2000/svg", width=width + "mm",
                     height=height + "mm", viewBox=f"0 0 {width} {height}")
    segments = set()
    for loop in loops:
        points = [(mm(x - left), mm(top - y)) for x, y in loop]
        for a, b in zip(points, points[1:] + points[:1]):
            segment = frozenset((a, b))
            if a == b or segment in segments:
                raise ValueError("Cut profile contains a zero-length or duplicate segment")
            segments.add(segment)
        commands = " L ".join(f"{x} {y}" for x, y in points)
        ET.SubElement(svg, "path", d=f"M {commands} Z", fill="none", stroke="#ff0000",
                      attrib={"stroke-width": "0.1"})
    ET.ElementTree(svg).write(path, encoding="utf-8", xml_declaration=True)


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
