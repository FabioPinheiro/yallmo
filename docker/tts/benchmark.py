"""Compare sequential text-to-WAV latency on the two running TTS services."""
import argparse
from contextlib import closing
from http.client import HTTPConnection, HTTPException
import io
import json
import os
from statistics import mean, median
from time import perf_counter
import wave


PASSAGE = "Welcome to Yallmo Buddy. You can listen to this message in a local voice."


def measure(conn, payload):
    start = perf_counter()
    conn.request("POST", "/v1/audio/speech", payload, {"Content-Type": "application/json"})
    response = conn.getresponse()
    data = response.read()
    ms = (perf_counter() - start) * 1000

    if response.status != 200 or response.headers.get_content_type() != "audio/wav":
        raise ValueError(f"HTTP {response.status}: {data[:200]!r}")
    with wave.open(io.BytesIO(data), "rb") as wav:
        frames = wav.getnframes()
        size = frames * wav.getnchannels() * wav.getsampwidth()
        if not frames or len(wav.readframes(frames)) != size:
            raise ValueError("Empty or incomplete WAV")
        return ms, frames / wav.getframerate()


def benchmark(host, port, model, voice, repeats):
    payload = json.dumps({"model": model, "voice": voice, "input": PASSAGE, "response_format": "wav"}).encode()
    with closing(HTTPConnection(host, port, timeout=60)) as conn:
        # Establish HTTP before timing the first synthesis, just as a voice picker would.
        conn.request("GET", f"/v1/voices?model={model}")
        response = conn.getresponse()
        if response.status != 200:
            raise ValueError(f"Voice list returned HTTP {response.status}")
        names = {v["id"]: v["name"] for v in json.load(response)["data"]}
        if voice not in names:
            raise ValueError(f"Voice not installed: {voice}")
        first, _ = measure(conn, payload)
        warm, durations = zip(*(measure(conn, payload) for _ in range(repeats)))
    return names[voice], first, warm, mean(durations)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--piper", default="en_US-lessac-medium", help="Piper voice ID")
    parser.add_argument("--kokoro", default="af_heart", help="Kokoro voice ID")
    parser.add_argument("--repeats", type=int, default=10, help="Requests after the first per voice")
    args = parser.parse_args()
    if args.repeats < 1:
        parser.error("--repeats must be positive")

    print(f"Text: {PASSAGE}\n")
    print("| Engine | Voice | First (ms) | Warm mean (ms) | Warm median (ms) | Warm min–max (ms) | Mean warm WAV (s) |")
    print("| --- | --- | ---: | ---: | ---: | ---: | ---: |")
    sequences = []
    for engine, voice, port in [("Piper", args.piper, 6016), ("Kokoro", args.kokoro, 6017)]:
        try:
            port = int(os.getenv(f"{engine.upper()}_PORT", port))
            name, first, warm, duration = benchmark(args.host, port, engine.lower(), voice, args.repeats)
        except (OSError, HTTPException, ValueError, wave.Error, EOFError) as exc:
            parser.exit(1, f"{engine} ({args.host}:{port}): {exc}\n")
        print(f"| {engine} | {name} ({voice}) | {first:.1f} | {mean(warm):.1f} | {median(warm):.1f} "
              f"| {min(warm):.1f}–{max(warm):.1f} | {duration:.2f} |", flush=True)
        sequences.append(f"- {engine} warm (ms): " + ", ".join(f"{ms:.1f}" for ms in warm))
    print("", *sequences, sep="\n")


if __name__ == "__main__":
    main()
