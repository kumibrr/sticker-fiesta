import Foundation
import StickerFiestaZlib
import XCTest
@testable import StickerFiestaCore

final class LibraryTests: XCTestCase {
    func testSetLinksAndNames() throws {
        XCTAssertEqual(try SetLink.name(from: "Try https://t.me/addstickers/HotCherry"), "HotCherry")
        XCTAssertEqual(try SetLink.name(from: "tg://addstickers?set=HotCherry"), "HotCherry")
        XCTAssertEqual(try SetLink.name(from: " HotCherry "), "HotCherry")
        XCTAssertThrowsError(try SetLink.name(from: "https://t.me.evil.test/addstickers/HotCherry"))
        XCTAssertThrowsError(try SetLink.name(from: "https://t.me/addstickers/HotCherry/extra"))
        XCTAssertThrowsError(try SetLink.name(from: "https://t.me/addstickers/HotCherry or https://wa.me/stickerpack/Second"))
        XCTAssertThrowsError(try SetLink.name(from: "https://t.me/addstickers/HotCherry or https://t.me/addstickers/Second"))
    }

    func testSharedProviderReferencesPreserveTheSelectedSource() throws {
        let discord = "https://discord.com/channels/42/99"
        let discordMessage = "https://discord.com/channels/42/99/123"
        let directMessage = "Copied <https://discord.com/channels/@me/99/123>."
        let signal = "https://signal.art/addstickers/#pack_id=abc&pack_key=def"
        XCTAssertEqual(try SharedPackLink.reference(from: "Join “\(discord)”.", for: "discord"), discord)
        XCTAssertEqual(try SharedPackLink.reference(from: "Copied “\(discordMessage)”.", for: "discord"), discordMessage)
        XCTAssertEqual(try SharedPackLink.reference(from: directMessage, for: "discord"), directMessage)
        XCTAssertEqual(try SharedPackLink.reference(from: "Try <\(signal)>.", for: "signal"), signal)
        XCTAssertEqual(try SharedPackLink.reference(from: "42/17,18", for: "discord"), "42/17,18")
        let matrix = "matrix:!room:example.test#pack key"
        XCTAssertEqual(try SharedPackLink.reference(from: matrix, for: "matrix"), matrix)
        XCTAssertThrowsError(try SharedPackLink.reference(from: "Join \(discord)", for: "signal")) { error in
            XCTAssertEqual(error.localizedDescription, "Choose Discord as the source for this pack link.")
        }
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

    func testSyncFetchesRepeatedAssetsOnceAndPreservesStickerOrder() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let stickers = (0..<32).map { sticker($0 % 2) }
        let feed = CountingFeed(stickers: stickers)
        let collection = try await library.trackAndSync("Example", from: feed)

        let fetchCounts = await feed.fetchCounts
        XCTAssertEqual(fetchCounts, ["item-0": 1, "item-1": 1])
        let gallery = try await library.gallerySources(in: collection.id)
        XCTAssertEqual(gallery.partRanges, [0..<29, 29..<32])
        XCTAssertEqual(try gallery.stickers.map { try Data(contentsOf: $0.url) },
                       stickers.map { Data("still-\($0.fileID)".utf8) })
    }

    func testGalleryUsesPersistedPartBoundariesAndOriginalStickerOrder() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        _ = try await library.track("Example")
        _ = try await library.sync("example", from: FakeFeed(stickers: (0..<92).map { sticker($0) }))

