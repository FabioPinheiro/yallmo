#!/usr/bin/env python3
"""Shared Google Photos album -> local JPEG cache -> Linux framebuffer.

Uses Google's undocumented, read-only shared-album web interface. No login,
Google cookies, desktop, or browser required. The renderer runs unprivileged;
a system service attaches it to a dedicated Linux virtual console.
"""
from __future__ import annotations

import argparse
import fcntl
import hashlib
import io
import json
import logging
import mmap
import os
from pathlib import Path
import random
import re
import signal
import struct
import sys
import tempfile
import threading
import time
from urllib.parse import parse_qs, urlsplit

import numpy as np
from PIL import Image, ImageOps
import requests

from console import VirtualConsole

ROOT = Path(__file__).resolve().parent
LOG = logging.getLogger("photo-frame")
STOP = threading.Event()
# Counter-rotate the pixels relative to the physical turn of the monitor.
SCREEN_TRANSPOSE = {90: Image.Transpose.ROTATE_90, 270: Image.Transpose.ROTATE_270}


def atomic_json(path, value):
    path = Path(path)
    fd, temporary = tempfile.mkstemp(prefix=".tmp-", dir=path.parent)
    try:
        with os.fdopen(fd, "w") as stream:
            json.dump(value, stream)
            stream.write("\n")
        os.replace(temporary, path)
    finally:
        Path(temporary).unlink(missing_ok=True)


def config():
    cfg = json.loads((ROOT / "config.json").read_text())
    if cfg["interval_seconds"] < 1:
        raise ValueError("interval_seconds must be positive")
    rotation = cfg.get("screen_rotation", 0)
    if type(rotation) is not int or rotation not in (0, 90, 270):
        raise ValueError("screen_rotation must be 0, 90, or 270")
    return cfg


def initial_album_data(html):
    # Decode the JSON value, never eval Google's surrounding JavaScript.
    for match in re.finditer(r"AF_initDataCallback\(\{key:\s*['\"]ds:\d+['\"]", html):
        start = html.find("data:", match.end())
        if start < 0:
            continue
        try:
            data, _ = json.JSONDecoder().raw_decode(html, start + 5)
        except ValueError:
            continue
        if (isinstance(data, list) and len(data) >= 4
                and isinstance(data[1], list) and isinstance(data[3], list)
                and (not data[1] or is_photo(data[1][0]))):
            return data
    raise ValueError("Shared-album data not found; link access or Google format changed")


def is_photo(row):
    return (isinstance(row, list) and len(row) > 1 and isinstance(row[0], str)
            and isinstance(row[1], list) and bool(row[1])
            and isinstance(row[1][0], str)
            and urlsplit(row[1][0]).hostname == "lh3.googleusercontent.com")


def rpc_page(text):
    for line in text.splitlines():
        if "wrb.fr" not in line:
            continue
        for row in json.loads(line):
            if row[0] == "wrb.fr" and row[1] == "snAcKc" and isinstance(row[2], str):
                data = json.loads(row[2])
                if isinstance(data, list) and len(data) >= 3 and isinstance(data[1], list):
                    return data
    raise ValueError("Google did not return an album page")


def fetch_album(session, url):
    response = session.get(url, timeout=(10, 45))
    response.raise_for_status()
    location = urlsplit(response.url)
    if location.hostname != "photos.google.com" or not location.path.startswith("/share/"):
        raise ValueError("The link did not resolve to a public Google Photos shared album")
    album_id = location.path.split("/")[2]
    auth_key = parse_qs(location.query).get("key", [None])[0]
    page = initial_album_data(response.text)
    title = page[3][1] if len(page[3]) > 1 else "Google Photos"
    photos = {}
    tokens = set()
    for page_number in range(1, 101):
        for row in page[1]:
            if is_photo(row):
                photos[row[0]] = row[1][0]
        LOG.info("Album page %d: %d items discovered", page_number, len(photos))
        token = page[2]
        if not token:
            if not photos:
                raise ValueError("Album has no usable images; existing cache retained")
            return title, photos
        if token in tokens:
            raise ValueError("Google repeated a pagination token")
        tokens.add(token)
        args = [album_id, token, None, auth_key]
        response = session.post(
            "https://photos.google.com/_/PhotosUi/data/batchexecute",
            params={"rpcids": "snAcKc", "source-path": location.path, "rt": "c"},
            data={"f.req": json.dumps([[["snAcKc", json.dumps(args), None, "generic"]]])},
            timeout=(10, 45),
        )
        response.raise_for_status()
        page = rpc_page(response.text)
    raise ValueError("Album exceeds the safety limit of 100 pages; existing cache retained")


