// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "YallmoBuddy",
    platforms: [.macOS(.v14)],
    products: [.executable(name: "YallmoBuddy", targets: ["YallmoBuddy"])],
    targets: [
        .target(name: "YallmoBuddyCore"),
        .executableTarget(name: "YallmoBuddy", dependencies: ["YallmoBuddyCore"]),
        .testTarget(name: "YallmoBuddyCoreTests", dependencies: ["YallmoBuddyCore"])
    ]
)
