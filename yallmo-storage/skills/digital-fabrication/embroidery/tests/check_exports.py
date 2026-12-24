"""Check the embroidery exporters with temporary Blender and Python designs."""

from pathlib import Path
import struct
import subprocess
from tempfile import TemporaryDirectory
from xml.etree import ElementTree as ET

import numpy as np
from PIL import Image
from pyembroidery import COLOR_CHANGE, END, JUMP, STITCH, read_dst, read_jef

from stitch_sampler import sampler
from embroidery_digitizer import Action, Cubic, digitize, running_stitch
from embroidery_export import export, machine_commands, machine_drops


TESTS = Path(__file__).resolve().parent
SCRIPTS = TESTS.parent / "scripts"
BLENDER = ["blender", "--background", "--factory-startup", "--threads", "2", "--python-exit-code", "1"]


def check_jef_plus(work, jef):
    # A JEF reader sees only the flattened pattern. Check the JEF+ extension
    # and the embedded component separately, including the placement and sum.
    path = work / "flower.jef+"
    assert read_jef(str(path)).stitches == jef.stitches
    data = path.read_bytes()
    standard = (work / "flower.jef").read_bytes()
    offset, flags = struct.unpack_from("<II", data)
    assert flags == 1 and offset == 116 + 8 + 22  # one colour
    assert data[8:offset - 22] == standard[8:124]
    assert data[offset - 22:offset] == b"\0" * 8 + b"JANOME\0\0\x01" + b"\0" * 5
    words, = struct.unpack_from("<I", data, 28)
    end = offset + 2 * words
    assert data[offset:end] == standard[124:] and data[end:end + 2] == b"\0\0"
    trailer = data[end + 2:]
    component = trailer[52:]
    assert struct.unpack_from("<13I", trailer) == (
        1, 1, 36, sum(component), 0, len(component), 0, 0, 100, 0, 0, 0, 0,
    )
    assert component == standard[:4] + b"\x01\0\0\0" + standard[8:] + b"\0\0"


def check_embroidery(work):
    subprocess.run([*BLENDER, "--python", str(TESTS / "flower.py")], cwd=work, check=True)
    # Reopen the editable file to make sure export doesn't rely on generator state.
    subprocess.run([
        *BLENDER, "flower.blend", "--python", str(SCRIPTS / "embroider.py"), "--", "flower", "--jef-plus",
    ], cwd=work, check=True)
    jef = read_jef(str(work / "flower.jef"))
    dst = read_dst(str(work / "flower.dst"))
    assert jef.stitches == dst.stitches and jef.stitches[-1][2] == END
    assert len(jef.threadlist) == 1 and jef.bounds() == (-250, -250, 250, 250)
    check_jef_plus(work, jef)
    drops = [(x, y) for x, y, command in jef.stitches if command == STITCH]
    assert len(drops) == 257 and drops[0] == drops[-1]
    lengths = np.linalg.norm(np.diff(drops, axis=0), axis=1) / 10
    assert lengths.min() >= 1 and lengths.max() <= 1.7
    with Image.open(work / "flower.png") as preview:
        assert preview.size == (800, 800) and preview.getextrema()[0][0] < preview.getextrema()[0][1]
    svg = ET.parse(work / 'flower.svg')
    assert [(int(c.get('cx')), int(c.get('cy'))) for c in svg.findall('.//{*}circle')] == drops
    print("OK: editable 50 mm flower, matching JEF+, JEF, DST and SVG (257 needle drops) and PNG preview")


def check_collection(work):
    subprocess.run([
        *BLENDER, '--python', str(TESTS / 'embroidery_collection.py'),
        '--python', str(SCRIPTS / 'embroider.py'), '--', 'parts', '--collection', 'Parts', '--hoop-mm', '30', '12',
    ], cwd=work, check=True)
    assert '30 × 12 mm' in ET.parse(work / 'parts.svg').findtext('{*}desc')
    pattern = read_jef(str(work / 'parts.jef'))
    assert len(pattern.threadlist) == 2
    drops = [(x, y) for x, y, code in pattern.stitches if code == STITCH]
    # The band is first despite reverse creation order; translated frame ends at x=28 mm.
    assert drops[:21] == [(-140 + i*5, 38 if i % 2 == 0 else 8) for i in range(21)]
    assert min(x for x, y in drops[21:]) == 20 and max(x for x, y in drops[21:]) == 140
    print('OK: Blender collection ordering, transforms, custom spacing and colour change')


