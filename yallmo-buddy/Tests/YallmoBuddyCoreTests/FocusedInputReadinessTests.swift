import XCTest
@testable import YallmoBuddyCore

@MainActor
final class FocusedInputReadinessTests: XCTestCase {
    enum Failure: Error { case focusChanged, secureField }

    func testLazyAccessibilityIsPreparedOnceAndRetried() async throws {
        var probes = 0
        var preparations = 0
        var pauses = 0
        let ready = try await FocusedInputReadiness.waitUntilReady(
            validateDestination: {},
            probe: { probes += 1; return probes == 3 },
            prepareAccessibility: { preparations += 1 },
            pause: { pauses += 1 }
        )
        XCTAssertTrue(ready)
        XCTAssertEqual(probes, 3)
        XCTAssertEqual(preparations, 1)
        XCTAssertEqual(pauses, 2)
    }

    func testReadinessRetriesAreBounded() async throws {
        var probes = 0
        var pauses = 0
        let ready = try await FocusedInputReadiness.waitUntilReady(
            attempts: 4, validateDestination: {},
            probe: { probes += 1; return false },
            prepareAccessibility: {}, pause: { pauses += 1 }
        )
        XCTAssertFalse(ready)
        XCTAssertEqual(probes, 4)
        XCTAssertEqual(pauses, 3)
    }

    func testFocusLossDuringWarmupStopsProbing() async throws {
        var valid = true
        var probes = 0
        do {
            _ = try await FocusedInputReadiness.waitUntilReady(
                validateDestination: { if !valid { throw Failure.focusChanged } },
                probe: { probes += 1; return false }, prepareAccessibility: {},
                pause: { valid = false }
            )
            XCTFail("Focus loss must abort readiness")
        } catch Failure.focusChanged {
            XCTAssertEqual(probes, 1)
        }
    }

    func testFocusLossDuringSuccessfulProbeIsRejected() async throws {
        var valid = true
        do {
            _ = try await FocusedInputReadiness.waitUntilReady(
                validateDestination: { if !valid { throw Failure.focusChanged } },
                probe: { valid = false; return true }, prepareAccessibility: {}, pause: {}
            )
            XCTFail("Do not accept an AX result if the destination changed during the query")
        } catch Failure.focusChanged {}
    }

    func testSecureFieldIsNotRetried() async throws {
        var preparations = 0
        var pauses = 0
        do {
            _ = try await FocusedInputReadiness.waitUntilReady(
                validateDestination: {}, probe: { throw Failure.secureField },
                prepareAccessibility: { preparations += 1 }, pause: { pauses += 1 }
            )
            XCTFail("A secure field must abort readiness")
        } catch Failure.secureField {
            XCTAssertEqual(preparations, 0)
            XCTAssertEqual(pauses, 0)
        }
    }

    func testCancellationStopsRetries() async throws {
        var probes = 0
        do {
            _ = try await FocusedInputReadiness.waitUntilReady(
                validateDestination: {}, probe: { probes += 1; return false },
                prepareAccessibility: {}, pause: { throw CancellationError() }
            )
            XCTFail("Cancellation must propagate")
        } catch is CancellationError {
            XCTAssertEqual(probes, 1)
        }
    }
}
