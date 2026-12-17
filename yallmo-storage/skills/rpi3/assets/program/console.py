"""Own one Linux virtual console, yielding safely to text consoles.

The service manager supplies a controlling tty. The renderer never needs root.
VT_PROCESS is essential: KD_GRAPHICS + VT_AUTO alone can prevent VT switching.
Signal handlers only set flags; release is acknowledged between frame writes.
"""
from __future__ import annotations

import fcntl
import logging
import os
import re
import signal
import struct
import sys

LOG = logging.getLogger("photo-frame")
KDSETMODE = 0x4B3A
KDGETMODE = 0x4B3B
VT_GETMODE = 0x5601
VT_SETMODE = 0x5602
VT_GETSTATE = 0x5603
VT_RELDISP = 0x5605
KD_GRAPHICS = 1
VT_PROCESS = 1
VT_ACKACQ = 2


class VirtualConsole:
    def __init__(self, path):
        match = re.fullmatch(r"/dev/tty([1-9][0-9]*)", path)
        if not match or os.ttyname(sys.stdin.fileno()) != path:
            raise ValueError("Start the display through photo-frame-display.service on its dedicated tty")
        self.number = int(match[1])
        self.fd = os.open("/dev/tty", os.O_RDWR | os.O_NOCTTY)
        self.release_pending = self.acquire_pending = False
        self.active = False
        self.redraw = True
        self.previous_handlers = {}
        self.old_mode = self.old_kd = None
        try:
            self.old_mode = fcntl.ioctl(self.fd, VT_GETMODE, bytes(8))
            self.old_kd = struct.unpack("i", fcntl.ioctl(self.fd, KDGETMODE, bytes(4)))[0]
            for sig, handler in [(signal.SIGUSR1, self._release), (signal.SIGUSR2, self._acquire)]:
                self.previous_handlers[sig] = signal.signal(sig, handler)
            mode = struct.pack("BBhhh", VT_PROCESS, 0, signal.SIGUSR1, signal.SIGUSR2, 0)
            fcntl.ioctl(self.fd, VT_SETMODE, mode)
            fcntl.ioctl(self.fd, KDSETMODE, KD_GRAPHICS)
            state = fcntl.ioctl(self.fd, VT_GETSTATE, bytes(6))
            self.active = struct.unpack("HHH", state)[0] == self.number
            LOG.info("Owns tty%d in graphics mode; Ctrl+Alt+F2 for console, Ctrl+Alt+F%d to return",
                     self.number, self.number)
        except Exception:
            self.close()
            raise

    def _release(self, *_):
        self.release_pending = True

    def _acquire(self, *_):
        self.acquire_pending = True

    def poll(self):
        if self.release_pending:
            self.release_pending = False
            self.active = False
            fcntl.ioctl(self.fd, VT_RELDISP, 1)
            LOG.info("Released slideshow console; framebuffer writes paused")
        if self.acquire_pending:
            self.acquire_pending = False
            fcntl.ioctl(self.fd, VT_RELDISP, VT_ACKACQ)
            self.active = True
            self.redraw = True
            LOG.info("Reacquired slideshow console; restoring photo")
        return self.active

    def close(self):
        if self.fd is None:
            return
        # Restore both graphics and switching mode, even after an exception.
        try:
            if self.old_kd is not None:
                fcntl.ioctl(self.fd, KDSETMODE, self.old_kd)
        finally:
            try:
                if self.old_mode is not None:
                    fcntl.ioctl(self.fd, VT_SETMODE, self.old_mode)
            finally:
                for sig, handler in self.previous_handlers.items():
                    signal.signal(sig, handler)
                os.close(self.fd)
                self.fd = None

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()
