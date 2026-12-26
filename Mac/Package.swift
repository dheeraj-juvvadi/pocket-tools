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
        // The checksum pins Sparkle 2.11.1, including its signed installer helpers.
        .binaryTarget(name: "Sparkle",
            url: "https://github.com/sparkle-project/Sparkle/releases/download/2.11.1/Sparkle-for-Swift-Package-Manager.zip",
            checksum: "a2117a9371eae8058cee212525e16c0613b553ab068e66e70642e3b0a3ef9628"),
        .target(name: "PocketEngine"),
        .executableTarget(name: "PocketBar", dependencies: ["PocketEngine", "Sparkle"],
            linkerSettings: [.unsafeFlags(["-Xlinker", "-rpath", "-Xlinker", "@executable_path/../Frameworks"])]),
        .testTarget(name: "PocketEngineTests", dependencies: ["PocketEngine"]),
        .testTarget(name: "PocketBarTests", dependencies: ["PocketBar"])
    ]
)
