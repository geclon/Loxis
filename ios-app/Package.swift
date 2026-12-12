// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "LoxisCore",
    defaultLocalization: "en",
    platforms: [
        .iOS(.v16),
        .macOS(.v13)
    ],
    products: [
        .library(name: "WearProxy", targets: ["WearProxy"])
    ],
    targets: [
        .target(
            name: "WearProxy",
            path: "Sources/WearProxy",
            resources: [
                .process("Resources")
            ]
        ),
        .testTarget(
            name: "LoxisCoreTests",
            dependencies: ["WearProxy"],
            path: "Tests",
            exclude: ["BackgroundTests", "DiagnosticsTests"]
        )
    ]
)
