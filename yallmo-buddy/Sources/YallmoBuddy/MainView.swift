import SwiftUI
import AppKit
import Combine
import YallmoBuddyCore

// Keep transient state owned by this view without depending on the SDK's State macro plugin.
private final class MainViewState: ObservableObject {
    @Published var clearConfirmation = false
    @Published var search = ""
}

struct MainView: View {
    @ObservedObject var model: AppModel
    @StateObject private var viewState = MainViewState()
    var body: some View {
        NavigationSplitView {
            VStack(alignment: .leading, spacing: 12) {
                Label("YallmoBuddy", systemImage: "waveform").font(.title3.bold()).padding(.horizontal)
                Button { model.selectedID = nil } label: { Label("Live workspace", systemImage: "mic") }
                    .buttonStyle(.bordered).padding(.horizontal)
                List(selection: $model.selectedID) {
                    Section("Transcripts · \(model.history.count)") {
                        ForEach(model.history.filter { viewState.search.isEmpty || $0.text.localizedCaseInsensitiveContains(viewState.search) || $0.language.localizedCaseInsensitiveContains(viewState.search) }) { item in
                            VStack(alignment: .leading, spacing: 6) {
                                Text(item.text).lineLimit(2).font(.body)
                                HStack {
                                    Text(item.date.formatted(date: .omitted, time: .shortened))
                                    Spacer()
                                    Text(item.language.uppercased())
                                }.font(.caption).foregroundStyle(.secondary)
                            }.padding(.vertical, 6).tag(item.id)
                        }
                    }
                }.searchable(text: $viewState.search, prompt: "Search transcripts")
                if model.history.isEmpty { Text("Completed transcripts appear here.").font(.caption).foregroundStyle(.secondary).padding() }
                HStack {
                    Label(model.saveHistory ? "Saved on this Mac" : "Session-only history", systemImage: model.saveHistory ? "internaldrive" : "lock")
                    Spacer()
                    Button(role: .destructive) { viewState.clearConfirmation = true } label: { Image(systemName: "trash") }
                        .disabled(model.history.isEmpty || model.busy).help("Clear transcript history")
                }.font(.caption).foregroundStyle(.secondary).padding()
                Text(AppVersion.displayLabel)
                    .font(.caption2).foregroundStyle(.secondary).textSelection(.enabled)
                    .padding(.horizontal).padding(.bottom, 12)
            }.padding(.top, 18).navigationSplitViewColumnWidth(min: 220, ideal: 260, max: 320)
        } detail: {
            ScrollView {
                VStack(alignment: .leading, spacing: 22) {
                    HStack {
                        VStack(alignment: .leading, spacing: 5) {
                            Text(model.selected == nil ? "Your voice, at the cursor." : "Transcript").font(.largeTitle.bold())
                            Text("Local recognition · No automatic Enter or Send").foregroundStyle(.secondary)
                        }
                        Spacer()
                        SettingsLink { Image(systemName: "gearshape").font(.title3) }.help("Settings")
                    }
                    HStack(spacing: 12) {
                        Circle().fill(model.engineStatus == "Connected" ? Color.green : Color.secondary).frame(width: 8, height: 8)
                        Text(model.engineStatus).font(.callout.bold())
                        Text(model.engineModel.isEmpty ? model.endpoint : model.engineModel)
                            .font(.caption.monospaced()).foregroundStyle(.secondary).lineLimit(1).truncationMode(.middle)
                        Spacer()
                        Button("Test connection") { model.testConnection() }.disabled(model.busy)
                    }.padding(14).background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 12))

                    GroupBox("Output") {
                        VStack(alignment: .leading, spacing: 10) {
                            Toggle("Type at cursor", isOn: $model.autoType)
                            Toggle("Copy completed text to clipboard", isOn: $model.copyToClipboard)
                            Text("Choose either or both. Clipboard copying replaces its current contents and keeps the transcript available for manual paste. Changes are saved automatically.")
                                .font(.caption).foregroundStyle(.secondary)
                        }.padding(8)
                    }.disabled(model.busy)
                    Label(model.notice, systemImage: "info.circle")
                        .font(.callout).foregroundStyle(.secondary).textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)

                    TeacherWorkspace(model: model, teacher: model.teacher)
                    if let item = model.selected {
                        GroupBox {
                            VStack(alignment: .leading, spacing: 18) {
                                HStack {
                                    Text(item.date.formatted()).foregroundStyle(.secondary)
                                    Spacer()
                                    Text("\(item.language.uppercased()) · \(String(format: "%.1f", item.duration))s").foregroundStyle(.secondary)
                                }.font(.caption)
                                Text(item.text).font(.title3).lineSpacing(7).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
                                Divider()
                                Text(item.outcome).font(.caption).foregroundStyle(.secondary)
                                HStack {
                                    Button { model.copy(item) } label: { Label("Copy", systemImage: "doc.on.doc") }
                                    Button { model.teacher.read(item.text) } label: { Label("Read aloud", systemImage: "speaker.wave.2") }
                                        .disabled(model.busy)
                                    Button { model.typeAgain(item) } label: { Label("Type again", systemImage: "keyboard") }
                                        .disabled(model.busy || !model.typingAllowed || item.outcome.hasPrefix("Incomplete"))
                                    Spacer()
                                }
                            }.padding(14)
                        }
                    } else {
                        GroupBox {
                            VStack(alignment: .leading, spacing: 18) {
                                HStack {
                                    Label(model.phase.rawValue, systemImage: model.phase == .recording ? "record.circle.fill" : "waveform")
                                        .foregroundStyle(model.phase == .recording ? Color.red : Color.primary)
                                    Spacer()
                                    Text("\(String(format: "%.1f", model.elapsed)) / 30s").font(.caption.monospaced()).foregroundStyle(.secondary)
                                }
                                Text(model.preview.isEmpty ? "Your words will appear here as you speak." : model.preview)
                                    .font(.title3).foregroundStyle(model.preview.isEmpty ? .secondary : .primary)
                                    .lineSpacing(6).textSelection(.enabled).frame(maxWidth: .infinity, minHeight: 125, alignment: .topLeading)
                                Divider()
                                HStack {
                                    Picker("Language", selection: $model.language) {
                                        Text("English").tag("en")
                                        Text("Portuguese (Portugal)").tag("pt-PT")
                                        Text("Auto").tag("auto")
                                    }.frame(maxWidth: 240).disabled(model.busy)
                                    Spacer()
                                    if model.busy && model.phase != .inserting {
                                        Button("Cancel", role: .cancel) { model.cancel() }
                                    }
                                    Button(model.phase == .recording ? (model.autoType ? "Stop & type" : "Stop") : "Record") { model.toggle() }
                                        .buttonStyle(.borderedProminent).tint(model.phase == .recording ? .red : .accentColor)
                                        .disabled(model.busy && model.phase != .recording)
                                }
                                Text(model.autoType ? "Destination: \(model.destination). Hold Fn/Globe while speaking in your focused text field; release to type." : (model.copyToClipboard ? "Automatic typing is off. Completed recordings go to history and the clipboard." : "Automatic typing is off. Recordings stay in history."))
                                    .font(.caption).foregroundStyle(.secondary)
                            }.padding(14)
                        }
                    }
                    GroupBox("Permissions") {
                        VStack(spacing: 12) {
                            PermissionRow(title: "Microphone", granted: model.microphoneAllowed, action: model.requestMicrophone)
                            Divider()
                            PermissionRow(title: "Accessibility", granted: model.typingAllowed, action: model.requestTyping)
                            Divider()
                            PermissionRow(title: "Input Monitoring (Fn key)", granted: model.inputMonitoringAllowed, action: model.requestInputMonitoring)
                        }.padding(10)
                    }
                    if !model.shortcutAvailable {
                        Label("Fn listening unavailable. Allow Input Monitoring, then reopen the app if requested. Record/Stop buttons still work.", systemImage: "exclamationmark.triangle")
                            .font(.caption).foregroundStyle(.orange)
                    }
                    DisclosureGroup("Connection & typing diagnostics · no audio, transcripts or tokens") {
                        VStack(alignment: .leading, spacing: 8) {
                            if model.diagnostics.isEmpty { Text("No checks yet. Test connection does not capture the microphone.") }
                            ForEach(Array(model.diagnostics.enumerated()), id: \.offset) { _, line in Text(line).font(.caption.monospaced()) }
                        }.foregroundStyle(.secondary).frame(maxWidth: .infinity, alignment: .leading).padding(.top, 8)
                    }
                }.padding(30)
            }
        }
        .frame(minWidth: 880, minHeight: 600)
        .confirmationDialog("Clear all transcript history?", isPresented: $viewState.clearConfirmation) {
            Button("Clear history", role: .destructive) { model.clearHistory() }
        } message: { Text("This removes this app's saved history too. It does not change your clipboard or text already entered into other apps.") }
    }
}

