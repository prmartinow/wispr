// swift-tools-version:5.9
import Foundation
import PackageDescription

let talk = ProcessInfo.processInfo.environment["WISPR_BUILD_TALK"] == "1"
let package = Package(
    name: "wispr",
    platforms: [.macOS(.v13)],
    dependencies: talk ? [
        .package(url: "https://github.com/livekit/client-sdk-swift.git", exact: "2.21.0")
    ] : [],
    targets: [
        .executableTarget(
            name: "wispr",
            dependencies: talk ? [.product(name: "LiveKit", package: "client-sdk-swift")] : [],
            path: "Sources/wispr",
            swiftSettings: talk ? [.define("WISPR_TALK")] : []
        )
    ]
)
