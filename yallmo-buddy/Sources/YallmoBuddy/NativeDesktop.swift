import AppKit
import AVFoundation
import ApplicationServices
import Carbon.HIToolbox
import Security
import YallmoBuddyCore

struct NativeFailure: Error, LocalizedError {
    let message: String
    var errorDescription: String? { message }
}

enum TokenStore {
    private static let service = "fmgp.yallmo.buddy"
    static func load() -> String {
        let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service, kSecAttrAccount as String: "engine",
            kSecReturnData as String: true, kSecMatchLimit as String: kSecMatchLimitOne]
        var value: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &value) == errSecSuccess,
              let data = value as? Data else { return "" }
        return String(decoding: data, as: UTF8.self)
    }
    static func save(_ token: String) throws {
        let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service, kSecAttrAccount as String: "engine"]
        if token.isEmpty {
            let result = SecItemDelete(query as CFDictionary)
            guard result == errSecSuccess || result == errSecItemNotFound else {
                throw NativeFailure(message: "Could not remove the token from Keychain.")
            }
        } else {
            let attributes: [String: Any] = [kSecValueData as String: Data(token.utf8)]
            let result = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
            if result == errSecItemNotFound {
                var item = query; item.merge(attributes) { _, new in new }
                guard SecItemAdd(item as CFDictionary, nil) == errSecSuccess else {
                    throw NativeFailure(message: "Could not save the token in Keychain.")
                }
            } else if result != errSecSuccess { throw NativeFailure(message: "Could not update the Keychain token.") }
        }
    }
}

/// Listen-only Fn/Globe key tracking. Never suppresses system shortcuts, reads typed text, or logs key events.
/// The tap and watchdog are attached to the main run loop; callbacks into AppModel run there as well.
final class FnHoldShortcut {
    private var tap: CFMachPort?
    private var source: CFRunLoopSource?
    private var poll: DispatchSourceTimer?
    private var pending: DispatchWorkItem?
    private var pendingID: UUID?
    private var gesture = PushToTalkGesture()
    var onPressed: (() -> Void)?
    var onReleased: (() -> Void)?
    var onInterrupted: (() -> Void)?
    var onAvailabilityChanged: ((Bool) -> Void)?
    var isHeld: Bool { gesture.isHeld }
    var isInstalled: Bool { tap.map { CGEvent.tapIsEnabled(tap: $0) } ?? false }

