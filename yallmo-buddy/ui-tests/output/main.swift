#if canImport(AppKit)
import AppKit
#endif

// No XCTest dependency. The focus checks also run on Linux with a Swift toolchain.
@main
struct OutputChecks {
    enum Failure: Error { case focusChanged, secureField }

    @MainActor
    static func main() async throws {
        var checks = 0
        func expect(_ condition: @autoclosure () -> Bool, _ description: String) {
            precondition(condition(), description)
            checks += 1
        }

        var probes = 0
        var preparations = 0
        var pauses = 0
        var validations = 0
        var ready = try await FocusedInputReadiness.waitUntilReady(
            validateDestination: { validations += 1 },
            probe: { probes += 1; return true },
            prepareAccessibility: { preparations += 1 },
            pause: { pauses += 1 }
        )
        expect(ready && probes == 1, "A ready app needs only one probe")
        expect(preparations == 0 && pauses == 0, "Do not enable extra AX modes for an already accessible app")
        expect(validations == 2, "Validate destination before and after a successful AX query")

        probes = 0; preparations = 0; pauses = 0
        ready = try await FocusedInputReadiness.waitUntilReady(
            validateDestination: {},
            probe: { probes += 1; return probes == 3 },
            prepareAccessibility: { preparations += 1 },
            pause: { pauses += 1 }
        )
        expect(ready && probes == 3, "Lazy Chromium accessibility can become ready on a later probe")
        expect(preparations == 1 && pauses == 2, "Warm up once, then allow asynchronous tree initialization")

        probes = 0; preparations = 0; pauses = 0
        ready = try await FocusedInputReadiness.waitUntilReady(
            attempts: 4,
            validateDestination: {},
            probe: { probes += 1; return false },
            prepareAccessibility: { preparations += 1 },
            pause: { pauses += 1 }
        )
        expect(!ready && probes == 4, "Missing focused input exhausts a bounded retry budget")
        expect(preparations == 1 && pauses == 3, "Do not wait again after the final failed probe")

        preparations = 0; pauses = 0
        ready = try await FocusedInputReadiness.waitUntilReady(
            attempts: 1, validateDestination: {}, probe: { false },
            prepareAccessibility: { preparations += 1 }, pause: { pauses += 1 }
        )
        expect(!ready && preparations == 0 && pauses == 0, "A single failed attempt performs no unused warm-up")

        var destinationValid = true
        probes = 0
        do {
            _ = try await FocusedInputReadiness.waitUntilReady(
                validateDestination: { if !destinationValid { throw Failure.focusChanged } },
                probe: { probes += 1; return false },
                prepareAccessibility: {},
                pause: { destinationValid = false }
            )
            preconditionFailure("Focus loss must throw")
        } catch Failure.focusChanged {
            expect(probes == 1, "Do not probe or deliver to a destination after the user switches apps")
        }

        destinationValid = true
        do {
            _ = try await FocusedInputReadiness.waitUntilReady(
                validateDestination: { if !destinationValid { throw Failure.focusChanged } },
                probe: { destinationValid = false; return true },
                prepareAccessibility: {}, pause: {}
            )
            preconditionFailure("Focus loss during an AX query must throw")
        } catch Failure.focusChanged {
            expect(true, "Reject success if focus changed during the AX query")
        }

        preparations = 0; pauses = 0
        do {
            _ = try await FocusedInputReadiness.waitUntilReady(
                validateDestination: {}, probe: { throw Failure.secureField },
                prepareAccessibility: { preparations += 1 }, pause: { pauses += 1 }
            )
            preconditionFailure("A secure field must throw")
        } catch Failure.secureField {
            expect(preparations == 0 && pauses == 0, "Do not retry or bypass a secure-field rejection")
        }

        probes = 0
        do {
            _ = try await FocusedInputReadiness.waitUntilReady(
                validateDestination: {}, probe: { probes += 1; return false },
                prepareAccessibility: {}, pause: { throw CancellationError() }
            )
            preconditionFailure("Cancellation must propagate")
        } catch is CancellationError {
            expect(probes == 1, "Cancelled waiting never performs another probe")
        }

        probes = 0
        let cancelled = Task { @MainActor in
            try await FocusedInputReadiness.waitUntilReady(
                validateDestination: {}, probe: { probes += 1; return true },
                prepareAccessibility: {}, pause: {}
            )
        }
        cancelled.cancel()
        do {
            _ = try await cancelled.value
            preconditionFailure("An already cancelled task must throw")
        } catch is CancellationError {
            expect(probes == 0, "An already cancelled task never touches the destination")
        }

        #if canImport(AppKit)
        // Never use the operator's general clipboard in tests.
        let board = NSPasteboard.withUniqueName()
        defer { board.releaseGlobally() }
        let customType = NSPasteboard.PasteboardType("fmgp.yallmo.buddy.test-marker")
        board.declareTypes([.string, customType], owner: nil)
        expect(board.setString("previous clipboard", forType: .string), "Seed previous clipboard text")
        expect(board.setString("previous non-text data", forType: customType), "Seed an additional clipboard type")
        let before = board.changeCount
        let disabled = TranscriptClipboard.copy("must not be copied", enabled: false, to: board)
        expect(disabled == nil, "Clipboard output is skipped when disabled")
        expect(board.changeCount == before, "Disabled output must not even clear the pasteboard")
        expect(board.string(forType: .string) == "previous clipboard", "Disabled output preserves previous text")
        expect(board.string(forType: customType) == "previous non-text data", "Disabled output preserves all clipboard types")

        let transcript = "Olá 👋\nsecond line\tend"
        let copied = TranscriptClipboard.copy(transcript, enabled: true, to: board)
        expect(copied == true, "Enabled output reports a successful native pasteboard write")
        expect(board.string(forType: .string) == transcript, "Copy exact Unicode text, including newlines and tabs")
        expect(board.string(forType: customType) == nil, "Enabled output intentionally replaces old clipboard contents")
        _ = TranscriptClipboard.copy("later transcript", enabled: false, to: board)
        expect(board.string(forType: .string) == transcript, "Turning copying off does not erase previously copied text")
        #else
        print("Native clipboard checks skipped: AppKit requires macOS.")
        #endif
        print("\(checks) output checks passed.")
    }
}
