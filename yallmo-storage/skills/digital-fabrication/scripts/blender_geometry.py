"""Shared Blender geometry and millimetre formatting for printing and cutting."""

from contextlib import contextmanager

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