    func install() -> Bool {
        guard CGPreflightListenEventAccess() else { uninstall(); return false }
        if let tap {
            if CGEvent.tapIsEnabled(tap: tap) { return true }
            perform(gesture.interrupted())
            CGEvent.tapEnable(tap: tap, enable: true)
            if CGEvent.tapIsEnabled(tap: tap) { return true }
            uninstall()
        }
        let mask = (CGEventMask(1) << CGEventType.flagsChanged.rawValue)
            | (CGEventMask(1) << CGEventType.keyDown.rawValue)
        guard let created = CGEvent.tapCreate(tap: .cgSessionEventTap, place: .headInsertEventTap,
            options: .listenOnly, eventsOfInterest: mask, callback: { _, type, event, context in
                guard let context else { return Unmanaged.passUnretained(event) }
                let owner = Unmanaged<FnHoldShortcut>.fromOpaque(context).takeUnretainedValue()
                owner.handle(type, event: event)
                return Unmanaged.passUnretained(event)
            }, userInfo: Unmanaged.passUnretained(self).toOpaque()),
            let runLoopSource = CFMachPortCreateRunLoopSource(kCFAllocatorDefault, created, 0) else {
                onAvailabilityChanged?(false); return false
        }
        tap = created; source = runLoopSource
        CFRunLoopAddSource(CFRunLoopGetMain(), runLoopSource, .commonModes)
        CGEvent.tapEnable(tap: created, enable: true)
        let timer = DispatchSource.makeTimerSource(queue: .main)
        timer.schedule(deadline: .now() + .milliseconds(100), repeating: .milliseconds(100))
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            guard CGPreflightListenEventAccess() else { uninstall(); return }
            if let tap, !CGEvent.tapIsEnabled(tap: tap) {
                perform(gesture.interrupted())
                CGEvent.tapEnable(tap: tap, enable: true)
                onAvailabilityChanged?(CGEvent.tapIsEnabled(tap: tap))
            }
            // A lost release event must not leave the microphone running.
            if gesture.isHeld && !CGEventSource.flagsState(.combinedSessionState).contains(.maskSecondaryFn) {
                perform(gesture.fnChanged(down: false))
            }
        }
        poll = timer; timer.resume()
        onAvailabilityChanged?(isInstalled)
        return isInstalled
    }
    private func handle(_ type: CGEventType, event: CGEvent) {
        if type == .tapDisabledByTimeout || type == .tapDisabledByUserInput {
            perform(gesture.interrupted())
            if let tap { CGEvent.tapEnable(tap: tap, enable: true) }
            onAvailabilityChanged?(isInstalled)
            return
        }
        if type == .keyDown { perform(gesture.anotherKey()); return }
        guard type == .flagsChanged else { return }
        let flags = event.flags
        let fnDown = flags.contains(.maskSecondaryFn)
        let modifiers: CGEventFlags = [.maskShift, .maskControl, .maskAlternate, .maskCommand]
        let modified = !flags.intersection(modifiers).isEmpty
        if event.getIntegerValueField(.keyboardEventKeycode) == Int64(kVK_Function) {
            perform(gesture.fnChanged(down: fnDown, otherModifiers: modified))
        } else if gesture.isHeld {
            // Only the physical Fn key can start a gesture; arrow/F-key flags cannot.
            if !fnDown { perform(gesture.fnChanged(down: false)) }
            else if modified { perform(gesture.anotherKey()) }
        }
    }
    private func perform(_ effect: PushToTalkGesture.Effect) {
        switch effect {
        case .none: break
        case .arm:
            pending?.cancel()
            let ticket = UUID(); pendingID = ticket
            let work = DispatchWorkItem { [weak self] in
                guard let self, pendingID == ticket else { return }
                guard CGEventSource.flagsState(.combinedSessionState).contains(.maskSecondaryFn) else {
                    perform(gesture.fnChanged(down: false)); return
                }
                perform(gesture.delayElapsed())
            }
            pending = work
            DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(150), execute: work)
        case .disarm:
            pending?.cancel(); pending = nil; pendingID = nil
        case .start:
            pending = nil; pendingID = nil; onPressed?()
        case .finish:
            pending?.cancel(); pending = nil; pendingID = nil; onReleased?()
        case .interrupt:
            pending?.cancel(); pending = nil; pendingID = nil; onInterrupted?()
        }
    }
    func uninstall() {
        perform(gesture.interrupted())
        pending?.cancel(); pending = nil; pendingID = nil; poll?.cancel(); poll = nil
        if let source { CFRunLoopRemoveSource(CFRunLoopGetMain(), source, .commonModes) }
        if let tap { CGEvent.tapEnable(tap: tap, enable: false); CFMachPortInvalidate(tap) }
        source = nil; tap = nil; onAvailabilityChanged?(false)
    }
    deinit {
        pending?.cancel(); poll?.cancel()
        if let source { CFRunLoopRemoveSource(CFRunLoopGetMain(), source, .commonModes) }
        if let tap { CGEvent.tapEnable(tap: tap, enable: false); CFMachPortInvalidate(tap) }
    }
}

