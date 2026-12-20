"""Offline regression tests: run .venv/bin/python -m unittest -v."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import MagicMock, patch

import frame

PHOTO = ['media-id', ['https://lh3.googleusercontent.com/example', 100, 200]]
PAGE = [None, [PHOTO], None, ['album-id', 'Album title']]


class AlbumTests(unittest.TestCase):
    def test_extracts_album_json_not_unrelated_script_data(self):
        html = "AF_initDataCallback({key: 'ds:0', data:[null]});" + (
            "AF_initDataCallback({key: 'ds:1', data:" + json.dumps(PAGE) + "});")
        self.assertEqual(frame.initial_album_data(html), PAGE)

    def test_missing_album_is_error(self):
        with self.assertRaises(ValueError):
            frame.initial_album_data('<html>Login required</html>')

    def test_untrusted_image_host_is_not_accepted(self):
        self.assertFalse(frame.is_photo(['id', ['https://evil.example/photo']]))
        self.assertFalse(frame.is_photo(['id', ['https://lh3.googleusercontent.com.evil.example/photo']]))
        self.assertTrue(frame.is_photo(PHOTO))

    def test_rpc_response(self):
        response = ")]}'\n\n123\n" + json.dumps([['wrb.fr', 'snAcKc', json.dumps(PAGE)]])
        self.assertEqual(frame.rpc_page(response), PAGE)

    def test_rpc_error_does_not_replace_cache_with_empty_list(self):
        with self.assertRaises(ValueError):
            frame.rpc_page(json.dumps([['wrb.fr', 'snAcKc', None]]))

    def test_pagination_fetches_second_page(self):
        first = [None, [PHOTO], 'next-token', ['album', 'Title']]
        second = [None, [['id2', ['https://lh3.googleusercontent.com/second']]], None]

        class Response:
            def __init__(self, text, url='https://photos.google.com/share/album?key=test'):
                self.text, self.url = text, url
            def raise_for_status(self):
                pass

        class Session:
            def get(self, *args, **kwargs):
                return Response("AF_initDataCallback({key: 'ds:1', data:" + json.dumps(first) + "});")
            def post(self, url, **kwargs):
                payload = json.loads(kwargs['data']['f.req'])
                self.args = json.loads(payload[0][0][1])
                return Response(json.dumps([['wrb.fr', 'snAcKc', json.dumps(second)]]))

        session = Session()
        title, photos = frame.fetch_album(session, 'https://photos.app.goo.gl/example')
        self.assertEqual(title, 'Title')
        self.assertEqual(len(photos), 2)
        self.assertEqual(session.args, ['album', 'next-token', None, 'test'])

    def test_manifest_cannot_escape_cache(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'cache').mkdir()
            name = 'a' * 64 + '.jpg'
            (root / 'cache' / name).touch()
            (root / 'manifest.json').write_text(json.dumps({'files': [name, '../config.json']}))
            with patch.object(frame, 'ROOT', root):
                self.assertEqual(frame.cached_files(), [root / 'cache' / name])

    def test_atomic_json(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'manifest.json'
            frame.atomic_json(path, {'files': []})
            self.assertEqual(json.loads(path.read_text()), {'files': []})
            self.assertEqual(len(list(Path(directory).iterdir())), 1)


class FramebufferWakeTests(unittest.TestCase):
    def make_framebuffer(self, state):
        fb = frame.Framebuffer.__new__(frame.Framebuffer)
        fb.fd = 99
        fb.blank_path = MagicMock()
        fb.blank_path.read_text.return_value = state
        return fb

    def test_on_screen_never_receives_redundant_dpms(self):
        fb = self.make_framebuffer('0\n')
        with patch.object(frame.fcntl, 'ioctl') as ioctl:
            for _ in range(10):
                fb.wake()
            ioctl.assert_not_called()

    def test_blanked_screen_is_woken_once(self):
        fb = self.make_framebuffer('4\n')
        fb.blank_path.read_text.side_effect = ['4\n', '0\n', '0\n']
        with patch.object(frame.fcntl, 'ioctl') as ioctl:
            fb.wake()
            fb.wake()
            fb.wake()
            ioctl.assert_called_once_with(99, 0x4611, 0)

    def test_unknown_state_does_not_spam_display_driver(self):
        fb = self.make_framebuffer('')
        fb.blank_path.read_text.side_effect = OSError('No sysfs state')
        with patch.object(frame.fcntl, 'ioctl') as ioctl:
            fb.wake()
            ioctl.assert_not_called()


class FramebufferRotationTests(unittest.TestCase):
    def test_portrait_photo_fills_rotated_screen_in_both_directions(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'portrait.png'
            image = frame.Image.new('RGB', (2, 3), 'red')
            image.putpixel((0, 0), (0, 255, 0))
            image.save(path)
            fb = frame.Framebuffer.__new__(frame.Framebuffer)
            fb.width, fb.height = 3, 2
            fb.channels = [(11, 5, 0), (5, 6, 0), (0, 5, 0)]
            fb.alpha = (0, 0, 0)
            fb.pixels = frame.np.zeros((2, 3), dtype='<u2')
            fb.wake = MagicMock()
            red, green = 0xf800, 0x07e0
            for rotation, expected in (
                (90, [[red, red, red], [green, red, red]]),
                (270, [[red, red, green], [red, red, red]]),
            ):
                with self.subTest(rotation=rotation):
                    fb.screen_rotation = rotation
                    fb.show(path)
                    self.assertEqual(fb.pixels.tolist(), expected)


if __name__ == '__main__':
    unittest.main()
