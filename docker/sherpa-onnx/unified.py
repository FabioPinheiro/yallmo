"""Finish-only Nemotron Labs Unified ASR (Pisar INT8 export)."""
from contextlib import contextmanager
from pathlib import Path
import shutil
import tempfile

import numpy as np
import sherpa_onnx

PROFILE = "nemotron-unified-offline"
REVISION = "7691099b36bdb2978117a78834442435e55d59f3"
MODEL = f"pisar-nemotron-unified-asr-0.6b-int8-offline-{REVISION[:12]}"
PROMPTS = {"en": "en", "pt-PT": "pt", "auto": "auto"}


class UnifiedOffline:
    """One resident recognizer. The engine serializes prompt changes and decoding."""

    def __init__(self, directory, threads):
        self.directory = Path(directory)
        self.threads = threads
        # This specific export folds the prompt into lang_proj.0.bias. langs.txt
        # starts with its byte offset in encoder.onnx, then language/row pairs.
        offset, *rows = (self.directory / "langs.txt").read_text().splitlines()
        self.offset = int(offset)
        table = (self.directory / "bias.bin").read_bytes()
        width = 2048 * 4  # float32[2048]
        if len(table) != width * len(rows):
            raise RuntimeError("Invalid Unified bias table")
        self.bias = {}
        for row in rows:
            language, index = row.split()
            start = int(index) * width
            self.bias[language] = table[start:start + width]
        with (self.directory / "encoder.onnx").open("rb") as encoder:
            encoder.seek(self.offset)
            if encoder.read(width) != self.bias["auto"]:
                raise RuntimeError("Unified prompt offset does not match encoder")
        self.language = None
        self.select_language("auto")

    @contextmanager
    def _encoder(self, prompt):
        original = self.directory / "encoder.onnx"
        if prompt == "auto":
            yield original
            return
        # Keep the pinned image immutable. Sherpa loads the graph synchronously;
        # the private copy is not needed once from_transducer has returned.
        with tempfile.TemporaryDirectory() as temp:
            patched = Path(temp) / "encoder.onnx"
            shutil.copyfile(original, patched)
            with patched.open("r+b") as encoder:
                encoder.seek(self.offset)
                encoder.write(self.bias[prompt])
            yield patched

    def select_language(self, language):
        if language == self.language:
            return
        with self._encoder(PROMPTS[language]) as encoder:
            self.language = None
            self.recognizer = None  # drop the old native session before loading another
            self.recognizer = sherpa_onnx.OfflineRecognizer.from_transducer(
                encoder=str(encoder), decoder=str(self.directory / "decoder.onnx"),
                joiner=str(self.directory / "joiner.onnx"), tokens=str(self.directory / "tokens.txt"),
                model_type="nemo_transducer", feature_dim=128, sample_rate=16000,
                num_threads=self.threads, provider="cpu", decoding_method="greedy_search",
            )
            self.language = language

    def transcribe(self, pcm):
        # NVIDIA specifies at least 80 ms. Do not invent text on empty/silent input.
        samples = np.frombuffer(pcm, dtype="<i2")
        if len(samples) < 1280 or not samples.any():
            return {"text": ""}
        stream = self.recognizer.create_stream()
        stream.accept_waveform(16000, samples.astype(np.float32) / 32768.0)
        self.recognizer.decode_stream(stream)
        return {"text": stream.result.text.strip()}
