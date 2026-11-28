// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "WussatCore",
    platforms: [.iOS(.v17), .macOS(.v13)],
    products: [.library(name: "WussatCore", targets: ["WussatCore"])],
    targets: [
        .target(name: "WussatCore"),
        .testTarget(name: "WussatCoreTests", dependencies: ["WussatCore"])
    ]
)
