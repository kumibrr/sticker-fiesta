import Foundation

struct WhatsAppStickerArchive {
    struct SelectionRequired: Error {
        let choices: [WhatsAppCreatorArchiveSelection.Choice]
    }

    let title: String
    let publisher: String?
    let cover: Data?
    private struct Sticker {
        let data: Data
        let entry: StickerZIP.Entry
        let emojis: [String]

        func read() throws -> Data {
            try data.withUnsafeBytes { bytes in
                let zip = StickerZIP(bytes: bytes, invalidArchive: WhatsAppStickerArchive.invalidArchive)
                return try zip.extract(entry, limit: WhatsAppStickerArchive.entryLimit)
            }
        }
    }

    private let stickers: [Sticker]

    var stickerCount: Int { stickers.count }

    private static let entryLimit = 2 * 1024 * 1024
    private static let metadataLimit = 4096
    private static let emojiCommentPrefix = Data("Sticker Fiesta emojis v1\n".utf8)
    private static let emojiCommentLimit = 16_384
    private static let emojiCommentMaxEntries = 30
    private static let maxStickers = 500
    private static let auxiliaryNames: Set<String> = ["title.txt", "author.txt", "cover.png", "tray.png"]
    private static let invalidArchive = StickerFiestaError.failure("The .wastickers archive is invalid.")
    private static let creatorManifestNames: Set<String> = ["contents.json", "sticker_packs.wasticker"]
    private static let pathSeparator = UInt8(ascii: "/")
    private static let invalidCreator = StickerFiestaError.failure("The WhatsApp creator manifest is invalid.")
    private static let invalidCreatorPaths = StickerFiestaError.failure("The WhatsApp creator ZIP contains invalid or duplicate paths.")
    private static let oversizedCreator = StickerFiestaError.failure("The WhatsApp creator ZIP exceeds the archive size limits.")

    private static let partEntryLimit = 16 * 1024 * 1024
    private static let incompleteBundle = StickerFiestaError.failure("Keep every numbered WhatsApp part in the ZIP, once each.")
    private static let mismatchedBundle = StickerFiestaError.failure("The numbered parts must belong to the same WhatsApp collection.")

    static func parse(_ data: Data, requiresMetadata: Bool, creatorPackID: String? = nil) throws -> Self? {
        try data.withUnsafeBytes { bytes in
            let zip = StickerZIP(bytes: bytes, invalidArchive: invalidArchive)
            let entries: [StickerZIP.Entry]
            do {
                entries = try zip.entries()
            } catch where requiresMetadata {
                return nil
            }
            let files = entries.filter { $0.name.utf8.last != pathSeparator }
            let manifests = files.filter { entry in
                guard let basename = entry.name.utf8.split(separator: pathSeparator).last else { return false }
                return creatorManifestNames.contains(String(decoding: basename, as: UTF8.self))
            }
            if let manifest = manifests.first {
                guard manifests.count == 1 else {
                    throw StickerFiestaError.failure("The WhatsApp creator ZIP contains more than one manifest.")
                }
                return try readCreator(data, zip: zip, manifest: manifest, entries: entries, selectedID: creatorPackID)
            }
            guard creatorPackID == nil else { return nil }
            if !files.isEmpty, files.allSatisfy({ $0.name.lowercased().hasSuffix(".wastickers") }) {
                return try readBundle(zip, entries: files)
            }
            guard !requiresMetadata || files.contains(where: {
                let name = $0.name.lowercased()
                return name == "title.txt" || name == "author.txt"
            }) else { return nil }
            return try readPart(data, zip: zip, entries: files)
        }
    }

    private struct CreatorManifest: Decodable {
        struct Pack: Decodable {
            struct Artwork: Decodable {
                let imageFile: String
                let emojis: [String]?
            }

            let identifier: String?
            let name: String
            let publisher: String?
            let trayImageFile: String?
            let stickers: [Artwork]
        }

        private enum CodingKeys: String, CodingKey { case stickerPacks }
        let packs: [Pack]?

        init(from decoder: Decoder) throws {
            let manifest = try decoder.container(keyedBy: CodingKeys.self)
            guard manifest.contains(.stickerPacks) else {
                packs = nil
                return
            }
            packs = try manifest.decode([Pack].self, forKey: .stickerPacks)
        }
    }

