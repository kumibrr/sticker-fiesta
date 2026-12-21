import Foundation
#if canImport(CryptoKit)
import CryptoKit
#endif

public struct StickerCollection: Codable, Identifiable, Sendable {
    public let id: String
    public let telegramName: String
    public fileprivate(set) var title: String
    public fileprivate(set) var stickerCount: Int
    public fileprivate(set) var lastChecked: Date?
    public fileprivate(set) var lastError: String?
    public fileprivate(set) var parts: [StickerPack]
    public fileprivate(set) var retiredParts: Bool
    fileprivate let filePublisher: String?
    public fileprivate(set) var provider: String?
    fileprivate var whatsAppRevisionReviewPending: Bool?

    public var isFileImport: Bool { StickerPackFile.isCollectionID(id) }
    public var confirmedPartCount: Int { parts.filter(\.confirmed).count }
    public var needsWhatsAppRevisionReview: Bool { whatsAppRevisionReviewPending == true }

    public var confirmedStickerCount: Int {
        // A set with fewer than three originals has repeated stickers in its WhatsApp payload.
        min(stickerCount, parts.lazy.filter(\.confirmed).map(\.stickerCount).reduce(0, +))
    }

    public var whatsAppResumePartID: String? {
        guard needsWhatsAppRevisionReview ||
                (parts.count > 1 && parts.contains(where: { $0.opened || $0.confirmed })) else { return nil }
        return (parts.first { $0.opened && !$0.confirmed } ?? parts.first { !$0.confirmed })?.id
    }

    fileprivate func pendingWhatsAppReview(afterUpdating revisedParts: [StickerPack]) -> Bool? {
        guard revisedParts.contains(where: { !$0.confirmed }) else { return nil }
        if needsWhatsAppRevisionReview { return true }
        // A replaced part loses its confirmation and open state, but the collection still needs review.
        guard whatsAppResumePartID != nil, parts.map(\.revision) != revisedParts.map(\.revision) else { return nil }
        return true
    }

    /// Zero-based ranges of original stickers in the same order as `parts`.
    public var whatsAppPartRanges: [Range<Int>] {
        var start = 0
        return parts.map { part in
            let end = min(start + part.stickerCount, stickerCount)
            defer { start = end }
            return start..<end
        }
    }

    public var effectiveProvider: String {
        if let provider, !provider.isEmpty { return provider }
        return isFileImport ? "files" : "telegram"
    }

    public var providerLabel: String {
        switch effectiveProvider {
        case "whatsapp": return "WhatsApp"
        case "telegram": return "Telegram"
        case "signal": return "Signal"
        case "discord": return "Discord"
        case "matrix": return "Matrix"
        case "slack": return "Slack"
        case "teams", "teams-api": return "Microsoft Teams"
        case "line", "line-animated": return "LINE"
        default: return "Pack file"
        }
    }
}

public struct StickerPack: Codable, Identifiable, Equatable, Sendable {
    public let id: String
    public let title: String
    public let revision: UUID
    public let animated: Bool
    fileprivate var openedInWhatsApp: Bool
    fileprivate var pendingHandoffID: UUID?
    fileprivate var confirmationRecorded: Bool?
    fileprivate let stickers: [CachedSticker]
    fileprivate let tray: String

    private enum CodingKeys: String, CodingKey {
        case id, title, revision, animated, pendingHandoffID, confirmationRecorded, stickers, tray
        case openedInWhatsApp = "opened"
    }

    public var opened: Bool { openedInWhatsApp || pendingHandoffID != nil }
    public var confirmed: Bool { confirmationRecorded == true }
    public var stickerCount: Int { stickers.count }

    fileprivate mutating func acknowledgeHandoff() {
        openedInWhatsApp = true
        pendingHandoffID = nil
    }
}

public struct WhatsAppHandoffAttempt: Sendable {
    public let payload: Data
    public let collection: StickerCollection
    fileprivate let partID: String
    fileprivate let revision: UUID
    fileprivate let pendingID: UUID?
}

public struct StickerSource: Sendable {
    public let url: URL
    public let emojis: [String]
}

public final class StickerExportFile: Sendable {
    public let url: URL
    public let title: String
    public let byteCount: Int

    fileprivate init(url: URL, title: String, byteCount: Int) {
        self.url = url
        self.title = title
        self.byteCount = byteCount
    }

    deinit { try? FileManager.default.removeItem(at: url.deletingLastPathComponent()) }
}

public enum LocalStickerImport: Sendable {
    case imported(StickerCollection)
    case chooseCreatorPack(WhatsAppCreatorArchiveSelection)
    case needsConversion(StickerImportSnapshot)
}

public struct WhatsAppCreatorArchiveSelection: Sendable {
    public typealias Choice = ArchivePackChoice
    public let choices: [Choice]
    fileprivate let snapshot: StickerImportSnapshot
}

public struct ArchivePackChoice: Identifiable, Decodable, Equatable, Sendable {
    public let id: String
    public let label: String
    public let stickerCount: Int?

