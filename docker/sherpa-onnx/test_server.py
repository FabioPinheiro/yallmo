import asyncio
import contextlib
import io
import json
import unittest
from unittest.mock import Mock, patch, sentinel

import numpy as np

from server import create_stream, decode, main, parse_config as parse_wire

def parse_config(message, profile="zipformer-en"):
    if isinstance(message, str):
        old = json.loads(message)
        if "config" in old:
            config = old["config"]
            config["format"] = "pcm16le-mono-16000"
            message = json.dumps(dict(type="start", version=1, config=config))
    return parse_wire(message, profile)


class ConfigTests(unittest.TestCase):
    def test_default_and_hotwords(self):
        self.assertEqual(parse_config('{"config": {}}'), (16000, "", "en"))
        self.assertEqual(parse_config('{"config": {"hotwords": ["Yallmo", "Scala JS"]}}'),
                         (16000, "YALLMO/SCALA JS", "en"))

    def test_rejects_invalid_config_and_hotword_control_characters(self):
        for message in [b"audio", '{}', '{"config": {"sample_rate": true}}',
                        '{"config": {"sample_rate": 0}}',
                        '{"config": {"hotwords": "Scala"}}',
                        '{"config": {"hotwords": ["Scala/Java"]}}',
                        '{"config": {"hotwords": ["ZIO:100"]}}']:
            with self.subTest(message=message), self.assertRaises((ValueError, KeyError)):
                parse_config(message)

    def test_multilingual_language_selection(self):
        for language in ("en", "pt-PT", "auto"):
            self.assertEqual(parse_config('{"config":{"language":"' + language + '"}}',
                                          "nemotron-multilingual"), (16000, "", language))
        for request, profile in [('{"config":{"language":"pt-PT"}}', "zipformer-en"),
                                 ('{"config":{"language":"unknown"}}', "nemotron-multilingual"),
                                 ('{"config":{"hotwords":["Scala"]}}', "nemotron-multilingual")]:
            with self.subTest(request=request), self.assertRaises(ValueError):
                parse_config(request, profile)

    def test_language_is_set_before_audio_for_multilingual_only(self):
        recognizer = Mock()
        stream = create_stream(recognizer, "", "pt-PT", "nemotron-multilingual")
        stream.set_option.assert_called_once_with("language", "pt-PT")
        recognizer = Mock()
        stream = create_stream(recognizer, "ZIO", "en", "zipformer-en")
        recognizer.create_stream.assert_called_once_with("ZIO")
        stream.set_option.assert_not_called()


class DecodeTests(unittest.TestCase):
    def recognizer(self, endpoint=False):
        recognizer = Mock()
        recognizer.is_ready.return_value = False
        recognizer.is_endpoint.return_value = endpoint
        recognizer.get_result.return_value = " HELLO WORLD "
        return recognizer

    def test_pcm16_conversion_and_partial(self):
        recognizer, stream = self.recognizer(), Mock()
        result = decode(recognizer, stream, 16000, b"\x00\x80\x00\x00\xff\x7f")
        self.assertEqual(result, {"partial": "HELLO WORLD"})
        rate, samples = stream.accept_waveform.call_args.args
        self.assertEqual(rate, 16000)
        np.testing.assert_allclose(samples, [-1, 0, 32767 / 32768])
        recognizer.reset.assert_not_called()

    def test_endpoint_finalizes_and_resets(self):
        recognizer, stream = self.recognizer(endpoint=True), Mock()
        self.assertEqual(decode(recognizer, stream, 16000, b"\x00\x00"), {"text": "HELLO WORLD"})
        recognizer.reset.assert_called_once_with(stream)

    def test_eof_flushes_lookahead_and_marks_input_finished(self):
        recognizer, stream = self.recognizer(), Mock()
        self.assertEqual(decode(recognizer, stream, 16000, eof=True), {"text": "HELLO WORLD"})
        self.assertEqual(len(stream.accept_waveform.call_args.args[1]), 8000)
        stream.input_finished.assert_called_once()
        recognizer.reset.assert_not_called()
        decode(recognizer, stream, 16000, eof=True, tail_seconds=1.0)
        self.assertEqual(len(stream.accept_waveform.call_args.args[1]), 16000)

    def test_rejects_odd_length_pcm(self):
        with self.assertRaises(ValueError):
            decode(self.recognizer(), Mock(), 16000, b"\x00")


class MainTests(unittest.TestCase):
    def test_ctrl_c_exits_without_a_traceback(self):
        output = io.StringIO()
        with patch("server.serve", new_callable=Mock, return_value=sentinel.workflow) as serve, \
             patch("server.asyncio.run", side_effect=KeyboardInterrupt) as run, \
             contextlib.redirect_stderr(output):
            main([])
        run.assert_called_once_with(sentinel.workflow)
        self.assertEqual(serve.call_args.args[0].port, 6006)
        self.assertEqual(output.getvalue(), "")

    def test_runtime_failures_are_not_suppressed(self):
        with patch("server.serve", new_callable=Mock, return_value=sentinel.workflow), \
             patch("server.asyncio.run", side_effect=RuntimeError("synthetic failure")):
            with self.assertRaises(RuntimeError):
                main([])

    def test_unrelated_cancellation_is_not_suppressed(self):
        with patch("server.serve", new_callable=Mock, return_value=sentinel.workflow), \
             patch("server.asyncio.run", side_effect=asyncio.CancelledError):
            with self.assertRaises(asyncio.CancelledError):
                main([])


if __name__ == "__main__":
    unittest.main()
