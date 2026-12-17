"""Virtual console protocol and renderer isolation, without real tty access."""
import signal
import struct
import threading
import unittest
from unittest.mock import MagicMock, patch

import console
import frame


class ConsoleTests(unittest.TestCase):
    def make_console(self):
        calls = []
        old_mode = bytes(8)

        def ioctl(fd, request, argument):
            calls.append((request, argument))
            if request == console.VT_GETMODE:
                return old_mode
            if request == console.KDGETMODE:
                return struct.pack('i', 0)
            if request == console.VT_GETSTATE:
                return struct.pack('HHH', 7, 0, 0)
            return 0

        patches = [
            patch.object(console.os, 'ttyname', return_value='/dev/tty7'),
            patch.object(console.os, 'open', return_value=99),
            patch.object(console.os, 'close'),
            patch.object(console.fcntl, 'ioctl', side_effect=ioctl),
            patch.object(console.signal, 'signal', return_value=signal.SIG_DFL),
        ]
        for item in patches:
            item.start()
            self.addCleanup(item.stop)
        return console.VirtualConsole('/dev/tty7'), calls

    def test_graphics_mode_and_process_control(self):
        vt, calls = self.make_console()
        self.assertTrue(vt.active)
        self.assertIn((console.KDSETMODE, console.KD_GRAPHICS), calls)
        mode = next(arg for req, arg in calls if req == console.VT_SETMODE)
        self.assertEqual(struct.unpack('BBhhh', mode),
                         (console.VT_PROCESS, 0, signal.SIGUSR1, signal.SIGUSR2, 0))
        vt.close()

    def test_release_acknowledged_outside_signal_handler(self):
        vt, calls = self.make_console()
        count = len(calls)
        vt._release()
        self.assertEqual(len(calls), count)
        self.assertFalse(vt.poll())
        self.assertEqual(calls[-1], (console.VT_RELDISP, 1))
        count = len(calls)
        self.assertFalse(vt.poll())
        self.assertEqual(len(calls), count)
        vt.close()

    def test_reacquisition_requests_immediate_redraw(self):
        vt, calls = self.make_console()
        vt._release()
        vt.poll()
        vt.redraw = False
        vt._acquire()
        self.assertTrue(vt.poll())
        self.assertTrue(vt.redraw)
        self.assertEqual(calls[-1], (console.VT_RELDISP, console.VT_ACKACQ))
        vt.close()

    def test_close_restores_text_and_auto_switching(self):
        vt, calls = self.make_console()
        vt.close()
        self.assertEqual(calls[-2:], [(console.KDSETMODE, 0), (console.VT_SETMODE, bytes(8))])
        vt.close()  # idempotent

    def test_wrong_terminal_fails_before_changing_console(self):
        with patch.object(console.os, 'ttyname', return_value='/dev/pts/0'):
            with self.assertRaises(ValueError):
                console.VirtualConsole('/dev/tty7')

    def test_renderer_never_writes_while_console_inactive(self):
        vt = MagicMock()
        vt.poll.return_value = False
        vt.__enter__.return_value = vt
        fb = MagicMock()
        stop = threading.Event()
        with (patch.object(frame, 'STOP', stop),
              patch.object(stop, 'wait', side_effect=lambda _: stop.set()),
              patch.object(frame, 'VirtualConsole', return_value=vt),
              patch.object(frame, 'Framebuffer', return_value=fb),
              patch.object(frame, 'cached_files', return_value=['photo.jpg'])):
            frame.display({'framebuffer': '/dev/fb0', 'shuffle': False, 'interval_seconds': 30})
        fb.show.assert_not_called()
        fb.wake.assert_not_called()
        fb.close.assert_called_once()


if __name__ == '__main__':
    unittest.main()