    private static func readCreator(_ data: Data, zip: StickerZIP, manifest: StickerZIP.Entry,
                                    entries: [StickerZIP.Entry], selectedID: String?) throws -> Self? {
        let metadata = try zip.extract(manifest, limit: entryLimit)
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        guard let decoded = try? decoder.decode(CreatorManifest.self, from: metadata) else { throw invalidCreator }
        guard let packs = decoded.packs else { return nil }
        guard !packs.isEmpty else { throw invalidCreator }
        var ids: Set<String> = []
        for pack in packs {
            try Task.checkCancellation()
            let id = pack.identifier ?? ""
            guard StickerPackFile.validText(pack.name, limit: 256),
                  StickerPackFile.validText(pack.publisher ?? "", limit: 256, allowEmpty: true),
                  !pack.stickers.isEmpty,
                  id.isEmpty || (isCreatorPath(id) && !id.utf8.contains(pathSeparator)) else { throw invalidCreator }
            guard pack.stickers.count <= maxStickers else {
                throw StickerFiestaError.failure("A pack can contain up to 500 stickers.")
            }
            if packs.count > 1, id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !ids.insert(id).inserted {
                throw StickerFiestaError.failure("Each creator pack must have a unique identifier.")
            }
        }

        var files: [String: StickerZIP.Entry] = [:]
        var paths: Set<String> = []
        var expandedBytes = 0
        let fileLimit = max(maxStickers + 16, packs.reduce(16) { $0 + $1.stickers.count + 1 })
        for entry in entries {
            try Task.checkCancellation()
            let directory = entry.name.utf8.last == pathSeparator
            let path = directory ? String(decoding: entry.name.utf8.dropLast(), as: UTF8.self) : entry.name
            guard zip.hasUTF8Name(entry), isCreatorPath(path), paths.insert(path).inserted else {
                throw invalidCreatorPaths
            }
            guard entry.fits(limit: StickerPackFile.maxFileSize - expandedBytes) else { throw oversizedCreator }
            expandedBytes += entry.uncompressedSize
            if !directory {
                guard files.count < fileLimit else { throw oversizedCreator }
                files[path] = entry
            }
        }

        guard let pack = try selectCreatorPack(packs, selectedID: selectedID) else { return nil }
        let identifier = pack.identifier ?? ""
        let manifestPath = manifest.name.utf8
        let folder = manifestPath.lastIndex(of: pathSeparator).map {
            String(decoding: manifestPath[...$0], as: UTF8.self)
        } ?? ""

        func exactFile(_ path: String) -> StickerZIP.Entry? {
            // Swift String equality ignores Unicode normalization differences.
            guard let entry = files[path], entry.name.utf8.elementsEqual(path.utf8) else { return nil }
            return entry
        }

        var resolvedPaths: [String: String] = [:]
        func asset(_ path: String) throws -> StickerZIP.Entry {
            guard isCreatorPath(path) else { throw invalidCreatorPaths }
            let direct = exactFile(folder + path)
            let inPack = identifier.isEmpty ? nil : exactFile(folder + identifier + "/" + path)
            guard direct == nil || inPack == nil else {
                throw StickerFiestaError.failure("The WhatsApp creator ZIP contains ambiguous asset paths.")
            }
            guard let entry = direct ?? inPack else {
                throw StickerFiestaError.failure("The WhatsApp creator ZIP is missing an asset listed in its manifest.")
            }
            if let previous = resolvedPaths.updateValue(path, forKey: entry.name), previous != path {
                throw invalidCreatorPaths
            }
            guard entry.uncompressedSize > 0 else { throw invalidCreator }
            return entry
        }

        let cover: Data?
        if let tray = pack.trayImageFile, !tray.isEmpty {
            cover = try zip.extract(asset(tray), limit: entryLimit)
        } else {
            cover = nil
        }
        var total = cover?.count ?? 0
        var stickers: [Sticker] = []
        for artwork in pack.stickers {
            try Task.checkCancellation()
            let entry = try asset(artwork.imageFile)
            guard entry.fits(limit: min(entryLimit, StickerPackFile.maxFileSize - total)) else { throw oversizedCreator }
            let emojis = artwork.emojis ?? []
            guard emojis.count <= 3, emojis.allSatisfy({ StickerPackFile.validText($0, limit: 32) }) else {
                throw StickerFiestaError.failure("The WhatsApp creator manifest contains invalid emoji metadata.")
            }
            total += entry.uncompressedSize
            stickers.append(Sticker(data: data, entry: entry, emojis: emojis))
        }
        return Self(title: pack.name, publisher: pack.publisher, cover: cover, stickers: stickers)
    }

