"""Download checksum-pinned streaming ASR models, retaining their INT8 files."""
import hashlib
from pathlib import Path
import tarfile
import tempfile
import urllib.request

import sentencepiece as spm

MODEL = "sherpa-onnx-streaming-zipformer-en-2023-06-26"
URL = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/{MODEL}.tar.bz2"
SHA256 = "639e25b578e9e997131402199419c13a941f8e4e198e2da1ce57dbf5cf401282"
MULTILINGUAL = "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11"
MULTILINGUAL_SHA256 = "c6bf5e0df765f9d5b43bc9e0536d4b4b3e7d40bdf5ecf13e45f134c51c05ae3a"


def prepare(destination, profile="nemotron-multilingual"):
    destination = Path(destination)
    destination.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as temp:
        archive = Path(temp) / "model.tar.bz2"
        if profile == "nemotron-multilingual":
            model, checksum = MULTILINGUAL, MULTILINGUAL_SHA256
            print("Downloading multilingual streaming model (~453 MiB)…", flush=True)
        elif profile == "zipformer-en":
            model, checksum = MODEL, SHA256
            print("Downloading English streaming model (~296 MiB)…", flush=True)
        else:
            raise ValueError(f"Unknown model profile: {profile}")
        url = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/{model}.tar.bz2"
        with urllib.request.urlopen(url, timeout=120) as response, archive.open("wb") as out:
            import shutil
            shutil.copyfileobj(response, out)
        with archive.open("rb") as source:
            if hashlib.file_digest(source, "sha256").hexdigest() != checksum:
                raise RuntimeError("Model checksum mismatch")
        with tarfile.open(archive) as bundle:
            names = ("tokens.txt", "bpe.model") if profile == "zipformer-en" else ("tokens.txt",)
            for name in names:
                source = bundle.extractfile(f"{model}/{name}")
                (destination / name).write_bytes(source.read())
            for kind in ("encoder", "decoder", "joiner"):
                suffix = "-epoch-99-avg-1-chunk-16-left-128.int8.onnx" if profile == "zipformer-en" else ".int8.onnx"
                source = bundle.extractfile(f"{model}/{kind}{suffix}")
                (destination / f"{kind}.onnx").write_bytes(source.read())
    if profile == "zipformer-en":
        export_vocab(destination)


def export_vocab(destination):
    destination = Path(destination)
    tokenizer = spm.SentencePieceProcessor(model_file=str(destination / "bpe.model"))
    with (destination / "bpe.vocab").open("w") as out:
        for i in range(tokenizer.get_piece_size()):
            out.write(f"{tokenizer.id_to_piece(i)}\t{tokenizer.get_score(i)}\n")


if __name__ == "__main__":
    import sys
    prepare(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else "nemotron-multilingual")
