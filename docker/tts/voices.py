"""Voice catalogues and build-time installation. No runtime downloads."""
import hashlib
from pathlib import Path
import shutil
import tarfile
import tempfile
import urllib.request


# Voice ID -> (display name, BCP 47 language, Sherpa-ONNX release archive SHA-256)
PIPER = {
    "en_US-lessac-medium": (
        "Lessac", "en-US", "9e3febfacf0abf4270172d2958bcec246032b7e88efc2720840cc80c93de334e",
    ),
    "en_GB-alba-medium": (
        "Alba", "en-GB", "fcd45962906933eec4431d3688f7d74aaac8713c87c6717f91fd3b23463aa1a1",
    ),
}

KOKORO_BUNDLE = "kokoro-multi-lang-v1_0"
KOKORO_SHA256 = "60703707bc05ccd48d60e1eb723f38b07d6e474795a0b6a588d7220400e0f7a4"
# English subset of the pinned ONNX id2speaker metadata. Index = speaker ID.
KOKORO_EN = (
    "af_alloy", "af_aoede", "af_bella", "af_heart", "af_jessica", "af_kore",
    "af_nicole", "af_nova", "af_river", "af_sarah", "af_sky", "am_adam",
    "am_echo", "am_eric", "am_fenrir", "am_liam", "am_michael", "am_onyx",
    "am_puck", "am_santa", "bf_alice", "bf_emma", "bf_isabella", "bf_lily",
    "bm_daniel", "bm_fable", "bm_george", "bm_lewis",
)


def install_bundle(destination: Path, bundle: str, checksum: str, filenames=None):
    url = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/{bundle}.tar.bz2"
    with tempfile.TemporaryDirectory(dir=destination.parent) as tmp:
        archive = Path(tmp) / "voice.tar.bz2"
        with urllib.request.urlopen(url, timeout=120) as response, archive.open("wb") as out:
            shutil.copyfileobj(response, out)
        with archive.open("rb") as source:
            if hashlib.file_digest(source, "sha256").hexdigest() != checksum:
                raise RuntimeError(f"Checksum mismatch: {bundle}")
        # piper-phonemize supplies its own eSpeak data for both engines.
        with tarfile.open(archive) as tar:
            files = (m for m in tar if m.isfile() and Path(m.name).parent == Path(bundle)
                     and (filenames is None or Path(m.name).name in filenames))
            tar.extractall(tmp, members=files, filter="data")
        (Path(tmp) / bundle).rename(destination)


def install(destination: Path, engine: str):
    destination.mkdir(parents=True, exist_ok=True)
    if engine == "piper":
        for voice, (_, _, checksum) in PIPER.items():
            install_bundle(destination / voice, f"vits-piper-{voice}", checksum)
    elif engine == "kokoro":
        install_bundle(destination / "kokoro", KOKORO_BUNDLE, KOKORO_SHA256,
                       {"LICENSE", "README.md", "model.onnx", "tokens.txt", "voices.bin"})
    else:
        raise ValueError(f"Unknown TTS engine: {engine}")


if __name__ == "__main__":
    import sys
    install(Path(sys.argv[1]), sys.argv[2])
