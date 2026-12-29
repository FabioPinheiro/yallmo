import AppKit
import AVFoundation
import ApplicationServices
import Combine
import YallmoBuddyCore

@MainActor
final class AppModel: ObservableObject {
    enum Phase: String { case idle = "Ready to dictate", testing = "Testing connection", connecting = "Connecting", recording = "Recording", finishing = "Finishing", waitingForRelease = "Release Fn to type", inserting = "Typing" }
    @Published var phase: Phase = .idle
    @Published var endpoint = UserDefaults.standard.string(forKey: "endpoint") ?? "ws://localhost:6006/stream"
    @Published var language = UserDefaults.standard.string(forKey: "language") ?? "en"
    @Published var token = TokenStore.load()
    @Published var autoType = UserDefaults.standard.object(forKey: "autoType") as? Bool ?? true {
        didSet { UserDefaults.standard.set(autoType, forKey: "autoType") }
    }
    @Published var copyToClipboard = UserDefaults.standard.bool(forKey: "copyToClipboard") {
        didSet { UserDefaults.standard.set(copyToClipboard, forKey: "copyToClipboard") }
    }
    @Published var saveHistory = UserDefaults.standard.bool(forKey: "saveHistory")
    @Published var history: [HistoryEntry] = []
    @Published var selectedID: UUID?
    @Published var preview = ""
    @Published var engineStatus = "Not checked"
    @Published var engineModel = ""
    @Published var notice = "Hold Fn/Globe in another app to record; release it to finish and type."
    @Published var microphoneAllowed = false
    @Published var typingAllowed = false
    @Published var shortcutAvailable = false
    @Published var inputMonitoringAllowed = false
    @Published var elapsed: Double = 0
    @Published var destination = "the focused application"
    @Published var diagnostics: [String] = []

