import Foundation

/// Version numbers are maintained only in Resources/Info.plist and read from the running app bundle.
enum AppVersion {
    static var displayLabel: String {
        guard let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String,
              let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String,
              !version.isEmpty, !build.isEmpty else {
            // `swift run` has no packaged app metadata; never imply that it is a particular release.
            return "Yallmo Buddy · unversioned build"
        }
        return "Yallmo Buddy · v\(version) (build \(build))"
    }
}
