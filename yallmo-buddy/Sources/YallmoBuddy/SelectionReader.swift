import AppKit
import ApplicationServices
import Carbon.HIToolbox
import YallmoBuddyCore

/// Reads only the explicit selection, never AXValue, document contents or the clipboard.
enum SelectionReader {
    static func read(from app: NSRunningApplication?) throws -> String {
        guard AXIsProcessTrusted() else {
            throw SpeechFailure("Allow Accessibility in Permissions to read selected text, then try again.")
        }
        guard let app, app.processIdentifier != ProcessInfo.processInfo.processIdentifier else {
            throw SpeechFailure("Select text in another app first, or enter practice text below.")
        }
        let application = AXUIElementCreateApplication(app.processIdentifier)
        AXUIElementSetMessagingTimeout(application, 0.5)
        var focused: CFTypeRef?
        guard AXUIElementCopyAttributeValue(application, kAXFocusedUIElementAttribute as CFString, &focused) == .success,
              let focused, CFGetTypeID(focused) == AXUIElementGetTypeID() else {
            throw SpeechFailure("Cannot access the focused control. Select text in the source app and try again, or use Read clipboard explicitly.")
        }
        let element = focused as! AXUIElement
        AXUIElementSetMessagingTimeout(element, 0.5)
        var selected: CFTypeRef?
        guard AXUIElementCopyAttributeValue(element, kAXSelectedTextAttribute as CFString, &selected) == .success,
              let text = selected as? String, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw SpeechFailure("This app exposes no selected text. Select text first, or use Read clipboard explicitly. The clipboard was not read.")
        }
        guard text.unicodeScalars.count <= 50_000 else { throw SpeechFailure("Select at most 50,000 code points at a time.") }
        return text
    }
}

/// Registers only the chosen Command–Option chord; Fn remains exclusively dictation.
final class SelectionShortcut {
    private var hotKey: EventHotKeyRef?
    private var handler: EventHandlerRef?
    var onPressed: (() -> Void)?

    func install(key: String) -> Bool {
        if let hotKey { UnregisterEventHotKey(hotKey); self.hotKey = nil }
        let codes = ["R": kVK_ANSI_R, "T": kVK_ANSI_T, "S": kVK_ANSI_S]
        guard let code = codes[key] else { return false }
        if handler == nil {
            var kind = EventTypeSpec(eventClass: OSType(kEventClassKeyboard), eventKind: UInt32(kEventHotKeyPressed))
            let result = InstallEventHandler(GetApplicationEventTarget(), { _, event, context in
                guard let event, let context else { return OSStatus(eventNotHandledErr) }
                var id = EventHotKeyID()
                guard GetEventParameter(event, EventParamName(kEventParamDirectObject), EventParamType(typeEventHotKeyID),
                                        nil, MemoryLayout<EventHotKeyID>.size, nil, &id) == noErr,
                      id.signature == 0x59425453, id.id == 1 else { return OSStatus(eventNotHandledErr) }
                Unmanaged<SelectionShortcut>.fromOpaque(context).takeUnretainedValue().onPressed?()
                return noErr
            }, 1, &kind, Unmanaged.passUnretained(self).toOpaque(), &handler)
            guard result == noErr else { return false }
        }
        return RegisterEventHotKey(UInt32(code), UInt32(cmdKey | optionKey),
                                  EventHotKeyID(signature: 0x59425453, id: 1), GetApplicationEventTarget(), 0, &hotKey) == noErr
    }

    deinit {
        if let hotKey { UnregisterEventHotKey(hotKey) }
        if let handler { RemoveEventHandler(handler) }
    }
}
