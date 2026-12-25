"""Validate text or a bounded SSML 1.1 subset before running native synthesis."""
from dataclasses import dataclass, replace
from decimal import Decimal
import re

from defusedxml import ElementTree as XML
from defusedxml.common import DefusedXmlException


MAX_CHARS = 500
MAX_SEGMENTS = 32
MAX_PAUSE_MS = 10000
SSML = "{http://www.w3.org/2001/10/synthesis}"
LANG = "{http://www.w3.org/XML/1998/namespace}lang"


class InvalidRequest(Exception):
    def __init__(self, message, param="input", status=400):
        super().__init__(message)
        self.param = param
        self.status = status


@dataclass(frozen=True)
class Speech:
    voice: str | None
    speed: float
    volume_db: float = 0
    text: str = ""


@dataclass(frozen=True)
class Silence:
    milliseconds: int


def check_voice(voice, catalogue):
    if not isinstance(voice, str) or not voice:
        raise InvalidRequest("A voice ID is required", "voice")
    if voice not in catalogue:
        raise InvalidRequest("Voice not installed", "voice", 404)


def prosody(node, style):
    if not node.attrib:
        raise InvalidRequest("Expected rate or volume on prosody")
    if "rate" in node.attrib:
        rate = re.fullmatch(r"([0-9]+(?:\.[0-9]+)?)%", node.get("rate"))
        if not rate:
            raise InvalidRequest("Expected a percentage rate")
        speed = style.speed * (float(rate[1]) / 100)
        if not 0.5 <= speed <= 2:
            raise InvalidRequest("Effective speed must be between 0.5 and 2")
        style = replace(style, speed=speed)
    if "volume" in node.attrib:
        volume = re.fullmatch(r"([+-]?[0-9]+(?:\.[0-9]+)?)dB", node.get("volume"))
        if not volume:
            raise InvalidRequest("Expected a volume adjustment in dB")
        db = style.volume_db + float(volume[1])
        if not -60 <= db <= 12:
            raise InvalidRequest("Effective volume must be between -60 and +12 dB")
        style = replace(style, volume_db=db)
    return style


def pause_ms(value):
    match = re.fullmatch(r"([0-9]+(?:\.[0-9]+)?)(ms|s)", value)
    if not match:
        raise InvalidRequest("Expected a break time such as 500ms or 0.5s")
    ms = Decimal(match[1]) * (1000 if match[2] == "s" else 1)
    if ms > MAX_PAUSE_MS:
        raise InvalidRequest("Too much silence", status=413)
    if int(ms) != ms:
        raise InvalidRequest("Break time must be a whole number of milliseconds")
    return int(ms)


ATTRIBUTES = {
    "speak": {"version", LANG}, "p": set(), "s": set(), "voice": {"name"},
    "prosody": {"volume", "rate"}, "break": {"time"}, "sub": {"alias"},
}


def ssml_segments(text, default, catalogue):
    try:
        root = XML.fromstring(text, forbid_dtd=True, forbid_entities=True, forbid_external=True)
    except (XML.ParseError, DefusedXmlException, ValueError):
        raise InvalidRequest("Invalid or unsafe SSML") from None
    if root.tag not in ("speak", SSML + "speak") or root.get("version", "1.1") != "1.1":
        raise InvalidRequest("Expected an SSML 1.1 speak document")
    if root.get(LANG, "en").lower() not in ("en", "en-us", "en-gb"):
        raise InvalidRequest("Only English SSML is supported")
    prefix = SSML if root.tag.startswith(SSML) else ""

    def walk(node, style, depth):
        if depth > 12:
            raise InvalidRequest("SSML nesting too deep", status=413)
        tag = node.tag.removeprefix(prefix)
        if (not node.tag.startswith(prefix) or tag not in ATTRIBUTES or (depth and tag == "speak")
                or node.attrib.keys() - ATTRIBUTES[tag]):
            raise InvalidRequest("Unsupported SSML element or attribute")
        if tag == "break":
            if len(node) or (node.text or "").strip():
                raise InvalidRequest("Break must be empty")
            yield Silence(pause_ms(node.get("time", "")))
            return
        if tag == "sub":
            alias = node.get("alias", "")
            if len(node) or not alias.strip():
                raise InvalidRequest("Sub requires an alias and cannot contain elements")
            yield replace(style, text=alias)
            return
        if tag == "voice":
            check_voice(node.get("name"), catalogue)
            style = replace(style, voice=node.get("name"))
        if tag == "prosody":
            style = prosody(node, style)
        # Zero-duration boundaries keep adjacent paragraphs and sentences separate.
        if tag in ("p", "s"):
            yield Silence(0)
        if node.text:
            yield replace(style, text=node.text)
        for child in node:
            yield from walk(child, style, depth + 1)
            if child.tail:
                yield replace(style, text=child.tail)
        if tag in ("p", "s"):
            yield Silence(0)

    yield from walk(root, default, 0)


def plan_speech(text, input_type, voice, speed, catalogue) -> list[Speech | Silence]:
    if not isinstance(text, str) or not text.strip() or "\0" in text:
        raise InvalidRequest("Non-empty text input is required")
    try:
        text.encode("utf-8")
    except UnicodeEncodeError:
        raise InvalidRequest("Invalid Unicode input") from None
    if type(speed) not in (int, float) or not 0.5 <= speed <= 2:
        raise InvalidRequest("Expected speed between 0.5 and 2", "speed")
    if voice is not None or input_type == "text":
        check_voice(voice, catalogue)
    default = Speech(voice, speed)
    if input_type == "text":
        parts = [replace(default, text=text)]
    elif input_type == "ssml":
        parts = ssml_segments(text, default, catalogue)
    else:
        raise InvalidRequest("Expected text or ssml", "input_type")

    plan = []
    chars = silence = 0
    previous = None
    for part in parts:
        if isinstance(part, Silence):
            previous = None
            silence += part.milliseconds
            if part.milliseconds:
                plan.append(part)
        else:
            # Keep trailing punctuation with the preceding utterance, even if a
            # closing voice/prosody tag intervenes. It is not a new utterance.
            style = replace(part, text="")
            if previous is not None and (style == previous or not part.text.strip(" \r\n\t.,;:!?…")):
                plan[-1] = replace(plan[-1], text=plan[-1].text + part.text)
            elif part.text.strip():
                check_voice(part.voice, catalogue)
                plan.append(part)
                previous = style
            else:
                continue
            chars += len(part.text)
        if chars > MAX_CHARS or silence > MAX_PAUSE_MS or len(plan) > MAX_SEGMENTS:
            raise InvalidRequest("Speech plan exceeds text, silence or segment limits", status=413)
    if not any(isinstance(segment, Speech) for segment in plan):
        raise InvalidRequest("Speech input must include text")
    return plan
