import Foundation

public enum DictationError: Error, LocalizedError {
    case invalidEndpoint, invalidResponse, incomplete, overflow
    case engine(String)
    public var errorDescription: String? {
        switch self {
        case .invalidEndpoint: return "Use ws://localhost:6006/stream, or a trusted wss:// endpoint. No URL credentials or query parameters."
        case .invalidResponse: return "The engine returned an invalid or out-of-order response."
        case .incomplete: return "The engine disconnected before confirming completion. Nothing was typed."
        case .overflow: return "Audio could not be forwarded fast enough. Recording cancelled instead of dropping samples."
        case .engine(let code):
            switch code {
            case "Busy": return "The engine is busy with another recording."
            case "Authentication": return "The engine rejected the authentication token."
            case "InvalidConfig": return "The engine does not accept these recording settings."
            case "Timeout": return "The engine timed out."
            case "Limit": return "The engine recording limit was reached."
            default: return "Recognition failed. Check the engine and try a new recording."
            }
        }
    }
}

public enum EngineEndpoint {
    public static func parse(_ value: String) throws -> URL {
        guard let parts = URLComponents(string: value.trimmingCharacters(in: .whitespacesAndNewlines)),
              let scheme = parts.scheme, ["ws", "wss"].contains(scheme),
              let host = parts.host, !host.isEmpty,
              parts.path == "/stream", parts.user == nil, parts.password == nil,
              parts.query == nil, parts.fragment == nil,
              parts.port.map({ (1...65535).contains($0) }) ?? true,
              scheme == "wss" || ["localhost", "127.0.0.1", "[::1]", "::1"].contains(host),
              let url = parts.url else { throw DictationError.invalidEndpoint }
        return url
    }
    public static func readiness(_ stream: URL) -> URL {
        var parts = URLComponents(url: stream, resolvingAgainstBaseURL: false)!
        parts.scheme = parts.scheme == "wss" ? "https" : "http"
        parts.path = "/ready"
        return parts.url!
    }
    public static func start(language: String) throws -> String {
        struct Config: Encodable { let language: String; let format = "pcm16le-mono-16000" }
        struct Start: Encodable { let type = "start"; let version = 1; let config: Config }
        return String(decoding: try JSONEncoder().encode(Start(config: Config(language: language))), as: UTF8.self)
    }
}

public struct EngineEvent: Decodable {
    public let type: String
    public let version: Int?
    public let model: String?
    public let language: String?
    public let format: String?
    public let maxChunkBytes: Int?
    public let maxRecordingBytes: Int?
    public let segmentId: String?
    public let sequence: Int?
    public let text: String?
    public let code: String?
    public static func decode(_ data: Data) throws -> EngineEvent {
        guard data.count <= 65_536 else { throw DictationError.invalidResponse }
        do { return try JSONDecoder().decode(Self.self, from: data) }
        catch { throw DictationError.invalidResponse }
    }
}

/// Mirrors the existing engine's segment replacement/completion semantics. No transport, history or insertion effects.
public struct Transcript {
    public static let maxPCMBytes = 960_000
    public static let maxChunkBytes = 6_400
    public private(set) var model = ""
    public private(set) var partial = ""
    public private(set) var finals: [String] = []
    public private(set) var ready = false
    public private(set) var completed = false
    private var sequence = 0
    private var active: UUID?
    private var finalized: Set<UUID> = []
    public init() {}
    public var text: String { (finals + [partial]).filter { !$0.isEmpty }.joined(separator: " ") }
    public var finalText: String { finals.filter { !$0.isEmpty }.joined(separator: " ") }

    public mutating func accept(_ event: EngineEvent, language: String) throws {
        guard !completed else { throw DictationError.invalidResponse }
        if event.type == "error" { throw DictationError.engine(event.code ?? "Inference") }
        if event.type == "ready" {
            guard !ready, event.version == 1, event.language == language,
                  event.format == "pcm16le-mono-16000", event.maxChunkBytes == Self.maxChunkBytes,
                  event.maxRecordingBytes == Self.maxPCMBytes, let name = event.model,
                  !name.isEmpty, name.count <= 256 else { throw DictationError.invalidResponse }
            ready = true; model = name
            return
        }
        guard ready, let next = event.sequence, next > sequence else { throw DictationError.invalidResponse }
        if event.type == "completed" {
            guard active == nil else { throw DictationError.invalidResponse }
            sequence = next; completed = true; return
        }
        guard ["partial", "final"].contains(event.type), let raw = event.segmentId,
              let id = UUID(uuidString: raw), id.uuidString.lowercased() == raw,
              let value = event.text, value.utf8.count <= 32_768,
              text.utf8.count + value.utf8.count <= 131_072,
              !finalized.contains(id), active == nil || active == id else { throw DictationError.invalidResponse }
        sequence = next
        if event.type == "partial" { active = id; partial = value }
        else { finalized.insert(id); finals.append(value); active = nil; partial = "" }
    }
}

public struct HistoryEntry: Identifiable, Codable {
    public let id: UUID
    public let date: Date
    public let text: String
    public let language: String
    public let duration: Double
    public var outcome: String
    public init(text: String, language: String, duration: Double, outcome: String) {
        id = UUID(); date = Date(); self.text = text; self.language = language
        self.duration = duration; self.outcome = outcome
    }
}
