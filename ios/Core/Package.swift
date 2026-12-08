// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "StickerFiestaCore",
    platforms: [.iOS(.v17), .macOS(.v13)],
    products: [.library(name: "StickerFiestaCore", targets: ["StickerFiestaCore"])],
    targets: [
        .systemLibrary(name: "StickerFiestaZlib"),
        .target(name: "StickerFiestaCore", dependencies: ["StickerFiestaZlib"]),
        .testTarget(name: "StickerFiestaCoreTests", dependencies: ["StickerFiestaCore"])
    ]
)
