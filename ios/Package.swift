// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "NepaliKeyboardShared",
    platforms: [
        .iOS(.v16),
        .macOS(.v13),
    ],
    products: [
        .library(
            name: "KeyboardShared",
            targets: ["KeyboardShared"]
        ),
    ],
    dependencies: [
        .package(path: "Packages/NepaliKeyboardTLM"),
    ],
    targets: [
        .target(
            name: "KeyboardShared",
            dependencies: [
                .product(name: "NepaliKeyboardTLM", package: "NepaliKeyboardTLM"),
            ],
            path: "Shared"
        ),
        .testTarget(
            name: "KeyboardSharedTests",
            dependencies: [
                "KeyboardShared",
                .product(name: "NepaliKeyboardTLM", package: "NepaliKeyboardTLM"),
            ],
            path: "Tests/KeyboardSharedTests"
        ),
    ]
)
