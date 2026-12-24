"""Convert an ordered stitch plan to machine coordinates and export it."""

from io import BytesIO
from pathlib import Path
import struct

from PIL import Image, ImageDraw
from pyembroidery import COLOR_CHANGE, END, JUMP, STITCH, TRIM, EmbPattern, write_dst, write_jef

from embroidery_digitizer import Action, StitchPlan
from embroidery_inspection import DEFAULT_HOOP_MM, inspect_plan, validate_hoop
from embroidery_svg import write_svg


def _prepare(plan):
    commands, report = inspect_plan(plan)
    for i, (_, point) in enumerate(commands):
        if max(map(abs, point)) >= 1000:
            raise ValueError(f"Command {i}: keep both dimensions under 200 mm for the JEF writer's hoop range")
    return commands, report


def machine_commands(plan: StitchPlan):
    commands, _ = _prepare(plan)
    yield from commands


def machine_drops(plan: StitchPlan):
    return [p for cmd, p in machine_commands(plan) if cmd.action is Action.STITCH]


def encode_jef_plus(jef):
    """Wrap pyembroidery's JEF as one centred, unscaled JEF+ design."""
    offset, = struct.unpack_from("<I", jef)
    colours, words = struct.unpack_from("<II", jef, 24)
    if offset != 116 + 8 * colours or len(jef) != offset + 2 * words or not jef.endswith(b"\x80\x10"):
        raise ValueError("Unexpected JEF layout; cannot build JEF+")

    # Layout observed in https://github.com/EmbroidePy/samples (*-me.jef+).
    # Both copies use flag 1 and two padding bytes after the counted END word.
    design = struct.pack("<II", offset, 1) + jef[8:] + b"\0\0"
    extension = struct.pack("<8x8sIH", b"JANOME", 1, 0)
    header = struct.pack("<I", offset + len(extension)) + design[4:offset] + extension

    # One component: directory with byte sum, then a 36-byte placement record
    # and the original design with its own (unextended) stitch offset.
    directory = struct.pack("<4I", 1, 1, 36, sum(design))
    placement = struct.pack("<9I", 0, len(design), 0, 0, 100, 0, 0, 0, 0)
    return header + design[offset:] + directory + placement + design


def export(base, plan: StitchPlan, *, jef_plus=False, hoop_mm=DEFAULT_HOOP_MM):
    commands, report = _prepare(plan)
    validate_hoop(commands, hoop_mm)
    width, height = hoop_mm
    report = f'Usable hoop: {width:g} × {height:g} mm (centred)\n{report}'
    codes = {Action.JUMP: JUMP, Action.TRIM: TRIM, Action.CHANGE_THREAD: COLOR_CHANGE,
             Action.STITCH: STITCH, Action.END: END}
    pattern = EmbPattern()
    runs = []
    radius = 0
    for i, (cmd, point) in enumerate(commands):
        if not pattern.threadlist or cmd.action is Action.CHANGE_THREAD:
            pattern.add_thread(cmd.thread)
        pattern.add_stitch_absolute(codes[cmd.action], *point)
        if cmd.action is Action.STITCH:
            if i == 0 or commands[i-1][0].action is not Action.STITCH:
                runs.append((cmd.thread, i, []))
            runs[-1][2].append(point)
            radius = max(radius, abs(point[0]), abs(point[1]))
    buffer = BytesIO()
    write_jef(pattern, buffer, settings={'trims': True})
    jef = buffer.getvalue()
    Path(str(base) + ".jef").write_bytes(jef)
    if jef_plus:
        Path(str(base) + ".jef+").write_bytes(encode_jef_plus(jef))
    write_dst(pattern, str(base) + ".dst", settings={'full_jump': True})

    write_svg(str(base) + '.svg', commands, runs, report)
    scale = 1080 / max(1, radius)
    image = Image.new("RGB", (2400, 2400), "#faf7f0")
    draw = ImageDraw.Draw(image)
    for thread, _, drops in runs:
        coords = [(1200 + x * scale, 1200 + y * scale) for x, y in drops]
        draw.line(coords, fill=thread, width=10, joint="curve")
        for x, y in coords:
            draw.ellipse((x - 6, y - 6, x + 6, y + 6), fill="#452671")
    image.resize((800, 800), Image.Resampling.LANCZOS).save(str(base) + ".png")
    formats = ".jef+, .jef" if jef_plus else ".jef"
    print(f"Exported {base}{formats}, .dst, .png and .svg: {len(plan.drops_mm)} needle drops")
    print(report)
