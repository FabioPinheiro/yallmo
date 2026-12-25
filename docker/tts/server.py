"""Local Piper or Kokoro speech for short Yallmo Buddy auditions."""
import asyncio
from dataclasses import dataclass
import io
import json
import os
from pathlib import Path
import wave

from aiohttp import web
import numpy as np
from piper_phonemize import phonemize_espeak
import sherpa_onnx

from speech_plan import InvalidRequest, Silence, plan_speech
from voices import KOKORO_EN, PIPER


@dataclass(frozen=True)
class Voice:
    name: str
    language: str
    model: sherpa_onnx.OfflineTts
    phonemizer: str
    speaker: int | None = None  # Piper uses one model per voice; Kokoro shares one.


def load_voices(root: Path, engine: str):
    if engine == "kokoro":
        folder = root / "kokoro"
        kokoro = sherpa_onnx.OfflineTtsKokoroModelConfig(
            model=str(folder / "model.onnx"),
            tokens=str(folder / "tokens.txt"),
            voices=str(folder / "voices.bin"),
        )
        config = sherpa_onnx.OfflineTtsConfig(
            model=sherpa_onnx.OfflineTtsModelConfig(kokoro=kokoro, num_threads=2, provider="cpu")
        )
        if not config.validate():
            raise RuntimeError("Invalid Kokoro model")
        model = sherpa_onnx.OfflineTts(config)
        if model.num_speakers != 54:
            raise RuntimeError("Unexpected Kokoro v1.0 speaker table")
        voices = {}
        for sid, key in enumerate(KOKORO_EN):
            # The bundled eSpeak data has en-gb-x-rp but no bare en-gb voice.
            language, phonemizer = ("en-US", "en-us") if key.startswith("a") else ("en-GB", "en-gb-x-rp")
            name = key.split("_")[1].title()
            voices[key] = Voice(name, language, model, phonemizer, sid)
        return voices

    if engine != "piper":
        raise ValueError(f"Unknown TTS engine: {engine}")
    voices = {}
    for voice, (name, language, _) in PIPER.items():
        folder = root / voice
        vits = sherpa_onnx.OfflineTtsVitsModelConfig(
            model=str(folder / f"{voice}.onnx"),
            tokens=str(folder / "tokens.txt"),
        )
        config = sherpa_onnx.OfflineTtsConfig(
            model=sherpa_onnx.OfflineTtsModelConfig(vits=vits, num_threads=2, provider="cpu")
        )
        if not config.validate():
            raise RuntimeError(f"Invalid Piper model: {voice}")
        model = sherpa_onnx.OfflineTts(config)
        voices[voice] = Voice(name, language, model, model.lang)
    return voices


