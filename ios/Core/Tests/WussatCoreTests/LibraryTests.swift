import Foundation
import XCTest
@testable import WussatCore

final class LibraryTests: XCTestCase {
    func testSetLinksAndNames() throws {
        XCTAssertEqual(try SetLink.name(from: "Try https://t.me/addstickers/HotCherry"), "HotCherry")
        XCTAssertEqual(try SetLink.name(from: "tg://addstickers?set=HotCherry"), "HotCherry")
        XCTAssertEqual(try SetLink.name(from: " HotCherry "), "HotCherry")
        XCTAssertThrowsError(try SetLink.name(from: "https://t.me.evil.test/addstickers/HotCherry"))
        XCTAssertThrowsError(try SetLink.name(from: "https://t.me/addstickers/HotCherry/extra"))
    }

    func testSplitsKeepAllOriginalsInOrderAndMeetPackLimits() throws {
        for count in 3...200 {
            let input = Array(0..<count)
            let parts = try PackRules.parts(input)
            XCTAssertEqual(parts.count, (count + 29) / 30)
            XCTAssertEqual(parts.flatMap { $0 }, input)
            XCTAssertTrue(parts.allSatisfy { (3...30).contains($0.count) })
        }
        XCTAssertEqual(try PackRules.parts([1]), [[1, 1, 1]])
        XCTAssertEqual(try PackRules.parts([1, 2]), [[1, 2, 2]])
        XCTAssertThrowsError(try PackRules.parts([Int]()))
    }

    func testStickerExportUsesOriginalOrderWithoutWhatsAppPadding() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        _ = try await library.track("Example")
        let collection = try await library.sync("example", from: FakeFeed(stickers: [sticker(1), sticker(0)]))
        XCTAssertEqual(collection.parts.first?.stickerCount, 3)