    private static func selectCreatorPack(_ packs: [CreatorManifest.Pack], selectedID: String?) throws -> CreatorManifest.Pack? {
        if let selectedID { return packs.first { $0.identifier == selectedID } }
        if packs.count == 1 { return packs.first }
        var titles: [String: Int] = [:]
        for pack in packs { titles[pack.name, default: 0] += 1 }
        let choices = packs.compactMap { pack -> WhatsAppCreatorArchiveSelection.Choice? in
            guard let id = pack.identifier else { return nil }
            let label = titles[pack.name] == 1 ? pack.name : "\(pack.name) (\(id))"
            return .init(id: id, label: label, stickerCount: pack.stickers.count)
        }
        throw SelectionRequired(choices: choices)
    }

    private static func isCreatorPath(_ path: String) -> Bool {
        guard !path.isEmpty, !path.unicodeScalars.contains(where: {
            $0.value < 32 || (127...159).contains($0.value) || $0 == "\\" || $0 == ":"
        }) else { return false }
        // A combining mark can join a slash into one Character. ZIP still uses the ASCII byte as a separator.
        return path.utf8.split(separator: pathSeparator, omittingEmptySubsequences: false).allSatisfy {
            !$0.isEmpty && !$0.elementsEqual([0x2e]) && !$0.elementsEqual([0x2e, 0x2e])
        }
    }

    private static func readEmojiComment(_ zip: StickerZIP) -> [Data: [String]] {
        guard let comment = zip.comment(limit: emojiCommentLimit), comment.starts(with: emojiCommentPrefix) else {
            return [:]
        }
        let json = comment.dropFirst(emojiCommentPrefix.count)
        // JSONDecoder also accepts UTF-16 and UTF-32, which are outside this comment format.
        guard !json.contains(0), String(data: json, encoding: .utf8) != nil,
              let tags = try? JSONDecoder().decode([String: [String]].self, from: json),
              tags.count <= emojiCommentMaxEntries,
              tags.values.allSatisfy({ emojis in
                  (1...3).contains(emojis.count) && emojis.allSatisfy { StickerPackFile.validText($0, limit: 32) }
              }) else { return [:] }

        // Match ZIP filenames by their UTF-8 bytes, preserving case and Unicode normalization.
        return Dictionary(uniqueKeysWithValues: tags.map { (Data($0.key.utf8), $0.value) })
    }

    private static func readPart(_ data: Data, zip: StickerZIP, entries: [StickerZIP.Entry]) throws -> Self {
        var files: [String: StickerZIP.Entry] = [:]
        var stickerNames: [String] = []
        for entry in entries {
            let name = entry.name.lowercased()
            guard !name.hasPrefix("."), !name.contains("/") else { continue }
            let isSticker = !auxiliaryNames.contains(name) && (name.hasSuffix(".webp") || name.hasSuffix(".png"))
            guard isSticker || auxiliaryNames.contains(name) else { continue }
            guard files.updateValue(entry, forKey: name) == nil else {
                throw StickerFiestaError.failure("The .wastickers archive contains duplicate filenames.")
            }
            if isSticker {
                guard stickerNames.count < maxStickers else {
                    throw StickerFiestaError.failure("A pack can contain up to 500 stickers.")
                }
                stickerNames.append(name)
            }
        }
        guard !stickerNames.isEmpty else {
            throw StickerFiestaError.failure("The .wastickers archive contains no WebP or PNG stickers.")
        }

        func metadata(_ name: String) throws -> String? {
            guard let entry = files[name] else { return nil }
            let contents = try zip.extract(entry, limit: metadataLimit)
            guard let value = String(data: contents, encoding: .utf8) else {
                throw StickerFiestaError.failure("The .wastickers metadata must use UTF-8.")
            }
            let cleaned = value.unicodeScalars.map { CharacterSet.controlCharacters.contains($0) ? " " : String($0) }
                .joined().trimmingCharacters(in: .whitespacesAndNewlines)
            return cleaned.isEmpty ? nil : cleaned
        }

        let title = try metadata("title.txt") ?? "WhatsApp pack"
        let publisher = try metadata("author.txt")
        let coverEntry = files["cover.png"] ?? files["tray.png"]
        let cover = try coverEntry.map { try zip.extract($0, limit: entryLimit) }
        let emojiTags = readEmojiComment(zip)
        let order = stickerNames.sorted { left, right in
            let result = left.compare(right, options: .numeric, locale: Locale(identifier: "en_US_POSIX"))
            return result == .orderedSame ? left < right : result == .orderedAscending
        }
        var stickers: [Sticker] = []
        var total = 0
        for name in order {
            try Task.checkCancellation()
            guard let entry = files[name], entry.fits(limit: min(entryLimit, StickerPackFile.maxFileSize - total)) else {
                throw invalidArchive
            }
            total += entry.uncompressedSize
            let emojis = zip.hasUTF8Name(entry) && !entry.name.utf8.contains(pathSeparator)
                ? emojiTags[Data(entry.name.utf8)] : nil
            stickers.append(Sticker(data: data, entry: entry, emojis: emojis ?? []))
        }
        return Self(title: title, publisher: publisher, cover: cover, stickers: stickers)
    }

