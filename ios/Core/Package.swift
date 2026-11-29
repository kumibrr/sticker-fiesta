// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "WussatCore",
    platforms: [.iOS(.v17), .macOS(.v13)],
    products: [.library(name: "WussatCore", targets: ["WussatCore"])],
    targets: [
        .systemLibrary(name: "WussatZlib"),
        .target(name: "WussatCore", dependencies: ["WussatZlib"]),
        .testTarget(name: "WussatCoreTests", dependencies: ["WussatCore"])
    ]
)
