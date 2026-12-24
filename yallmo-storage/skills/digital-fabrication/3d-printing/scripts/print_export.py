"""Validate Blender solids and export binary STL or a registered 3MF assembly."""

from contextlib import contextmanager
import struct
import xml.etree.ElementTree as ET
from zipfile import ZIP_DEFLATED, ZipFile

import bmesh

from blender_geometry import geometry, mm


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
