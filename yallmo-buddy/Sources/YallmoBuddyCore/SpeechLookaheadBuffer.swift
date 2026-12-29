import Foundation

/// Pending audio only: the currently playing clip is removed from this buffer.
/// Reserve the provider's worst-case response before each request, so even a paused player
/// cannot exceed three minutes of queued audio. Byte and item caps also bound tiny/metadata-heavy clips.
public struct SpeechLookaheadBuffer {
    public struct Item {
        public let index: Int
        public let data: Data
        public let duration: Double
    }

    public static let maxSeconds = 180.0
    public static let maxBytes = SpeechWav.maxBytes * 2
    public static let maxClips = 128
    public private(set) var seconds = 0.0
    public private(set) var byteCount = 0
    public private(set) var count = 0
    private var items: [Item] = []

    public init() {}

    /// The caller must allow only one synthesis request in flight.
    public var canRequest: Bool {
        seconds + SpeechWav.maxSeconds <= Self.maxSeconds &&
        byteCount + SpeechWav.maxBytes <= Self.maxBytes && count < Self.maxClips
    }

    public mutating func append(index: Int, data: Data) throws {
        let duration = try SpeechWav.duration(data)
        guard seconds + duration <= Self.maxSeconds, byteCount + data.count <= Self.maxBytes,
              count < Self.maxClips else { throw SpeechFailure("The speech lookahead buffer is full.") }
        items.append(Item(index: index, data: data, duration: duration))
        seconds += duration; byteCount += data.count; count = items.count
    }

    public mutating func popFirst() -> Item? {
        guard !items.isEmpty else { return nil }
        let item = items.removeFirst()
        seconds = max(0, seconds - item.duration); byteCount -= item.data.count; count = items.count
        if items.isEmpty { seconds = 0 }
        return item
    }
}
