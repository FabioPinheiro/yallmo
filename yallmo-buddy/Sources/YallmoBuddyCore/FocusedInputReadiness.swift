/// Bounded accessibility warm-up. Never retries text delivery: a failed delivery may already have typed text.
/// The caller checks permission/destination ownership and rejects secure fields in its probe.
@MainActor
public enum FocusedInputReadiness {
    public static func waitUntilReady(
        attempts: Int = 16,
        validateDestination: () throws -> Void,
        probe: () throws -> Bool,
        prepareAccessibility: () -> Void,
        pause: () async throws -> Void = { try await Task.sleep(nanoseconds: 200_000_000) }
    ) async throws -> Bool {
        precondition(attempts > 0)
        for attempt in 0..<attempts {
            try Task.checkCancellation()
            try validateDestination()
            if try probe() {
                // A destination can change while a synchronous accessibility request is in flight.
                try validateDestination()
                return true
            }
            guard attempt + 1 < attempts else { return false }
            if attempt == 0 { prepareAccessibility() }
            try await pause()
        }
        return false
    }
}
