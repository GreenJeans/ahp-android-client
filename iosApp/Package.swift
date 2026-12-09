// swift-tools-version:5.9
// The Notification Service Extension's push code (no UIKit, no Kotlin) as a package, so its tests run on the Mac with `swift test`:
//   cd iosApp && swift test
// The Xcode project compiles the same files into the HostlinePush extension target; this package is for the tests only.
import PackageDescription

let package = Package(
    name: "HostlinePushKit",
    platforms: [.macOS(.v13), .iOS(.v16)],
    targets: [
        .target(
            name: "HostlinePushKit",
            path: "HostlinePush",
            exclude: ["NotificationService.swift", "Info.plist", "HostlinePush.entitlements"],
            sources: ["WebPush.swift", "PushKeychain.swift", "PushContent.swift"]
        ),
        .testTarget(name: "HostlinePushTests", dependencies: ["HostlinePushKit"], path: "HostlinePushTests"),
    ]
)