def download_image(session, url, target, width, height):
    # A bounding box, NOT a crop: portrait photos remain complete.
    url = url.split("=", 1)[0] + f"=w{width}-h{height}"
    content = io.BytesIO()
    with session.get(url, timeout=(10, 45), stream=True) as response:
        response.raise_for_status()
        for chunk in response.iter_content(64 * 1024):
            content.write(chunk)
            if content.tell() > 30 * 1024 * 1024:
                raise ValueError("Image exceeds 30 MiB download limit")
    content.seek(0)
    with Image.open(content) as original:
        image = ImageOps.exif_transpose(original).convert("RGB")
        image.thumbnail((width, height), Image.Resampling.LANCZOS)
        temporary = target.with_suffix(".tmp")
        try:
            image.save(temporary, format="JPEG", quality=88)
            os.replace(temporary, target)
        finally:
            temporary.unlink(missing_ok=True)


def sync(cfg):
    cache = ROOT / "cache"
    cache.mkdir(mode=0o700, exist_ok=True)
    with requests.Session() as session:
        session.headers["User-Agent"] = "Mozilla/5.0 (compatible; PersonalPhotoFrame/1.0)"
        title, photos = fetch_album(session, cfg["album_url"])
        files = [hashlib.sha256(key.encode()).hexdigest() + ".jpg" for key in photos]
        manifest = {"title": title, "files": files, "album_items": len(files)}
        # Publish only after complete enumeration; viewer skips not-yet-downloaded files.
        atomic_json(ROOT / "manifest.json", manifest)
        downloaded = failed = 0
        wanted = set(files)
        # Remove no-longer-shared items only after successful full album enumeration.
        for old in cache.glob("*.jpg"):
            if old.name not in wanted:
                old.unlink()
        used = sum(p.stat().st_size for p in cache.glob("*.jpg"))
        budget = cfg.get("cache_limit_mb", 2048) * 1024 * 1024
        for index, (key, url) in enumerate(photos.items()):
            if STOP.is_set():
                break
            target = cache / files[index]
            if target.is_file():
                continue
            if used >= budget:
                LOG.warning("Cache budget reached; raise cache_limit_mb to store more items")
                break
            try:
                download_image(session, url, target, cfg["download_width"], cfg["download_height"])
                used += target.stat().st_size
                downloaded += 1
                if downloaded == 1 or downloaded % 25 == 0:
                    LOG.info("Downloaded %d new images (%d/%d cached)", downloaded,
                             sum((cache / f).is_file() for f in files), len(files))
            except (requests.RequestException, OSError, ValueError, Image.DecompressionBombError) as error:
                # Avoid logging Google's capability URLs / album keys.
                failed += 1
                LOG.warning("Image %d download failed (%s); retry next sync", index + 1, type(error).__name__)
        LOG.info("Sync finished: %d album items, %d cached, %d new, %d failed", len(files),
                 sum((cache / f).is_file() for f in files), downloaded, failed)
        atomic_json(ROOT / "sync-status.json", {
            "last_sync": time.time(), "album_items": len(files),
            "cached": sum((cache / f).is_file() for f in files), "failed": failed,
        })
        if failed:
            raise RuntimeError("Some images failed; cached images remain available")


