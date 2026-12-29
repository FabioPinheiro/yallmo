import Foundation

public struct SpeechFailure: Error, LocalizedError {
    public let message: String
    public init(_ message: String) { self.message = message }
    public var errorDescription: String? { message }
}

public struct LocalVoice: Decodable, Identifiable, Equatable {
    public let model: String
    public let id: String
    public let name: String
    public let language: String
}

/// The standalone client targets exactly one local service; it never falls back to another engine.
public enum SpeechEndpoint {
    public static func parse(_ text: String) throws -> URL {
        guard let parts = URLComponents(string: text), let host = parts.host,
              parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil,
              parts.path.isEmpty || parts.path == "/",
              parts.scheme == "https" || (parts.scheme == "http" && ["localhost", "127.0.0.1", "::1", "[::1]"].contains(host)),
              let url = parts.url else {
            throw SpeechFailure("Use an http:// loopback or https:// service URL without a path, credentials or query.")
        }
        return url
    }

    public static func models(_ data: Data) throws -> [String] {
        struct Model: Decodable { let id: String }
        struct Reply: Decodable { let data: [Model] }
        let ids = try JSONDecoder().decode(Reply.self, from: data).data.map(\.id)
        guard ids.count == 1, ["piper", "kokoro"].contains(ids[0]) else {
            throw SpeechFailure("Expected one installed Piper or Kokoro model.")
        }
        return ids
    }

    public static func voices(_ data: Data, model: String) throws -> [LocalVoice] {
        struct Reply: Decodable { let data: [LocalVoice] }
        let voices = try JSONDecoder().decode(Reply.self, from: data).data
        guard !voices.isEmpty, voices.allSatisfy({ $0.model == model && !$0.id.isEmpty }),
              Set(voices.map(\.id)).count == voices.count else {
            throw SpeechFailure("The service returned invalid or missing voices.")
        }
        return voices
    }
}

public struct SpeechClip: Equatable {
    public let sentence: Int
    public let text: String
}

public enum SpeechText {
    public static func body(model: String, voice: String, input: String, speed: Double) throws -> Data {
        struct Body: Encodable {
            let model: String; let voice: String; let input: String; let speed: Double
            let input_type = "text"; let response_format = "wav"
        }
        guard ["piper", "kokoro"].contains(model), !voice.isEmpty,
              speed.isFinite, (0.5...2).contains(speed), !input.isEmpty, input.unicodeScalars.count <= 500 else {
            throw SpeechFailure("Choose an installed voice, speed 0.5–2×, and 1–500 code points per clip.")
        }
        let data = try JSONEncoder().encode(Body(model: model, voice: voice, input: input, speed: speed))
        guard data.count <= 8_192 else { throw SpeechFailure("The encoded speech request exceeds 8192 bytes.") }
        return data
    }

    /// Sentence strings come from the platform's linguistic tokenizer. Splitting never drops Unicode scalars.
    public static func clips(sentences: [String], model: String, voice: String, speed: Double) throws -> [SpeechClip] {
        var result: [SpeechClip] = []
        for (index, sentence) in sentences.enumerated() {
            var pending = ""
            for scalar in sentence.unicodeScalars {
                var next = pending; next.unicodeScalars.append(scalar)
                if (try? body(model: model, voice: voice, input: next, speed: speed)) == nil {
                    guard !pending.isEmpty else { throw SpeechFailure("Cannot encode this speech request.") }
                    result.append(SpeechClip(sentence: index, text: pending)); pending = ""
                }
                pending.unicodeScalars.append(scalar)
            }
            if !pending.isEmpty { result.append(SpeechClip(sentence: index, text: pending)) }
        }
        return result
    }
}

/// Validate complete RIFF chunks before handing untrusted audio to AVAudioPlayer.
public enum SpeechWav {
    public static let maxSeconds = 90.0
    public static let maxBytes = 90 * 48_000 * 2 + 65_536
    public static func sampleRate(_ data: Data) throws -> Int { try metadata(data).sampleRate }
    public static func duration(_ data: Data) throws -> Double { try metadata(data).duration }

    private static func metadata(_ data: Data) throws -> (sampleRate: Int, duration: Double) {
        func invalid() -> SpeechFailure { SpeechFailure("The service returned incomplete or unsupported WAV audio.") }
        guard data.count >= 12, data.count <= maxBytes else { throw invalid() }
        let bytes = [UInt8](data)
        func u16(_ i: Int) -> Int { Int(bytes[i]) | Int(bytes[i + 1]) << 8 }
        func u32(_ i: Int) -> Int { u16(i) | u16(i + 2) << 16 }
        func tag(_ i: Int, _ text: String) -> Bool { Array(bytes[i..<i + 4]) == Array(text.utf8) }
        guard tag(0, "RIFF"),
              u32(4) == bytes.count - 8, tag(8, "WAVE") else { throw invalid() }
        var offset = 12; var rate = 0; var frames = 0
        while offset < bytes.count {
            guard bytes.count - offset >= 8 else { throw invalid() }
            let size = u32(offset + 4); let start = offset + 8
            guard size <= bytes.count - start else { throw invalid() }
            if tag(offset, "fmt ") {
                guard rate == 0, size >= 16, u16(start) == 1, u16(start + 2) == 1 else { throw invalid() }
                rate = u32(start + 4)
                guard (1...48_000).contains(rate), u32(start + 8) == rate * 2,
                      u16(start + 12) == 2, u16(start + 14) == 16 else { throw invalid() }
            } else if tag(offset, "data") {
                guard rate > 0, frames == 0, size > 0, size % 2 == 0 else { throw invalid() }
                frames = size / 2
                guard frames <= rate * 90 else { throw invalid() }
            }
            offset = start + size + size % 2
        }
        guard offset == bytes.count, frames > 0 else { throw invalid() }
        return (rate, Double(frames) / Double(rate))
    }
}