    private static func readBundle(_ zip: StickerZIP, entries: [StickerZIP.Entry]) throws -> Self {
        guard entries.count <= maxStickers / 3, Set(entries.map(\.name)).count == entries.count else {
            throw incompleteBundle
        }
        var parts = [Self?](repeating: nil, count: entries.count)
        var archivedBytes = 0
        var expandedBytes = 0
        for entry in entries {
            try Task.checkCancellation()
            let data = try zip.extract(entry, limit: min(partEntryLimit, StickerPackFile.maxFileSize - archivedBytes))
            archivedBytes += data.count
            let part = try data.withUnsafeBytes { bytes in
                let inner = StickerZIP(bytes: bytes, invalidArchive: invalidArchive)
                let members = try inner.entries()
                let names = Set(members.map { $0.name.lowercased() })
                guard names.contains("title.txt"), names.contains("author.txt") else { throw invalidArchive }
                for member in members {
                    guard member.fits(limit: StickerPackFile.maxFileSize - expandedBytes) else { throw invalidArchive }
                    expandedBytes += member.uncompressedSize
                }
                return try readPart(data, zip: inner, entries: members)
            }
            if entries.count == 1, partNumber(in: part.title) == nil { return part }
            guard let position = partNumber(in: part.title), position.total == entries.count,
                  (1...entries.count).contains(position.index), parts[position.index - 1] == nil else {
                throw incompleteBundle
            }
            guard (3...30).contains(part.stickerCount) else {
                throw StickerFiestaError.failure("Each numbered WhatsApp part must contain between 3 and 30 stickers.")
            }
            parts[position.index - 1] = part
        }

        let ordered = parts.compactMap { $0 }
        guard ordered.count == entries.count, let first = ordered.first,
              let title = partNumber(in: first.title)?.title else { throw incompleteBundle }
        let titleAtLimit = first.title.unicodeScalars.count == 128
        for (index, part) in ordered.enumerated() {
            let suffix = " (\(index + 1)/\(ordered.count))"
            let name = part.title.dropLast(suffix.count)
            // Older exports shorten long names again when the part number gains digits.
            let shortened = String(title.unicodeScalars.prefix(128 - suffix.count))
            guard name == title || (titleAtLimit && name == shortened),
                  part.publisher == first.publisher, part.cover == first.cover else { throw mismatchedBundle }
        }
        let stickers = ordered.flatMap(\.stickers)
        guard stickers.count <= maxStickers else { throw invalidArchive }
        return Self(title: title.trimmingCharacters(in: .whitespacesAndNewlines),
                    publisher: first.publisher, cover: first.cover, stickers: stickers)
    }

    private static func partNumber(in title: String) -> (title: String, index: Int, total: Int)? {
        guard let start = title.range(of: " (", options: .backwards)?.lowerBound, title.last == ")" else { return nil }
        let fields = title[start...].dropFirst(2).dropLast().split(separator: "/", omittingEmptySubsequences: false)
        guard fields.count == 2, let index = Int(fields[0]), let total = Int(fields[1]),
              index > 0, total > 0, String(index) == fields[0], String(total) == fields[1],
              start != title.startIndex else { return nil }
        return (String(title[..<start]), index, total)
    }

    func validateAndCheckAnimation() throws -> Bool {
        var animated = false
        for sticker in stickers {
            try Task.checkCancellation()
            let data = try sticker.read()
            if !animated { animated = StickerWebP(data)?.isAnimated == true }
        }
        return animated
    }

    func sticker(at index: Int) throws -> Data {
        try stickers[index].read()
    }

    func emojis(at index: Int) -> [String] {
        stickers[index].emojis
    }
}