class Framebuffer:
    def __init__(self, path, screen_rotation=0):
        self.screen_rotation = screen_rotation
        self.fd = os.open(path, os.O_RDWR)
        try:
            var = bytearray(160)
            fcntl.ioctl(self.fd, 0x4600, var, True)  # FBIOGET_VSCREENINFO
            values = struct.unpack_from("40I", var)
            self.width, self.height, virtual_width, virtual_height, xoffset, yoffset, self.bpp = values[:7]
            if self.bpp not in (16, 32):
                raise ValueError(f"Unsupported framebuffer depth: {self.bpp}")
            self.channels = [values[8:11], values[11:14], values[14:17]]
            self.alpha = values[17:20]
            if any(msb or bits > 8 for offset, bits, msb in self.channels):
                raise ValueError("Unsupported framebuffer color bitfields")
            attributes = Path("/sys/class/graphics") / Path(path).name
            self.blank_path = attributes / "blank"
            stride = int((attributes / "stride").read_text())
            self.memory = mmap.mmap(self.fd, stride * virtual_height, mmap.MAP_SHARED,
                                    mmap.PROT_READ | mmap.PROT_WRITE)
            self.pixels = np.ndarray((self.height, self.width),
                                     dtype="<u2" if self.bpp == 16 else "<u4",
                                     buffer=self.memory, offset=yoffset * stride + xoffset * (self.bpp // 8),
                                     strides=(stride, self.bpp // 8))
        except Exception:
            os.close(self.fd)
            raise
        LOG.info("Framebuffer: %dx%d, %d bpp; screen rotation: %d degrees",
                 self.width, self.height, self.bpp, self.screen_rotation)

    def wake(self):
        # FBIOBLANK is a display power-management operation, not a harmless
        # keepalive. Never send redundant DPMS requests to an already-on screen.
        try:
            if self.blank_path.read_text().strip() != "0":
                fcntl.ioctl(self.fd, 0x4611, 0)  # FBIOBLANK / FB_BLANK_UNBLANK
        except OSError:
            pass

    def show(self, path):
        transpose = SCREEN_TRANSPOSE.get(self.screen_rotation)
        width, height = (self.height, self.width) if transpose is not None else (self.width, self.height)
        with Image.open(path) as original:
            image = ImageOps.contain(ImageOps.exif_transpose(original).convert("RGB"),
                                     (width, height), Image.Resampling.LANCZOS)
            canvas = Image.new("RGB", (width, height), "black")
            canvas.paste(image, ((width - image.width) // 2, (height - image.height) // 2))
        if transpose is not None:
            canvas = canvas.transpose(transpose)
        rgb = np.asarray(canvas)
        packed = np.zeros((self.height, self.width), dtype=np.uint32)
        for channel, (offset, bits, msb) in enumerate(self.channels):
            packed |= (rgb[:, :, channel].astype(np.uint32) >> (8 - bits)) << offset
        offset, bits, msb = self.alpha
        if bits:
            packed |= ((1 << bits) - 1) << offset
        self.wake()
        self.pixels[:] = packed

    def close(self):
        del self.pixels
        self.memory.close()
        os.close(self.fd)


def cached_files():
    try:
        manifest = json.loads((ROOT / "manifest.json").read_text())
        # Restrict manifest entries to cache basenames, never arbitrary paths.
        return [ROOT / "cache" / name for name in manifest["files"]
                if re.fullmatch(r"[a-f0-9]{64}\.jpg", name) and (ROOT / "cache" / name).is_file()]
    except (OSError, ValueError, KeyError):
        return sorted((ROOT / "cache").glob("*.jpg"))


def display(cfg, once=False):
    with VirtualConsole(cfg.get("tty", "/dev/tty7")) as console:
        fb = Framebuffer(cfg["framebuffer"], cfg.get("screen_rotation", 0))
        try:
            def wait_for_console():
                while not STOP.is_set():
                    if console.poll():
                        return True
                    STOP.wait(0.1)
                return False

            def idle(seconds, path=None):
                deadline = time.monotonic() + seconds
                next_wake_check = 0
                while not STOP.is_set() and time.monotonic() < deadline:
                    if console.poll():
                        if path is not None and console.redraw:
                            fb.show(path)
                            console.redraw = False
                        if time.monotonic() >= next_wake_check:
                            fb.wake()
                            next_wake_check = time.monotonic() + 5
                    STOP.wait(min(0.1, max(0, deadline - time.monotonic())))

            previous = None
            while not STOP.is_set():
                files = cached_files()
                if cfg.get("shuffle", True):
                    random.shuffle(files)
                    if len(files) > 1 and files[0] == previous:
                        files[0], files[1] = files[1], files[0]
                if not files:
                    LOG.info("Waiting for the first cached photo")
                    idle(5)
                    continue
                for path in files:
                    if not wait_for_console():
                        break
                    try:
                        fb.show(path)
                        console.redraw = False
                        previous = path
                        LOG.info("Showing photo %s", path.stem[:10])
                    except (OSError, ValueError) as error:
                        LOG.warning("Cannot display cached photo (%s)", type(error).__name__)
                        idle(0.5)
                        continue
                    if once:
                        return
                    idle(cfg["interval_seconds"], path)
        finally:
            fb.close()


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["sync", "display", "test-display"])
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    signal.signal(signal.SIGTERM, lambda *_: STOP.set())
    signal.signal(signal.SIGINT, lambda *_: STOP.set())
    cfg = config()
    try:
        if args.command == "sync":
            # Prevent two manual/timer syncs from writing the cache concurrently.
            with (ROOT / ".sync.lock").open("w") as lock:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                sync(cfg)
        else:
            display(cfg, once=args.command == "test-display")
    except Exception as error:
        LOG.error("%s failed (%s); cached photos are retained", args.command, type(error).__name__)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
