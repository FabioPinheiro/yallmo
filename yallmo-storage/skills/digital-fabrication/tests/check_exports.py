"""Check a combined print/cut project, then run the embroidery suite."""

from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import xml.etree.ElementTree as ET
from zipfile import ZipFile

import numpy as np


TESTS = Path(__file__).resolve().parent
SCRIPTS = TESTS.parent / "scripts"
BLENDER = ["blender", "--background", "--factory-startup", "--threads", "2", "--python-exit-code", "1"]


def check_exports(work):
    subprocess.run([
        *BLENDER, "--python", str(TESTS / "tag.py"),
        "--python", str(SCRIPTS / "fabricate.py"), "--", "tag.3mf", "tag.stl", "tag.svg",
    ], cwd=work, check=True)
    assert (work / "tag.blend").stat().st_size > 0
    with ZipFile(work / "tag.3mf") as archive:
        rel, = ET.fromstring(archive.read("_rels/.rels"))
        model = ET.fromstring(archive.read(rel.get("Target").lstrip("/")))
    assert model.get("unit") == "millimeter"
    ns = {"": "http://schemas.microsoft.com/3dmanufacturing/core/2015/02"}
    objects = {o.get("id"): o for o in model.findall("resources/object", ns)}
    item, = model.findall("build/item", ns)
    assembly = objects[item.get("objectid")]
    parts = [objects[c.get("objectid")] for c in assembly.findall("components/component", ns)]
    bounds = {}
    for part in parts:
        assert part.findall("mesh/triangles/triangle", ns)
        vertices = part.findall("mesh/vertices/vertex", ns)
        xyz = np.array([[float(v.get(axis)) for axis in "xyz"] for v in vertices])
        bounds[part.get("name")] = np.array([xyz.min(axis=0), xyz.max(axis=0)])
    assert len(parts) == 2 and np.allclose(bounds["Base"], [[-20, -20, 0], [20, 20, 2]])
    assert np.allclose(bounds["Star"][:, 2], [2, 2.6])

    stl = (work / "tag.stl").read_bytes()
    count = int.from_bytes(stl[80:84], "little")
    assert count == len(model.findall(".//triangle", ns))
    assert len(stl) == 84 + 50 * count
    faces = np.frombuffer(stl, offset=84, dtype=[
        ("normal", "<f4", 3), ("vertices", "<f4", (3, 3)), ("attribute", "<u2"),
    ])
    assert np.allclose(np.linalg.norm(faces["normal"], axis=1), 1)
    xyz = faces["vertices"].reshape(-1, 3)
    assert np.allclose(xyz.min(axis=0), [-20, -20, 0])
    assert np.allclose(xyz.max(axis=0), [20, 20, 2.6])

    svg = ET.parse(work / "tag.svg").getroot()
    assert svg.get("width") == svg.get("height") == "40mm"
    assert svg.get("viewBox") == "0 0 40 40"
    contours = []
    for path in svg.findall("{http://www.w3.org/2000/svg}path"):
        d = path.get("d")
        assert d.startswith("M ") and d.endswith(" Z")
        xy = np.array([p.split() for p in d[2:-2].split(" L ")], dtype=float)
        contours.append([*xy.min(axis=0), *xy.max(axis=0)])
    assert np.allclose(sorted(contours), [[0, 0, 40, 40], [17.5, 2.5, 22.5, 7.5]])
    print("OK: two registered 3MF parts, matching binary STL and two closed SVG paths at 40 mm scale", flush=True)


if __name__ == "__main__":
    with TemporaryDirectory() as directory:
        check_exports(Path(directory))
    embroidery = TESTS.parent / "embroidery" / "tests"
    for test in ("test_embroidery_digitizer.py", "check_exports.py"):
        subprocess.run([sys.executable, str(embroidery / test)], check=True)
