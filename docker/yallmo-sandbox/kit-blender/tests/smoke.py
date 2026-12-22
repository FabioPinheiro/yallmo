"""Check the kit's dependencies without a checkout or mounted skills."""

import json
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory

import numpy as np
from PIL import Image
from pyembroidery import read_dst, read_jef


def check(work):
    subprocess.run([
        "blender", "--background", "--factory-startup", "--threads", "2",
        "--python-exit-code", "1", "--python", str(Path(__file__).resolve().with_name("probe.py")),
    ], cwd=work, check=True)
    for reader, name in [(read_jef, "probe.jef"), (read_dst, "probe.dst")]:
        probe = reader(str(work / name))
        assert probe.stitches[0][:2] == [10, 10], name
    print("OK: Blender and system Python share Pillow and pyembroidery")
    assert (work / "scene.blend").stat().st_size > 0
    with Image.open(work / "frame-0001.png") as still:
        still.thumbnail((48, 32))
        still.convert("RGB").save(work / "still.jpg")

    subprocess.run([
        "ffmpeg", "-v", "error", "-framerate", "2", "-start_number", "1",
        "-i", "frame-%04d.png", "-c:v", "libx264", "-pix_fmt", "yuv420p", "clip.mp4",
    ], cwd=work, check=True)
    probe = subprocess.check_output([
        "ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
        "stream=codec_name,duration", "-of", "json", "clip.mp4",
    ], cwd=work)
    stream, = json.loads(probe)["streams"]
    assert stream["codec_name"] == "h264" and float(stream["duration"]) == 5, stream

    subprocess.run([
        "ffmpeg", "-v", "error", "-i", "clip.mp4", "-vf", "fps=1,scale=48:32", "preview-%d.jpg",
    ], cwd=work, check=True)
    frames = sorted(work.glob("preview-*.jpg"))
    assert len(frames) == 5, frames
    with Image.open(frames[0]) as first, Image.open(frames[-1]) as last:
        assert first.size == last.size == (48, 32)
        assert not np.array_equal(first, last), "no motion in preview"
    print("OK: Cycles CPU, editable scene, still, five-second H.264 MP4 and five previews")


if __name__ == "__main__":
    with TemporaryDirectory() as directory:
        check(Path(directory))
