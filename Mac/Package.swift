// swift-tools-version: 5.10
import PackageDescription

let package = Package(
    name: "Pocket",
    platforms: [.macOS(.v14)],
    products: [
        .library(name: "PocketEngine", targets: ["PocketEngine"]),
        .executable(name: "PocketBar", targets: ["PocketBar"])
    ],
    targets: [
        .target(name: "PocketEngine"),
        .executableTarget(name: "PocketBar", dependencies: ["PocketEngine"]),
        .testTarget(name: "PocketEngineTests", dependencies: ["PocketEngine"]),
        .testTarget(name: "PocketBarTests", dependencies: ["PocketBar"])
    ]
)