private struct PermissionRow: View {
    let title: String
    let granted: Bool
    let action: () -> Void
    var body: some View {
        HStack {
            Image(systemName: granted ? "checkmark.circle.fill" : "circle.dashed").foregroundStyle(granted ? Color.green : Color.secondary)
            VStack(alignment: .leading) { Text(title).font(.callout.bold()); Text(granted ? "Allowed" : "Needs permission").font(.caption).foregroundStyle(.secondary) }
            Spacer()
            if !granted { Button("Allow", action: action) }
        }.frame(maxWidth: .infinity)
    }
}

struct PreferencesView: View {
    @ObservedObject var model: AppModel
    var body: some View {
        Form {
            Section("Recognition engine") {
                TextField("WebSocket endpoint", text: $model.endpoint).textFieldStyle(.roundedBorder)
                SecureField("Optional authentication token", text: $model.token).textFieldStyle(.roundedBorder)
                Text("Plain ws:// is restricted to loopback. Use wss:// for another machine. Tokens are saved in Keychain.")
                    .font(.caption).foregroundStyle(.secondary)
                Button("Test HTTP + WebSocket") { model.testConnection() }
            }
            TeacherSettings(teacher: model.teacher)
            Section("Fn / Globe shortcut") {
                Text("Hold Fn to record; release to finish and type. A quick tap is ignored. Use an Apple keyboard or one that exposes the macOS Fn key.")
                Text("In System Settings → Keyboard, set ‘Press Fn/🌐 key to’ to ‘Do Nothing’. Disable or change Apple's double-Fn Dictation shortcut and any other dictation app using Fn.")
                    .font(.caption).foregroundStyle(.secondary)
                Text("Fn uses a listen-only event listener with Input Monitoring access. It does not store typed keys or suppress system events. Fn+another key cancels dictation so ordinary Fn shortcuts are not turned into transcripts.")
                    .font(.caption).foregroundStyle(.secondary)
                Button("Enable / recheck Fn listening") { model.requestInputMonitoring() }
            }
            Section("Typing & privacy") {
                Toggle("Type completed text automatically", isOn: $model.autoType)
                Toggle("Copy completed text to clipboard", isOn: $model.copyToClipboard)
                Text("Typing and clipboard copying are independent and saved automatically. Clipboard copying is off by default. When on, completed transcripts and Type again replace the clipboard—even if typing fails. Other apps and clipboard managers may read the text. Turning it off does not erase text already copied.")
                    .font(.caption).foregroundStyle(.secondary)
                Toggle("Save transcript history on this Mac", isOn: $model.saveHistory)
                Text("History saving is off by default. No audio is saved. Turning saving off removes this app's saved history; current-session transcripts remain available.")
                    .font(.caption).foregroundStyle(.secondary)
                Text("Typing uses native Unicode keyboard events, not automatic paste. Some applications may not accept them. Verify the destination before retrying. With clipboard copying off, only the explicit Copy button changes the clipboard.")
                    .font(.caption).foregroundStyle(.secondary)
            }
            Section {
                Button("Save settings") { model.saveSettings() }.buttonStyle(.borderedProminent)
                Text(model.notice).font(.caption).foregroundStyle(.secondary)
            }
        }.formStyle(.grouped).disabled(model.busy)
    }
}
