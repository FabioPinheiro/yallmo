"""Replay a private JSONL corpus against one local v1 engine. No transcript output."""
import argparse
import asyncio
import hashlib
import json
import os
from pathlib import Path
import time
import unicodedata
import wave
from collections import Counter

import websockets


def words(text):
    text = unicodedata.normalize("NFC", text.casefold())
    return "".join(c if c.isalnum() else " " for c in text).split()


def errors(reference, prediction):
    previous = list(range(len(prediction) + 1))
    for i, word in enumerate(reference, 1):
        current = [i]
        for j, guess in enumerate(prediction, 1):
            current.append(min(current[-1] + 1, previous[j] + 1, previous[j - 1] + (word != guess)))
        previous = current
    return previous[-1]


def read_clip(path):
    with wave.open(str(path), "rb") as wav:
        if wav.getparams()[:3] != (1, 2, 16000) or not 0 < wav.getnframes() <= 480000:
            raise ValueError("Expected mono 16 kHz PCM16 WAV up to 30 seconds")
        pcm = wav.readframes(wav.getnframes())
        if len(pcm) != 2 * wav.getnframes():
            raise ValueError("Truncated WAV")
        return pcm


async def replay(url, language, pcm):
    token = os.environ.get("SHERPA_AUTH_TOKEN")
    headers = {"Authorization": "Bearer " + token} if token else {}
    config = dict(language=language, format="pcm16le-mono-16000")
    async with websockets.connect(url, extra_headers=headers, close_timeout=1) as ws:
        start = time.monotonic()
        await ws.send(json.dumps(dict(type="start", version=1, config=config)))
        ready = json.loads(await ws.recv())
        admitted = time.monotonic()
        if ready.get("type") != "ready" or ready.get("version") != 1 or any(ready.get(k) != v for k, v in config.items()):
            raise RuntimeError("Invalid Ready or admission rejected")

        async def send_audio():
            for i in range(0, len(pcm), 3200):
                chunk = pcm[i:i + 3200]
                await asyncio.sleep(admitted + (i + len(chunk)) / 32000 - time.monotonic())
                await ws.send(chunk)
            finish = time.monotonic()
            await ws.send('{"type":"finish"}')
            return finish

        first_partial = None
        finals = []
        sequence = 0
        async with asyncio.TaskGroup() as tasks:
            sender = tasks.create_task(send_audio())
            while True:
                event = json.loads(await ws.recv())
                now = time.monotonic()
                if event["type"] == "error" or event.get("sequence", 0) <= sequence:
                    raise RuntimeError("Recognition failed or sequence out of order")
                sequence = event["sequence"]
                if event["type"] == "completed" and finals and sender.done():
                    break
                if event["type"] == "final":
                    finals.append(event["text"])
                elif event["type"] == "partial":
                    if first_partial is None and event["text"].strip():
                        first_partial = round((now - admitted) * 1000)
                else:
                    raise RuntimeError("Unexpected v1 event")
        metrics = dict(model=ready["model"], ready_ms=round((admitted - start) * 1000),
                       first_partial_ms=first_partial, finish_ms=round((now - sender.result()) * 1000))
        return " ".join(finals), metrics


async def evaluate(manifest, port):
    totals = {}
    digest = hashlib.sha256()
    model = None
    for number, line in enumerate(manifest.read_text(encoding="utf-8").splitlines(), 1):
        entry = json.loads(line)
        pcm = read_clip(manifest.parent / entry["wav"])
        group, language = entry["group"], entry["language"]
        if group not in ("en", "pt-PT", "mixed") or language not in ("en", "pt-PT", "auto"):
            raise ValueError("Invalid group or prompt")
        reference = words(entry["reference"])
        if not reference:
            raise ValueError("Expected a nonempty reference for WER")
        digest.update(hashlib.sha256(pcm).digest())
        digest.update(json.dumps([group, language, reference]).encode())
        async with asyncio.timeout(70):
            text, metrics = await replay(f"ws://127.0.0.1:{port}/stream", language, pcm)
        if model is not None and model != metrics["model"]:
            raise RuntimeError("Engine changed during evaluation")
        model = metrics["model"]
        counts = dict(errors=errors(reference, words(text)), words=len(reference))
        for key in (group, "overall"):
            totals.setdefault(key, Counter()).update(counts)
        print(json.dumps(dict(clip=number, group=group, language=language, **metrics, **counts)))
    if not totals:
        raise ValueError("Empty manifest")
    print(json.dumps(dict(corpus_sha256=digest.hexdigest(), model=model,
                          wer={k: v["errors"] / v["words"] for k, v in totals.items()})))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--port", type=int, required=True, choices=(6006, 6007))
    args = parser.parse_args()
    asyncio.run(evaluate(args.manifest, args.port))
