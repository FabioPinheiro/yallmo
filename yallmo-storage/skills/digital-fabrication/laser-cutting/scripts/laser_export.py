"""Trace closed planar contours and export an SVG in millimetres."""

import xml.etree.ElementTree as ET

from blender_geometry import geometry, mm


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
