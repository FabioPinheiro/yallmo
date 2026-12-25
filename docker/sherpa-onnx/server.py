"""Standalone version-1 WebSocket recognizer. Never logs recognition payloads."""
import argparse
import asyncio
import hmac
import http
import json
import os
import uuid
from pathlib import Path

import numpy as np
import sherpa_onnx
import websockets

import unified

VERSION = 1
MAX_CHUNK_BYTES = 6400
MAX_RECORDING_BYTES = 960000
MODELS = {
    unified.PROFILE: unified.MODEL,
    "nemotron-multilingual": "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11",
    "zipformer-en": "sherpa-onnx-streaming-zipformer-en-2023-06-26",
}

def create_recognizer(model_dir, threads, profile=unified.PROFILE):
    if profile == unified.PROFILE:
        return unified.UnifiedOffline(model_dir, threads)
    model = Path(model_dir)
    options = dict(decoding_method="greedy_search")
    if profile == "zipformer-en":
        options = dict(decoding_method="modified_beam_search", max_active_paths=4,
                       modeling_unit="bpe", bpe_vocab=str(model / "bpe.vocab"), hotwords_score=1.5)
    return sherpa_onnx.OnlineRecognizer.from_transducer(
        tokens=str(model / "tokens.txt"),
        encoder=str(model / "encoder.onnx"),
        decoder=str(model / "decoder.onnx"),
        joiner=str(model / "joiner.onnx"),
        num_threads=threads,
        sample_rate=16000,
        enable_endpoint_detection=True,
        rule1_min_trailing_silence=2.4,
        rule2_min_trailing_silence=1.2,
        rule3_min_utterance_length=30,
        provider="cpu",
        **options,
    )


def parse_config(message, profile=unified.PROFILE):
    if not isinstance(message, str):
        raise ValueError("Send a JSON config before audio")
    request = json.loads(message)
    if not isinstance(request, dict) or not isinstance(request.get("config"), dict):
        raise ValueError("Expected a JSON object containing config")
    config = request["config"]
    if set(request) != {"type", "version", "config"} or set(config) - {"format", "language", "hotwords"}:
        raise ValueError("Unknown configuration fields")
    if type(request.get("version")) is not int or request.get("version") != 1 or request.get("type") != "start":
        raise ValueError("Unsupported protocol")
    if config.get("format") != "pcm16le-mono-16000":
        raise ValueError("Unsupported format")
    rate = 16000
    language = config.get("language", "en")
    multilingual = profile in ("nemotron-multilingual", unified.PROFILE)
    allowed = ("en", "pt-PT", "auto") if multilingual else ("en",)
    if not isinstance(language, str) or language not in allowed:
        raise ValueError("Language not supported by this model.")
    words = config.get("hotwords", [])
    if multilingual and words:
        raise ValueError("Vocabulary hints are not enabled for the multilingual model yet; clear the hints box.")
    if not isinstance(words, list) or len(words) > 50:
        raise ValueError("Use at most 50 hotwords/phrases")
    for word in words:
        if not isinstance(word, str) or not 1 <= len(word) <= 100:
            raise ValueError("Each hotword must contain 1–100 characters")
        # These characters have control meanings in sherpa's hotword parser.
        if any(c in word for c in "/:#\r\n"):
            raise ValueError("Hotwords cannot contain / : # or newlines")
        if not word.isascii() or not word.strip():
            raise ValueError("This English test accepts nonempty ASCII hotwords")
    return rate, "/".join(word.strip().upper() for word in words), language


def create_stream(recognizer, hotwords, language, profile):
    stream = recognizer.create_stream(hotwords) if hotwords else recognizer.create_stream()
    if profile == "nemotron-multilingual":
        stream.set_option("language", language)
    return stream


def decode(recognizer, stream, sample_rate, pcm=None, eof=False, tail_seconds=0.5):
    if pcm is not None:
        if len(pcm) % 2:
            raise ValueError("PCM16 chunks must contain an even number of bytes")
        samples = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
        stream.accept_waveform(sample_rate, samples)
    if eof:
        # Flush encoder lookahead, then mark the stream finished.
        stream.accept_waveform(sample_rate, np.zeros(int(sample_rate * tail_seconds), dtype=np.float32))
        stream.input_finished()
    while recognizer.is_ready(stream):
        recognizer.decode_stream(stream)
    text = recognizer.get_result(stream).strip()
    if eof or recognizer.is_endpoint(stream):
        if not eof:
            recognizer.reset(stream)
        return {"text": text}
    return {"partial": text}


