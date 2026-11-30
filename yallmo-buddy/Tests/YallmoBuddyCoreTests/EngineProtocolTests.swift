import XCTest
@testable import YallmoBuddyCore

final class EngineProtocolTests: XCTestCase {
    private let id = "e47a0767-d6ba-4d61-9eee-de93aee9656f"
    private func event(_ value: String) throws -> EngineEvent { try .decode(Data(value.utf8)) }
    private func ready() throws -> Transcript {
        var result = Transcript()
        try result.accept(event(#"{"type":"ready","version":1,"model":"test","language":"en","format":"pcm16le-mono-16000","maxChunkBytes":6400,"maxRecordingBytes":960000}"#), language: "en")
        return result
    }
    func testReplacementAndExplicitCompletion() throws {
        var text = try ready()
        try text.accept(event("{\"type\":\"partial\",\"sequence\":1,\"segmentId\":\"\(id)\",\"text\":\"old\"}"), language: "en")
        try text.accept(event("{\"type\":\"partial\",\"sequence\":2,\"segmentId\":\"\(id)\",\"text\":\"revised\"}"), language: "en")
        XCTAssertEqual(text.text, "revised")
        try text.accept(event("{\"type\":\"final\",\"sequence\":3,\"segmentId\":\"\(id)\",\"text\":\"finished\"}"), language: "en")
        XCTAssertFalse(text.completed)
        try text.accept(event(#"{"type":"completed","sequence":4}"#), language: "en")
        XCTAssertEqual(text.finalText, "finished"); XCTAssertTrue(text.completed)
    }
    func testDuplicateAndUnfinalizedCompletionAreRejected() throws {
        var text = try ready()
        let partial = try event("{\"type\":\"partial\",\"sequence\":1,\"segmentId\":\"\(id)\",\"text\":\"preview\"}")
        try text.accept(partial, language: "en")
        XCTAssertThrowsError(try text.accept(partial, language: "en"))
        XCTAssertThrowsError(try text.accept(event(#"{"type":"completed","sequence":2}"#), language: "en"))
    }
    func testEndpointIsLoopbackOrEncryptedAndNeverCarriesCredentials() throws {
        let url = try EngineEndpoint.parse("ws://localhost:6006/stream")
        XCTAssertEqual(EngineEndpoint.readiness(url).absoluteString, "http://localhost:6006/ready")
        for invalid in ["ws://remote.example/stream", "ws://localhost:6006/stream?token=private", "wss://user:secret@host/stream", "wss://host/other"] {
            XCTAssertThrowsError(try EngineEndpoint.parse(invalid))
        }
    }
    func testEngineErrorHasSafeMessage() throws {
        var text = Transcript()
        XCTAssertThrowsError(try text.accept(event(#"{"type":"error","code":"Busy"}"#), language: "en")) { error in
            XCTAssertTrue(error.localizedDescription.contains("busy"))
        }
    }
}