def synthesize(catalogue, plan, silence_scale):
    # Phonemize the whole plan before inference. Numbers and symbols can expand
    # beyond the text budget; reserve two boundary tokens per Kokoro call.
    prepared = []
    total = 0
    for part in plan:
        if isinstance(part, Silence):
            prepared.append(part)
            continue
        voice = catalogue[part.voice]
        sentences = [s for s in phonemize_espeak(part.text, voice.phonemizer) if s]
        if not sentences:
            raise InvalidRequest("Input produced no speech", status=422)
        count = sum(map(len, sentences))
        total += count
        if total > 1024 or any(len(s) > 512 for s in sentences) or (voice.speaker is not None and count > 510):
            raise InvalidRequest("Speech too long; try shorter sentences", status=413)
        config = sherpa_onnx.GenerationConfig()
        config.speed = part.speed
        config.silence_scale = silence_scale
        if voice.speaker is None:
            config.phoneme_codepoints = [[ord(c) for c in sentence] for sentence in sentences]
        else:
            config.sid = voice.speaker
            config.tokens = sentences
        prepared.append((voice.model, config, part.volume_db))

    rate = next(iter(catalogue.values())).model.sample_rate
    output = io.BytesIO()
    with wave.open(output, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(rate)
        for item in prepared:
            if isinstance(item, Silence):
                pcm = bytes(2 * round(rate * item.milliseconds / 1000))
            else:
                model, config, volume_db = item
                audio = model.generate("", config)
                if audio.sample_rate != rate:
                    raise RuntimeError("Incompatible voice sample rate")
                samples = np.asarray(audio.samples, dtype=np.float32)
                if not samples.size:
                    raise InvalidRequest("Input produced no speech", status=422)
                scaled = samples * (10 ** (volume_db / 20))
                pcm = (np.clip(scaled, -1, 1) * 32767).astype("<i2").tobytes()
            if wav.getnframes() + len(pcm) // 2 > rate * 90:
                raise InvalidRequest("Audio exceeds 90 seconds", status=413)
            wav.writeframesraw(pcm)
    return output.getvalue()


def error(status, message, param=None):
    codes = {400: "invalid_value", 404: "not_found", 413: "request_too_large", 415: "unsupported_media_type",
             422: "no_speech", 500: "synthesis_failed", 503: "busy"}
    return web.json_response({"error": {
        "message": message, "param": param, "code": codes[status],
        "type": "server_error" if status >= 500 else "invalid_request_error",
    }}, status=status)


def check_model(model, engine):
    if not isinstance(model, str) or not model:
        raise InvalidRequest("A model ID is required", "model")
    if model != engine:
        raise InvalidRequest("Model not installed", "model", 404)


def only_fields(data, allowed):
    for key in data:
        if key not in allowed or data[key] is None:
            raise InvalidRequest("Unsupported parameter or null value", key)


async def parse_request(request, catalogue, engine):
    if request.content_type not in ("application/json", "application/ssml+xml"):
        raise InvalidRequest("Expected application/json or application/ssml+xml", None, 415)
    try:
        body = (await request.read()).decode("utf-8")
    except web.HTTPRequestEntityTooLarge:
        raise InvalidRequest("Request body too large", None, 413) from None
    except UnicodeDecodeError:
        raise InvalidRequest("Expected UTF-8", None) from None
    if request.content_type == "application/ssml+xml":
        only_fields(request.query, {"model", "voice"})
        data = {**request.query, "input": body, "input_type": "ssml"}
    else:
        only_fields(request.query, set())
        try:
            data = json.loads(body)
        except (ValueError, RecursionError):
            raise InvalidRequest("Invalid JSON", None) from None
        if not isinstance(data, dict):
            raise InvalidRequest("Expected a JSON object", None)
        only_fields(data, {"model", "voice", "input", "input_type", "response_format", "speed", "options"})
    check_model(data.get("model"), engine)
    if data.get("response_format", "wav") != "wav":
        raise InvalidRequest("Only WAV output is supported", "response_format")
    options = data.get("options", {})
    if not isinstance(options, dict):
        raise InvalidRequest("Expected an options object", "options")
    only_fields(options, {"silence_scale"})
    scale = options.get("silence_scale", 0.2)
    if type(scale) not in (int, float) or not 0 <= scale <= 2:
        raise InvalidRequest("Expected silence_scale between 0 and 2", "options.silence_scale")
    plan = plan_speech(data.get("input"), data.get("input_type", "text"), data.get("voice"),
                       data.get("speed", 1), catalogue)
    return plan, scale


def create_app(catalogue, engine, created):
    app = web.Application(client_max_size=8192)
    # Serialize the native phonemizer and avoid queuing obsolete Play requests.
    busy = asyncio.Lock()

    async def models(request):
        return web.json_response({"object": "list", "data": [
            {"id": engine, "object": "model", "owned_by": "local", "created": created}
        ]})

    async def voices(request):
        try:
            only_fields(request.query, {"model"})
            check_model(request.query.get("model", engine), engine)
        except InvalidRequest as exc:
            return error(exc.status, str(exc), exc.param)
        return web.json_response({"object": "list", "data": [
            {"id": key, "object": "voice", "model": engine, "name": voice.name, "language": voice.language}
            for key, voice in catalogue.items()
        ]})

    async def speech(request):
        try:
            plan, scale = await parse_request(request, catalogue, engine)
            if busy.locked():
                return error(503, "Speech synthesis busy")
            async with busy:
                audio = await asyncio.to_thread(synthesize, catalogue, plan, scale)
        except InvalidRequest as exc:
            return error(exc.status, str(exc), exc.param)
        except Exception:
            return error(500, "Speech synthesis failed")
        return web.Response(body=audio, content_type="audio/wav", headers={"Cache-Control": "no-store"})

    app.router.add_get("/v1/models", models)
    app.router.add_get("/v1/voices", voices)
    app.router.add_post("/v1/audio/speech", speech)
    return app


if __name__ == "__main__":
    root = Path("/models")
    engine = os.environ["TTS_ENGINE"]
    app = create_app(load_voices(root, engine), engine, int(root.stat().st_mtime))
    web.run_app(app, host="0.0.0.0", port=int(os.environ["TTS_PORT"]), access_log=None)