class Engine:
    def __init__(self, recognizer, profile, token=None):
        self.recognizer, self.profile, self.token = recognizer, profile, token
        self.busy = False

    async def process_request(self, path, headers):
        if headers.get("Upgrade", "").lower() == "websocket":
            return None
        if path != "/ready":
            return http.HTTPStatus.NOT_FOUND, [], b"Not found\n"
        body = json.dumps(dict(version=VERSION, model=MODELS[self.profile], ready=True)).encode()
        return http.HTTPStatus.OK, [("Content-Type", "application/json"), ("Cache-Control", "no-store")], body

    async def recognize(self, ws, path):
        async def error(code):
            try:
                await asyncio.wait_for(ws.send(json.dumps(dict(type="error", code=code))), 5)
                await ws.close(code=1008)
            except (websockets.ConnectionClosed, asyncio.TimeoutError):
                pass

        if path != "/stream":
            await error("Protocol")
            return
        if self.token and not hmac.compare_digest(ws.request_headers.get("Authorization", ""), "Bearer " + self.token):
            await error("Authentication")
            return
        if self.busy:
            await error("Busy")
            return
        self.busy = True
        operation = None

        async def native(function, *args):
            nonlocal operation
            # Retain the admission slot through native loading/decoding, even on timeout.
            operation = asyncio.create_task(asyncio.to_thread(function, *args))
            return await asyncio.wait_for(asyncio.shield(operation), 15)

        try:
            rate, hints, language = parse_config(await asyncio.wait_for(ws.recv(), 10), self.profile)
            offline = self.profile == unified.PROFILE
            if offline:
                await native(self.recognizer.select_language, language)
                recording = bytearray()
            else:
                stream = create_stream(self.recognizer, hints, language, self.profile)
            await ws.send(json.dumps(dict(type="ready", version=VERSION, model=MODELS[self.profile],
                                         language=language, format="pcm16le-mono-16000",
                                         maxChunkBytes=MAX_CHUNK_BYTES, maxRecordingBytes=MAX_RECORDING_BYTES)))
            segment, revision, total = str(uuid.uuid4()), 0, 0
            while True:
                message = await asyncio.wait_for(ws.recv(), 10)
                finish = isinstance(message, str)
                if finish:
                    if json.loads(message) != {"type": "finish"}:
                        raise ValueError("Invalid control")
                else:
                    if not message or len(message) > MAX_CHUNK_BYTES or len(message) % 2:
                        raise ValueError("Invalid chunk")
                    total += len(message)
                    if total > MAX_RECORDING_BYTES:
                        await error("Limit")
                        return
                if offline:
                    if not finish:
                        recording.extend(message)
                        continue
                    result = await native(self.recognizer.transcribe, recording)
                else:
                    result = await native(decode, self.recognizer, stream, rate, None if finish else message,
                                          finish, 1.0 if self.profile == "nemotron-multilingual" else 0.5)
                revision += 1
                final = "text" in result
                await asyncio.wait_for(ws.send(json.dumps(dict(
                    type="final" if final else "partial", segmentId=segment,
                    sequence=revision, text=result.get("text", result.get("partial", ""))))), 5)
                if final:
                    segment = str(uuid.uuid4())
                if finish:
                    await asyncio.wait_for(ws.send(json.dumps(dict(type="completed", sequence=revision + 1))), 5)
                    await ws.close(code=1000)
                    return
        except websockets.ConnectionClosed:
            pass
        except asyncio.TimeoutError:
            await error("Timeout")
        except (ValueError, KeyError, TypeError, json.JSONDecodeError):
            await error("InvalidConfig")
        except Exception:
            # Neither native diagnostics nor protocol envelopes are safe error payloads.
            await error("Inference")
        finally:
            if operation is not None:
                try:
                    await asyncio.shield(operation)
                except Exception:
                    pass
            self.busy = False


async def serve(args):
    engine = Engine(create_recognizer(args.model_dir, args.threads, args.profile),
                    args.profile, os.environ.get("SHERPA_AUTH_TOKEN"))
    async with websockets.serve(engine.recognize, args.host, args.port,
                                process_request=engine.process_request, max_size=8192,
                                max_queue=2, ping_interval=20, ping_timeout=20, close_timeout=1):
        print(f"ASR ready protocol={VERSION} model={MODELS[args.profile]}", flush=True)
        await asyncio.Future()


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--model-dir", default="/models")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=6006)
    parser.add_argument("--threads", type=int, default=2)
    parser.add_argument("--profile", choices=tuple(MODELS), default=os.environ.get("ASR_MODEL", unified.PROFILE))
    try:
        asyncio.run(serve(parser.parse_args(argv)))
    except KeyboardInterrupt:
        # asyncio.run has already cancelled/cleaned up the server. Ctrl+C is an expected user exit.
        pass


if __name__ == "__main__":
    main()
