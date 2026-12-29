import SwiftUI
import AppKit

@main
@MainActor
struct YallmoBuddyApp: App {
    @StateObject private var model = AppModel()
    var body: some Scene {
        WindowGroup("YallmoBuddy", id: "main") {
            MainView(model: model)
                .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
                    model.refreshPermissions()
                }
        }
        .defaultSize(width: 1_020, height: 720)
        Settings { PreferencesView(model: model).frame(width: 580).padding(24) }
        MenuBarExtra {
            MenuContent(model: model)
        } label: {
            Image(systemName: model.phase == .recording ? "mic.fill" : "waveform")
                .accessibilityLabel("YallmoBuddy")
                .help("YallmoBuddy")
        }
    }
}

private struct MenuContent: View {
    @ObservedObject var model: AppModel
    @Environment(\.openWindow) private var openWindow
    var body: some View {
        Text(model.phase.rawValue)
        Button(model.phase == .recording ? (model.autoType ? "Stop and type" : "Stop dictation") : "Start dictation") { model.toggle() }
            .disabled(model.busy && model.phase != .recording)
        if model.busy && model.phase != .inserting { Button("Cancel") { model.cancel() } }
        Divider()
        TeacherMenu(model: model, teacher: model.teacher)
        Divider()
        Button("History & connection…") { openWindow(id: "main"); NSApplication.shared.activate() }
        SettingsLink { Text("Settings…") }
        Divider()
        Text("Hold Fn/Globe to record · Release to finish")
        Text(AppVersion.displayLabel)
        Button("Quit YallmoBuddy") { model.teacher.stop(); model.cancel(); NSApplication.shared.terminate(nil) }
    }
}
