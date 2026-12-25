"""Native fake-recognizer transport tests, not image/model-inference acceptance."""
import asyncio
import json
import threading
import unittest
from pathlib import Path
from unittest.mock import Mock
import websockets
from server import Engine, parse_config
from unified import PROFILE, MODEL
from evaluate import replay

FIXTURES = json.loads((Path(__file__).parent / "fixtures/protocol-v1.json").read_text())
START = FIXTURES["start"]

class ProtocolTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.recognizer = Mock()
        self.recognizer.is_ready.return_value = False
        self.recognizer.is_endpoint.return_value = False
        self.recognizer.get_result.return_value = "revised text"
        self.engine = Engine(self.recognizer, "zipformer-en")
        self.server = await websockets.serve(self.engine.recognize, "127.0.0.1", 0,
                                             process_request=self.engine.process_request, max_size=8192)
        self.url = "ws://127.0.0.1:%d/stream" % self.server.sockets[0].getsockname()[1]

    async def asyncTearDown(self):
        self.server.close()
        await self.server.wait_closed()

    async def test_ready_partial_revision_final_and_explicit_completion(self):
        async with websockets.connect(self.url) as ws:
            await ws.send(json.dumps(START))
            ready = json.loads(await ws.recv())
            self.assertEqual(ready["type"], "ready")
            self.assertEqual(ready["maxChunkBytes"], 6400)
            await ws.send(b"\0\0" * 1600)
            first = json.loads(await ws.recv())
            await ws.send(b"\0\0" * 1600)
            second = json.loads(await ws.recv())
            self.assertEqual(first["segmentId"], second["segmentId"])
            self.assertEqual(second["sequence"], first["sequence"] + 1)
            await ws.send('{"type":"finish"}')
            final, done = json.loads(await ws.recv()), json.loads(await ws.recv())
            self.assertEqual(final["type"], "final")
            self.assertEqual(final["segmentId"], first["segmentId"])
            self.assertEqual(done, dict(type="completed", sequence=final["sequence"] + 1))
        for _ in range(100):
            if not self.engine.busy: break
            await asyncio.sleep(0.001)
        self.assertFalse(self.engine.busy)

    async def test_busy_cancel_releases_slot_and_auth_rejection_is_structured(self):
        async with websockets.connect(self.url) as first:
            await first.send(json.dumps(START)); await first.recv()
            async with websockets.connect(self.url) as second:
                self.assertEqual(json.loads(await second.recv())["code"], "Busy")
        for _ in range(100):
            if not self.engine.busy: break
            await asyncio.sleep(0.001)
        self.assertFalse(self.engine.busy)
        self.engine.token = "private"
        async with websockets.connect(self.url) as ws:
            self.assertEqual(json.loads(await ws.recv()), dict(type="error", code="Authentication"))

    async def test_cancel_during_native_decode_keeps_busy_until_ownership_ends(self):
        entered = threading.Event()
        release = threading.Event()

        def blocked_result(_stream):
            entered.set()
            if not release.wait(5):
                raise RuntimeError("test decode release timed out")
            return "late result"

        self.recognizer.get_result.side_effect = blocked_result
        try:
            async with websockets.connect(self.url) as first:
                await first.send(json.dumps(START))
                self.assertEqual(json.loads(await first.recv())["type"], "ready")
                await first.send(b"\0\0" * 1600)
                self.assertTrue(await asyncio.wait_for(asyncio.to_thread(entered.wait), 1))
                await first.close()
                self.assertTrue(self.engine.busy)
                async with websockets.connect(self.url) as second:
                    self.assertEqual(json.loads(await second.recv()), dict(type="error", code="Busy"))
                release.set()
                for _ in range(100):
                    if not self.engine.busy:
                        break
                    await asyncio.sleep(0.01)
                self.assertFalse(self.engine.busy)
                with self.assertRaises(websockets.ConnectionClosed):
                    await first.recv()
            self.recognizer.get_result.side_effect = None
            async with websockets.connect(self.url) as third:
                await third.send(json.dumps(START))
                self.assertEqual(json.loads(await third.recv())["type"], "ready")
        finally:
            release.set()

    async def test_bad_language_and_odd_pcm_fail_without_completed(self):
        async with websockets.connect(self.url) as ws:
            await ws.send(json.dumps({**START, "config": {**START["config"], "language": "pt-PT"}}))
            self.assertEqual(json.loads(await ws.recv())["code"], "InvalidConfig")
        async with websockets.connect(self.url) as ws:
            await ws.send(json.dumps(START)); await ws.recv()
            await ws.send(b"x")
            self.assertEqual(json.loads(await ws.recv())["type"], "error")

    async def test_unified_replay_buffers_until_finish_and_has_no_partials(self):
        self.engine.profile = PROFILE
        self.recognizer.transcribe.return_value = {"text": "olá"}
        pcm = b"\x01\x00" * 1700
        text, metrics = await replay(self.url, "pt-PT", pcm)
        self.assertEqual(text, "olá")
        self.assertEqual(metrics["model"], MODEL)
        self.assertIsNone(metrics["first_partial_ms"])
        self.recognizer.select_language.assert_called_once_with("pt-PT")
        self.recognizer.transcribe.assert_called_once_with(pcm)
        self.recognizer.create_stream.assert_not_called()

    async def test_unified_cancel_or_limit_does_not_decode(self):
        self.engine.profile = PROFILE
        for count in (1, 151):
            async with websockets.connect(self.url) as ws:
                await ws.send(json.dumps(START))
                self.assertEqual(json.loads(await ws.recv())["type"], "ready")
                for _ in range(count):
                    await ws.send(b"\0" * 6400)
                if count == 151:
                    self.assertEqual(json.loads(await ws.recv()), dict(type="error", code="Limit"))
            for _ in range(100):
                if not self.engine.busy:
                    break
                await asyncio.sleep(0.001)
            self.recognizer.transcribe.assert_not_called()

    async def test_unified_disconnect_during_prompt_load_holds_admission(self):
        self.engine.profile = PROFILE
        entered, release = threading.Event(), threading.Event()

        def load(_language):
            entered.set()
            release.wait(5)

        self.recognizer.select_language.side_effect = load
        try:
            async with websockets.connect(self.url) as ws:
                await ws.send(json.dumps(START))
                self.assertTrue(await asyncio.to_thread(entered.wait, 1))
            async with websockets.connect(self.url) as ws:
                self.assertEqual(json.loads(await ws.recv()), dict(type="error", code="Busy"))
        finally:
            release.set()

    def test_unknown_format_protocol_and_fields_rejected(self):
        for request in [{**START, "version": True}, {**START, "version": 2},
                        {**START, "config": {**START["config"], "sample_rate": 48000}},
                        {**START, "config": {**START["config"], "format": "wav"}}]:
            with self.assertRaises(ValueError): parse_config(json.dumps(request))
