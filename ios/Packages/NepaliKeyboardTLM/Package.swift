// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "NepaliKeyboardTLM",
    platforms: [
        .iOS(.v16),
        .macOS(.v13),
    ],
    products: [
        .library(
            name: "NepaliKeyboardTLM",
            targets: ["NepaliKeyboardTLM"]
        ),
    ],
    targets: [
        .target(
            name: "NepaliKeyboardTLM",
            path: "Sources/NepaliKeyboardTLM"
        ),
        .testTarget(
            name: "NepaliKeyboardTLMTests",
            dependencies: ["NepaliKeyboardTLM"],
            path: "Tests/NepaliKeyboardTLMTests",
            resources: [.copy("Fixtures")]
        ),
    ]
)
