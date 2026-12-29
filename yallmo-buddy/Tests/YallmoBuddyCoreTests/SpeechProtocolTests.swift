import XCTest
@testable import YallmoBuddyCore

final class SpeechProtocolTests: XCTestCase {
    func testEndpointNeverIncludesCredentialsAndNeverFallsBack() throws {
        XCTAssertEqual(try SpeechEndpoint.parse("http://127.0.0.1:6017").appendingPathComponent("v1/audio/speech").absoluteString,
                       "http://127.0.0.1:6017/v1/audio/speech")
        XCTAssertNoThrow(try SpeechEndpoint.parse("https://speech.example"))
        for value in ["http://remote.example", "http://user:secret@localhost:6017", "http://localhost:6017/v1", "http://localhost:6017?token=secret", "file:///tmp/voice"] {
            XCTAssertThrowsError(try SpeechEndpoint.parse(value))
        }
    }

    func testDiscoveryAcceptsOnlyMatchingInstalledVoices() throws {
        XCTAssertEqual(try SpeechEndpoint.models(Data(#"{"data":[{"id":"kokoro"}]}"#.utf8)), ["kokoro"])
        XCTAssertThrowsError(try SpeechEndpoint.models(Data(#"{"data":[{"id":"other"}]}"#.utf8)))
        XCTAssertThrowsError(try SpeechEndpoint.models(Data(#"{"data":[]}"#.utf8)))
        let data = Data(#"{"data":[{"model":"kokoro","id":"af_heart","name":"Heart","language":"en-US"}]}"#.utf8)
        XCTAssertEqual(try SpeechEndpoint.voices(data, model: "kokoro").first?.id, "af_heart")
        XCTAssertThrowsError(try SpeechEndpoint.voices(data, model: "piper"))
    }

    func testRequestIsPlainTextWithExactSelectedModelVoiceAndSpeed() throws {
        let input = "\"Hello\"\\\n👩🏽‍💻 <voice>not SSML</voice>"
        let bytes = try SpeechText.body(model: "kokoro", voice: "af_heart", input: input, speed: 0.75)
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with: bytes) as? [String: Any])
        XCTAssertEqual(body["model"] as? String, "kokoro")
        XCTAssertEqual(body["voice"] as? String, "af_heart")
        XCTAssertEqual(body["input"] as? String, input)
        XCTAssertEqual(body["input_type"] as? String, "text")
        XCTAssertEqual(body["response_format"] as? String, "wav")
        XCTAssertEqual(body["speed"] as? Double, 0.75)
        XCTAssertLessThanOrEqual(bytes.count, 8_192)
    }

    func testLimitsCountCodePointsNotGraphemesAndPreserveEscapedUnicode() throws {
        let sentences = [String(repeating: "👩🏽‍💻\"\\\n", count: 160), "Next sentence."]
        let clips = try SpeechText.clips(sentences: sentences, model: "kokoro", voice: "af_heart", speed: 1)
        XCTAssertEqual(clips.filter { $0.sentence == 0 }.map(\.text).joined(), sentences[0])
        XCTAssertEqual(clips.filter { $0.sentence == 1 }.map(\.text).joined(), sentences[1])
        XCTAssertGreaterThan(clips.count, 2)
        for clip in clips {
            XCTAssertLessThanOrEqual(clip.text.unicodeScalars.count, 500)
            XCTAssertLessThanOrEqual(try SpeechText.body(model: "kokoro", voice: "af_heart", input: clip.text, speed: 1).count, 8_192)
        }
        XCTAssertNoThrow(try SpeechText.body(model: "piper", voice: "voice", input: String(repeating: "a", count: 500), speed: 2))
        XCTAssertThrowsError(try SpeechText.body(model: "piper", voice: "voice", input: String(repeating: "a", count: 501), speed: 1))
    }

    func testInvalidSpeedVoiceAndEncodedByteLimit() {
        for speed in [0.49, 2.01, Double.nan, Double.infinity] {
            XCTAssertThrowsError(try SpeechText.body(model: "kokoro", voice: "af_heart", input: "Hello", speed: speed))
        }
        XCTAssertThrowsError(try SpeechText.body(model: "kokoro", voice: "", input: "Hello", speed: 1))
        XCTAssertThrowsError(try SpeechText.body(model: "kokoro", voice: String(repeating: "x", count: 8_192), input: "Hello", speed: 1))
    }

    private func wav(rate: Int, frames: Int = 100, channels: Int = 1, bits: Int = 16) -> Data {
        var result = Data()
        func tag(_ text: String) { result.append(contentsOf: text.utf8) }
        func u16(_ value: Int) { result.append(UInt8(value & 255)); result.append(UInt8((value >> 8) & 255)) }
        func u32(_ value: Int) { u16(value & 65_535); u16((value >> 16) & 65_535) }
        tag("RIFF"); u32(36 + frames * 2); tag("WAVE")
        tag("fmt "); u32(16); u16(1); u16(channels); u32(rate); u32(rate * 2); u16(2); u16(bits)
        tag("data"); u32(frames * 2); result.append(Data(repeating: 0, count: frames * 2))
        return result
    }

    func testBothProviderRatesAndCompletePCM16Wav() throws {
        XCTAssertEqual(try SpeechWav.sampleRate(wav(rate: 22_050)), 22_050)
        XCTAssertEqual(try SpeechWav.sampleRate(wav(rate: 24_000)), 24_000)
        XCTAssertThrowsError(try SpeechWav.sampleRate(wav(rate: 24_000).dropLast()))
        XCTAssertThrowsError(try SpeechWav.sampleRate(wav(rate: 24_000, channels: 2)))
        XCTAssertThrowsError(try SpeechWav.sampleRate(wav(rate: 24_000, bits: 8)))
        XCTAssertThrowsError(try SpeechWav.sampleRate(wav(rate: 24_000, frames: 0)))
        XCTAssertThrowsError(try SpeechWav.sampleRate(wav(rate: 48_001)))
    }

    func testLookaheadIsOrderedAndReservesSpaceForAnUnknownResponse() throws {
        let clip = wav(rate: 24_000, frames: 24_000 * 90)
        XCTAssertEqual(try SpeechWav.duration(clip), 90)
        var buffer = SpeechLookaheadBuffer()
        XCTAssertTrue(buffer.canRequest)
        try buffer.append(index: 0, data: clip)
        XCTAssertTrue(buffer.canRequest)
        try buffer.append(index: 1, data: clip)
        XCTAssertEqual(buffer.seconds, 180)
        XCTAssertFalse(buffer.canRequest)
        XCTAssertThrowsError(try buffer.append(index: 2, data: clip))
        XCTAssertEqual(buffer.count, 2)
        XCTAssertEqual(buffer.popFirst()?.index, 0)
        XCTAssertTrue(buffer.canRequest)
        XCTAssertEqual(buffer.popFirst()?.index, 1)
        XCTAssertEqual(buffer.seconds, 0)
        XCTAssertEqual(buffer.byteCount, 0)
    }

    func testLookaheadCapsTinyClipsAndRejectsInvalidAudio() throws {
        var buffer = SpeechLookaheadBuffer()
        let tiny = wav(rate: 22_050, frames: 1)
        for index in 0..<SpeechLookaheadBuffer.maxClips { try buffer.append(index: index, data: tiny) }
        XCTAssertFalse(buffer.canRequest)
        buffer = SpeechLookaheadBuffer()
        XCTAssertTrue(buffer.canRequest)
        XCTAssertThrowsError(try buffer.append(index: 0, data: Data(tiny.dropLast())))
        XCTAssertEqual(buffer.count, 0)
    }

    func testRejectsOversizeAndOverlongAudio() {
        XCTAssertThrowsError(try SpeechWav.sampleRate(Data(repeating: 0, count: SpeechWav.maxBytes + 1)))
        XCTAssertThrowsError(try SpeechWav.sampleRate(wav(rate: 24_000, frames: 24_000 * 90 + 1)))
        XCTAssertThrowsError(try SpeechWav.sampleRate(Data("RIFF".utf8)))
    }
}