    private enum CodingKeys: String, CodingKey {
        case id, label
        case stickerCount = "sticker_count"
    }
}

private struct CachedSticker: Codable, Equatable, Sendable {
    let asset: String
    let emoji: String
    let additionalEmojis: [String]?

    var emojis: [String] { [emoji] + (additionalEmojis ?? []) }
}

enum PackRules {
    static func parts<T>(_ stickers: [T], previousSizes: [Int] = []) throws -> [[T]] {
        guard let last = stickers.last else {
            throw StickerFiestaError.failure("The Telegram set is empty.")
        }
        if stickers.count < 3 {
            return [stickers + Array(repeating: last, count: 3 - stickers.count)]
        }
        let partCount = (stickers.count + 29) / 30
        let canKeepBoundaries = previousSizes.count == partCount
        var result: [[T]] = []
        var offset = 0
        while offset < stickers.count {
            let remaining = stickers.count - offset
            var count = (31...32).contains(remaining) ? remaining - 3 : min(remaining, 30)
            let remainingParts = partCount - result.count - 1
            if canKeepBoundaries && remainingParts > 0 {
                let oldCount = previousSizes[result.count]
                let tail = remaining - oldCount
                if (3...30).contains(oldCount) && (3 * remainingParts...30 * remainingParts).contains(tail) {
                    count = oldCount
                }
            }
            result.append(Array(stickers[offset..<(offset + count)]))
            offset += count
        }
        return result
    }

    static func title(_ name: String, part: Int, total: Int) -> String {
        let suffix = total > 1 ? " (\(part)/\(total))" : ""
        var shortened = ""
        var length = suffix.utf16.count
        for character in name {
            let count = String(character).utf16.count
            if length + count > 128 { break }
            shortened.append(character)
            length += count
        }
        return shortened + suffix
    }
}