        let reopened = try StickerLibrary(root: root, processor: FakeProcessor())
        let collections = try await reopened.collections()
        let collection = try XCTUnwrap(collections.first)
        let gallery = try await reopened.gallerySources(in: "example")
        XCTAssertEqual(collection.whatsAppPartRanges, [0..<30, 30..<60, 60..<89, 89..<92])
        XCTAssertEqual(gallery.partRanges, collection.whatsAppPartRanges)
        XCTAssertEqual(try gallery.stickers[89..<92].map { try Data(contentsOf: $0.url) },
                       [Data("still-item-89".utf8), Data("still-item-90".utf8), Data("still-item-91".utf8)])
    }

    func testGalleryPartRangeExcludesWhatsAppPadding() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        _ = try await library.track("Example")
        let collection = try await library.sync("example", from: FakeFeed(stickers: [sticker(0), sticker(1)]))

        let gallery = try await library.gallerySources(in: "example")
        XCTAssertEqual(collection.whatsAppPartRanges, [0..<2])
        XCTAssertEqual(gallery.partRanges, collection.whatsAppPartRanges)
        XCTAssertEqual(gallery.stickers.count, 2)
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
        XCTAssertEqual(reordered.whatsAppResumePartID, reordered.parts.first?.id)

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

    func testUnreadablePackIndexDoesNotHideHealthyPacksAndReimportRestoresIt() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let healthy = try await library.track("Healthy")
        let file = try filePack(in: root, stickerCount: 31)
        let imported = try await library.importFile(file)
        let index = root.appendingPathComponent(imported.id).appendingPathComponent("index.json")
        let unreadable = Data(repeating: 0, count: 32)
        try unreadable.write(to: index, options: .atomic)

        let reopened = try StickerLibrary(root: root, processor: FakeProcessor())
        let available = try await reopened.collections()
        XCTAssertEqual(available.map(\.id), [healthy.id])
        XCTAssertEqual(try Data(contentsOf: index), unreadable)

        let restored = try await reopened.importFile(file)
        XCTAssertEqual(restored.id, imported.id)
        XCTAssertEqual(restored.parts.map(\.stickerCount), [28, 3])
        let repaired = try await reopened.collections()
        XCTAssertEqual(Set(repaired.map(\.id)), [healthy.id, imported.id])
    }

    func testInvalidSavedPackMetadataIsIsolatedAndCanBeReimported() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let healthy = try await library.track("Healthy")
        let file = try filePack(in: root, stickerCount: 31)
        let imported = try await library.importFile(file)
        let index = root.appendingPathComponent(imported.id).appendingPathComponent("index.json")
        let original = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: index)) as? [String: Any])
        let parts = try XCTUnwrap(original["parts"] as? [[String: Any]])
        let first = try XCTUnwrap(parts.first)
        let invalid: [(String, Any)] = [
            ("stickerCount", -1), ("stickerCount", 0), ("stickerCount", 32),
            ("id", healthy.id), ("parts", [first, first])
        ]

        for (field, value) in invalid {
            var edited = original
            edited[field] = value
            let bytes = try JSONSerialization.data(withJSONObject: edited)
            try bytes.write(to: index, options: .atomic)
            let snapshot = try await library.snapshot()
            XCTAssertEqual(snapshot.collections.map(\.id), [healthy.id], field)
            XCTAssertEqual(snapshot.unreadableIDs, [imported.id], field)
            XCTAssertEqual(try Data(contentsOf: index), bytes, field)
        }

        let restored = try await library.importFile(file)
        XCTAssertEqual(restored.id, imported.id)
        XCTAssertEqual(restored.whatsAppPartRanges, [0..<28, 28..<31])
        let snapshot = try await library.snapshot()
        XCTAssertTrue(snapshot.unreadableIDs.isEmpty)
        XCTAssertEqual(Set(snapshot.collections.map(\.id)), [healthy.id, imported.id])
    }

    func testReaddingATelegramLinkRepairsItsIndexOnlyAfterSuccessfulSync() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let healthy = try await library.track("Healthy")
        let tracked = try await library.track("Example")
        _ = try await library.sync(tracked.id, from: FakeFeed(stickers: (0..<3).map { sticker($0) }))
        let index = root.appendingPathComponent(tracked.id).appendingPathComponent("index.json")
        let broken = Data(repeating: 0, count: 32)
        try broken.write(to: index, options: .atomic)

        let link = "https://t.me/addstickers/Example"
        let stickers = (3..<34).map { sticker($0) }
        do {
            _ = try await library.trackAndSync(link, from: FakeFeed(stickers: stickers, fails: true))
            XCTFail("The failed download must leave the saved index intact.")
        } catch let error as CocoaError {
            XCTAssertEqual(error.code, .fileReadUnknown)
        }
        XCTAssertEqual(try Data(contentsOf: index), broken)
        let failed = try await library.snapshot()
        XCTAssertEqual(failed.collections.map(\.id), [healthy.id])
        XCTAssertEqual(failed.unreadableIDs, [tracked.id])

        let restored = try await library.trackAndSync(link, from: FakeFeed(stickers: stickers))
        XCTAssertEqual(restored.id, tracked.id)
        XCTAssertEqual(restored.whatsAppPartRanges, [0..<28, 28..<31])
        let reopened = try StickerLibrary(root: root, processor: FakeProcessor())
        let saved = try await reopened.snapshot()
        XCTAssertTrue(saved.unreadableIDs.isEmpty)
        XCTAssertEqual(Set(saved.collections.map(\.id)), [healthy.id, tracked.id])
        let originals = try await reopened.stickerSources(in: tracked.id)
        XCTAssertEqual(try originals.stickers.map { try Data(contentsOf: $0.url) },
                       (3..<34).map { Data("still-item-\($0)".utf8) })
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
        } catch StickerFiestaError.failure {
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

        try await reopened.recordConfirmation(secondPart, in: initial.id, confirmed: false)
        try await reopened.recordConfirmation(secondPart, in: initial.id, confirmed: false)
        let restored = try StickerLibrary(root: root, processor: FakeProcessor())
        let corrected = try await restored.collections()
        XCTAssertEqual(corrected.first?.confirmedPartCount, 1)
        XCTAssertEqual(corrected.first?.confirmedStickerCount, 28)
        XCTAssertEqual(corrected.first?.parts.last?.opened, true)
        XCTAssertEqual(corrected.first?.parts.last?.confirmed, false)

        try await restored.recordConfirmation(secondPart, in: initial.id)
        let reconfirmed = try await restored.collections()
        XCTAssertEqual(reconfirmed.first?.confirmedStickerCount, 31)
    }

    func testPreparingWhatsAppHandoffSavesResumeStateBeforeTheAppSwitch() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        _ = try await library.track("Example")
        let initial = try await library.sync("example", from: FakeFeed(stickers: (0..<31).map { sticker($0) }))
        let part = try XCTUnwrap(initial.parts.last)
        let handoff = try await library.prepareWhatsAppHandoff(part, in: initial.id)
        XCTAssertFalse(handoff.payload.isEmpty)
        XCTAssertEqual(handoff.collection.whatsAppResumePartID, part.id)

        let reopened = try StickerLibrary(root: root, processor: FakeProcessor())
        let pending = try await reopened.collections()
        XCTAssertEqual(pending.first?.whatsAppResumePartID, part.id)
        XCTAssertEqual(pending.first?.confirmedStickerCount, 0)
        let retry = try await reopened.prepareWhatsAppHandoff(part, in: initial.id)
        try await reopened.completeWhatsAppHandoff(retry, didOpen: false)
        let recovered = try await reopened.collections()
        XCTAssertEqual(recovered.first?.whatsAppResumePartID, part.id)

        try await reopened.completeWhatsAppHandoff(handoff, didOpen: false)
        let failed = try await reopened.collections()
        XCTAssertNil(failed.first?.whatsAppResumePartID)
        XCTAssertEqual(failed.first?.parts.last?.opened, false)

        let successful = try await reopened.prepareWhatsAppHandoff(part, in: initial.id)
        try await reopened.completeWhatsAppHandoff(successful, didOpen: true)
        let unsuccessfulRetry = try await reopened.prepareWhatsAppHandoff(part, in: initial.id)
        try await reopened.completeWhatsAppHandoff(unsuccessfulRetry, didOpen: false)
        let opened = try await reopened.collections()
        XCTAssertEqual(opened.first?.whatsAppResumePartID, part.id)
        XCTAssertEqual(opened.first?.confirmedStickerCount, 0)
    }

    func testWhatsAppHandoffCallbacksPreserveReplacementPartsAndManualConfirmations() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        _ = try await library.track("Example")
        let original = (0..<31).map { sticker($0) }
        let initial = try await library.sync("example", from: FakeFeed(stickers: original))
        let first = try XCTUnwrap(initial.parts.first)
        let oldHandoff = try await library.prepareWhatsAppHandoff(first, in: initial.id)

        var reordered = original
        reordered.swapAt(0, 1)
        let changed = try await library.sync(initial.id, from: FakeFeed(stickers: reordered))
        let replacement = try XCTUnwrap(changed.parts.first)
        let newHandoff = try await library.prepareWhatsAppHandoff(replacement, in: initial.id)
        try await library.completeWhatsAppHandoff(oldHandoff, didOpen: true)
        try await library.completeWhatsAppHandoff(oldHandoff, didOpen: false)
        try await library.completeWhatsAppHandoff(newHandoff, didOpen: false)
        let failed = try await library.collections()
        XCTAssertEqual(failed.first?.parts.first?.opened, false)

        let pending = try await library.prepareWhatsAppHandoff(replacement, in: initial.id)
        try await library.recordConfirmation(replacement, in: initial.id)
        try await library.completeWhatsAppHandoff(pending, didOpen: false)
        let confirmed = try await library.collections()
        XCTAssertEqual(confirmed.first?.parts.first?.opened, true)
        XCTAssertEqual(confirmed.first?.confirmedStickerCount, 28)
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
        XCTAssertEqual(changed.whatsAppResumePartID, changed.parts.first?.id)

        let previousPart = try XCTUnwrap(initial.parts.first)
        let currentPart = try XCTUnwrap(changed.parts.first)
        try await library.recordHandoff(currentPart, in: initial.id)
        do {
            try await library.recordConfirmation(previousPart, in: initial.id)
            XCTFail("A stale revision cannot confirm a replacement part")
        } catch StickerFiestaError.outdated {
        }
        let current = try await library.collections()
        XCTAssertEqual(current.first?.confirmedStickerCount, 3)

        try await library.recordConfirmation(currentPart, in: initial.id)
        do {
            try await library.recordConfirmation(previousPart, in: initial.id, confirmed: false)
            XCTFail("A stale revision cannot undo a replacement part's confirmation")
        } catch StickerFiestaError.outdated {
        }
        let intact = try await library.collections()
        XCTAssertEqual(intact.first?.confirmedStickerCount, 31)
    }

    func testAppendingAStickerKeepsTheUnchangedPartConfirmed() async throws {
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

        let grown = try await library.sync(initial.id, from: FakeFeed(stickers: original + [sticker(31)]))
        XCTAssertEqual(grown.parts.map(\.stickerCount), [28, 4])
        XCTAssertEqual(grown.parts.first?.revision, initial.parts.first?.revision)
        XCTAssertFalse(try XCTUnwrap(grown.parts.last).confirmed)
        XCTAssertEqual(grown.confirmedStickerCount, 28)

        let nearlyFull = try await library.sync(initial.id, from: FakeFeed(stickers: (0..<59).map { sticker($0) }))
        XCTAssertEqual(nearlyFull.parts.map(\.stickerCount), [30, 29])
    }

    func testShrinkingAnUnfinishedSyncKeepsTheReplacementReachableUntilConfirmed() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        _ = try await library.track("Example")
        let original = (0..<31).map { sticker($0) }
        let initial = try await library.sync("example", from: FakeFeed(stickers: original))
        let last = try XCTUnwrap(initial.parts.last)
        try await library.recordHandoff(last, in: initial.id)
        try await library.recordConfirmation(last, in: initial.id)

        let changed = try await library.sync(initial.id, from: FakeFeed(stickers: Array(original.prefix(12))))
        let replacement = try XCTUnwrap(changed.parts.first)
        XCTAssertEqual(changed.parts.count, 1)
        XCTAssertEqual(changed.confirmedStickerCount, 0)
        XCTAssertFalse(replacement.opened)
        XCTAssertEqual(changed.whatsAppResumePartID, replacement.id)

        let reopened = try StickerLibrary(root: root, processor: FakeProcessor())
        var saved = try await reopened.collections()
        XCTAssertEqual(saved.first?.whatsAppResumePartID, replacement.id)
        let failed = try await reopened.prepareWhatsAppHandoff(replacement, in: initial.id)
        try await reopened.completeWhatsAppHandoff(failed, didOpen: false)
        saved = try await reopened.collections()
        XCTAssertEqual(saved.first?.parts.first?.opened, false)
        XCTAssertEqual(saved.first?.whatsAppResumePartID, replacement.id)

        try await reopened.recordHandoff(replacement, in: initial.id)
        let complete = try await reopened.recordConfirmation(replacement, in: initial.id)
        XCTAssertEqual(complete.confirmedStickerCount, 12)
        XCTAssertNil(complete.whatsAppResumePartID)
    }

    func testConfirmationCountsOriginalStickersWithoutWhatsAppPadding() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        _ = try await library.track("Example")
        let initial = try await library.sync("example", from: FakeFeed(stickers: [sticker(0), sticker(1)]))
        let part = try XCTUnwrap(initial.parts.first)
        XCTAssertEqual(part.stickerCount, 3)

        try await library.recordHandoff(part, in: initial.id)
        let opened = try await library.collections()
        XCTAssertNil(opened.first?.whatsAppResumePartID)
        try await library.recordConfirmation(part, in: initial.id)
        let completed = try await library.collections()
        XCTAssertEqual(completed.first?.confirmedPartCount, 1)
        XCTAssertEqual(completed.first?.confirmedStickerCount, 2)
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
        XCTAssertEqual(json["ios_app_store_link"] as? String, "https://apps.apple.com/app/id6846768973")
        XCTAssertEqual(json["android_play_store_link"] as? String, "https://play.google.com/store/apps/details?id=com.kumibrr.stickerfiesta")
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
        let grown = try await library.importFile(filePack(in: root, stickerCount: 32, firstEmojis: ["👋"]))
        XCTAssertEqual(grown.parts.map(\.stickerCount), [28, 4])
        XCTAssertEqual(grown.parts.first?.revision, changed.parts.first?.revision)
        XCTAssertNotEqual(grown.parts.last?.revision, changed.parts.last?.revision)
        let reopened = try StickerLibrary(root: root, processor: FakeProcessor())
        let loaded = try await reopened.collections()
        XCTAssertEqual(loaded.first?.parts, grown.parts)
        try await reopened.remove(imported.id)
        let remaining = try await reopened.collections()
        XCTAssertTrue(remaining.isEmpty)
    }

    func testSmallPackExportExcludesWhatsAppPadding() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        var firstTransferID: String?
        for count in 1...2 {
            let url = try filePack(in: root, stickerCount: count)
            let collection = try await library.importFile(url)
            XCTAssertEqual(collection.parts.map(\.stickerCount), [3])

            let transferURL: URL
            do {
                let transfer = try await library.prepareTransfer(in: collection.id)
                transferURL = transfer.url
                try withExtendedLifetime(transfer) {
                    let data = try Data(contentsOf: transferURL)
                    let export = try StickerPackFile.parse(data)
                    XCTAssertEqual(transfer.byteCount, data.count)
                    XCTAssertEqual(transfer.title, collection.title)
                    XCTAssertNotEqual(export.collectionID, collection.id)
                    if let firstTransferID {
                        XCTAssertEqual(export.id, firstTransferID)
                    }
                    firstTransferID = export.id
                    XCTAssertEqual(export.stickers.count, count)
                    XCTAssertEqual(export.stickers.map(\.emojis), Array([["😀", "👍"], ["🙂"]].prefix(count)))
                }
            }
            XCTAssertFalse(FileManager.default.fileExists(atPath: transferURL.path))
        }
    }

    func testReimportKeepsUnfinishedReviewWhenEveryPartChanges() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let initial = try await library.importFile(filePack(in: root, stickerCount: 31))
        let first = try XCTUnwrap(initial.parts.first)
        try await library.recordHandoff(first, in: initial.id)

        let shorter = try filePack(in: root, stickerCount: 12, firstEmojis: ["👋"])
        let changed = try await library.importFile(shorter)
        let replacement = try XCTUnwrap(changed.parts.first)
        XCTAssertEqual(changed.parts.count, 1)
        XCTAssertFalse(replacement.opened)
        XCTAssertEqual(changed.whatsAppResumePartID, replacement.id)
        let unchanged = try await library.importFile(shorter)
        XCTAssertEqual(unchanged.whatsAppResumePartID, replacement.id)

        try await library.recordHandoff(replacement, in: initial.id)
        _ = try await library.recordConfirmation(replacement, in: initial.id)
        let afterCompletion = try await library.importFile(filePack(in: root, stickerCount: 8))
        XCTAssertEqual(afterCompletion.confirmedStickerCount, 0)
        XCTAssertNil(afterCompletion.whatsAppResumePartID)
    }

    func testOfflineBackupRestoresAllPartsAndKeepsImportedPackIdentity() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let originalURL = try filePack(in: root, stickerCount: 31)
        let original = try await library.importFile(originalURL)
        let backupURL: URL
        do {
            let backup = try await library.prepareBackup(in: original.id)
            backupURL = backup.url
            XCTAssertEqual(backupURL.lastPathComponent, "File pack.stickerfiesta")
            let originalPack = try StickerPackFile.parse(Data(contentsOf: originalURL))
            let saved = try StickerPackFile.parse(Data(contentsOf: backupURL))
            XCTAssertEqual(saved.collectionID, original.id)
            XCTAssertEqual(saved.cover, originalPack.cover)
            XCTAssertEqual(saved.stickers.map(\.data), originalPack.stickers.map(\.data))
            XCTAssertEqual(saved.stickers.map(\.handoffEmojis), originalPack.stickers.map(\.handoffEmojis))
            let restoredLibrary = try StickerLibrary(root: root.appendingPathComponent("restore"), processor: FakeProcessor())
            let restored = try await restoredLibrary.importFile(backupURL)
            withExtendedLifetime(backup) {
                XCTAssertEqual(restored.id, original.id)
                XCTAssertEqual(restored.parts.map(\.stickerCount), [28, 3])
                XCTAssertEqual(restored.stickerCount, 31)
            }
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: backupURL.deletingLastPathComponent().path))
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
            } catch StickerFiestaError.failure {
            }
        }
        let stored = try await library.collections()
        XCTAssertEqual(stored.map(\.id), [imported.id])
        XCTAssertEqual(stored.first?.parts, imported.parts)
    }

    func testImportsAWhatsAppFileLocallyAndKeepsItsMetadataAndOrder() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let first = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let second = try XCTUnwrap(Data(base64Encoded: "UklGRi4AAABXRUJQVlA4TCEAAAAv/8F/EAdQsihyAQMCgWR/7xmK6H/Gf/7zn//85z//+T8A"))
        let cover = try XCTUnwrap(Data(base64Encoded: fileCover))
        let url = root.appendingPathComponent("Shared.wastickers")
        try makeWasArchive([
            stored("10.webp", second), stored("title.txt", Data("Shared pack\n".utf8)),
            stored("2.webp", first), stored("author.txt", Data("Artist".utf8)),
            stored("cover.png", cover), stored("._2.webp", Data("Finder metadata".utf8)),
        ]).write(to: url)

        let collection = try await library.importFile(url)
        let pack = try XCTUnwrap(collection.parts.first)
        XCTAssertEqual(collection.title, "Shared pack")
        let payload = try await library.payload(for: pack, in: collection.id)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: payload) as? [String: Any])
        XCTAssertEqual(json["publisher"] as? String, "Artist")
        XCTAssertEqual(collection.effectiveProvider, "whatsapp")
        XCTAssertEqual(collection.stickerCount, 2)
        let assets = try await library.stickerSources(in: collection.id)
        XCTAssertEqual(try assets.stickers.map { try Data(contentsOf: $0.url) }, [first, second])
        XCTAssertEqual(assets.stickers.map(\.emojis), [["🙂"], ["🙂"]])
        let tray = try await library.cover(for: pack, in: collection.id)
        XCTAssertEqual(tray, cover)
        let again = try await library.importFile(url)
        XCTAssertEqual(again.id, collection.id)
        XCTAssertEqual(again.parts.first?.revision, pack.revision)
        let renamed = url.deletingPathExtension().appendingPathExtension("zip")
        try FileManager.default.copyItem(at: url, to: renamed)
        let recovered = try await library.importFile(renamed)
        XCTAssertEqual(recovered.id, collection.id)
        XCTAssertEqual(recovered.parts.first?.revision, pack.revision)
        XCTAssertEqual(recovered.effectiveProvider, "whatsapp")
    }

    func testWhatsAppZipCommentUsesExactFilenamesAndKeepsEmojiOrder() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let sticker = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let cover = try XCTUnwrap(Data(base64Encoded: fileCover))
        let url = root.appendingPathComponent("Shared.wastickers")
        let entries = [
            stored("10.webp", sticker), stored("2.WEBP", sticker), stored("é.webp", sticker), stored("cover.png", cover),
        ]
        let comment = Data("""
            Sticker Fiesta emojis v1
            {"10.webp":["👍","🔥"],"2.WEBP":["👨‍👩‍👧‍👦"],"2.webp":["😀"],"e\u{301}.webp":["🎉"]}
            """.utf8)
        try whatsappArchive(entries, comment: comment).write(to: url)

        let collection = try await library.importFile(url)
        let assets = try await library.stickerSources(in: collection.id)
        XCTAssertEqual(assets.stickers.map(\.emojis), [["👨‍👩‍👧‍👦"], ["👍", "🔥"], ["🙂"]])
    }

    func testInvalidWhatsAppZipCommentsKeepAllArtworkAndDefaultEmojis() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let sticker = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let cover = try XCTUnwrap(Data(base64Encoded: fileCover))
        let url = root.appendingPathComponent("Shared.wastickers")
        let entries = [stored("1.webp", sticker), stored("2.webp", sticker), stored("cover.png", cover)]
        let prefix = Data("Sticker Fiesta emojis v1\n".utf8)
        let valid = Data(#"{"1.webp":["⭐"]}"#.utf8)
        let tooMany = [#""1.webp":["⭐"]"#] + (2...31).map { #""\#($0).webp":["👍"]"# }
        let tooLong = String(repeating: "😀", count: 33)
        let tooManyJSON = "{" + tooMany.joined(separator: ",") + "}"
        let tooManyComment = prefix + Data(tooManyJSON.utf8)
        let invalid: [Data] = [
            Data("Unrecognized comment".utf8),
            prefix + Data([0xff]),
            prefix + Data(#"{"1.webp":["⭐"],"2.webp":[" "]}"#.utf8),
            prefix + Data(#"{"1.webp":["⭐"],"unknown.webp":[]}"#.utf8),
            prefix + Data(#"{"1.webp":["⭐"],"2.webp":["\#(tooLong)"]}"#.utf8),
            tooManyComment,
            prefix + valid + Data(repeating: 0x20, count: 16_384),
        ]
        for comment in invalid {
            try whatsappArchive(entries, comment: comment).write(to: url)
            let collection = try await library.importFile(url)
            let assets = try await library.stickerSources(in: collection.id)
            XCTAssertEqual(try assets.stickers.map { try Data(contentsOf: $0.url) }, [sticker, sticker])
            XCTAssertEqual(assets.stickers.map(\.emojis), [["🙂"], ["🙂"]])
        }
    }

    func testImportsCreatorArchivesLocallyInManifestOrder() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let first = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let second = try XCTUnwrap(Data(base64Encoded: "UklGRi4AAABXRUJQVlA4TCEAAAAv/8F/EAdQsihyAQMCgWR/7xmK6H/Gf/7zn//85z//+T8A"))
        let cover = try XCTUnwrap(Data(base64Encoded: fileCover))
        let manifest = try creatorManifest([
            ["image_file": "art/10.webp", "emojis": ["😀", "👍"]],
            ["image_file": "2.webp"],
            ["image_file": "art/10.webp", "emojis": ["🔥"]]
        ], tray: "tray.png")

        for (extensionName, manifestName, assetFolder) in [
            ("zip", "contents.json", "creator/pack-id/"),
            ("wastickers", "sticker_packs.wasticker", "creator/")
        ] {
            let url = root.appendingPathComponent("Shared.\(extensionName)")
            try makeWasArchive([
                stored(assetFolder + "2.webp", second), stored("creator/" + manifestName, manifest),
                stored(assetFolder + "art/10.webp", first), stored(assetFolder + "tray.png", cover),
                stored("unrelated.webp", second),
            ]).write(to: url)
            let collection = try await library.importFile(url)
            XCTAssertEqual(collection.title, "Creator pack")
            XCTAssertEqual(collection.effectiveProvider, "whatsapp")
            let assets = try await library.stickerSources(in: collection.id)
            XCTAssertEqual(try assets.stickers.map { try Data(contentsOf: $0.url) }, [first, second, first])
            XCTAssertEqual(assets.stickers.map(\.emojis), [["😀", "👍"], ["🙂"], ["🔥"]])
            let pack = try XCTUnwrap(collection.parts.first)
            let payload = try await library.payload(for: pack, in: collection.id)
            let json = try XCTUnwrap(JSONSerialization.jsonObject(with: payload) as? [String: Any])
            XCTAssertEqual(json["publisher"] as? String, "Artist")
            let importedCover = try await library.cover(for: pack, in: collection.id)
            XCTAssertEqual(importedCover, cover)
        }
    }

    func testUnrecognizedCreatorManifestsKeepOriginalBytesForConversion() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let image = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let archive = makeWasArchive([stored("1.webp", image), stored("contents.json", Data("{}".utf8))])
        for extensionName in ["zip", "wastickers"] {
            let url = root.appendingPathComponent("Unrecognized.\(extensionName)")
            try archive.write(to: url)
            guard case .needsConversion(let snapshot) = try await library.importLocalFile(url) else {
                return XCTFail("Expected the unknown archive to remain available for conversion.")
            }
            XCTAssertEqual(try Data(contentsOf: snapshot.fileURL), archive)
        }
        let collections = try await library.collections()
        XCTAssertTrue(collections.isEmpty)
    }

    func testRecognizesAnArchiveWithMultipleCreatorPacksLocally() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let image = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let otherImage = try XCTUnwrap(Data(base64Encoded: "UklGRi4AAABXRUJQVlA4TCEAAAAv/8F/EAdQsihyAQMCgWR/7xmK6H/Gf/7zn//85z//+T8A"))
        let cover = try XCTUnwrap(Data(base64Encoded: fileCover))
        let first: [String: Any] = ["identifier": "first", "name": "Creator pack", "tray_image_file": "tray.png",
                                    "stickers": [["image_file": "1.webp"]]]
        let secondSticker: [String: Any] = ["image_file": "1.webp", "emojis": ["🔥", "👍"]]
        let second: [String: Any] = ["identifier": "second#pack", "name": "Creator pack", "tray_image_file": "tray.png",
                                     "stickers": Array(repeating: secondSticker, count: 31)]
        let manifest = try JSONSerialization.data(withJSONObject: ["sticker_packs": [first, second]])
        let archive = makeWasArchive([
            stored("creator/first/1.webp", image), stored("creator/contents.json", manifest),
            stored("creator/second#pack/1.webp", otherImage), stored("creator/tray.png", cover)
        ])
        let expected = [
            WhatsAppCreatorArchiveSelection.Choice(id: "first", label: "Creator pack (first)", stickerCount: 1),
            WhatsAppCreatorArchiveSelection.Choice(id: "second#pack", label: "Creator pack (second#pack)", stickerCount: 31)
        ]
        for extensionName in ["zip", "wastickers"] {
            let url = root.appendingPathComponent("Multiple.\(extensionName)")
            try archive.write(to: url)
            guard case .chooseCreatorPack(let pending) = try await library.importLocalFile(url) else {
                return XCTFail("A recognized multi-pack creator archive should offer a local selection.")
            }
            XCTAssertEqual(pending.choices, expected)
            let existing = try await library.collections()
            XCTAssertTrue(existing.isEmpty)
        }

        let url = root.appendingPathComponent("Multiple.zip")
        guard case .chooseCreatorPack(let selection) = try await library.importLocalFile(url) else {
            return XCTFail("Expected a pack selection.")
        }
        try Data().write(to: url)
        do {
            _ = try await library.importCreatorPack("unknown", from: selection)
            XCTFail("A pack outside the selection cannot be imported.")
        } catch StickerFiestaError.failure {}

        let chosen = try await library.importCreatorPack("second#pack", from: selection)
        XCTAssertEqual(chosen.effectiveProvider, "whatsapp")
        XCTAssertEqual(chosen.stickerCount, 31)
        XCTAssertEqual(chosen.parts.map(\.stickerCount), [28, 3])
        let artwork = try await library.stickerSources(in: chosen.id)
        XCTAssertEqual(artwork.stickers.map(\.emojis), Array(repeating: ["🔥", "👍"], count: 31))
        XCTAssertEqual(try artwork.stickers.map { try Data(contentsOf: $0.url) }, Array(repeating: otherImage, count: 31))

        let other = try await library.importCreatorPack("first", from: selection)
        let repeated = try await library.importCreatorPack("second#pack", from: selection)
        XCTAssertEqual(repeated.id, chosen.id)
        XCTAssertNotEqual(other.id, chosen.id)
        let collections = try await library.collections()
        XCTAssertEqual(Set(collections.map(\.id)), [chosen.id, other.id])
    }

    func testRejectsInvalidCreatorManifestAssetsAndCountsLocally() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let image = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let cover = try XCTUnwrap(Data(base64Encoded: fileCover))
        let validManifest = try creatorManifest([["image_file": "é.webp"]])
        let sticker = stored("creator/é.webp", image)
        var oversized = sticker
        oversized.uncompressedSize = 2 * 1024 * 1024 + 1
        var overBudget = stored("unrelated.dat", Data())
        overBudget.uncompressedSize = StickerPackFile.maxFileSize
        let creator: [String: Any] = ["identifier": "same-id", "name": "Creator pack", "stickers": [["image_file": "é.webp"]]]
        let duplicateIDs = try JSONSerialization.data(withJSONObject: ["sticker_packs": [creator, creator]])
        let invalid: [(Data, [WasZIPEntry])] = [
            (Data(#"{"sticker_packs": false}"#.utf8), [sticker]),
            (duplicateIDs, [sticker]),
            (try creatorManifest([]), [sticker]),
            (try creatorManifest([["image_file": "../é.webp"]]), [stored("é.webp", image)]),
            (try creatorManifest([["image_file": "./é.webp"]]), [sticker]),
            (try creatorManifest([["image_file": "art//é.webp"]]), [stored("creator/art/é.webp", image)]),
            (try creatorManifest([["image_file": "art\né.webp"]]), [stored("creator/art\né.webp", image)]),
            (try creatorManifest([["image_file": "É.webp"]]), [sticker]),
            (try creatorManifest([["image_file": "e\u{301}.webp"]]), [sticker]),
            (try creatorManifest([["image_file": "é.webp"]], tray: "missing.png"), [sticker]),
            (try creatorManifest(Array(repeating: ["image_file": "é.webp"], count: 501)), [sticker]),
            (validManifest, []),
            (validManifest, [sticker, sticker]),
            (validManifest, [sticker, stored("creator/./é.webp", image)]),
            (validManifest, [sticker, stored("creator/art/./\u{301}é.webp", image)]),
            (validManifest, [sticker, stored("creator/e\u{301}.webp", image)]),
            (validManifest, [sticker, stored("creator/pack-id/é.webp", image)]),
            (try creatorManifest([["image_file": "é.webp"], ["image_file": "pack-id/é.webp"]]),
                [stored("creator/pack-id/é.webp", image)]),
            (validManifest, [sticker, stored("creator/sticker_packs.wasticker", validManifest)]),
            (validManifest, [oversized]),
            (validManifest, [sticker, overBudget]),
            (try creatorManifest([["image_file": "é.webp", "emojis": ["😀", "😀", "😀", "😀"]]]), [sticker]),
        ]
        for extensionName in ["zip", "wastickers"] {
            let url = root.appendingPathComponent("Invalid.\(extensionName)")
            for (index, fixture) in invalid.enumerated() {
                let (manifest, entries) = fixture
                try makeWasArchive([
                    stored("creator/contents.json", manifest),
                    stored("cover.png", cover), stored("decoy.webp", image),
                ] + entries).write(to: url)
                do {
                    _ = try await library.importLocalFile(url)
                    XCTFail("Invalid creator archive \(index) must fail locally.")
                } catch StickerFiestaError.failure {}
            }
        }
        let collections = try await library.collections()
        XCTAssertTrue(collections.isEmpty)
    }

    func testRestoresACombinedWhatsAppZipLocallyInPartOrder() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let first = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let last = try XCTUnwrap(Data(base64Encoded: "UklGRi4AAABXRUJQVlA4TCEAAAAv/8F/EAdQsihyAQMCgWR/7xmK6H/Gf/7zn//85z//+T8A"))
        let cover = try XCTUnwrap(Data(base64Encoded: fileCover))
        func part(_ index: Int, count: Int, sticker: Data, author: String = "Artist") -> Data {
            let stickers = (1...count).map { stored("\($0).webp", sticker) }
            let entries = stickers + [
                stored("title.txt", Data("Fiesta (\(index)/2)".utf8)),
                stored("author.txt", Data(author.utf8)), stored("cover.png", cover),
            ]
            guard index == 2 else { return makeWasArchive(entries) }
            return whatsappArchive(entries, comment: Data("""
                Sticker Fiesta emojis v1
                {"2.webp":["🙌","🎉"]}
                """.utf8))
        }
        let url = root.appendingPathComponent("Combined.zip")
        let beginning = stored("z.wastickers", part(1, count: 28, sticker: first))
        try makeWasArchive([stored("folder/a.wastickers", part(2, count: 3, sticker: last)), beginning]).write(to: url)
        let collection = try await library.importFile(url)
        XCTAssertEqual(collection.title, "Fiesta")
        XCTAssertEqual(collection.effectiveProvider, "whatsapp")
        XCTAssertEqual(collection.parts.map(\.stickerCount), [28, 3])
        let assets = try await library.stickerSources(in: collection.id)
        XCTAssertEqual(try assets.stickers.map { try Data(contentsOf: $0.url) },
                       Array(repeating: first, count: 28) + Array(repeating: last, count: 3))
        XCTAssertEqual(assets.stickers.map(\.emojis),
                       Array(repeating: ["🙂"], count: 29) + [["🙌", "🎉"], ["🙂"]])

        let renamed = root.appendingPathComponent("Combined.wastickers")
        try FileManager.default.copyItem(at: url, to: renamed)
        let recovered = try await library.importFile(renamed)
        XCTAssertEqual(recovered.id, collection.id)
        XCTAssertEqual(recovered.parts.map(\.stickerCount), [28, 3])

        for entries in [[beginning],
                        [beginning, stored("a.wastickers", part(1, count: 3, sticker: last))],
                        [beginning, stored("a.wastickers", part(2, count: 3, sticker: last, author: "Other"))]] {
            try makeWasArchive(entries).write(to: url)
            do {
                _ = try await library.importLocalFile(url)
                XCTFail("An invalid bundle must be rejected locally.")
            } catch {
                XCTAssertTrue(error.localizedDescription.contains("WhatsApp"))
            }
        }
        let saved = try await library.collections()
        XCTAssertEqual(saved.map(\.id), [collection.id])
    }

    func testLargeMixedWhatsAppFileKeepsItsAnimationsAcrossParts() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let still = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let webp = try XCTUnwrap(StickerWebP(still))
        let animated = try XCTUnwrap(webp.holdingStill())
        let cover = try XCTUnwrap(Data(base64Encoded: fileCover))
        let entries = (1...31).reversed().map { stored("\($0).webp", $0 == 31 ? animated : still) }
        let url = root.appendingPathComponent("Mixed.wastickers")
        try makeWasArchive(entries + [stored("tray.png", cover)]).write(to: url)

        let collection = try await library.importFile(url)
        XCTAssertEqual(collection.parts.map(\.stickerCount), [28, 3])
        XCTAssertEqual(collection.stickerCount, 31)
        XCTAssertTrue(collection.parts.allSatisfy(\.animated))
        let assets = try await library.stickerSources(in: collection.id)
        XCTAssertEqual(try assets.stickers.map { try Data(contentsOf: $0.url) },
                       Array(repeating: animated, count: 31))

        let first = try XCTUnwrap(collection.parts.first)
        let last = try XCTUnwrap(collection.parts.last)
        XCTAssertNil(collection.whatsAppResumePartID)
        try await library.recordHandoff(last, in: collection.id)
        let reopened = try StickerLibrary(root: root, processor: FakeProcessor())
        let opened = try await reopened.collections()
        XCTAssertEqual(opened.first?.confirmedStickerCount, 0)
        XCTAssertEqual(opened.first?.whatsAppResumePartID, last.id)
        try await reopened.recordConfirmation(last, in: collection.id)
        let partial = try await reopened.collections()
        XCTAssertEqual(partial.first?.confirmedStickerCount, 3)
        XCTAssertEqual(partial.first?.whatsAppResumePartID, first.id)

        try await reopened.recordHandoff(first, in: collection.id)
        try await reopened.recordConfirmation(first, in: collection.id)
        let complete = try await reopened.collections()
        XCTAssertEqual(complete.first?.confirmedStickerCount, 31)
        XCTAssertNil(complete.first?.whatsAppResumePartID)

        let undone = try await reopened.recordConfirmation(last, in: collection.id, confirmed: false)
        XCTAssertEqual(undone.confirmedStickerCount, 28)
        XCTAssertEqual(undone.confirmedPartCount, 1)
        XCTAssertEqual(undone.whatsAppResumePartID, last.id)
        let saved = try await reopened.collections()
        XCTAssertEqual(saved.first?.parts, undone.parts)
    }

    func testGenericAndChatZIPsKeepTheirOriginalBytesForConversion() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let image = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let url = root.appendingPathComponent("Shared.zip")
        for entries in [[stored("1.webp", image)],
                        [stored("STK-20260101-WA0001.webp", image), stored("_chat.txt", Data("Chat transcript".utf8))]] {
            let expected = makeWasArchive(entries)
            try expected.write(to: url)
            let snapshotURL: URL
            do {
                guard case .needsConversion(let selected) = try await library.importLocalFile(url, provider: "whatsapp") else {
                    return XCTFail("A ZIP without pack metadata must go through conversion.")
                }
                snapshotURL = selected.fileURL
                XCTAssertNotEqual(snapshotURL, url)
                XCTAssertEqual(selected.byteCount, expected.count)
                XCTAssertEqual(selected.filename, "Shared.zip")
                try Data(repeating: 0, count: expected.count).write(to: url)
                try withExtendedLifetime(selected) {
                    XCTAssertEqual(try Data(contentsOf: snapshotURL), expected)
                }
            }
            XCTAssertFalse(FileManager.default.fileExists(atPath: snapshotURL.path))
        }
        let collections = try await library.collections()
        XCTAssertTrue(collections.isEmpty)
    }

    func testFailedWhatsAppConversionDiscardsStagedStickers() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let image = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let processor = ArchiveStageProcessor(root: root, converted: image)
        let library = try StickerLibrary(root: root, processor: processor)
        let url = root.appendingPathComponent("Interrupted.wastickers")
        try makeWasArchive([stored("1.png", Data("first".utf8)), stored("2.png", Data("second".utf8))]).write(to: url)

        do {
            _ = try await library.importFile(url)
            XCTFail("The failed import must not publish")
        } catch StickerFiestaError.failure(let message) {
            XCTAssertEqual(message, "Second conversion failed.")
        }
        let stagedFirst = await processor.sawStagedSticker
        XCTAssertTrue(stagedFirst)
        let collections = try await library.collections()
        XCTAssertTrue(collections.isEmpty)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: root.path), [url.lastPathComponent])
    }

    func testRejectsOversizedFilesBeforeConversion() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let url = root.appendingPathComponent("Large.zip")
        try Data().write(to: url)
        let handle = try FileHandle(forWritingTo: url)
        try handle.truncate(atOffset: UInt64(StickerPackFile.maxFileSize) + 1)
        try handle.close()
        do {
            _ = try await library.importLocalFile(url)
            XCTFail("Oversized files must not reach conversion.")
        } catch StickerFiestaError.failure(let message) {
            XCTAssertTrue(message.contains("128 MiB"))
        }
    }

    func testInvalidWhatsAppArchivesDoNotPublishPartialCollections() async throws {
        let root = temporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let library = try StickerLibrary(root: root, processor: FakeProcessor())
        let image = try XCTUnwrap(Data(base64Encoded: fileSticker))
        let url = root.appendingPathComponent("Invalid.wastickers")
        var damaged = stored("2.webp", image)
        damaged.checksum ^= 1
        for entries in [[stored("1.webp", image), damaged],
                        [stored("1.webp", image), stored("1.WEBP", image)],
                        [stored("../outside.webp", image)]] {
            try makeWasArchive(entries).write(to: url)
            do {
                _ = try await library.importFile(url)
                XCTFail("The invalid archive was published")
            } catch StickerFiestaError.failure {}
        }
        let renamed = root.appendingPathComponent("Invalid.zip")
        try makeWasArchive([stored("title.txt", Data("Broken pack".utf8)), damaged]).write(to: renamed)
        do {
            _ = try await library.importLocalFile(renamed)
            XCTFail("A recognized WhatsApp pack with a corrupt sticker must not reach conversion.")
        } catch StickerFiestaError.failure {}
        let collections = try await library.collections()
        XCTAssertTrue(collections.isEmpty)
    }

    private func creatorManifest(_ stickers: [[String: Any]], tray: String? = nil) throws -> Data {
        var pack: [String: Any] = [
            "identifier": "pack-id", "name": "Creator pack", "publisher": "Artist", "stickers": stickers
        ]
        pack["tray_image_file"] = tray
        return try JSONSerialization.data(withJSONObject: ["sticker_packs": [pack]])
    }

    private func whatsappArchive(_ entries: [WasZIPEntry], comment: Data) -> Data {
        var archive = makeWasArchive(entries)
        archive.removeLast(2)
        let length = UInt16(comment.count).littleEndian
        withUnsafeBytes(of: length) { archive.append(contentsOf: $0) }
        archive.append(comment)
        return archive
    }

    private func stored(_ name: String, _ contents: Data) -> WasZIPEntry {
        let checksum = contents.withUnsafeBytes { bytes in
            crc32(0, bytes.bindMemory(to: Bytef.self).baseAddress, uInt(bytes.count))
        }
        return WasZIPEntry(name: name, payload: contents, uncompressedSize: contents.count,
                           checksum: UInt32(checksum), method: 0)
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

private actor CountingFeed: StickerFeed {
    let stickers: [RemoteSticker]
    private(set) var fetchCounts: [String: Int] = [:]

    init(stickers: [RemoteSticker]) {
        self.stickers = stickers
    }

    func fetchSet(_ name: String) async throws -> RemoteSet {
        RemoteSet(title: "Example", stickers: stickers)
    }

    func fetchSticker(_ sticker: RemoteSticker) async throws -> Data {
        fetchCounts[sticker.fileID, default: 0] += 1
        try await Task.sleep(nanoseconds: 20_000_000)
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

private actor ArchiveStageProcessor: StickerProcessor {
    let root: URL
    let converted: Data
    private(set) var sawStagedSticker = false

    init(root: URL, converted: Data) {
        self.root = root
        self.converted = converted
    }

    func convert(_ data: Data, format: StickerFormat, animated: Bool) async throws -> Data {
        if data == Data("first".utf8) { return converted }
        let staging = try FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)
            .filter { $0.lastPathComponent.hasPrefix(".wastickers-import-") }
        let files = try staging.flatMap { try FileManager.default.contentsOfDirectory(at: $0, includingPropertiesForKeys: nil) }
        sawStagedSticker = try files.contains { try Data(contentsOf: $0) == converted }
        throw StickerFiestaError.failure("Second conversion failed.")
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
