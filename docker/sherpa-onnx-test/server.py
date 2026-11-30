"""Local streaming ASR test. Vosk-compatible PCM16 WebSocket wire protocol.

Not a production/authenticated service. Publish the Docker port on loopback only.
No audio, transcripts, or hotwords are written to disk or application logs.
"""
import argparse
import asyncio
import http
import json
import os
from pathlib import Path

import numpy as np
import sherpa_onnx
import websockets


def create_recognizer(model_dir, threads, profile="zipformer-en"):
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


def parse_config(message, profile="zipformer-en"):
    if not isinstance(message, str):
        raise ValueError("Send a JSON config before audio")
    request = json.loads(message)
    if not isinstance(request, dict) or not isinstance(request.get("config"), dict):
        raise ValueError("Expected a JSON object containing config")
    config = request["config"]
    rate = config.get("sample_rate", 16000)
    if isinstance(rate, bool) or not isinstance(rate, int) or not 8000 <= rate <= 96000:
        raise ValueError("sample_rate must be an integer between 8000 and 96000")
    language = config.get("language", "en")
    allowed = ("en", "pt-PT", "pt-BR", "auto") if profile == "nemotron-multilingual" else ("en",)
    if not isinstance(language, str) or language not in allowed:
        raise ValueError("Language not supported by this model. Rebuild with nemotron-multilingual for Portuguese/Auto.")
    words = config.get("hotwords", [])
    if profile == "nemotron-multilingual" and words:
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


async def serve(args):
    recognizer = create_recognizer(args.model_dir, args.threads, args.profile)
    busy = False
    page = (Path(args.page).read_text()
            .replace('value="ws://localhost:2700"', 'value=""')
            .replace('data-model="external"', f'data-model="{args.profile}"'))

    async def process_request(path, headers):
        if headers.get("Upgrade", "").lower() == "websocket":
            return None
        if path not in ("/", "/vosk.html"):
            return http.HTTPStatus.NOT_FOUND, [], b"Not found\n"
        return http.HTTPStatus.OK, [("Content-Type", "text/html; charset=utf-8"),
                                    ("Cache-Control", "no-store")], page.encode()

    async def recognize(ws, path):
        nonlocal busy
        if busy:
            await ws.send(json.dumps({"error": "Test server already has an active client"}))
            await ws.close(code=1013)
            return
        busy = True
        try:
            rate, hotwords, language = parse_config(await asyncio.wait_for(ws.recv(), timeout=10), args.profile)
            stream = create_stream(recognizer, hotwords, language, args.profile)
            async for message in ws:
                if isinstance(message, str):
                    if json.loads(message).get("eof") != 1:
                        raise ValueError("Expected PCM16 audio or an EOF message")
                    result = await asyncio.to_thread(decode, recognizer, stream, rate, eof=True,
                                                     tail_seconds=1.0 if args.profile == "nemotron-multilingual" else 0.5)
                    await ws.send(json.dumps(result))
                    await ws.close(code=1000)
                    break
                result = await asyncio.to_thread(decode, recognizer, stream, rate, message)
                await ws.send(json.dumps(result))
        except websockets.ConnectionClosed:
            pass
        except (ValueError, KeyError, TypeError, asyncio.TimeoutError) as error:
            await ws.send(json.dumps({"error": str(error)}))
            await ws.close(code=1008)
        finally:
            busy = False

    async with websockets.serve(recognize, args.host, args.port,
                                process_request=process_request, max_size=65536,
                                max_queue=8, ping_interval=20, ping_timeout=20):
        print(f"Streaming ASR ({args.profile}) ready at http://localhost:{args.port} (one client)", flush=True)
        await asyncio.Future()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--model-dir", default="/models")
    parser.add_argument("--page", default="/app/vosk.html")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=6006)
    parser.add_argument("--threads", type=int, default=2)
    parser.add_argument("--profile", choices=("zipformer-en", "nemotron-multilingual"),
                        default=os.environ.get("ASR_MODEL", "zipformer-en"))
    asyncio.run(serve(parser.parse_args()))