@MainActor
enum KeyboardInserter {
    static func requestAccess() {
        let options = [kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String: true] as CFDictionary
        _ = AXIsProcessTrustedWithOptions(options)
    }
    static func insert(_ original: String, into target: NSRunningApplication,
                       diagnostic: (String) -> Void = { _ in }) async throws {
        try validatePermission(for: target)
        let current = NSWorkspace.shared.frontmostApplication
        if current?.processIdentifier == ProcessInfo.processInfo.processIdentifier {
            target.activate(options: [])
            // Activation is asynchronous. Wait for this app to yield, but never steal focus from a third app.
            for _ in 0..<20 {
                try Task.checkCancellation()
                try validatePermission(for: target)
                guard NSWorkspace.shared.frontmostApplication?.processIdentifier == ProcessInfo.processInfo.processIdentifier else { break }
                try await Task.sleep(nanoseconds: 50_000_000)
            }
        }
        try validateDestination(target)
        let application = AXUIElementCreateApplication(target.processIdentifier)
        // Bound synchronous AX calls so an unresponsive app cannot indefinitely block Buddy's main actor.
        _ = AXUIElementSetMessagingTimeout(application, 0.2)
        var lastFailure = "No focused element returned"
        func failedProbe(_ reason: String) {
            if lastFailure != reason { diagnostic("Accessibility: \(reason)") }
            lastFailure = reason
        }
        let ready = try await FocusedInputReadiness.waitUntilReady(
            validateDestination: { try validateDestination(target) },
            probe: {
                var focused: CFTypeRef?
                let result = AXUIElementCopyAttributeValue(application, kAXFocusedUIElementAttribute as CFString, &focused)
                guard result == .success else {
                    failedProbe("AXFocusedUIElement error \(result.rawValue)"); return false
                }
                guard let value = focused, CFGetTypeID(value) == AXUIElementGetTypeID() else {
                    failedProbe("AXFocusedUIElement returned no element"); return false
                }
                let element = unsafeBitCast(value, to: AXUIElement.self)
                _ = AXUIElementSetMessagingTimeout(element, 0.2)
                var subrole: CFTypeRef?
                let subroleResult = AXUIElementCopyAttributeValue(element, kAXSubroleAttribute as CFString, &subrole)
                guard (subrole as? String) != "AXSecureTextField" else {
                    diagnostic("Typing refused: secure field")
                    throw NativeFailure(message: "Typing into a detected password field is disabled.")
                }
                // Normal inputs may have no subrole. Transport/stale-element errors must not bypass the check.
                guard subroleResult == .success || subroleResult == .noValue || subroleResult == .attributeUnsupported else {
                    failedProbe("AXSubrole error \(subroleResult.rawValue)"); return false
                }
                return true
            },
            prepareAccessibility: { prepareAccessibility(application, diagnostic: diagnostic) }
        )
        guard ready else {
            diagnostic("Typing stopped: focused input unavailable after accessibility warm-up")
            throw NativeFailure(message: "Cannot verify a focused input. Transcript saved without typing. \(lastFailure).")
        }
        diagnostic("Focused input verified")
        // Text only: no Enter/Send key. Flatten newlines to avoid executing terminal input.
        var scalars = String.UnicodeScalarView()
        for scalar in original.unicodeScalars {
            if CharacterSet.newlines.contains(scalar) || scalar.value == 9 {
                scalars.append(" ".unicodeScalars.first!)
            } else if !CharacterSet.controlCharacters.contains(scalar) { scalars.append(scalar) }
        }
        let text = String(scalars)
        let units = Array(text.utf16)
        guard let source = CGEventSource(stateID: .privateState) else {
            throw NativeFailure(message: "Could not create keyboard input.")
        }
        var offset = 0
        while offset < units.count {
            try Task.checkCancellation()
            try validatePermission(for: target)
            guard NSWorkspace.shared.frontmostApplication?.processIdentifier == target.processIdentifier else {
                throw NativeFailure(message: "Focus changed during typing. Some text may already have been inserted; do not retry blindly.")
            }
            var end = min(offset + 20, units.count)
            if end < units.count && (0xD800...0xDBFF).contains(units[end - 1]) { end -= 1 }
            let chunk = Array(units[offset..<end])
            guard let down = CGEvent(keyboardEventSource: source, virtualKey: 0, keyDown: true),
                  let up = CGEvent(keyboardEventSource: source, virtualKey: 0, keyDown: false) else {
                throw NativeFailure(message: "Could not create keyboard input; some text may already have been inserted.")
            }
            chunk.withUnsafeBufferPointer { buffer in
                down.keyboardSetUnicodeString(stringLength: buffer.count, unicodeString: buffer.baseAddress!)
                up.keyboardSetUnicodeString(stringLength: buffer.count, unicodeString: buffer.baseAddress!)
            }
            down.flags = []; up.flags = []
            down.post(tap: .cghidEventTap); up.post(tap: .cghidEventTap)
            offset = end
            try await Task.sleep(nanoseconds: 8_000_000)
        }
    }
    private static func validatePermission(for target: NSRunningApplication) throws {
        guard AXIsProcessTrusted(), !target.isTerminated else {
            throw NativeFailure(message: "Typing needs Accessibility permission and a running destination application. If typing already started, review the destination before retrying.")
        }
    }
    private static func validateDestination(_ target: NSRunningApplication) throws {
        try validatePermission(for: target)
        guard NSWorkspace.shared.frontmostApplication?.processIdentifier == target.processIdentifier else {
            throw NativeFailure(message: "Focus changed. Transcript saved; use Type again when the destination is ready.")
        }
    }
    private static func prepareAccessibility(_ application: AXUIElement, diagnostic: (String) -> Void) {
        // Chromium/Electron may not build their accessibility tree until an assistive client asks for the app role.
        // Do not read AXValue or selected text: diagnostics must never contain destination contents.
        var role: CFTypeRef?
        let roleResult = AXUIElementCopyAttributeValue(application, kAXRoleAttribute as CFString, &role)
        diagnostic("Accessibility warm-up: AXRole result \(roleResult.rawValue)")
        // Electron explicitly exposes AXManualAccessibility. Some browsers expose AXEnhancedUserInterface.
        // Request support only when advertised as writable; do not toggle VoiceOver or change global settings.
        for attribute in ["AXManualAccessibility", "AXEnhancedUserInterface"] {
            var settable = DarwinBoolean(false)
            let check = AXUIElementIsAttributeSettable(application, attribute as CFString, &settable)
            guard check == .success, settable.boolValue else {
                diagnostic("Accessibility warm-up: \(attribute) not writable (check \(check.rawValue))")
                continue
            }
            let result = AXUIElementSetAttributeValue(application, attribute as CFString, kCFBooleanTrue)
            diagnostic("Accessibility warm-up: \(attribute) result \(result.rawValue)")
            if result == .success { break }
        }
    }
}

