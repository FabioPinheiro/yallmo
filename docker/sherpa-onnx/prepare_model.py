"""Download checksum-pinned ASR models, retaining their INT8 files."""
import hashlib
from pathlib import Path
import shutil
import tarfile
import tempfile
import urllib.request

import sentencepiece as spm

import unified

MODEL = "sherpa-onnx-streaming-zipformer-en-2023-06-26"
URL = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/{MODEL}.tar.bz2"
SHA256 = "639e25b578e9e997131402199419c13a941f8e4e198e2da1ce57dbf5cf401282"
MULTILINGUAL = "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11"
MULTILINGUAL_SHA256 = "c6bf5e0df765f9d5b43bc9e0536d4b4b3e7d40bdf5ecf13e45f134c51c05ae3a"


UNIFIED_SHA256 = {
    "LICENSE.md": "222d7f77ca2f2c26bf45156776b6d70207a9f963b3d9ff43e659684c1ddd4895",
    "encoder.onnx": "cc129abcd7f8374bf421d29282047c746c154ca98b6435b358d0cafc926c7250",
    "decoder.onnx": "18753da5ca260c9252106d9bb9574ff7d14273d7b064daf74ab90fd6db785b32",
    "joiner.onnx": "4ca733f529e8c695ff971f9a6b940b7909cc9766dffb1e2c854fed759e87edbf",
    "tokens.txt": "94139a0b2134fd40664ca72260026fa8a073336bb2f062239c8ecde2c8031763",
    "langs.txt": "e3e3349042f7d3f7d0a4cb3b7cc35f215e09c8a223c8d2c8511dfe04d1a2dbea",
    "bias.bin": "5604ccaa37dfd21345fd4c69256c2eb695c705943c97f30681e365938e3e6224",
}


def prepare_unified(destination):
    url = f"https://huggingface.co/pisar/nemotron-unified-asr-0.6b-sherpa-onnx/resolve/{unified.REVISION}"
    with tempfile.TemporaryDirectory(dir=destination) as temp:
        for name, checksum in UNIFIED_SHA256.items():
            target = Path(temp) / name
            with urllib.request.urlopen(f"{url}/{name}?download=true", timeout=120) as response, target.open("wb") as out:
                shutil.copyfileobj(response, out)
            with target.open("rb") as source:
                if hashlib.file_digest(source, "sha256").hexdigest() != checksum:
                    raise RuntimeError(f"Unified checksum mismatch: {name}")
        for name in UNIFIED_SHA256:
            (Path(temp) / name).replace(destination / name)


def prepare(destination, profile=unified.PROFILE):
    destination = Path(destination)
    destination.mkdir(parents=True, exist_ok=True)
    if profile == unified.PROFILE:
        return prepare_unified(destination)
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
    prepare(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else unified.PROFILE)
