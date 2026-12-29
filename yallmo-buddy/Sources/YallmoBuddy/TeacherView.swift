import SwiftUI
import AppKit
import ApplicationServices

struct TeacherWorkspace: View {
    @ObservedObject var model: AppModel
    @ObservedObject var teacher: ReadAloudTeacher

    var body: some View {
        GroupBox("Read-aloud Teacher · Listen → Repeat") {
            VStack(alignment: .leading, spacing: 12) {
                Text("Select text in another app and press ⌥⌘\(teacher.shortcutKey). Heart is Kokoro’s af_heart voice. You can also enter text here or read a transcript.")
                    .font(.caption).foregroundStyle(.secondary)
                TextEditor(text: $teacher.text)
                    .font(.body).frame(minHeight: 90, maxHeight: 160)
                    .accessibilityLabel("Teacher practice text")
                    .disabled(model.busy || teacher.active)
                HStack {
                    Button("Speak Selection") { model.speakSelection() }
                    Button("Read clipboard") { model.readClipboard() }
                        .help("Explicitly read the current clipboard as practice text. Does not change the clipboard.")
                    Button { teacher.read(teacher.text) } label: { Label("Read aloud", systemImage: "speaker.wave.2") }
                        .disabled(teacher.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }.disabled(model.busy)
                if !model.typingAllowed {
                    Button("Open Accessibility settings") {
                        model.requestTyping()
                        if let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility") {
                            NSWorkspace.shared.open(url)
                        }
                    }
                }
                TeacherPlaybackControls(teacher: teacher)
                Text(teacher.status).font(.callout).foregroundStyle(.secondary).textSelection(.enabled)
                Divider()
                HStack {
                    Button {
                        if model.practicing && model.phase == .recording { model.stop() }
                        else { model.recordPractice() }
                    } label: {
                        Label(model.practicing && model.phase == .recording ? "Stop practice" : "Record practice", systemImage: "mic")
                    }.buttonStyle(.borderedProminent)
                        .disabled((model.busy && !(model.practicing && model.phase == .recording)) || teacher.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    if model.practicing { Button("Cancel practice", role: .cancel) { model.cancel() } }
                    Text("Stops the teacher before recording. No typing, clipboard changes or saved history.")
                        .font(.caption).foregroundStyle(.secondary)
                }
                if model.practicing {
                    Text(model.preview.isEmpty ? "Repeat the text above…" : model.preview)
                        .foregroundStyle(.secondary).textSelection(.enabled)
                }
                if !teacher.practiceTranscript.isEmpty {
                    Text("Your practice transcript").font(.caption.bold())
                    Text(teacher.practiceTranscript).textSelection(.enabled)
                    Text("Compare the wording with the teacher text. This is speech recognition, not a pronunciation score or model training.")
                        .font(.caption).foregroundStyle(.secondary)
                }
            }.padding(10)
        }
    }
}

struct TeacherPlaybackControls: View {
    @ObservedObject var teacher: ReadAloudTeacher
    var body: some View {
        HStack {
            Button { teacher.navigate(-1) } label: { Label("Previous", systemImage: "backward.end") }
            Button { teacher.togglePause() } label: { Label(teacher.paused ? "Resume" : "Pause", systemImage: teacher.paused ? "play" : "pause") }
            Button { teacher.navigate(1) } label: { Label("Next", systemImage: "forward.end") }
                .disabled(teacher.sentence >= teacher.sentenceCount)
            Button { teacher.stop() } label: { Label("Stop", systemImage: "stop") }
        }.disabled(!teacher.active)
    }
}

struct TeacherMenu: View {
    @ObservedObject var model: AppModel
    @ObservedObject var teacher: ReadAloudTeacher
    var body: some View {
        Button("Speak Selection · ⌥⌘\(teacher.shortcutKey)") { model.speakSelection() }.disabled(model.busy)
        Button("Read clipboard") { model.readClipboard() }.disabled(model.busy)
        if teacher.active {
            Button(teacher.paused ? "Resume reading" : "Pause reading") { teacher.togglePause() }
            Button("Stop reading") { teacher.stop() }
        }
    }
}

struct TeacherSettings: View {
    @ObservedObject var teacher: ReadAloudTeacher
    var body: some View {
        Section("Read-aloud Teacher · Local TTS") {
            TextField("Speech service URL", text: $teacher.endpoint).textFieldStyle(.roundedBorder)
            Text("Default: Kokoro at http://127.0.0.1:6017. Piper can use port 6016. No Yallmo server or recognition token is used. Remote services require HTTPS.")
                .font(.caption).foregroundStyle(.secondary)
            Button("Discover voices") { teacher.discoverVoices() }.disabled(teacher.loading)
            if !teacher.voices.isEmpty {
                Picker("Voice (\(teacher.model))", selection: $teacher.voice) {
                    if !teacher.voices.contains(where: { $0.id == teacher.voice }) {
                        Text("Choose an installed voice").tag(teacher.voice)
                    }
                    ForEach(teacher.voices) { voice in Text("\(voice.name) · \(voice.id)").tag(voice.id) }
                }
            }
            HStack {
                Text("Speed \(String(format: "%.2f", teacher.speed))×")
                Slider(value: $teacher.speed, in: 0.5...2, step: 0.05).accessibilityLabel("Speech speed")
            }
            Picker("Speak Selection shortcut", selection: $teacher.shortcutKey) {
                Text("⌥⌘R").tag("R")
                Text("⌥⌘T").tag("T")
                Text("⌥⌘S").tag("S")
            }
            Button("Test Voice") { teacher.testVoice() }.disabled(teacher.loading)
            if teacher.active { Button("Stop voice test") { teacher.stop() } }
            Text(teacher.status).font(.caption).foregroundStyle(.secondary)
            Text("Speech settings save automatically. Endpoint changes clear model and voice choices. Selection and practice text stay in memory only. Read clipboard is always explicit; Fn remains dictation.")
                .font(.caption).foregroundStyle(.secondary)
        }
    }
}

/// A nonactivating player keeps the source application's selection and keyboard focus intact.
@MainActor
final class TeacherPanel {
    private let panel: NSPanel
    init(teacher: ReadAloudTeacher) {
        panel = NSPanel(contentRect: NSRect(x: 0, y: 0, width: 460, height: 170),
                        styleMask: [.titled, .closable, .nonactivatingPanel], backing: .buffered, defer: false)
        panel.title = "YallmoBuddy · Teacher"
        panel.level = .floating; panel.hidesOnDeactivate = false; panel.isReleasedWhenClosed = false
        panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        panel.contentView = NSHostingView(rootView: FloatingTeacherPlayer(teacher: teacher))
        panel.center()
    }
    func show() { panel.orderFrontRegardless() }
}

private struct FloatingTeacherPlayer: View {
    @ObservedObject var teacher: ReadAloudTeacher
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(teacher.status).font(.callout).lineLimit(3)
            TeacherPlaybackControls(teacher: teacher)
            if !AXIsProcessTrusted() {
                Button("Open Accessibility settings") {
                    if let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility") {
                        NSWorkspace.shared.open(url)
                    }
                }
            }
        }.padding(16).frame(width: 460, height: 170, alignment: .leading)
    }
}
