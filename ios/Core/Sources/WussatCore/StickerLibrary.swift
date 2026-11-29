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

    public var isFileImport: Bool { StickerPackFile.isCollectionID(id) }
    public var confirmedPartCount: Int { parts.filter(\.confirmed).count }

    public var confirmedStickerCount: Int {
        parts.lazy.filter(\.confirmed).map(\.stickerCount).reduce(0, +)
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
    public fileprivate(set) var opened: Bool
    fileprivate var confirmationRecorded: Bool?
    fileprivate let stickers: [CachedSticker]
    fileprivate let tray: String

    public var confirmed: Bool { confirmationRecorded == true }
    public var stickerCount: Int { stickers.count }
}

public struct StickerSource: Sendable {
    public let url: URL
    public let emojis: [String]
}

private struct CachedSticker: Codable, Equatable, Sendable {
    let asset: String
    let emoji: String
    let additionalEmojis: [String]?

    var emojis: [String] { [emoji] + (additionalEmojis ?? []) }
}

enum PackRules {
    static func parts<T>(_ stickers: [T]) throws -> [[T]] {
        guard let last = stickers.last else {
            throw WussatError.failure("The Telegram set is empty.")
        }
        if stickers.count < 3 {
            return [stickers + Array(repeating: last, count: 3 - stickers.count)]
        }
        var result: [[T]] = []
        var offset = 0
        while offset < stickers.count {
            let remaining = stickers.count - offset
            let count = (31...32).contains(remaining) ? remaining - 3 : min(remaining, 30)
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
    private let root: URL
    private let processor: any StickerProcessor
    private var syncing: Set<String> = []

    public init(root: URL, processor: any StickerProcessor) throws {
        self.root = root
        self.processor = processor
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    }

    public func collections() throws -> [StickerCollection] {
        let directories = try FileManager.default.contentsOfDirectory(at: root,
            includingPropertiesForKeys: nil, options: [.skipsHiddenFiles])
        return try directories.filter { Self.isCollectionID($0.lastPathComponent) }
            .compactMap { try read($0.lastPathComponent) }
            .sorted { $0.title.localizedStandardCompare($1.title) == .orderedAscending }
    }

    public func track(_ link: String) throws -> StickerCollection {
        let name = try SetLink.name(from: link)
        let id = name.lowercased()
        if let previous = try read(id) { return previous }
        let entry = StickerCollection(id: id, telegramName: name, title: name, stickerCount: 0,
                                      lastChecked: nil, lastError: nil, parts: [], retiredParts: false,
                                      filePublisher: nil, provider: "telegram")
        try save(entry)
        return entry
    }

    public func importFile(_ url: URL, provider: String = "files") throws -> StickerCollection {
        try publish(StickerPackFile.read(url), provider: provider)
    }

    public func importData(_ data: Data, provider: String = "files") throws -> StickerCollection {
        try publish(StickerPackFile.parse(data), provider: provider)
    }

    public func importWhatsAppPack(_ pack: WhatsAppCatalogPack) async throws -> StickerCollection {
        guard !pack.stickers.isEmpty else {
            throw WussatError.failure("This WhatsApp sticker pack is empty.")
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
                throw WussatError.failure("A sticker exceeds WhatsApp’s size limit.")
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

    public func exportPackData(in id: String) throws -> Data {
        guard let collection = try read(id), let firstPart = collection.parts.first else {
            throw WussatError.packMissing
        }
        let assets = try assetDirectory(id)
        let cover = try Data(contentsOf: assets.appendingPathComponent(firstPart.tray))
        let originals = collection.parts.lazy.flatMap(\.stickers).prefix(collection.stickerCount)
        let stickers: [ExportablePackFile.Sticker] = try originals.map { sticker in
            let bytes = try Data(contentsOf: assets.appendingPathComponent(sticker.asset))
            return ExportablePackFile.Sticker(data: bytes, emojis: sticker.emojis)
        }
        guard !stickers.isEmpty else {
            throw WussatError.failure("This pack has no stickers to send yet.")
        }
        let hashHex = Self.sha256Hex("export\0\(collection.id)\0\(collection.title)")
        let payload = ExportablePackFile(
            schema: 1,
            id: hashHex,
            title: collection.title,
            publisher: collection.filePublisher ?? "Sticker Fiesta",
            animated: firstPart.animated,
            cover: cover,
            stickers: stickers
        )
        return try JSONEncoder().encode(payload)
    }

    private func publish(_ source: StickerPackFile, provider: String = "files") throws -> StickerCollection {
        let id = source.collectionID
        let previous = try read(id)
        let batches = try PackRules.parts(source.stickers)
        let assets = try assetDirectory(id)
        let publisher = PackRules.title(source.publisher ?? "", part: 1, total: 1)
        let publishedBy = publisher.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? "Sticker Fiesta" : publisher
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
            let identifier = Self.partID(id, animated: source.animated, number: number)
            let title = PackRules.title(source.title, part: number, total: batches.count)
            if let old = oldParts[identifier], previous?.filePublisher == publishedBy, old.title == title,
               old.stickers.count == batch.count,
               source.cover == (try? Data(contentsOf: assets.appendingPathComponent(old.tray))),
               zip(old.stickers, batch).allSatisfy({ cached, incoming in
                   cached.emojis == incoming.handoffEmojis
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
            try source.cover.write(to: assets.appendingPathComponent(tray))
            let stickers = try batch.enumerated().map { offset, incoming in
                try Task.checkCancellation()
                let asset = "\(revision.uuidString)/\(offset).webp"
                try incoming.data.write(to: assets.appendingPathComponent(asset))
                let emojis = incoming.handoffEmojis
                return CachedSticker(asset: asset, emoji: emojis[0], additionalEmojis: Array(emojis.dropFirst()))
            }
            parts.append(StickerPack(id: identifier, title: title, revision: revision, animated: source.animated,
                                     opened: false, stickers: stickers, tray: tray))
        }

        if let previous, previous.title == source.title, previous.stickerCount == source.stickers.count,
           previous.parts == parts, previous.effectiveProvider == provider { return previous }

        try Task.checkCancellation()
        let retired = Set(oldParts.keys).subtracting(parts.map(\.id))
        let entry = StickerCollection(id: id, telegramName: "", title: source.title,
                                      stickerCount: source.stickers.count, lastChecked: Date(), lastError: nil,
                                      parts: parts, retiredParts: previous?.retiredParts == true || !retired.isEmpty,
                                      filePublisher: publishedBy, provider: provider)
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
        guard !syncing.contains(id) else { throw WussatError.busy }
        if FileManager.default.fileExists(atPath: directory.path) {
            let tombstone = root.appendingPathComponent(".removed-" + UUID().uuidString, isDirectory: true)
            try FileManager.default.moveItem(at: directory, to: tombstone)
            try? FileManager.default.removeItem(at: tombstone)
        }
    }

    public func sync(_ id: String, from feed: any StickerFeed) async throws -> StickerCollection {
        guard let previous = try read(id) else { throw WussatError.packMissing }
        guard !previous.isFileImport else {
            throw WussatError.failure("Import an updated .stickerfiesta file to update this pack.")
        }
        guard syncing.insert(id).inserted else { throw WussatError.busy }
        defer { syncing.remove(id) }
        do {
            let remote = try await feed.fetchSet(previous.telegramName)
            let animated = remote.stickers.contains { $0.format != .still }
            let batches = try PackRules.parts(remote.stickers)
            let assets = try assetDirectory(id)
            try FileManager.default.createDirectory(at: assets, withIntermediateDirectories: true)

            var updated: [StickerPack] = []
            for (index, batch) in batches.enumerated() {
                var stickers: [CachedSticker] = []
                for sticker in batch {
                    try Task.checkCancellation()
                    let asset = try await prepare(sticker, animated: animated, feed: feed, in: assets)
                    let emoji = sticker.emoji.count == 1 ? sticker.emoji : "🙂"
                    stickers.append(CachedSticker(asset: asset, emoji: emoji, additionalEmojis: nil))
                }
                let cover = stickers[0].asset
                let trayName = "tray-" + cover + ".png"
                let trayURL = assets.appendingPathComponent(trayName)
                let traySize = try? trayURL.resourceValues(forKeys: [.fileSizeKey]).fileSize
                if !(1...50_000).contains(traySize ?? 0) {
                    let still = try await processor.tray(from: Data(contentsOf: assets.appendingPathComponent(cover)))
                    guard (1...50_000).contains(still.count) else {
                        throw WussatError.failure("The cover image exceeds WhatsApp’s tray limit.")
                    }
                    try still.write(to: trayURL, options: .atomic)
                }
                let number = index + 1
                let identifier = Self.partID(id, animated: animated, number: number)
                let title = PackRules.title(remote.title, part: number, total: batches.count)
                updated.append(StickerPack(id: identifier, title: title, revision: UUID(), animated: animated,
                                           opened: false, stickers: stickers, tray: trayName))
            }

            try Task.checkCancellation()
            var entry = try read(id) ?? previous
            let retired = Set(entry.parts.map(\.id)).subtracting(updated.map(\.id))
            let existing = Dictionary(uniqueKeysWithValues: entry.parts.map { ($0.id, $0) })
            entry.parts = updated.map { pack in
                if let old = existing[pack.id], old.title == pack.title, old.stickers == pack.stickers,
                   old.tray == pack.tray { return old }
                return pack
            }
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
        guard let collection = try read(id) else { throw WussatError.packMissing }
        let assets = try assetDirectory(id)
        let stickers = collection.parts.lazy.flatMap(\.stickers).prefix(collection.stickerCount)
        return (collection.title, stickers.map { sticker in
            StickerSource(url: assets.appendingPathComponent(sticker.asset), emojis: sticker.emojis)
        })
    }

    public func payload(for pack: StickerPack, in id: String) throws -> Data {
        let (entry, index) = try locate(pack, in: id)
        let current = entry.parts[index]
        let assets = try assetDirectory(id)
        let tray = try Data(contentsOf: assets.appendingPathComponent(current.tray))
        let images = try current.stickers.map { sticker in
            let bytes = try Data(contentsOf: assets.appendingPathComponent(sticker.asset))
            return Payload.Sticker(imageData: bytes, emojis: sticker.emojis, accessibilityText: "")
        }
        let payload = Payload(identifier: current.id, name: current.title, publisher: entry.filePublisher ?? "Sticker Fiesta",
                              tray: tray, animated: current.animated ? true : nil, stickers: images)
        return try JSONEncoder().encode(payload)
    }

    public func recordHandoff(_ pack: StickerPack, in id: String) throws {
        let stored = try locate(pack, in: id)
        var entry = stored.collection
        entry.parts[stored.index].opened = true
        try save(entry)
    }

    public func recordConfirmation(_ pack: StickerPack, in id: String) throws {
        let stored = try locate(pack, in: id)
        var entry = stored.collection
        guard entry.parts[stored.index].opened else {
            throw WussatError.failure("Open this part in WhatsApp before confirming its import.")
        }
        guard !entry.parts[stored.index].confirmed else { return }
        entry.parts[stored.index].confirmationRecorded = true
        try save(entry)
    }

    private func locate(_ pack: StickerPack, in id: String) throws -> (collection: StickerCollection, index: Int) {
        guard let entry = try read(id) else { throw WussatError.packMissing }
        guard let index = entry.parts.firstIndex(where: { $0.id == pack.id && $0.revision == pack.revision }) else {
            throw WussatError.outdated
        }
        return (entry, index)
    }

    private func prepare(_ sticker: RemoteSticker, animated: Bool, feed: any StickerFeed,
                         in assets: URL) async throws -> String {
        // Telegram's file_unique_id is stable across bot tokens. Hex keeps path names case-safe.
        let identifier = Data(sticker.uniqueID.utf8)
        guard (1...96).contains(identifier.count) else {
            throw WussatError.failure("Telegram returned an invalid sticker identifier.")
        }
        let key = identifier.map { String(format: "%02x", $0) }.joined()
        let asset = "v1-" + (animated ? "a-" : "s-") + sticker.format.rawValue + "-" + key + ".webp"
        let file = assets.appendingPathComponent(asset)
        let limit = animated ? 500_000 : 100_000
        let cachedSize = try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize
        if !(1...limit).contains(cachedSize ?? 0) {
            let input = try await feed.fetchSticker(sticker)
            let bytes = try await processor.convert(input, format: sticker.format, animated: animated)
            guard (1...limit).contains(bytes.count) else {
                throw WussatError.failure("A converted sticker exceeds WhatsApp’s size limit.")
            }
            try bytes.write(to: file, options: .atomic)
        }
        return asset
    }

    private static func partID(_ id: String, animated: Bool, number: Int) -> String {
        id + (animated ? "-animated-" : "-static-") + String(number)
    }

    static func isCollectionID(_ id: String) -> Bool {
        StickerPackFile.isCollectionID(id) || (id == id.lowercased() && SetLink.isName(id))
    }

    private func directory(_ id: String) throws -> URL {
        guard Self.isCollectionID(id) else { throw WussatError.invalidLink }
        return root.appendingPathComponent(id, isDirectory: true)
    }

    private func assetDirectory(_ id: String) throws -> URL {
        try directory(id).appendingPathComponent("media", isDirectory: true)
    }

    private func read(_ id: String) throws -> StickerCollection? {
        let index = try directory(id).appendingPathComponent("index.json")
        guard FileManager.default.fileExists(atPath: index.path) else { return nil }
        return try JSONDecoder().decode(StickerCollection.self, from: Data(contentsOf: index))
    }

    private func save(_ entry: StickerCollection) throws {
        let destination = try directory(entry.id)
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        let data = try JSONEncoder().encode(entry)
        try data.write(to: destination.appendingPathComponent("index.json"), options: .atomic)
    }

    private static func sha256Hex(_ text: String) -> String {
        #if canImport(CryptoKit)
        return SHA256.hash(data: Data(text.utf8)).map { String(format: "%02x", $0) }.joined()
        #else
        var hash = Array(repeating: UInt8(0), count: 32)
        for (i, byte) in Data(text.utf8).enumerated() { hash[i % 32] ^= byte }
        return hash.map { String(format: "%02x", $0) }.joined()
        #endif
    }
}

private struct ExportablePackFile: Encodable {
    struct Sticker: Encodable {
        let data: Data
        let emojis: [String]
    }

    let schema: Int
    let id: String
    let title: String
    let publisher: String
    let animated: Bool
    let cover: Data
    let stickers: [Sticker]
}

private struct Payload: Encodable {
    let identifier: String
    let name: String
    let publisher: String
    let tray: Data
    let animated: Bool?
    let stickers: [Sticker]

    enum CodingKeys: String, CodingKey {
        case identifier, name, publisher, stickers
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
