// Standard-library-only checks: no XCTest or macOS frameworks required.
var checks = 0
func expect(_ condition: @autoclosure () -> Bool, _ description: String) {
    precondition(condition(), description)
    checks += 1
}
var gesture = PushToTalkGesture()
expect(gesture.fnChanged(down: true) == .arm, "Fn down arms the hold")
expect(gesture.fnChanged(down: true) == .none, "Duplicate down does not retrigger")
expect(gesture.delayElapsed() == .start, "Holding starts exactly once")
expect(gesture.delayElapsed() == .none, "Repeated timers do not start again")
expect(gesture.fnChanged(down: false) == .finish, "Release finishes the active hold")
expect(!gesture.isHeld, "Release resets held state")
expect(gesture.fnChanged(down: false) == .none, "Duplicate release is ignored")

expect(gesture.fnChanged(down: true) == .arm, "Next hold can arm")
expect(gesture.fnChanged(down: false) == .disarm, "Quick tap cancels the pending start")
expect(gesture.delayElapsed() == .none, "No late microphone start after a quick release")
expect(gesture.fnChanged(down: true, otherModifiers: true) == .none, "Fn+modifier never starts")
expect(gesture.delayElapsed() == .none, "Modifier chord has no delayed start")
expect(gesture.fnChanged(down: false) == .none, "Modifier chord does not finish a recording")

expect(gesture.fnChanged(down: true) == .arm, "Arm before another key")
expect(gesture.anotherKey() == .disarm, "Fn+key cancels pending start")
expect(gesture.delayElapsed() == .none, "Cancelled chord cannot start later")
expect(gesture.fnChanged(down: false) == .none, "Cancelled chord never finalizes")
expect(gesture.fnChanged(down: true) == .arm, "Arm active interruption check")
expect(gesture.delayElapsed() == .start, "Start active interruption check")
expect(gesture.anotherKey() == .interrupt, "Another key interrupts active dictation")
expect(gesture.fnChanged(down: false) == .none, "Interrupted hold never auto-finishes")

expect(gesture.anotherKey() == .none, "Ordinary typing while idle is ignored")
expect(gesture.fnChanged(down: true) == .arm, "Arm listener loss check")
expect(gesture.delayElapsed() == .start, "Start listener loss check")
expect(gesture.interrupted() == .interrupt, "Listener loss cancels active dictation")
expect(!gesture.isHeld, "Listener loss clears state")
expect(gesture.fnChanged(down: false) == .none, "Lost listener does not paste on release")
expect(gesture.fnChanged(down: true) == .arm, "Arm pending listener loss")
expect(gesture.interrupted() == .disarm, "Listener loss cancels a pending start")
expect(gesture.delayElapsed() == .none, "Interrupted timer never starts capture")
print("\(checks) Fn gesture checks passed.")
