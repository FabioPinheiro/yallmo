import AppKit

@MainActor
enum TranscriptClipboard {
    /// nil means disabled: do not even clear the clipboard. A true/false result reports the attempted write.
    /// Intentionally leave the transcript available for manual paste; there is no timed restoration or Cmd-V.
    static func copy(_ text: String, enabled: Bool, to pasteboard: NSPasteboard? = nil) -> Bool? {
        guard enabled else { return nil }
        let destination = pasteboard ?? .general
        destination.clearContents()
        return destination.setString(text, forType: .string)
    }
}