public actor StickerLibrary {
    private static let hexDigits = Array("0123456789abcdef".utf8)

    private let root: URL
    private let processor: any StickerProcessor
    private var syncing: Set<String> = []

    public init(root: URL, processor: any StickerProcessor) throws {
        self.root = root
        self.processor = processor
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    }

    public func collections() throws -> [StickerCollection] {
        try snapshot().collections
    }

    public func snapshot() throws -> (collections: [StickerCollection], unreadableIDs: Set<String>) {
        let directories = try FileManager.default.contentsOfDirectory(at: root,
            includingPropertiesForKeys: nil, options: [.skipsHiddenFiles])
        var collections: [StickerCollection] = []
        collections.reserveCapacity(directories.count)
        var unreadableIDs: Set<String> = []
        for directory in directories {
            let id = directory.lastPathComponent
            guard Self.isCollectionID(id) else { continue }
            do {
                if let collection = try readIndex(in: directory, id: id) { collections.append(collection) }
            } catch is DecodingError {
                unreadableIDs.insert(id)
            }
        }
        collections.sort { $0.title.localizedStandardCompare($1.title) == .orderedAscending }
        return (collections, unreadableIDs)
    }

    public func track(_ link: String) throws -> StickerCollection {
        let name = try SetLink.name(from: link)
        if let previous = try read(name.lowercased()) { return previous }
        let entry = pendingTelegramSet(named: name)
        try save(entry)
        return entry
    }

    public func trackAndSync(_ link: String, from feed: any StickerFeed) async throws -> StickerCollection {
        let name = try SetLink.name(from: link)
        let previous: StickerCollection
        do {
            previous = try track(name)
        } catch is DecodingError {
            // Leave the unreadable index in place until the requested sync can replace it.
            return try await sync(pendingTelegramSet(named: name), from: feed, repairing: true)
        }
        return try await sync(previous, from: feed)
    }

    private func pendingTelegramSet(named name: String) -> StickerCollection {
        StickerCollection(id: name.lowercased(), telegramName: name, title: name, stickerCount: 0,
                          lastChecked: nil, lastError: nil, parts: [], retiredParts: false,
                          filePublisher: nil, provider: "telegram")
    }

    public func importFile(_ url: URL, provider: String = "files") async throws -> StickerCollection {
        switch try await importLocalFile(url, provider: provider) {
        case .imported(let collection):
            return collection
        case .chooseCreatorPack:
            throw StickerFiestaError.failure("Choose a pack in this archive.")
        case .needsConversion:
            throw StickerFiestaError.failure("Select a .stickerfiesta or .wastickers file.")
        }
    }

    public func importLocalFile(_ url: URL, provider: String = "files") async throws -> LocalStickerImport {
        try Task.checkCancellation()
        let snapshot = try StickerPackFile.stageLocalContents(url)
        defer { withExtendedLifetime(snapshot) {} }
        let fileExtension = url.pathExtension.lowercased()
        let explicitWhatsApp = fileExtension == "wastickers"
        let prefix: Data
        do {
            let input = try FileHandle(forReadingFrom: snapshot.fileURL)
            defer { try? input.close() }
            prefix = try input.read(upToCount: 4) ?? Data()
        }
        if fileExtension == "stickerfiesta" || (!explicitWhatsApp && prefix.first == UInt8(ascii: "{")) {
            let data = try Data(contentsOf: snapshot.fileURL, options: .alwaysMapped)
            return .imported(try importData(data, provider: provider))
        }

        if explicitWhatsApp || prefix.starts(with: [0x50, 0x4b, 0x03, 0x04]) {
            let data = try Data(contentsOf: snapshot.fileURL, options: .alwaysMapped)
            do {
                if let archive = try WhatsAppStickerArchive.parse(data, requiresMetadata: !explicitWhatsApp) {
                    return .imported(try await importWhatsAppArchive(archive, id: Self.sha256Hex(data)))
                }
            } catch let selection as WhatsAppStickerArchive.SelectionRequired {
                return .chooseCreatorPack(.init(choices: selection.choices, snapshot: snapshot))
            }
        }
        return .needsConversion(snapshot)
    }

    public func importCreatorPack(_ id: String, from selection: WhatsAppCreatorArchiveSelection) async throws -> StickerCollection {
        try Task.checkCancellation()
        guard selection.choices.contains(where: { $0.id == id }) else {
            throw StickerFiestaError.failure("The selected pack is not in this archive.")
        }
        let data = try Data(contentsOf: selection.snapshot.fileURL, options: .alwaysMapped)
        guard let archive = try WhatsAppStickerArchive.parse(data, requiresMetadata: true, creatorPackID: id) else {
            throw StickerFiestaError.failure("The selected pack is not in this archive.")
        }
        let archiveHash = Self.sha256Hex(data)
        return try await importWhatsAppArchive(archive, id: Self.sha256Hex("whatsapp-creator\0\(archiveHash)\0\(id)"))
    }

    public func importData(_ data: Data, provider: String = "files") throws -> StickerCollection {
        try publish(StickerPackFile.parse(data), provider: provider)
    }

    private func importWhatsAppArchive(_ archive: WhatsAppStickerArchive, id: String) async throws -> StickerCollection {
        let animated = try archive.validateAndCheckAnimation()
        let limit = animated ? 500_000 : 100_000
        let staging = root.appendingPathComponent(".wastickers-import-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: staging, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: staging) }
        var stickers: [(file: URL, emojis: [String])] = []
        for index in 0..<archive.stickerCount {
            try Task.checkCancellation()
            let original = try archive.sticker(at: index)
            let webp = StickerWebP(original)
            let output: Data
            if let webp, webp.isAnimated {
                guard webp.isValidAnimation else {
                    throw StickerFiestaError.failure("Sticker \(index + 1) is outside the WhatsApp animation limits.")
                }
                output = original
            } else if webp?.isValidStaticSticker == true, !animated, original.count <= limit {
                output = original
            } else if animated, let still = webp?.holdingStill() {
                output = still
            } else {
                output = try await processor.convert(original, format: .still, animated: animated)
            }
            guard output.count <= limit, let image = StickerWebP(output),
                  animated ? image.isValidAnimation : image.isValidStaticSticker else {
                throw StickerFiestaError.failure("Sticker \(index + 1) could not be prepared for WhatsApp.")
            }
            let file = staging.appendingPathComponent("\(index).webp")
            try output.write(to: file)
            stickers.append((file, archive.emojis(at: index)))
        }
        let cover: Data
        if let original = archive.cover, StickerPackFile.validCover(original) {
            cover = original
        } else {
            cover = try await processor.tray(from: Data(contentsOf: stickers[0].file))
        }
        guard StickerPackFile.validCover(cover) else {
            throw StickerFiestaError.failure("The pack cover could not be prepared for WhatsApp.")
        }
        try Task.checkCancellation()
        return try publish(id: "file_" + id, title: archive.title, publisher: archive.publisher,
                           animated: animated, cover: cover, stickers: stickers, provider: "whatsapp") { sticker in
            try StickerPackFile.Sticker(data: Data(contentsOf: sticker.file), emojis: sticker.emojis)
        }
    }

    public func importWhatsAppPack(_ pack: WhatsAppCatalogPack) async throws -> StickerCollection {
        guard !pack.stickers.isEmpty else {
            throw StickerFiestaError.failure("This WhatsApp sticker pack is empty.")
        }
        let animated = pack.stickers.contains {
            $0.format == "was" || StickerWebP($0.data)?.isAnimated == true
        }
        let limit = animated ? 500_000 : 100_000
        var converted: [StickerPackFile.Sticker] = []
        for item in pack.stickers {
            try Task.checkCancellation()
            let webp: Data
            if item.format == "was" {
                let json = try WhatsAppPackClient.unwrapWasToLottieJSON(item.data)
                webp = try await processor.convert(json, format: .tgs, animated: true)
            } else if let existing = StickerWebP(item.data),
                      (animated ? existing.isValidAnimation : existing.isValidStaticSticker) {
                webp = item.data
            } else {
                webp = try await processor.convert(item.data, format: .still, animated: animated)
            }
            guard (1...limit).contains(webp.count) else {
                throw StickerFiestaError.failure("A sticker exceeds WhatsApp’s size limit.")
            }
            converted.append(StickerPackFile.Sticker(data: webp, emojis: [item.emoji]))
        }
        let cover = try await processor.tray(from: converted[0].data)
        let hashHex = Self.sha256Hex("whatsapp\0https://wa.me/stickerpack/\(pack.packID)")
        let file = StickerPackFile(
            schema: 1,
            id: hashHex,
            title: pack.title,
            publisher: pack.publisher,
            animated: animated,
            cover: cover,
            stickers: converted
        )
        return try publish(file, provider: "whatsapp")
    }

    public func prepareBackup(in id: String) throws -> StickerExportFile {
        try prepareExport(in: id, preservingImportedID: true)
    }

    public func prepareTransfer(in id: String) throws -> StickerExportFile {
        try prepareExport(in: id, preservingImportedID: false)
    }

    private func prepareExport(in id: String, preservingImportedID: Bool) throws -> StickerExportFile {
        guard let collection = try read(id) else { throw StickerFiestaError.packMissing }
        try Task.checkCancellation()
        let files = FileManager.default
        let directory = files.temporaryDirectory.appendingPathComponent("StickerFiestaExport-\(UUID().uuidString)", isDirectory: true)
        let separators = CharacterSet.controlCharacters.union(.newlines)
            .union(CharacterSet(charactersIn: "/\\:*?\"<>|"))
        let safeTitle = collection.title.components(separatedBy: separators).joined(separator: "_")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let shortened = String(String.UnicodeScalarView(safeTitle.unicodeScalars.prefix(50)))
        let filename = shortened.isEmpty || shortened == "." || shortened == ".." ? "Sticker pack" : shortened
        let url = directory.appendingPathComponent(filename + ".stickerfiesta")
        try files.createDirectory(at: directory, withIntermediateDirectories: false)
        do {
            guard files.createFile(atPath: url.path, contents: nil) else {
                throw CocoaError(.fileWriteUnknown)
            }
            let output = try FileHandle(forWritingTo: url)
            defer { try? output.close() }
            let byteCount = try writeExport(collection, preservingImportedID: preservingImportedID, to: output)
            try output.close()
            return StickerExportFile(url: url, title: collection.title, byteCount: byteCount)
        } catch {
            try? files.removeItem(at: directory)
            throw error
        }
    }

    private func writeExport(_ collection: StickerCollection, preservingImportedID: Bool,
                             to output: FileHandle) throws -> Int {
        guard let firstPart = collection.parts.first else { throw StickerFiestaError.packMissing }
        let assets = try assetDirectory(collection.id)
        let cover = try Data(contentsOf: assets.appendingPathComponent(firstPart.tray))
        let originals = collection.parts.lazy.flatMap(\.stickers).prefix(collection.stickerCount)
        guard (1...500).contains(collection.stickerCount), originals.count == collection.stickerCount else {
            throw StickerFiestaError.failure("The collection needs between 1 and 500 stickers to export.")
        }
        let identifier = preservingImportedID && StickerPackFile.isCollectionID(collection.id)
            ? String(collection.id.dropFirst("file_".count))
            : Self.sha256Hex("export\0\(collection.id)\0\(collection.title)")
        let header = ExportPackHeader(
            schema: 1,
            id: identifier,
            title: collection.title,
            publisher: collection.filePublisher ?? "Sticker Fiesta",
            animated: firstPart.animated,
            cover: cover
        )
        let encoder = JSONEncoder()
        var total = 0
        let bufferLimit = 256 * 1024
        var buffer = Data(capacity: bufferLimit)
        func append(_ bytes: Data) throws {
            guard bytes.count <= StickerPackFile.maxFileSize - total else {
                throw StickerFiestaError.failure("The sticker file exceeds 128 MiB.")
            }
            if !buffer.isEmpty, buffer.count + bytes.count > bufferLimit {
                try output.write(contentsOf: buffer)
                buffer.removeAll(keepingCapacity: true)
            }
            if bytes.count >= bufferLimit {
                try output.write(contentsOf: bytes)
            } else {
                buffer.append(bytes)
            }
            total += bytes.count
        }
        try append(encoder.encode(header).dropLast())
        try append(Data(",\"stickers\":[".utf8))
        let limit = firstPart.animated ? 500_000 : 100_000
        for (index, sticker) in originals.enumerated() {
            try Task.checkCancellation()
            let bytes = try Data(contentsOf: assets.appendingPathComponent(sticker.asset))
            guard (1...limit).contains(bytes.count) else {
                throw StickerFiestaError.failure("Sticker \(index + 1) is outside the sticker file size limits.")
            }
            if index != 0 { try append(Data(",".utf8)) }
            try append(encoder.encode(ExportSticker(data: bytes, emojis: sticker.emojis)))
        }
        try append(Data("]}".utf8))
        try output.write(contentsOf: buffer)
        return total
    }

    private func publish(_ source: StickerPackFile, provider: String = "files") throws -> StickerCollection {
        try publish(id: source.collectionID, title: source.title, publisher: source.publisher,
                    animated: source.animated, cover: source.cover, stickers: source.stickers, provider: provider) { $0 }
    }

    private func publish<Asset>(id: String, title sourceTitle: String, publisher: String?, animated: Bool,
                                cover: Data, stickers: [Asset], provider: String,
                                readSticker: (Asset) throws -> StickerPackFile.Sticker) throws -> StickerCollection {
        let previous: StickerCollection?
        do {
            previous = try read(id)
        } catch is DecodingError {
            previous = nil
        }
        let batches = try PackRules.parts(stickers, previousSizes: previous?.parts.map(\.stickerCount) ?? [])
        let assets = try assetDirectory(id)
        let publisherName = PackRules.title(publisher ?? "", part: 1, total: 1)
        let publishedBy = publisherName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? "Sticker Fiesta" : publisherName
        let oldParts = Dictionary(uniqueKeysWithValues: (previous?.parts ?? []).map { ($0.id, $0) })

        var created: [URL] = []
        var published = false
        defer {
            if !published {
                for directory in created { try? FileManager.default.removeItem(at: directory) }
            }
        }

        var parts: [StickerPack] = []
        for (index, batch) in batches.enumerated() {
            try Task.checkCancellation()
            let number = index + 1
            let identifier = Self.partID(id, animated: animated, number: number)
            let title = PackRules.title(sourceTitle, part: number, total: batches.count)
            if let old = oldParts[identifier], previous?.filePublisher == publishedBy, old.title == title,
               old.stickers.count == batch.count,
               cover == (try? Data(contentsOf: assets.appendingPathComponent(old.tray))),
               try zip(old.stickers, batch).allSatisfy({ cached, incomingAsset in
                   let incoming = try readSticker(incomingAsset)
                   return cached.emojis == incoming.handoffEmojis
                       && incoming.data == (try? Data(contentsOf: assets.appendingPathComponent(cached.asset)))
               }) {
                parts.append(old)
                continue
            }

            let revision = UUID()
            let directory = assets.appendingPathComponent(revision.uuidString, isDirectory: true)
            created.append(directory)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            let tray = "\(revision.uuidString)/cover.png"
            try cover.write(to: assets.appendingPathComponent(tray))
            let cachedStickers = try batch.enumerated().map { offset, incomingAsset in
                try Task.checkCancellation()
                let incoming = try readSticker(incomingAsset)
                let asset = "\(revision.uuidString)/\(offset).webp"
                try incoming.data.write(to: assets.appendingPathComponent(asset))
                let emojis = incoming.handoffEmojis
                return CachedSticker(asset: asset, emoji: emojis[0], additionalEmojis: Array(emojis.dropFirst()))
            }
            parts.append(StickerPack(id: identifier, title: title, revision: revision, animated: animated,
                                     openedInWhatsApp: false, stickers: cachedStickers, tray: tray))
        }

        if let previous, previous.title == sourceTitle, previous.stickerCount == stickers.count,
           previous.parts == parts, previous.effectiveProvider == provider { return previous }

        try Task.checkCancellation()
        let retired = Set(oldParts.keys).subtracting(parts.map(\.id))
        let entry = StickerCollection(id: id, telegramName: "", title: sourceTitle,
                                      stickerCount: stickers.count, lastChecked: Date(), lastError: nil,
                                      parts: parts, retiredParts: previous?.retiredParts == true || !retired.isEmpty,
                                      filePublisher: publishedBy, provider: provider,
                                      whatsAppRevisionReviewPending: previous?.pendingWhatsAppReview(afterUpdating: parts))
        try save(entry)
        published = true

        let previousRevisions = Set(oldParts.values.map(\.revision))
        for revision in previousRevisions.subtracting(parts.map(\.revision)) {
            try? FileManager.default.removeItem(at: assets.appendingPathComponent(revision.uuidString))
        }
        return entry
    }

    public func remove(_ id: String) throws {
        let directory = try directory(id)
        guard !syncing.contains(id) else { throw StickerFiestaError.busy }
        if FileManager.default.fileExists(atPath: directory.path) {
            let tombstone = root.appendingPathComponent(".removed-" + UUID().uuidString, isDirectory: true)
            try FileManager.default.moveItem(at: directory, to: tombstone)
            try? FileManager.default.removeItem(at: tombstone)
        }
    }

    public func sync(_ id: String, from feed: any StickerFeed) async throws -> StickerCollection {
        guard let previous = try read(id) else { throw StickerFiestaError.packMissing }
        return try await sync(previous, from: feed)
    }

    private func sync(_ previous: StickerCollection, from feed: any StickerFeed,
                      repairing: Bool = false) async throws -> StickerCollection {
        guard !previous.isFileImport else {
            throw StickerFiestaError.failure("Import an updated .stickerfiesta file to update this pack.")
        }
        let id = previous.id
        guard syncing.insert(id).inserted else { throw StickerFiestaError.busy }
        defer { syncing.remove(id) }
        do {
            let remote = try await feed.fetchSet(previous.telegramName)
            let animated = remote.stickers.contains { $0.format != .still }
            let batches = try PackRules.parts(remote.stickers, previousSizes: previous.parts.map(\.stickerCount))
            let assets = try assetDirectory(id)
            try FileManager.default.createDirectory(at: assets, withIntermediateDirectories: true)

            var work: [(asset: String, sticker: RemoteSticker)] = []
            work.reserveCapacity(remote.stickers.count)
            var seenAssets: Set<String> = []
            let stickerBatches = try batches.map { batch in
                try batch.map { sticker in
                    let asset = try Self.assetName(for: sticker, animated: animated)
                    if seenAssets.insert(asset).inserted {
                        work.append((asset, sticker))
                    }
                    let emoji = sticker.emoji.count == 1 ? sticker.emoji : "🙂"
                    return CachedSticker(asset: asset, emoji: emoji, additionalEmojis: nil)
                }
            }

            let processor = self.processor
            try await withThrowingTaskGroup(of: Void.self) { group in
                let maxConcurrency = 8
                for (index, item) in work.enumerated() {
                    if index >= maxConcurrency { _ = try await group.next() }
                    try Task.checkCancellation()
                    group.addTask {
                        try await Self.prepare(item.sticker, asset: item.asset, animated: animated,
                                               feed: feed, processor: processor, in: assets)
                    }
                }
                try await group.waitForAll()
            }

            var readyTrays: Set<String> = []
            var updated: [StickerPack] = []
            updated.reserveCapacity(stickerBatches.count)
            for (index, stickers) in stickerBatches.enumerated() {
                try Task.checkCancellation()
                let cover = stickers[0].asset
                let trayName = "tray-" + cover + ".png"
                if readyTrays.insert(trayName).inserted {
                    let trayURL = assets.appendingPathComponent(trayName)
                    let traySize = try? trayURL.resourceValues(forKeys: [.fileSizeKey]).fileSize
                    if !(1...50_000).contains(traySize ?? 0) {
                        let still = try await processor.tray(from: Data(contentsOf: assets.appendingPathComponent(cover)))
                        guard (1...50_000).contains(still.count) else {
                            throw StickerFiestaError.failure("The cover image exceeds WhatsApp’s tray limit.")
                        }
                        try still.write(to: trayURL, options: .atomic)
                    }
                }
                let number = index + 1
                let identifier = Self.partID(id, animated: animated, number: number)
                let title = PackRules.title(remote.title, part: number, total: batches.count)
                updated.append(StickerPack(id: identifier, title: title, revision: UUID(), animated: animated,
                                           openedInWhatsApp: false, stickers: stickers, tray: trayName))
            }

            try Task.checkCancellation()
            var entry: StickerCollection
            do {
                entry = try read(id) ?? previous
            } catch is DecodingError where repairing {
                entry = previous
            }
            let retired = Set(entry.parts.map(\.id)).subtracting(updated.map(\.id))
            let existing = Dictionary(uniqueKeysWithValues: entry.parts.map { ($0.id, $0) })
            let revisedParts = updated.map { pack in
                if let old = existing[pack.id], old.title == pack.title, old.stickers == pack.stickers,
                   old.tray == pack.tray { return old }
                return pack
            }
            entry.whatsAppRevisionReviewPending = entry.pendingWhatsAppReview(afterUpdating: revisedParts)
            entry.parts = revisedParts
            entry.title = remote.title
            entry.stickerCount = remote.stickers.count
            entry.lastChecked = Date()
            entry.lastError = nil
            entry.retiredParts = entry.retiredParts || !retired.isEmpty
            try save(entry)
            return entry
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            if var entry = try? read(id) {
                entry.lastError = error.localizedDescription
                try? save(entry)
            }
            throw error
        }
    }

    public func cover(for pack: StickerPack, in id: String) throws -> Data {
        let (entry, index) = try locate(pack, in: id)
        return try Data(contentsOf: assetDirectory(id).appendingPathComponent(entry.parts[index].tray))
    }

    public func stickerSources(in id: String) throws -> (title: String, stickers: [StickerSource]) {
        guard let collection = try read(id) else { throw StickerFiestaError.packMissing }
        return (collection.title, try gallerySources(for: collection).stickers)
    }

    public func gallerySources(in id: String) throws -> (stickers: [StickerSource], partRanges: [Range<Int>]) {
        guard let collection = try read(id) else { throw StickerFiestaError.packMissing }
        return try gallerySources(for: collection)
    }

    private func gallerySources(for collection: StickerCollection) throws -> (stickers: [StickerSource],
                                                                                 partRanges: [Range<Int>]) {
        let assets = try assetDirectory(collection.id)
        var sources: [StickerSource] = []
        sources.reserveCapacity(collection.stickerCount)
        var ranges: [Range<Int>] = []
        ranges.reserveCapacity(collection.parts.count)
        for part in collection.parts {
            let start = sources.count
            for sticker in part.stickers.prefix(collection.stickerCount - start) {
                sources.append(StickerSource(url: assets.appendingPathComponent(sticker.asset), emojis: sticker.emojis))
            }
            ranges.append(start..<sources.count)
        }
        return (sources, ranges)
    }

    public func payload(for pack: StickerPack, in id: String) throws -> Data {
        let (entry, index) = try locate(pack, in: id)
        return try payload(for: entry.parts[index], in: entry)
    }

    private func payload(for current: StickerPack, in entry: StickerCollection) throws -> Data {
        let assets = try assetDirectory(entry.id)
        let tray = try Data(contentsOf: assets.appendingPathComponent(current.tray))
        let images = try current.stickers.map { sticker in
            let bytes = try Data(contentsOf: assets.appendingPathComponent(sticker.asset))
            return Payload.Sticker(imageData: bytes, emojis: sticker.emojis, accessibilityText: "")
        }
        let payload = Payload(identifier: current.id, name: current.title, publisher: entry.filePublisher ?? "Sticker Fiesta",
                              tray: tray, animated: current.animated ? true : nil, stickers: images)
        return try JSONEncoder().encode(payload)
    }

    public func prepareWhatsAppHandoff(_ pack: StickerPack, in id: String) throws -> WhatsAppHandoffAttempt {
        let (collection, index) = try locate(pack, in: id)
        var entry = collection
        let current = entry.parts[index]
        let data = try payload(for: current, in: entry)
        // The app can be suspended during the switch to WhatsApp. Save enough to resume
        // first, while keeping confirmed sticker counts separate from the open attempt.
        let pendingID = current.opened ? nil : UUID()
        if let pendingID {
            entry.parts[index].pendingHandoffID = pendingID
            try save(entry)
        }
        return WhatsAppHandoffAttempt(payload: data, collection: entry, partID: current.id,
                                      revision: current.revision, pendingID: pendingID)
    }

    public func completeWhatsAppHandoff(_ handoff: WhatsAppHandoffAttempt, didOpen: Bool) throws {
        guard var entry = try read(handoff.collection.id),
              let index = entry.parts.firstIndex(where: { $0.id == handoff.partID && $0.revision == handoff.revision }) else {
            return
        }
        if didOpen {
            try acknowledgeHandoff(in: entry, at: index)
        } else if let pendingID = handoff.pendingID, entry.parts[index].pendingHandoffID == pendingID {
            entry.parts[index].pendingHandoffID = nil
            try save(entry)
        }
    }

    public func recordHandoff(_ pack: StickerPack, in id: String) throws {
        let (entry, index) = try locate(pack, in: id)
        try acknowledgeHandoff(in: entry, at: index)
    }

    private func acknowledgeHandoff(in collection: StickerCollection, at index: Int) throws {
        let current = collection.parts[index]
        guard !current.openedInWhatsApp || current.pendingHandoffID != nil else { return }
        var entry = collection
        entry.parts[index].acknowledgeHandoff()
        try save(entry)
    }

    @discardableResult
    public func recordConfirmation(_ pack: StickerPack, in id: String, confirmed: Bool = true) throws -> StickerCollection {
        let stored = try locate(pack, in: id)
        var entry = stored.collection
        guard !confirmed || entry.parts[stored.index].opened else {
            throw StickerFiestaError.failure("Open this part in WhatsApp before confirming its import.")
        }
        guard entry.parts[stored.index].confirmed != confirmed else { return entry }
        if confirmed { entry.parts[stored.index].acknowledgeHandoff() }
        entry.parts[stored.index].confirmationRecorded = confirmed
        if entry.confirmedPartCount == entry.parts.count {
            entry.whatsAppRevisionReviewPending = nil
        }
        try save(entry)
        return entry
    }

    private func locate(_ pack: StickerPack, in id: String) throws -> (collection: StickerCollection, index: Int) {
        guard let entry = try read(id) else { throw StickerFiestaError.packMissing }
        guard let index = entry.parts.firstIndex(where: { $0.id == pack.id && $0.revision == pack.revision }) else {
            throw StickerFiestaError.outdated
        }
        return (entry, index)
    }

    private static func assetName(for sticker: RemoteSticker, animated: Bool) throws -> String {
        // Telegram's file_unique_id is stable across bot tokens. Hex keeps path names case-safe.
        let identifier = sticker.uniqueID.utf8
        guard (1...96).contains(identifier.count) else {
            throw StickerFiestaError.failure("Telegram returned an invalid sticker identifier.")
        }
        var hex: [UInt8] = []
        hex.reserveCapacity(identifier.count * 2)
        for byte in identifier {
            hex.append(hexDigits[Int(byte >> 4)])
            hex.append(hexDigits[Int(byte & 0x0f)])
        }
        return "v1-" + (animated ? "a-" : "s-") + sticker.format.rawValue + "-"
            + String(decoding: hex, as: UTF8.self) + ".webp"
    }

    private static func prepare(_ sticker: RemoteSticker, asset: String, animated: Bool,
                                feed: any StickerFeed, processor: any StickerProcessor, in assets: URL) async throws {
        try Task.checkCancellation()
        let file = assets.appendingPathComponent(asset)
        let limit = animated ? 500_000 : 100_000
        let cachedSize = try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize
        let tgsFile = sticker.format == .tgs ? file.deletingPathExtension().appendingPathExtension("tgs") : nil
        let needsTGS = tgsFile.map { !FileManager.default.fileExists(atPath: $0.path) } ?? false
        if !(1...limit).contains(cachedSize ?? 0) || needsTGS {
            let input = try await feed.fetchSticker(sticker)
            if let tgsFile {
                try? input.write(to: tgsFile, options: .atomic)
            }
            if !(1...limit).contains(cachedSize ?? 0) {
                let bytes = try await processor.convert(input, format: sticker.format, animated: animated)
                guard (1...limit).contains(bytes.count) else {
                    throw StickerFiestaError.failure("A converted sticker exceeds WhatsApp’s size limit.")
                }
                try Task.checkCancellation()
                try bytes.write(to: file, options: .atomic)
            }
        }
    }

    private static func partID(_ id: String, animated: Bool, number: Int) -> String {
        id + (animated ? "-animated-" : "-static-") + String(number)
    }

    static func isCollectionID(_ id: String) -> Bool {
        StickerPackFile.isCollectionID(id) || (id == id.lowercased() && SetLink.isName(id))
    }

    private func directory(_ id: String) throws -> URL {
        guard Self.isCollectionID(id) else { throw StickerFiestaError.invalidLink }
        return root.appendingPathComponent(id, isDirectory: true)
    }

    private func assetDirectory(_ id: String) throws -> URL {
        try directory(id).appendingPathComponent("media", isDirectory: true)
    }

    private func read(_ id: String) throws -> StickerCollection? {
        try readIndex(in: directory(id), id: id)
    }

    private func readIndex(in directory: URL, id: String) throws -> StickerCollection? {
        let index = directory.appendingPathComponent("index.json")
        let data: Data
        do {
            data = try Data(contentsOf: index)
        } catch CocoaError.fileReadNoSuchFile {
            return nil
        }
        let entry = try JSONDecoder().decode(StickerCollection.self, from: data)
        let storedCount = entry.parts.reduce(0) { $0 + $1.stickerCount }
        // A pending tracked set has no parts. A small imported set can have fewer originals than its payload.
        guard entry.id == id, (0...storedCount).contains(entry.stickerCount),
              entry.parts.isEmpty == (entry.stickerCount == 0),
              Set(entry.parts.map(\.id)).count == entry.parts.count else {
            throw DecodingError.dataCorrupted(.init(codingPath: [], debugDescription: "Invalid saved sticker pack metadata."))
        }
        return entry
    }

    private func save(_ entry: StickerCollection) throws {
        let destination = try directory(entry.id)
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        let data = try JSONEncoder().encode(entry)
        try data.write(to: destination.appendingPathComponent("index.json"), options: .atomic)
    }

    private static func sha256Hex(_ text: String) -> String {
        sha256Hex(Data(text.utf8))
    }

    private static func sha256Hex(_ data: Data) -> String {
        #if canImport(CryptoKit)
        return SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        #else
        var hash = Array(repeating: UInt8(0), count: 32)
        for (i, byte) in data.enumerated() { hash[i % 32] ^= byte }
        return hash.map { String(format: "%02x", $0) }.joined()
        #endif
    }
}

private struct ExportPackHeader: Encodable {
    let schema: Int
    let id: String
    let title: String
    let publisher: String
    let animated: Bool
    let cover: Data
}

private struct ExportSticker: Encodable {
    let data: Data
    let emojis: [String]
}

private struct Payload: Encodable {
    let identifier: String
    let name: String
    let publisher: String
    let iosAppStoreLink = "https://apps.apple.com/app/id6846768973"
    let androidPlayStoreLink = "https://play.google.com/store/apps/details?id=com.kumibrr.stickerfiesta"
    let tray: Data
    let animated: Bool?
    let stickers: [Sticker]

    enum CodingKeys: String, CodingKey {
        case identifier, name, publisher, stickers
        case iosAppStoreLink = "ios_app_store_link"
        case androidPlayStoreLink = "android_play_store_link"
        case tray = "tray_image"
        case animated = "animated_sticker_pack"
    }

    struct Sticker: Encodable {
        let imageData: Data
        let emojis: [String]
        let accessibilityText: String

        enum CodingKeys: String, CodingKey {
            case imageData = "image_data"
            case emojis
            case accessibilityText = "accessibility_text"
        }
    }
}
