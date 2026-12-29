import Foundation

func check(_ condition: @autoclosure () -> Bool, _ message: String) {
    guard condition() else { fatalError(message) }
}

func wav(rate: Int = 24_000, frames: Int, paddingBytes: Int = 0) -> Data {
    var result = Data()
    func tag(_ text: String) { result.append(contentsOf: text.utf8) }
    func u16(_ value: Int) { result.append(UInt8(value & 255)); result.append(UInt8((value >> 8) & 255)) }
    func u32(_ value: Int) { u16(value & 65_535); u16((value >> 16) & 65_535) }
    tag("RIFF"); u32(36 + frames * 2 + (paddingBytes > 0 ? 8 + paddingBytes : 0)); tag("WAVE")
    tag("fmt "); u32(16); u16(1); u16(1); u32(rate); u32(rate * 2); u16(2); u16(16)
    tag("data"); u32(frames * 2); result.append(Data(repeating: 0, count: frames * 2))
    if paddingBytes > 0 { tag("JUNK"); u32(paddingBytes); result.append(Data(repeating: 0, count: paddingBytes)) }
    return result
}

func checks() throws {
    let short = wav(frames: 24_000 * 30)
    let long = wav(frames: 24_000 * 90)
    let tiny = wav(frames: 1)
    check(tryDuration(short) == 30, "Duration uses actual PCM frames")
    check(tryDuration(wav(rate: 22_050, frames: 22_050 * 30)) == 30, "Piper uses its actual rate")

    var queue = SpeechLookaheadBuffer()
    check(queue.canRequest, "Empty queue admits a request")
    try queue.append(index: 0, data: long)
    check(queue.canRequest, "90 seconds leaves room for one worst-case clip")
    try queue.append(index: 1, data: long)
    check(queue.seconds == 180 && !queue.canRequest, "Paused buffering must stop at three minutes")
    do { try queue.append(index: 2, data: tiny); fatalError("Must reject overflow") } catch is SpeechFailure {}
    check(queue.count == 2 && queue.seconds == 180, "Rejection must not mutate the queue")
    check(queue.popFirst()?.index == 0, "Playback receives the first clip")
    check(queue.canRequest && queue.seconds == 90, "Playback consumption frees capacity")
    check(queue.popFirst()?.index == 1, "Playback keeps synthesis order")
    check(queue.count == 0 && queue.seconds == 0 && queue.byteCount == 0, "Consumption releases all queued bytes")

    // Simulate a fast producer while playback is paused. Reserve 90 seconds before each unknown response.
    var produced = 0
    while queue.canRequest {
        try queue.append(index: produced, data: short); produced += 1
    }
    check(produced == 4 && queue.seconds == 120, "Stop conservatively before an unknown response could exceed 180 seconds")
    for index in 0..<produced { check(queue.popFirst()?.index == index, "Sequence must remain FIFO") }

    for index in 0..<SpeechLookaheadBuffer.maxClips { try queue.append(index: index, data: tiny) }
    check(!queue.canRequest, "Tiny sentences also have an item bound")
    queue = SpeechLookaheadBuffer()
    check(queue.count == 0 && queue.canRequest, "Stop/navigation/replacement can discard all lookahead")

    let padded = wav(frames: 1, paddingBytes: 6_000_000)
    try queue.append(index: 0, data: padded)
    try queue.append(index: 1, data: padded)
    check(!queue.canRequest && queue.seconds < 1, "Metadata-heavy WAVs must obey the byte reservation, not just duration")
    do { try queue.append(index: 2, data: padded); fatalError("Must reject byte overflow") } catch is SpeechFailure {}

    queue = SpeechLookaheadBuffer()
    do { try queue.append(index: 0, data: Data(long.dropLast())); fatalError("Must reject truncated audio") } catch is SpeechFailure {}
    check(queue.count == 0, "Invalid WAVs never enter the queue")

    let sentences = [String(repeating: "👩🏽‍💻\"\\\n", count: 160), "Next sentence."]
    let clips = try SpeechText.clips(sentences: sentences, model: "kokoro", voice: "af_heart", speed: 1)
    for index in sentences.indices {
        check(clips.filter { $0.sentence == index }.map(\.text).joined() == sentences[index], "Splitting preserves text and sentence navigation")
    }
    for clip in clips {
        let body = try SpeechText.body(model: "kokoro", voice: "af_heart", input: clip.text, speed: 1)
        check(body.count <= 8_192 && clip.text.unicodeScalars.count <= 500, "Every lookahead request obeys provider limits")
    }
}

func tryDuration(_ data: Data) -> Double { try! SpeechWav.duration(data) }
try checks()
print("Speech checks passed: actual WAV duration, ordered lookahead, three-minute reservation, byte/item limits, reset, invalid audio and Unicode segmentation. Native playback/network cancellation still needs macOS acceptance.")
