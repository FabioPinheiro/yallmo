"""Run the skill's Blender exporters against temporary example designs."""

from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import xml.etree.ElementTree as ET
from zipfile import ZipFile

import numpy as np
from PIL import Image
from pyembroidery import END, STITCH, read_dst, read_jef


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
    print("OK: two registered 3MF parts, matching binary STL and two closed SVG paths at 40 mm scale")


def check_embroidery(work):
    subprocess.run([*BLENDER, "--python", str(TESTS / "flower.py")], cwd=work, check=True)
    # Reopen the editable file to make sure export doesn't rely on generator state.
    subprocess.run([*BLENDER, "flower.blend", "--python", str(SCRIPTS / "embroider.py"), "--", "flower"],
                   cwd=work, check=True)
    jef = read_jef(str(work / "flower.jef"))
    dst = read_dst(str(work / "flower.dst"))
    assert jef.stitches == dst.stitches and jef.stitches[-1][2] == END
    assert len(jef.threadlist) == 1 and jef.bounds() == (-250, -250, 250, 250)
    drops = [(x, y) for x, y, command in jef.stitches if command == STITCH]
    assert len(drops) == 257 and drops[0] == drops[-1]
    lengths = np.linalg.norm(np.diff(drops, axis=0), axis=1) / 10
    assert lengths.min() >= 1 and lengths.max() <= 1.7
    with Image.open(work / "flower.png") as preview:
        assert preview.size == (800, 800) and preview.getextrema()[0][0] < preview.getextrema()[0][1]
    print("OK: editable 50 mm flower, matching JEF and DST (257 needle drops) and PNG preview")


if __name__ == "__main__":
    with TemporaryDirectory() as directory:
        check_exports(Path(directory))
        check_embroidery(Path(directory))