/// No network operation runs in the audio callback. A bounded AsyncStream hands PCM to one sender.
final class MicrophoneCapture {
    private let engine = AVAudioEngine()
    private let lock = NSLock()
    private var stopped = true
    private var continuation: AsyncStream<Data>.Continuation?
    private var converter: AVAudioConverter?
    private var outputFormat: AVAudioFormat?
    var onFailure: ((Error) -> Void)?

    func start() throws -> AsyncStream<Data> {
        let input = engine.inputNode.outputFormat(forBus: 0)
        guard input.sampleRate > 0, input.channelCount > 0,
              let output = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 16_000, channels: 1, interleaved: true),
              let conversion = AVAudioConverter(from: input, to: output) else {
            throw NativeFailure(message: "The microphone is unavailable or its audio format cannot be converted.")
        }
        outputFormat = output; converter = conversion; stopped = false
        var sink: AsyncStream<Data>.Continuation!
        let stream = AsyncStream<Data>(bufferingPolicy: .bufferingOldest(8)) { sink = $0 }
        continuation = sink
        engine.inputNode.installTap(onBus: 0, bufferSize: 2_048, format: input) { [weak self] buffer, _ in
            guard let self else { return }
            self.lock.lock(); defer { self.lock.unlock() }
            guard !self.stopped else { return }
            let capacity = AVAudioFrameCount(ceil(Double(buffer.frameLength) * 16_000 / input.sampleRate)) + 64
            guard let converted = AVAudioPCMBuffer(pcmFormat: output, frameCapacity: capacity) else {
                self.onFailure?(NativeFailure(message: "Microphone audio conversion failed.")); return
            }
            var supplied = false
            var error: NSError?
            let status = conversion.convert(to: converted, error: &error) { _, state in
                if supplied { state.pointee = .noDataNow; return nil }
                supplied = true; state.pointee = .haveData; return buffer
            }
            if status == .error || error != nil { self.onFailure?(NativeFailure(message: "Microphone audio conversion failed.")); return }
            self.emit(converted)
        }
        do { engine.prepare(); try engine.start() }
        catch { stop(flush: false); throw NativeFailure(message: "Could not start microphone capture. Check permission and input device.") }
        return stream
    }
    private func emit(_ buffer: AVAudioPCMBuffer) {
        guard buffer.frameLength > 0, let samples = buffer.int16ChannelData?[0] else { return }
        let data = Data(bytes: samples, count: Int(buffer.frameLength) * 2)
        for offset in stride(from: 0, to: data.count, by: Transcript.maxChunkBytes) {
            let piece = data.subdata(in: offset..<min(offset + Transcript.maxChunkBytes, data.count))
            if let result = continuation?.yield(piece), case .dropped = result { onFailure?(DictationError.overflow) }
        }
    }
    func stop(flush: Bool = true) {
        lock.lock(); let active = !stopped; stopped = true; lock.unlock()
        guard active else { return }
        engine.stop(); engine.inputNode.removeTap(onBus: 0)
        lock.lock(); defer { lock.unlock() }
        if flush, let converter, let format = outputFormat {
            for _ in 0..<4 {
                guard let output = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 2_048) else { break }
                var error: NSError?
                let result = converter.convert(to: output, error: &error) { _, state in
                    state.pointee = .endOfStream; return nil
                }
                emit(output)
                if result == .endOfStream || result == .error || output.frameLength == 0 { break }
            }
        }
        continuation?.finish(); continuation = nil
    }
}