        let source = try await library.stickerSources(in: collection.id)
        XCTAssertEqual(source.title, collection.title)
        XCTAssertEqual(try source.stickers.map { try Data(contentsOf: $0.url) },
                       [Data("still-item-1".utf8), Data("still-item-0".utf8)])
    }

    func testPublishingIsAtomicAndOpenedProgressBelongsToEachRevision() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        _ = try await library.track("Example")
        let feed = FakeFeed(stickers: (0..<31).map { sticker($0) })
        let initial = try await library.sync("example", from: feed)
        XCTAssertEqual(initial.parts.map(\.stickerCount), [28, 3])
        XCTAssertEqual(initial.stickerCount, 31)
        let first = try XCTUnwrap(initial.parts.first)
        try await library.recordHandoff(first, in: initial.id)
        let unchanged = try await library.sync("example", from: FakeFeed(stickers: feed.stickers, fails: true))
        XCTAssertEqual(unchanged.parts.first?.revision, first.revision)
        XCTAssertEqual(unchanged.parts.first?.opened, true)

        var changed = feed.stickers
        changed.swapAt(0, 1)
        let reordered = try await library.sync("example", from: FakeFeed(stickers: changed))
        XCTAssertEqual(reordered.parts.first?.id, first.id)
        XCTAssertNotEqual(reordered.parts.first?.revision, first.revision)
        XCTAssertEqual(reordered.parts.first?.opened, false)
        XCTAssertEqual(reordered.parts.last?.revision, initial.parts.last?.revision)

        changed.append(sticker(31))
        do {
            _ = try await library.sync("example", from: FakeFeed(stickers: changed, fails: true))
            XCTFail("A sticker download should have failed")
        } catch {}
        let afterFailure = try await library.collections()
        XCTAssertEqual(afterFailure.first?.parts, reordered.parts)
        XCTAssertNotNil(afterFailure.first?.lastError)

        let reopened = try StickerLibrary(root: root, processor: FakeProcessor())
        let saved = try await reopened.collections()
        XCTAssertEqual(saved.first?.parts, reordered.parts)
        try await reopened.remove("example")
        let empty = try await reopened.collections()
        XCTAssertTrue(empty.isEmpty)
    }

    func testCountsOnlyConfirmedStickersAndPersistsProgressAcrossRestarts() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        _ = try await library.track("Example")
        let initial = try await library.sync("example", from: FakeFeed(stickers: (0..<31).map { sticker($0) }))
        let firstPart = try XCTUnwrap(initial.parts.first)
        let secondPart = try XCTUnwrap(initial.parts.last)

        do {
            try await library.recordConfirmation(firstPart, in: initial.id)
            XCTFail("A part must be opened before confirming it")
        } catch WussatError.failure {
        }
        try await library.recordHandoff(firstPart, in: initial.id)
        let pending = try await library.collections()
        XCTAssertEqual(pending.first?.parts.first?.opened, true)
        XCTAssertEqual(pending.first?.parts.first?.confirmed, false)
        XCTAssertEqual(pending.first?.confirmedPartCount, 0)
        XCTAssertEqual(pending.first?.confirmedStickerCount, 0)

        try await library.recordConfirmation(firstPart, in: initial.id)
        try await library.recordConfirmation(firstPart, in: initial.id)

        let reopened = try StickerLibrary(root: root, processor: FakeProcessor())
        let partial = try await reopened.collections()
        XCTAssertEqual(partial.first?.parts.first?.confirmed, true)
        XCTAssertEqual(partial.first?.confirmedPartCount, 1)
        XCTAssertEqual(partial.first?.confirmedStickerCount, 28)

        try await reopened.recordHandoff(secondPart, in: initial.id)
        try await reopened.recordConfirmation(secondPart, in: initial.id)
        let completed = try await reopened.collections()
        XCTAssertEqual(completed.first?.confirmedPartCount, 2)
        XCTAssertEqual(completed.first?.confirmedStickerCount, 31)
    }

    func testRevisionChangesClearOnlyAffectedPartConfirmations() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        _ = try await library.track("Example")
        let original = (0..<31).map { sticker($0) }
        let initial = try await library.sync("example", from: FakeFeed(stickers: original))
        for part in initial.parts {
            try await library.recordHandoff(part, in: initial.id)
            try await library.recordConfirmation(part, in: initial.id)
        }

        let unchanged = try await library.sync(initial.id, from: FakeFeed(stickers: original))
        XCTAssertEqual(unchanged.confirmedStickerCount, 31)
        var reordered = original
        reordered.swapAt(0, 1)
        let changed = try await library.sync(initial.id, from: FakeFeed(stickers: reordered))
        XCTAssertEqual(changed.confirmedStickerCount, 3)
        XCTAssertEqual(changed.parts.first?.confirmed, false)
        XCTAssertEqual(changed.parts.last?.confirmed, true)

        let previousPart = try XCTUnwrap(initial.parts.first)
        let currentPart = try XCTUnwrap(changed.parts.first)
        try await library.recordHandoff(currentPart, in: initial.id)
        do {
            try await library.recordConfirmation(previousPart, in: initial.id)
            XCTFail("A stale revision cannot confirm a replacement part")
        } catch WussatError.outdated {
        }
        let current = try await library.collections()
        XCTAssertEqual(current.first?.confirmedStickerCount, 3)
    }

    func testLegacyOpenedPartStartsWithoutImportConfirmation() throws {
        let data = Data("""
        {
            "id": "example", "telegramName": "Example", "title": "Example", "stickerCount": 31,
            "parts": [{
                "id": "example-static-1", "title": "Example (1/2)",
                "revision": "B0B34AA8-349B-4E3D-93F2-1DBC206A922D", "animated": false, "opened": true,
                "stickers": [{"asset": "example.webp", "emoji": "🙂"}], "tray": "example.png"
            }],
            "retiredParts": false
        }
        """.utf8)

        let legacy = try JSONDecoder().decode(StickerCollection.self, from: data)
        XCTAssertEqual(legacy.parts.first?.opened, true)
        XCTAssertEqual(legacy.parts.first?.confirmed, false)
        XCTAssertEqual(legacy.confirmedStickerCount, 0)
    }

    func testMixedSetUsesOneAnimatedWhatsAppPayloadWithBytesInTelegramOrder() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let feed = FakeFeed(stickers: [sticker(0), sticker(1, format: .tgs), sticker(2, format: .webm)])
        _ = try await library.track("Example")
        let collection = try await library.sync("example", from: feed)
        let part = try XCTUnwrap(collection.parts.first)
        XCTAssertEqual(collection.parts.count, 1)
        let payload = try await library.payload(for: part, in: collection.id)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: payload) as? [String: Any])
        XCTAssertEqual(json["identifier"] as? String, part.id)
        XCTAssertEqual(json["animated_sticker_pack"] as? Bool, true)
        let stickers = try XCTUnwrap(json["stickers"] as? [[String: Any]])
        XCTAssertEqual(stickers.count, 3)
        for (index, row) in stickers.enumerated() {
            XCTAssertEqual(row["image_data"] as? String, Data("animated-item-\(index)".utf8).base64EncodedString())
            XCTAssertEqual(row["emojis"] as? [String], ["🙂"])
        }
        XCTAssertNotNil(json["tray_image"] as? String)
    }

    func testWhatsAppCatalogImportConvertsWASAndStaticWebPAsAnimated() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let processor = CatalogProcessor()
        let library = try StickerLibrary(root: root, processor: processor)
        let still = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let pack = WhatsAppCatalogPack(packID: "MixedPack", title: "Mixed pack", publisher: "Artist", stickers: [
            WhatsAppCatalogSticker(data: still, format: "webp", emoji: "👍"),
            WhatsAppCatalogSticker(data: makeWasArchive([.animation(deflated: true)]), format: "was", emoji: "😀"),
        ])

        let collection = try await library.importWhatsAppPack(pack)

        let calls = await processor.calls
        XCTAssertEqual(calls, [
            .init(data: still, format: .still, animated: true),
            .init(data: WasZIPEntry.animationJSON, format: .tgs, animated: true),
        ])
        XCTAssertEqual(collection.effectiveProvider, "whatsapp")
        XCTAssertEqual(collection.stickerCount, 2)
        let part = try XCTUnwrap(collection.parts.first)
        XCTAssertTrue(part.animated)
        let stored = try await library.stickerSources(in: collection.id)
        XCTAssertEqual(stored.stickers.map(\.emojis), [["👍"], ["😀"]])
        XCTAssertEqual(try stored.stickers.map { try Data(contentsOf: $0.url) }, [
            Data("converted-still".utf8), Data("converted-tgs".utf8),
        ])
    }

    func testFileImportReusesWhatsAppHandoffAndPreservesUnchangedProgress() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let version = try filePack(in: root, stickerCount: 31)
        let imported = try await library.importFile(version)
        XCTAssertTrue(imported.isFileImport)
        XCTAssertEqual(imported.id, "file_" + String(repeating: "a", count: 64))
        XCTAssertEqual(imported.stickerCount, 31)
        XCTAssertEqual(imported.parts.map(\.stickerCount), [28, 3])
        let first = try XCTUnwrap(imported.parts.first)
        let last = try XCTUnwrap(imported.parts.last)
        let payload = try await library.payload(for: first, in: imported.id)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: payload) as? [String: Any])
        XCTAssertEqual(json["publisher"] as? String, "Artist")
        XCTAssertEqual(json["tray_image"] as? String, fileCover)
        let stickers = try XCTUnwrap(json["stickers"] as? [[String: Any]])
        XCTAssertEqual(stickers.first?["image_data"] as? String, fileSticker)
        XCTAssertEqual(stickers.first?["emojis"] as? [String], ["😀", "👍"])

        try await library.recordHandoff(last, in: imported.id)
        try await library.recordConfirmation(last, in: imported.id)
        let again = try await library.importFile(version)
        XCTAssertEqual(again.parts.first?.revision, first.revision)
        XCTAssertEqual(again.parts.last?.revision, last.revision)
        XCTAssertEqual(again.confirmedStickerCount, 3)

        let changed = try await library.importFile(filePack(in: root, stickerCount: 31, firstEmojis: ["👋"]))
        XCTAssertEqual(changed.parts.first?.id, first.id)
        XCTAssertNotEqual(changed.parts.first?.revision, first.revision)
        XCTAssertEqual(changed.parts.last?.revision, last.revision)
        XCTAssertEqual(changed.confirmedStickerCount, 3)
        let reopened = try StickerLibrary(root: root, processor: FakeProcessor())
        let loaded = try await reopened.collections()
        XCTAssertEqual(loaded.first?.parts, changed.parts)
        try await reopened.remove(imported.id)
        let remaining = try await reopened.collections()
        XCTAssertTrue(remaining.isEmpty)
    }

    func testSmallPackExportExcludesWhatsAppPadding() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        for count in 1...2 {
            let url = try filePack(in: root, stickerCount: count)
            let collection = try await library.importFile(url)
            XCTAssertEqual(collection.parts.map(\.stickerCount), [3])

            let data = try await library.exportPackData(in: collection.id)
            let export = try StickerPackFile.parse(data)
            XCTAssertEqual(export.stickers.count, count)
            XCTAssertEqual(export.stickers.map(\.emojis), Array([["😀", "👍"], ["🙂"]].prefix(count)))
        }
    }

    func testInvalidFileReplacementLeavesLastSuccessfulRevision() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let imported = try await library.importFile(filePack(in: root, stickerCount: 1))
        XCTAssertEqual(imported.parts.map(\.stickerCount), [3])
        for invalid in [try filePack(in: root, stickerCount: 1, sticker: fileCover),
                        try filePack(in: root, stickerCount: 1, id: "../../escape"),
                        try filePack(in: root, stickerCount: 1, cover: fileSticker),
                        try filePack(in: root, stickerCount: 1, animated: true)] {
            do {
                _ = try await library.importFile(invalid)
                XCTFail("An invalid pack file must not be published")
            } catch WussatError.failure {
            }
        }
        let stored = try await library.collections()
        XCTAssertEqual(stored.map(\.id), [imported.id])
        XCTAssertEqual(stored.first?.parts, imported.parts)
    }

    private let fileCover = "iVBORw0KGgoAAAANSUhEUgAAAGAAAABgCAYAAADimHc4AAAAO0lEQVR42u3BMQEAAADCoPVPbQhfoAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAgNcAkGAAAXyEu2cAAAAASUVORK5CYII="
    private let fileSticker = "UklGRiwAAABXRUJQVlA4TB8AAAAv/8F/EAcQEREQCCT7e89QRP8z/vOf//znP//5z/8BAA=="

    private func filePack(in root: URL, stickerCount: Int, firstEmojis: [String] = ["😀", "👍"],
                          id: String = String(repeating: "a", count: 64),
                          sticker: String? = nil, cover: String? = nil, animated: Bool = false) throws -> URL {
        let stickers: [[String: Any]] = (0..<stickerCount).map { index in
            ["data": sticker ?? fileSticker, "emojis": index == 0 ? firstEmojis : []]
        }
        let data = try JSONSerialization.data(withJSONObject: [
            "schema": 1, "id": id, "title": "File pack", "publisher": "Artist",
            "animated": animated, "cover": cover ?? fileCover, "stickers": stickers
        ])
        let url = root.appendingPathComponent(UUID().uuidString + ".stickerfiesta")
        try data.write(to: url)
        return url
    }

    private func sticker(_ index: Int, format: StickerFormat = .still) -> RemoteSticker {
        RemoteSticker(fileID: "item-\(index)", uniqueID: "unique-\(index)", emoji: "🙂", format: format)
    }

    private func temporaryRoot() -> URL {
        FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    }
}

private struct FakeFeed: StickerFeed {
    let stickers: [RemoteSticker]
    var fails = false

    func fetchSet(_ name: String) async throws -> RemoteSet {
        RemoteSet(title: "Example", stickers: stickers)
    }

    func fetchSticker(_ sticker: RemoteSticker) async throws -> Data {
        if fails { throw CocoaError(.fileReadUnknown) }
        return Data(sticker.fileID.utf8)
    }
}

private struct FakeProcessor: StickerProcessor {
    func convert(_ data: Data, format: StickerFormat, animated: Bool) async throws -> Data {
        var result = Data((animated ? "animated-" : "still-").utf8)
        result.append(data)
        return result
    }

    func tray(from sticker: Data) async throws -> Data { sticker }
}

private actor CatalogProcessor: StickerProcessor {
    struct Call: Equatable {
        let data: Data
        let format: StickerFormat
        let animated: Bool
    }

    private(set) var calls: [Call] = []

    func convert(_ data: Data, format: StickerFormat, animated: Bool) async throws -> Data {
        calls.append(Call(data: data, format: format, animated: animated))
        return Data("converted-\(format.rawValue)".utf8)
    }

    func tray(from sticker: Data) async throws -> Data { sticker }
}