    private let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 10; config.timeoutIntervalForResource = 60
        config.urlCache = nil
        return URLSession(configuration: config)
    }()
    let teacher = ReadAloudTeacher()
    private let selectionShortcut = SelectionShortcut()
    private lazy var teacherPanel = TeacherPanel(teacher: teacher)
    private var activeTraining = false
    private let shortcut = FnHoldShortcut()
    private var fnOperation: UUID?
    private var activationObserver: NSObjectProtocol?
    private var lastExternalApp: NSRunningApplication?
    private var target: NSRunningApplication?
    private var socket: URLSessionWebSocketTask?
    private var capture: MicrophoneCapture?
    private var sender: Task<Void, Never>?
    private var receiver: Task<Void, Never>?
    private var watchdog: Task<Void, Never>?
    private var autoStop: Task<Void, Never>?
    private var operation: UUID?
    private var transcript = Transcript()
    private var activeLanguage = "en"
    private var activeAutoType = true
    private var activeCopyToClipboard = false
    private var finishSent = false
    private var historyReadable = true
    var busy: Bool { phase != .idle }
    var selected: HistoryEntry? { history.first { $0.id == selectedID } }

    init() {
        selectionShortcut.onPressed = { [weak self] in self?.speakSelection() }
        teacher.onShortcutChanged = { [weak self] in self?.installSelectionShortcut() }
        teacher.onRead = { [weak self] in self?.teacherPanel.show() }
        installSelectionShortcut()
        shortcut.onPressed = { [weak self] in self?.fnPressed() }
        shortcut.onReleased = { [weak self] in self?.fnReleased() }
        shortcut.onInterrupted = { [weak self] in self?.fnInterrupted() }
        shortcut.onAvailabilityChanged = { [weak self] available in self?.shortcutAvailable = available }
        refreshPermissions()
        remember(NSWorkspace.shared.frontmostApplication)
        activationObserver = NSWorkspace.shared.notificationCenter.addObserver(
            forName: NSWorkspace.didActivateApplicationNotification, object: nil, queue: .main
        ) { [weak self] notification in
            let app = notification.userInfo?[NSWorkspace.applicationUserInfoKey] as? NSRunningApplication
            Task { @MainActor in self?.remember(app) }
        }
        if !shortcutAvailable { notice = "Enable Input Monitoring to use hold-Fn dictation. The Record button still works without it." }
        if saveHistory { loadHistory() }
    }
    private func remember(_ app: NSRunningApplication?) {
        if let app, app.processIdentifier != ProcessInfo.processInfo.processIdentifier { lastExternalApp = app }
    }
    private func destinationApp() -> NSRunningApplication? {
        let front = NSWorkspace.shared.frontmostApplication
        if let front, front.processIdentifier != ProcessInfo.processInfo.processIdentifier { return front }
        return lastExternalApp.flatMap { $0.isTerminated ? nil : $0 }
    }
    func refreshPermissions() {
        microphoneAllowed = AVCaptureDevice.authorizationStatus(for: .audio) == .authorized
        typingAllowed = AXIsProcessTrusted()
        inputMonitoringAllowed = CGPreflightListenEventAccess()
        shortcutAvailable = shortcut.install()
    }
    func requestMicrophone() {
        Task { _ = await AVCaptureDevice.requestAccess(for: .audio); refreshPermissions() }
    }
    func requestTyping() { KeyboardInserter.requestAccess(); refreshPermissions() }
    func requestInputMonitoring() {
        _ = CGRequestListenEventAccess()
        if !CGPreflightListenEventAccess(), let settings = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_ListenEvent") {
            NSWorkspace.shared.open(settings)
        }
        refreshPermissions()
        notice = "Allow this app in Input Monitoring. If macOS asks, quit and reopen it. Set the Fn/Globe key action to Do Nothing in Keyboard settings."
    }
    private func fnPressed() {
        guard !busy else { return }
        refreshPermissions()
        guard inputMonitoringAllowed, shortcutAvailable else { return }
        start()
        fnOperation = operation
    }
    private func fnReleased() {
        guard let id = fnOperation else { return }
        fnOperation = nil
        guard operation == id else { return }
        if phase == .connecting {
            cancel()
            notice = "Fn released before the microphone was ready. Setup cancelled; nothing was typed."
        } else if phase == .recording { stop() }
        else if phase == .waitingForRelease {
            target = destinationApp(); destination = target?.localizedName ?? "no destination"
        }
    }
    private func fnInterrupted() {
        guard let id = fnOperation else { return }
        fnOperation = nil
        guard operation == id else { return }
        cancel()
        notice = "Fn listening was interrupted or another key was pressed. Recording cancelled; nothing was typed."
    }
    func log(_ value: String) {
        diagnostics.insert("\(Date().formatted(date: .omitted, time: .standard))  \(value)", at: 0)
        diagnostics = Array(diagnostics.prefix(30))
    }
    func saveSettings() {
        do {
            _ = try EngineEndpoint.parse(endpoint)
            guard token.isEmpty || !token.contains(where: { $0.isWhitespace }) else {
                throw NativeFailure(message: "The authentication token cannot contain whitespace.")
            }
            try TokenStore.save(token)
            let defaults = UserDefaults.standard
            defaults.set(endpoint, forKey: "endpoint"); defaults.set(language, forKey: "language")
            defaults.set(autoType, forKey: "autoType"); defaults.set(copyToClipboard, forKey: "copyToClipboard")
            defaults.set(saveHistory, forKey: "saveHistory")
            if saveHistory { persistHistory() }
            else if FileManager.default.fileExists(atPath: historyURL.path) { try FileManager.default.removeItem(at: historyURL) }
            notice = "Settings saved. Tokens are stored in Keychain, not in history or diagnostics."
        } catch { notice = safe(error) }
    }
    private func request(_ url: URL) throws -> URLRequest {
        guard token.utf8.count <= 8_192, !token.unicodeScalars.contains(where: {
            CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0)
        }) else { throw NativeFailure(message: "The token must be at most 8 KB and cannot contain whitespace or control characters.") }
        var request = URLRequest(url: url)
        if !token.isEmpty { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        return request
    }
    private func receive(_ task: URLSessionWebSocketTask) async throws -> EngineEvent {
        let frame = try await task.receive()
        let data: Data
        switch frame {
        case .string(let string): data = Data(string.utf8)
        case .data: throw DictationError.invalidResponse
        @unknown default: throw DictationError.invalidResponse
        }
        return try EngineEvent.decode(data)
    }
    private func armTimeout(_ seconds: UInt64, id: UUID) {
        watchdog?.cancel()
        watchdog = Task { [weak self] in
            do { try await Task.sleep(nanoseconds: seconds * 1_000_000_000) } catch { return }
            guard let self, operation == id else { return }
            fail(NativeFailure(message: "The operation timed out. Check that the container is running."), id: id)
        }
    }
    func testConnection() {
        guard !busy else { return }
        let id = UUID(); operation = id; phase = .testing; engineStatus = "Checking…"
        armTimeout(15, id: id)
        receiver = Task { [weak self] in
            guard let self else { return }
            do {
                let url = try EngineEndpoint.parse(endpoint)
                // HTTP readiness alone does not establish authentication or WebSocket admission.
                let (bytes, response) = try await session.bytes(for: URLRequest(url: EngineEndpoint.readiness(url)))
                var data = Data()
                for try await byte in bytes {
                    guard data.count < 65_536, operation == id else { throw DictationError.invalidResponse }
                    data.append(byte)
                }
                struct Readiness: Decodable { let version: Int; let ready: Bool; let model: String }
                guard data.count <= 65_536, (response as? HTTPURLResponse)?.statusCode == 200,
                      let ready = try? JSONDecoder().decode(Readiness.self, from: data),
                      ready.version == 1, ready.ready, !ready.model.isEmpty else { throw DictationError.invalidResponse }
                guard operation == id else { return }
                engineModel = ready.model; log("HTTP readiness verified")
                let task = session.webSocketTask(with: try request(url)); task.maximumMessageSize = 65_536
                socket = task; task.resume()
                let selectedLanguage = language
                try await task.send(.string(try EngineEndpoint.start(language: selectedLanguage)))
                var probe = Transcript()
                try probe.accept(try await receive(task), language: selectedLanguage)
                guard probe.ready else { throw DictationError.invalidResponse }
                try await task.send(.string(#"{"type":"finish"}"#))
                while !probe.completed { try probe.accept(try await receive(task), language: selectedLanguage) }
                guard operation == id else { return }
                engineStatus = "Connected"; notice = "Ready, WebSocket admission and explicit completion verified. No microphone was used."
                log("WebSocket and empty-stream completion verified")
                cleanUp(); phase = .idle
            } catch { fail(error, id: id) }
        }
    }
    func toggle() {
        if phase == .recording { stop() }
        else if !busy { start() }
    }
    func start(training: Bool = false) {
        guard !busy else { return }
        teacher.stop()
        refreshPermissions()
        if !training && autoType && !typingAllowed { notice = "Enable Accessibility for automatic typing, or turn off Type at cursor to record to history/clipboard."; return }
        target = destinationApp(); destination = target?.localizedName ?? "no application selected"
        if !training && autoType && target == nil { notice = "Focus a destination text field in another app, then hold Fn/Globe."; return }
        let id = UUID(); operation = id; phase = .connecting; selectedID = nil
        preview = ""; transcript = Transcript(); elapsed = 0; finishSent = false
        activeTraining = training
        activeLanguage = language; activeAutoType = !training && autoType; activeCopyToClipboard = !training && copyToClipboard
        armTimeout(20, id: id)
        receiver = Task { [weak self] in
            guard let self else { return }
            do {
                guard await AVCaptureDevice.requestAccess(for: .audio) else { throw NativeFailure(message: "Microphone permission was denied. Enable it in System Settings.") }
                refreshPermissions()
                guard operation == id else { return }
                let url = try EngineEndpoint.parse(endpoint)
                let task = session.webSocketTask(with: try request(url)); task.maximumMessageSize = 65_536
                socket = task; task.resume()
                try await task.send(.string(try EngineEndpoint.start(language: activeLanguage)))
                let readyEvent = try await receive(task)
                guard operation == id else { return }
                try transcript.accept(readyEvent, language: activeLanguage)
                guard transcript.ready else { throw DictationError.invalidResponse }
                engineModel = transcript.model; engineStatus = "Connected"
                let microphone = MicrophoneCapture()
                microphone.onFailure = { [weak self] error in Task { @MainActor in self?.fail(error, id: id) } }
                capture = microphone
                let audio = try microphone.start()
                phase = .recording
                notice = activeTraining ? "Repeat the teacher text. Stop to see your transcript; nothing will be typed, copied or saved to history. Maximum 30 seconds."
                    : "Listening. Stop to finish; Cancel discards. Maximum 30 seconds."
                log("Recording started")
                armTimeout(45, id: id)
                autoStop = Task { [weak self] in
                    do { try await Task.sleep(nanoseconds: 30_000_000_000) } catch { return }
                    if self?.operation == id { self?.stop() }
                }
                sender = Task { [weak self] in
                    guard let self else { return }
                    var sent = 0
                    do {
                        for await data in audio {
                            guard operation == id, !Task.isCancelled else { return }
                            let remaining = Transcript.maxPCMBytes - sent
                            if remaining > 0 {
                                let chunk = data.prefix(remaining)
                                try await task.send(.data(Data(chunk)))
                                guard operation == id, !Task.isCancelled else { return }
                                sent += chunk.count
                                elapsed = Double(sent) / 32_000
                            }
                            if sent >= Transcript.maxPCMBytes && phase == .recording { stop() }
                        }
                        guard operation == id, !Task.isCancelled else { return }
                        finishSent = true
                        try await task.send(.string(#"{"type":"finish"}"#))
                    } catch { fail(error, id: id) }
                }
                while operation == id {
                    let event = try await receive(task)
                    guard operation == id else { return }
                    try transcript.accept(event, language: activeLanguage); preview = transcript.text
                    if transcript.completed {
                        guard finishSent else { throw DictationError.invalidResponse }
                        await complete(id: id); return
                    }
                }
            } catch { fail(error, id: id) }
        }
    }
    func stop() {
        guard phase == .recording, let id = operation else { return }
        // The destination is the user's focused app when Stop is requested, not a chat-specific draft.
        target = destinationApp(); destination = target?.localizedName ?? "no destination"
        phase = .finishing; autoStop?.cancel(); capture?.stop(); capture = nil
        armTimeout(20, id: id)
        notice = "Microphone stopped. Waiting for the engine's completed transcript…"
    }
    func cancel() {
        guard busy, phase != .inserting else { return }
        cleanUp(); phase = .idle; preview = ""
        notice = "Cancelled. Nothing was typed or added to history."; log("Operation cancelled")
    }
    private func complete(id: UUID) async {
        guard operation == id else { return }
        // At the 30-second limit inference may finish while Fn is still held. Do not type until release.
        if fnOperation == id && shortcut.isHeld {
            phase = .waitingForRelease
            closeTransport()
            armTimeout(60, id: id)
            notice = "Recording reached its limit. Release Fn to type the completed transcript, or Cancel to discard."
            while operation == id && fnOperation == id && shortcut.isHeld {
                do { try await Task.sleep(nanoseconds: 50_000_000) } catch { return }
            }
            guard operation == id, !Task.isCancelled else { return }
        }
        if activeTraining {
            let text = transcript.finalText
            cleanUp(cancelReceive: false); phase = .idle; preview = ""
            teacher.practiceTranscript = text
            notice = text.isEmpty ? "No practice speech was recognized. Try again."
                : "Practice complete. Compare your transcript with the teacher text. Nothing was typed, copied or saved to history."
            return
        }
        let text = transcript.finalText; let duration = elapsed; let selectedLanguage = activeLanguage
        let shouldType = activeAutoType; let shouldCopy = activeCopyToClipboard; let destinationApp = target
        // End all recognition ownership before keyboard insertion or user interaction.
        cleanUp(cancelReceive: false); phase = .inserting
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            phase = .idle; notice = "No speech was recognized. Nothing was typed."; return
        }
        // Copy before attempting insertion: an AX/focus failure must not prevent clipboard-only recovery.
        let clipboardNotice = automaticClipboardNotice(text, enabled: shouldCopy)
        var entry = HistoryEntry(text: text, language: selectedLanguage, duration: duration, outcome: "Recognized")
        if shouldType, let destinationApp {
            do {
                try await KeyboardInserter.insert(text, into: destinationApp, diagnostic: log)
                entry.outcome = "Keyboard events sent"
                notice = "Text input sent to \(destinationApp.localizedName ?? "the destination"). No Enter/Send key was pressed."
            } catch {
                entry.outcome = "Not fully typed — review before retrying"; notice = safe(error)
                log("Typing failed: \(safe(error))")
            }
        } else { notice = "Transcript saved to history. Automatic typing is off or no destination was available." }
        history.insert(entry, at: 0); trimHistory(); selectedID = entry.id; persistHistory(); phase = .idle
        notice += clipboardNotice
        log("Recognition completed")
    }
    private func fail(_ error: Error, id: UUID) {
        guard operation == id else { return }
        if !activeTraining && phase != .testing && !transcript.text.isEmpty {
            history.insert(HistoryEntry(text: transcript.text, language: activeLanguage, duration: elapsed,
                outcome: transcript.completed ? "Recognized — manual recovery only" : "Incomplete — manual recovery only"), at: 0)
            trimHistory(); persistHistory()
        }
        notice = safe(error)
        if case DictationError.engine("Busy") = error { engineStatus = "Busy" }
        else { engineStatus = "Check connection" }
        log("Operation failed; no automatic retry")
        cleanUp(); phase = .idle
    }
    private func closeTransport() {
        capture?.stop(flush: false); capture = nil
        sender?.cancel(); sender = nil
        socket?.cancel(with: .goingAway, reason: nil); socket = nil
    }
    private func cleanUp(cancelReceive: Bool = true) {
        operation = nil; fnOperation = nil; activeTraining = false
        watchdog?.cancel(); watchdog = nil; autoStop?.cancel(); autoStop = nil
        closeTransport()
        if cancelReceive { receiver?.cancel() }
        receiver = nil
    }
    private func safe(_ error: Error) -> String {
        if let known = error as? DictationError { return known.localizedDescription }
        if let known = error as? NativeFailure { return known.localizedDescription }
        return "Connection or recording failed. Check the container, endpoint and microphone. No automatic retry was made."
    }
    func copy(_ entry: HistoryEntry) {
        notice = TranscriptClipboard.copy(entry.text, enabled: true) == true
            ? "Transcript copied." : "Could not copy the transcript. Try Copy again."
    }
    private func automaticClipboardNotice(_ text: String, enabled: Bool) -> String {
        guard let copied = TranscriptClipboard.copy(text, enabled: enabled) else { return "" }
        log(copied ? "Transcript copied to clipboard" : "Clipboard write failed")
        return copied ? " Transcript copied to clipboard."
            : " Could not copy to clipboard; use the transcript's Copy button to retry."
    }
    func typeAgain(_ entry: HistoryEntry) {
        guard !busy else { return }
        guard !entry.outcome.hasPrefix("Incomplete"), !entry.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            notice = "Only a complete, nonempty transcript can be typed again."; return
        }
        let clipboardNotice = automaticClipboardNotice(entry.text, enabled: copyToClipboard)
        guard let app = destinationApp() else {
            notice = "Focus a destination application first." + clipboardNotice; return
        }
        phase = .inserting
        Task {
            do {
                try await KeyboardInserter.insert(entry.text, into: app, diagnostic: log)
                notice = "Keyboard events sent. Verify the destination before retrying."
            } catch {
                notice = safe(error); log("Typing failed: \(safe(error))")
            }
            notice += clipboardNotice
            phase = .idle
        }
    }
    private func installSelectionShortcut() {
        if !selectionShortcut.install(key: teacher.shortcutKey) {
            teacher.report("Could not register ⌥⌘\(teacher.shortcutKey). Choose another shortcut in Settings; Speak Selection in the menu still works.")
        }
    }
    func speakSelection() {
        teacherPanel.show()
        guard !busy else { teacher.report("Finish or cancel recording before reading text."); return }
        teacher.stop()
        do { teacher.read(try SelectionReader.read(from: destinationApp())) }
        catch { teacher.report(error.localizedDescription) }
    }
    func readClipboard() {
        guard !busy else { return }
        teacherPanel.show()
        teacher.stop()
        guard let value = NSPasteboard.general.string(forType: .string) else {
            teacher.report("No plain text is available on the clipboard."); return
        }
        teacher.read(value)
    }
    func recordPractice() {
        guard !busy else { return }
        guard !teacher.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            teacher.report("Select or enter teacher text before recording practice."); return
        }
        teacher.practiceTranscript = ""
        start(training: true)
    }
    var practicing: Bool { busy && activeTraining }
    func clearHistory() { history.removeAll(); selectedID = nil; historyReadable = true; persistHistory() }
    private var historyURL: URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("YallmoBuddy", isDirectory: true).appendingPathComponent("history.json")
    }
    private func trimHistory() {
        history = Array(history.prefix(100))
        while history.reduce(0, { $0 + $1.text.utf8.count }) > 1_500_000 { history.removeLast() }
    }
    private func loadHistory() {
        guard FileManager.default.fileExists(atPath: historyURL.path) else { return }
        do {
            let values = try historyURL.resourceValues(forKeys: [.fileSizeKey])
            guard (values.fileSize ?? Int.max) <= 2_000_000 else { throw DictationError.invalidResponse }
            let decoder = JSONDecoder(); decoder.dateDecodingStrategy = .iso8601
            history = try decoder.decode([HistoryEntry].self, from: Data(contentsOf: historyURL)); trimHistory()
        } catch { historyReadable = false; notice = "Saved history could not be read and was left untouched. Clear history explicitly before saving new entries." }
    }
    private func persistHistory() {
        guard saveHistory, historyReadable else { return }
        do {
            try FileManager.default.createDirectory(at: historyURL.deletingLastPathComponent(), withIntermediateDirectories: true,
                attributes: [.posixPermissions: 0o700])
            let encoder = JSONEncoder(); encoder.dateEncodingStrategy = .iso8601
            try encoder.encode(history).write(to: historyURL, options: .atomic)
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: historyURL.path)
        } catch { notice = "Transcript is available in this session, but local history could not be saved." }
    }
}
