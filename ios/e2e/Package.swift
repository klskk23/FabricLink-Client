// swift-tools-version:6.0
// End-to-end test of the iOS tunnel core on macOS (CI): the same OpenVPN3
// wrapper (FLOpenVPN, macOS slice) and TunnelSupervisor, with a utun
// interface standing in for the packet tunnel provider. Runs as root.
import PackageDescription

let package = Package(
    name: "TunnelE2E",
    platforms: [.macOS(.v13)],
    dependencies: [.package(path: "../FabricLinkKit")],
    targets: [
        .binaryTarget(name: "FLOpenVPN", path: "../ovpn3/out/FLOpenVPN.xcframework"),
        .executableTarget(
            name: "fl-tunnel-e2e",
            dependencies: ["FLOpenVPN", .product(name: "FabricLinkKit", package: "FabricLinkKit")],
            swiftSettings: [.swiftLanguageMode(.v5)],
            linkerSettings: [
                .linkedLibrary("c++"),
                .linkedFramework("CoreFoundation"),
                .linkedFramework("SystemConfiguration"),
                .linkedFramework("IOKit"),
                .linkedFramework("Security"),
            ]),
    ]
)
