"""Build-time HTTP integration tests for the image's installed engine."""
import io
import os
from pathlib import Path
import wave
from unittest.mock import patch

from aiohttp.test_utils import AioHTTPTestCase
import numpy as np

import server
from speech_plan import Silence, Speech, plan_speech


SPEECH = "/v1/audio/speech"
PASSAGE = "Welcome to Yallmo Buddy. You can listen to this message in a local voice."


class SpeechTests(AioHTTPTestCase):
    @classmethod
    def setUpClass(cls):
        cls.engine = engine = os.environ["TTS_ENGINE"]
        cls.catalogue = server.load_voices(Path(os.environ.get("TTS_TEST_MODELS", "/models")), engine)
        if engine == "piper":
            cls.us, cls.gb = "en_US-lessac-medium", "en_GB-alba-medium"
            cls.voice_count, cls.rate = 2, 22050
        else:
            cls.us, cls.gb = "af_heart", "bm_george"
            cls.voice_count, cls.rate = 28, 24000

    async def get_application(self):
        return server.create_app(self.catalogue, self.engine, 123)

    async def test_models(self):
        response = await self.client.get("/v1/models")
        self.assertEqual(await response.json(), {"object": "list", "data": [
            {"object": "model", "id": self.engine, "owned_by": "local", "created": 123}
        ]})
        response = await self.client.get("/v1/voices?model=unknown")
        self.assertEqual(response.status, 404)

    async def test_list_and_switch_voices(self):
        response = await self.client.get("/v1/voices")
        self.assertEqual(response.status, 200)
        body = await response.json()
        self.assertEqual(body["object"], "list")
        voices = body["data"]
        self.assertTrue(all(v["model"] == self.engine and v["object"] == "voice" for v in voices))
        languages = {v["id"]: v["language"] for v in voices}
        self.assertEqual(len(languages), self.voice_count)
        self.assertEqual(languages[self.us], "en-US")
        self.assertEqual(languages[self.gb], "en-GB")
        if self.us == "af_heart":
            self.assertEqual(self.catalogue[self.us].speaker, 3)
            self.assertEqual(self.catalogue[self.gb].speaker, 26)
            self.assertEqual({v.speaker for v in self.catalogue.values()}, set(range(28)))
        for voice in (self.us, self.gb, self.us):
            with self.subTest(voice=voice):
                response = await self.client.post(SPEECH, json={"model": self.engine, "voice": voice, "input": PASSAGE})
                self.assertEqual(response.status, 200)
                self.assertEqual(response.content_type, "audio/wav")
                with wave.open(io.BytesIO(await response.read())) as wav:
                    self.assertEqual(wav.getnchannels(), 1)
                    self.assertEqual(wav.getsampwidth(), 2)
                    self.assertEqual(wav.getframerate(), self.rate)
                    self.assertGreater(wav.getnframes(), wav.getframerate())
                    self.assertTrue(any(wav.readframes(wav.getnframes())))

    async def test_reject_invalid_requests_without_fallback(self):
        for body, status in [
            ({"input": PASSAGE}, 400),
            ({"voice": "not-installed", "input": PASSAGE}, 404),
            ({"voice": self.us, "input": "   "}, 400),
            ({"voice": self.us, "input": "\ud800"}, 400),
            ({"voice": self.us, "input": "..."}, 422),
            ({"voice": self.us, "input": "0 " * 250}, 413),
            ({"voice": self.gb, "input": "a" * 501}, 413),
            ({"voice": self.gb, "input": "a" * 9000}, 413),
            ({"voice": self.gb, "input": PASSAGE, "response_format": "mp3"}, 400),
        ]:
            response = await self.client.post(SPEECH, json={"model": self.engine, **body})
            self.assertEqual(response.status, status, body)
            self.assertEqual(set((await response.json())["error"]), {"message", "type", "code", "param"})
        response = await self.client.post(SPEECH, data="{}")
        self.assertEqual(response.status, 415)
        response = await self.client.post(SPEECH, data="{", headers={"Content-Type": "application/json"})
        self.assertEqual(response.status, 400)

    async def test_speed_and_gain_affect_output(self):
        samples = []
        for speed, volume in [(0.8, 0), (1.4, -30)]:
            doc = f'<speak><prosody volume="{volume}dB">Welcome to the local voice test</prosody>.</speak>'
            response = await self.client.post(SPEECH, json={
                "model": self.engine, "voice": self.us, "input_type": "ssml", "speed": speed, "input": doc,
            })
            self.assertEqual(response.status, 200)
            with wave.open(io.BytesIO(await response.read())) as wav:
                samples.append(np.frombuffer(wav.readframes(wav.getnframes()), dtype="<i2"))
        slow, fast = samples
        self.assertGreater(len(slow), len(fast))
        self.assertGreater(np.max(np.abs(slow)), np.max(np.abs(fast)) * 3)

    async def test_ssml_both_formats(self):
        doc = (f'<speak xmlns="http://www.w3.org/2001/10/synthesis" version="1.1" xml:lang="en-US">'
               f'<voice name="{self.us}"><prosody volume="-6dB" rate="120%">Hello.</prosody></voice>'
               f'<break time="500ms"/><voice name="{self.gb}">Goodbye!</voice></speak>')
        for path, kwargs in [
            (SPEECH, {"json": {"model": self.engine, "voice": self.us, "input_type": "ssml",
                               "speed": 1.1, "options": {"silence_scale": 0.4}, "input": doc}}),
            (f"{SPEECH}?model={self.engine}", {"data": doc, "headers": {"Content-Type": "application/ssml+xml"}}),
        ]:
            response = await self.client.post(path, **kwargs)
            data = await response.read()
            self.assertEqual(response.status, 200, data[:200])
            with wave.open(io.BytesIO(data)) as wav:
                self.assertEqual(wav.getframerate(), self.rate)
                left, gap, right = wav.readframes(wav.getnframes()).partition(bytes(self.rate))
                self.assertTrue(gap and any(left) and any(right))

    async def test_invalid_settings_and_ssml_never_reach_inference(self):
        base = {"voice": self.us, "input": "Hello"}
        response = await self.client.post(SPEECH, json=base)
        self.assertEqual((await response.json())["error"]["param"], "model")
        base["model"] = self.engine
        with patch.object(server, "synthesize") as render:
            for change in [{"speed": x} for x in (None, True, "1", 0, 2.1, float("nan"))] + [
                {"options": {"silence_scale": -1}}, {"instructions": "whisper"}, {"stream_format": "sse"},
                {"input_type": "xml"}, {"options": {"pitch": 1}}, {"model": "other"},
            ]:
                response = await self.client.post(SPEECH, json={**base, **change})
                self.assertEqual(response.status, 404 if "model" in change else 400, change)
            for doc, status in [
                ('<!DOCTYPE speak [<!ENTITY x "Hello">]><speak>&x;</speak>', 400),
                ('<!DOCTYPE speak SYSTEM "file:///not-allowed"><speak>Hello</speak>', 400),
                ('<speak>Hello<voice name="missing">World</voice></speak>', 404),
                ('<speak><audio src="file:///not-allowed"/></speak>', 400),
                ('<speak><prosody pitch="high">Hello</prosody></speak>', 400),
                ('<speak><prosody rate="300%">Hello</prosody></speak>', 400),
                ('<speak><prosody volume="+15dB">Hello</prosody></speak>', 400),
                ('<speak>Hi<break time="-1s"/></speak>', 400), ('<speak>Hi', 400),
                ('<speak>Hi<break time="6s"/><break time="5s"/></speak>', 413),
                ('<speak>' + '<s>Hello</s>' * 33 + '</speak>', 413),
                ('<speak>' + '<p>' * 13 + 'Hello' + '</p>' * 13 + '</speak>', 413),
                ('<speak><sub alias="' + 'a' * 501 + '">Hi</sub></speak>', 413),
            ]:
                response = await self.client.post(SPEECH, json={**base, "input_type": "ssml", "input": doc})
                self.assertEqual(response.status, status, doc)
            render.assert_not_called()

    async def test_plan_merging_scoping_and_literal_text(self):
        doc = (f'<speak><p>Hello <sub alias="World">W</sub>!</p><s>Next.</s><break time="0.5s"/>'
               f'<voice name="{self.gb}"><prosody rate="80%" volume="-6dB">Quiet.</prosody>'
               'Normal.</voice>Back.</speak>')
        self.assertEqual(plan_speech(doc, "ssml", self.us, 1.25, self.catalogue), [
            Speech(self.us, 1.25, 0, "Hello World!"), Speech(self.us, 1.25, 0, "Next."), Silence(500),
            Speech(self.gb, 1, -6, "Quiet."), Speech(self.gb, 1.25, 0, "Normal."), Speech(self.us, 1.25, 0, "Back."),
        ])
        self.assertEqual(plan_speech(doc, "text", self.us, 1, self.catalogue), [Speech(self.us, 1, 0, doc)])
