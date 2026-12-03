// swift-tools-version:6.0
// Code shared by the iOS app and its tunnel extension. Platform-neutral parts
// build and test on macOS too (`swift test`).
import PackageDescription

let package = Package(
    name: "FabricLinkKit",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [.library(name: "FabricLinkKit", targets: ["FabricLinkKit"])],
    targets: [
        .target(name: "FabricLinkKit", swiftSettings: [.swiftLanguageMode(.v5)]),
        .testTarget(name: "FabricLinkKitTests", dependencies: ["FabricLinkKit"], swiftSettings: [.swiftLanguageMode(.v5)]),
    ]
)
