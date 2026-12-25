import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import numpy as np

import evaluate
import prepare_model
import server
import unified


class UnifiedTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)
        self.auto = bytes(8192)
        self.en = b"e" * 8192
        self.pt = b"p" * 8192
        (self.directory / "langs.txt").write_text("3\nauto 0\nen 1\npt 2\n")
        (self.directory / "bias.bin").write_bytes(self.auto + self.en + self.pt)
        self.original = self.directory / "encoder.onnx"
        self.original.write_bytes(b"abc" + self.auto + b"xyz")
        patcher = patch("unified.sherpa_onnx.OfflineRecognizer.from_transducer")
        self.load = patcher.start()
        self.addCleanup(patcher.stop)

    def test_default_preparation_and_recognition_use_unified(self):
        with patch.object(prepare_model, "prepare_unified") as prepare:
            prepare_model.prepare(self.directory)
            prepare.assert_called_once_with(self.directory)
        self.assertIsInstance(server.create_recognizer(self.directory, 2), unified.UnifiedOffline)

    def test_selects_correct_bias_reuses_session_and_never_mutates_original(self):
        loaded = []
        self.load.side_effect = lambda **kw: loaded.append(Path(kw["encoder"]).read_bytes())
        model = unified.UnifiedOffline(self.directory, 2)
        for language in ["pt-PT", "pt-PT", "en", "auto"]:
            model.select_language(language)
        self.assertEqual(loaded, [b"abc" + b + b"xyz" for b in [self.auto, self.pt, self.en, self.auto]])
        self.assertEqual(self.original.read_bytes(), loaded[0])
        self.assertEqual(self.load.call_args.kwargs["model_type"], "nemo_transducer")

    def test_wrong_encoder_fails_before_load(self):
        self.original.write_bytes(b"wrong")
        with self.assertRaises(RuntimeError):
            unified.UnifiedOffline(self.directory, 2)
        self.load.assert_not_called()

    def test_checksum_error_does_not_install_partial_model(self):
        with patch("urllib.request.urlopen", return_value=io.BytesIO(b"invalid")):
            with self.assertRaisesRegex(RuntimeError, "checksum mismatch"):
                prepare_model.prepare(self.directory, unified.PROFILE)
        self.assertFalse((self.directory / "LICENSE.md").exists())

    def test_one_decode_per_recording_no_padding_or_silence_hallucination(self):
        model = unified.UnifiedOffline(self.directory, 2)
        native = self.load.return_value
        for pcm in (b"", b"\x01\x00", bytes(960000)):
            self.assertEqual(model.transcribe(pcm), {"text": ""})
        native.create_stream.assert_not_called()
        stream = native.create_stream.return_value
        stream.result.text = " olá "
        self.assertEqual(model.transcribe(b"\x00\x80" * 1280), {"text": "olá"})
        native.decode_stream.assert_called_once_with(stream)
        rate, samples = stream.accept_waveform.call_args.args
        self.assertEqual(rate, 16000)
        np.testing.assert_array_equal(samples, np.full(1280, -1.0, dtype=np.float32))

    def test_wer_preserves_accents_and_handles_insert_delete_substitute(self):
        reference = evaluate.words("OLÁ, ac\u0327a\u0303o!")
        self.assertEqual(reference, ["olá", "ação"])
        for prediction, count in [("ola ação", 1), ("olá", 1), ("olá uma ação", 1), ("", 2)]:
            self.assertEqual(evaluate.errors(reference, evaluate.words(prediction)), count)
