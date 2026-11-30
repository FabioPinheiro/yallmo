/// Fn-only gesture state, independent of macOS event APIs and recognition/network lifetimes.
/// A short dwell distinguishes a deliberate hold from a tap or Fn+key keyboard shortcut.
public struct PushToTalkGesture {
    public enum Effect: Equatable { case none, arm, disarm, start, finish, interrupt }
    private enum State: Equatable { case idle, pending, active, blocked }
    private var state: State = .idle
    public init() {}
    public var isHeld: Bool { state != .idle }

    public mutating func fnChanged(down: Bool, otherModifiers: Bool = false) -> Effect {
        if !down {
            let previous = state; state = .idle
            switch previous {
            case .pending: return .disarm
            case .active: return .finish
            case .idle, .blocked: return .none
            }
        }
        if otherModifiers { return block() }
        guard state == .idle else { return .none }
        state = .pending; return .arm
    }
    public mutating func delayElapsed() -> Effect {
        guard state == .pending else { return .none }
        state = .active; return .start
    }
    public mutating func anotherKey() -> Effect {
        guard state != .idle else { return .none }
        return block()
    }
    public mutating func interrupted() -> Effect {
        let previous = state; state = .idle
        if previous == .active { return .interrupt }
        return previous == .pending ? .disarm : .none
    }
    private mutating func block() -> Effect {
        let previous = state; state = .blocked
        if previous == .active { return .interrupt }
        return previous == .pending ? .disarm : .none
    }
}
