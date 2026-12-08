import Foundation
import XCTest
@testable import StickerFiestaCore
#if canImport(ImageIO)
import ImageIO
#endif

final class MessagesStickerStoreTests: XCTestCase {
    private let animation = "UklGRoQAAABXRUJQVlA4WAoAAAASAAAA/wEA/wEAQU5JTQYAAAAAAAAAAgBBTk1GKAAAAC0AAC0AADIAADIAAFAAAANWUDhMDwAAAC8ygAwQBxD9jwIGIqL/AQBBTk1GKAAAADcAADcAADIAADIAAIwAAAJWUDhMDwAAAC8ygAwQBxDR/yIHIqL/AQA="

    func testAnimatedWebPProvidesTimingForEveryFrame() throws {
        let data = try XCTUnwrap(Data(base64Encoded: animation))
        let timing = try XCTUnwrap(StickerWebP(data)?.animationTiming)
        XCTAssertEqual(timing.delaysMS, [80, 140])
        XCTAssertEqual(timing.loopCount, 2)
    }

    #if canImport(ImageIO)
    func testMessagesMediaPreservesDistinctFramesTransparencyAndTiming() throws {
        let input = try XCTUnwrap(Data(base64Encoded: animation))
        let output = try MessagesStickerImage.convert(input)
        let image = try XCTUnwrap(CGImageSourceCreateWithData(output as CFData, nil))
        let first = try XCTUnwrap(CGImageSourceCreateImageAtIndex(image, 0, nil))
        let second = try XCTUnwrap(CGImageSourceCreateImageAtIndex(image, 1, nil))
        XCTAssertEqual(CGImageSourceGetCount(image), 2)
        XCTAssertEqual(first.width, 408)
        XCTAssertEqual(first.height, 408)
        XCTAssertNotEqual(first.alphaInfo, .none)
        XCTAssertNotEqual(first.dataProvider?.data as Data?, second.dataProvider?.data as Data?)
        let properties = CGImageSourceCopyProperties(image, nil) as? [String: Any]
        let png = properties?[kCGImagePropertyPNGDictionary as String] as? [String: Any]
        XCTAssertEqual(png?[kCGImagePropertyAPNGLoopCount as String] as? Int, 2)
        for (index, duration) in [0.08, 0.14].enumerated() {
            let properties = CGImageSourceCopyPropertiesAtIndex(image, index, nil) as? [String: Any]
            let png = properties?[kCGImagePropertyPNGDictionary as String] as? [String: Any]
            let delay = try XCTUnwrap(png?[kCGImagePropertyAPNGUnclampedDelayTime as String] as? Double)
            XCTAssertEqual(delay, duration, accuracy: 0.001)
        }
    }
    #endif

    func testPublishingKeepsCurrentAndPreviousRevisionFiles() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = MessagesStickerStore(root: root)
        let png = Data([137, 80, 78, 71, 13, 10, 26, 10])

        try store.publish(id: "animals", title: "First", stickerCount: 1) { _ in (png, "Cat") }
        let first = try XCTUnwrap(store.packs().first)
        try store.publish(id: "animals", title: "Second", stickerCount: 1) { _ in (png, "Dog") }
        let second = try XCTUnwrap(store.packs().first)
        XCTAssertEqual(try Data(contentsOf: store.file(for: 0, in: first)), png)

        try store.publish(id: "animals", title: "Third", stickerCount: 1) { _ in (png, "Owl") }
        XCTAssertEqual(try store.packs().map(\.title), ["Third"])
        XCTAssertEqual(try Data(contentsOf: store.file(for: 0, in: second)), png)
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.file(for: 0, in: first).path))
    }

    func testFailedReplacementKeepsPublishedPackAndItsFiles() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = MessagesStickerStore(root: root)
        let png = Data([137, 80, 78, 71, 13, 10, 26, 10])
        try store.publish(id: "animals", title: "Animals", stickerCount: 1) { _ in (png, "Cat") }
        let original = try XCTUnwrap(store.packs().first)

        XCTAssertThrowsError(try store.publish(id: "animals", title: "New Animals", stickerCount: 2) { index in
            if index == 1 { throw CocoaError(.fileReadCorruptFile) }
            return (png, "Dog")
        })
        XCTAssertEqual(try store.packs(), [original])
        XCTAssertEqual(try Data(contentsOf: store.file(for: 0, in: original)), png)

        try store.remove("animals")
        XCTAssertTrue(try store.packs().isEmpty)
        XCTAssertFalse(FileManager.default.fileExists(atPath: store.file(for: 0, in: original).path))
    }
}