def check_sampler_svg(path, commands, expected, starts):
    root = ET.parse(path).getroot()
    layers = {g.get('id'): g for g in root.findall('{*}g')}
    stitches, travel = layers['stitches'], layers['travel']
    assert all(g.get('{http://www.inkscape.org/namespaces/inkscape}groupmode') == 'layer' for g in layers.values())
    drops = stitches.findall('{*}circle')
    assert [(int(c.get('cx')), int(c.get('cy'))) for c in drops] == expected
    assert [(int(c.get('data-command')), c.get('fill')) for c in drops] == [
        (i, cmd.thread) for i, (cmd, _) in enumerate(commands) if cmd.action is Action.STITCH]
    lines = stitches.findall('{*}polyline')
    assert len(lines) == len(starts)
    for line, start, end in zip(lines, starts, starts[1:] + [len(expected)]):
        points = [tuple(map(int, pair.split(','))) for pair in line.get('points').split()]
        assert points == expected[start:end] and line.get('stroke') == drops[start].get('fill')
        # The sampler hole is (27,3)–(33,9) mm before centring and flipping Y.
        for (x, y), (xx, yy) in zip(points, points[1:]):
            assert not (min(x, xx) < 65 and max(x, xx) > 5 and min(y, yy) < 89 and max(y, yy) > 29)

    symbols = {Action.JUMP: 'line', Action.TRIM: 'path', Action.CHANGE_THREAD: 'rect'}
    assert [(int(mark.get('data-command')), mark.tag.split('}')[-1]) for mark in travel] == [
        (i, symbols[cmd.action]) for i, (cmd, _) in enumerate(commands) if cmd.action in symbols]
    for line in travel.findall('{*}line'):
        i = int(line.get('data-command'))
        assert line.get('stroke-dasharray')
        assert (int(line.get('x1')), int(line.get('y1'))) == (commands[i-1][1] if i else (0, 0))
        assert (int(line.get('x2')), int(line.get('y2'))) == commands[i][1]
    print('OK: 504 SVG drops, thread colours, clear frame hole and separate travel layer')


def check_hoop(work):
    plan = running_stitch((Cubic((0, 0), (0, 0), (160, 0), (160, 0)),))
    assert machine_drops(plan)[-1] == (800, 0)  # Inside the JEF range.
    try:
        export(work / 'too-wide', plan, hoop_mm=(150, 100))
    except ValueError as exc:
        assert 'Command 0' in str(exc) and '150 × 100 mm hoop' in str(exc)
    else:
        raise AssertionError('Accepted design outside selected hoop')
    assert not list(work.glob('too-wide.*'))
    export(work / 'fits', plan, hoop_mm=(160, 100))
    assert read_jef(str(work / 'fits.jef')).bounds() == (-800, 0, 800, 0)
    print('OK: selected hoop checked before writing, exact fit without scaling')


def check_sampler(work):
    plan = digitize(sampler())
    export(work / 'sampler', plan, jef_plus=True)
    expected = machine_drops(plan)
    assert len(expected) == 504
    # Compare every penetration AND which ones start new runs. Trim encodings
    # and long-jump subdivisions differ between the formats.
    starts = []
    count = 0
    commands = list(machine_commands(plan))
    for cmd, _ in commands:
        if cmd.action is Action.JUMP:
            starts.append(count)
        elif cmd.action is Action.STITCH:
            count += 1
    check_sampler_svg(work / 'sampler.svg', commands, expected, starts)
    for ext, reader in [('jef', read_jef), ('jef+', read_jef), ('dst', read_dst)]:
        pattern = reader(str(work / f'sampler.{ext}'))
        if ext != 'dst':
            assert len(pattern.threadlist) == 3
        assert sum(c == COLOR_CHANGE for _, _, c in pattern.stitches) == 2
        assert pattern.stitches[-1][2] == END
        drops, restarts = [], []
        travel = False
        for x, y, code in pattern.stitches:
            if code == JUMP:
                travel = True
            elif code == STITCH:
                if travel:
                    restarts.append(len(drops))
                travel = False
                drops.append((x, y))
        assert drops == expected and restarts == starts, ext
    with Image.open(work / 'sampler.png') as image:
        # Centre of the frame hole, not a stitched or previewed travel line.
        assert image.getpixel((448, 475)) == (250, 247, 240)
    for length, diagnostic in [(0.4, '0.3 mm'), (200, '200 mm')]:
        line = Cubic((0, 0), (0, 0), (length, 0), (length, 0))
        try:
            machine_drops(running_stitch((line,)))
        except ValueError as exc:
            assert diagnostic in str(exc)
        else:
            raise AssertionError(f'Unexpectedly accepted line of length {length}')
    print('OK: nine styles, three threads, exact drops and run boundaries in JEF+, JEF and DST')


if __name__ == "__main__":
    with TemporaryDirectory() as directory:
        check_embroidery(Path(directory))
        check_sampler(Path(directory))
        check_collection(Path(directory))
        check_hoop(Path(directory))
