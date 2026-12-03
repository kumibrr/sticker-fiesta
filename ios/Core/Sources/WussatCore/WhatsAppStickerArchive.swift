import Foundation

struct WhatsAppStickerArchive {
    let title: String
    let publisher: String?
    let cover: Data?
    private struct Sticker {
        let data: Data
        let entry: StickerZIP.Entry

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
    private static let maxStickers = 500
    private static let auxiliaryNames: Set<String> = ["title.txt", "author.txt", "cover.png", "tray.png"]
    private static let invalidArchive = WussatError.failure("The .wastickers archive is invalid.")

    private static let partEntryLimit = 16 * 1024 * 1024
    private static let incompleteBundle = WussatError.failure("Keep every numbered WhatsApp part in the ZIP, once each.")
    private static let mismatchedBundle = WussatError.failure("The numbered parts must belong to the same WhatsApp collection.")

    static func parse(_ data: Data, requiresMetadata: Bool) throws -> Self? {
        try data.withUnsafeBytes { bytes in
            let zip = StickerZIP(bytes: bytes, invalidArchive: invalidArchive)
            let files: [StickerZIP.Entry]
            do {
                files = try zip.entries().filter { !$0.name.hasSuffix("/") }
            } catch where requiresMetadata {
                return nil
            }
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

    private static func readPart(_ data: Data, zip: StickerZIP, entries: [StickerZIP.Entry]) throws -> Self {
        var files: [String: StickerZIP.Entry] = [:]
        var stickerNames: [String] = []
        for entry in entries {
            let name = entry.name.lowercased()
            guard !name.hasPrefix("."), !name.contains("/") else { continue }
            let isSticker = !auxiliaryNames.contains(name) && (name.hasSuffix(".webp") || name.hasSuffix(".png"))
            guard isSticker || auxiliaryNames.contains(name) else { continue }
            guard files.updateValue(entry, forKey: name) == nil else {
                throw WussatError.failure("The .wastickers archive contains duplicate filenames.")
            }
            if isSticker {
                guard stickerNames.count < maxStickers else {
                    throw WussatError.failure("A pack can contain up to 500 stickers.")
                }
                stickerNames.append(name)
            }
        }
        guard !stickerNames.isEmpty else {
            throw WussatError.failure("The .wastickers archive contains no WebP or PNG stickers.")
        }

        func metadata(_ name: String) throws -> String? {
            guard let entry = files[name] else { return nil }
            let contents = try zip.extract(entry, limit: metadataLimit)
            guard let value = String(data: contents, encoding: .utf8) else {
                throw WussatError.failure("The .wastickers metadata must use UTF-8.")
            }
            let cleaned = value.unicodeScalars.map { CharacterSet.controlCharacters.contains($0) ? " " : String($0) }
                .joined().trimmingCharacters(in: .whitespacesAndNewlines)
            return cleaned.isEmpty ? nil : cleaned
        }

        let title = try metadata("title.txt") ?? "WhatsApp pack"
        let publisher = try metadata("author.txt")
        let coverEntry = files["cover.png"] ?? files["tray.png"]
        let cover = try coverEntry.map { try zip.extract($0, limit: entryLimit) }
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
            stickers.append(Sticker(data: data, entry: entry))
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
                throw WussatError.failure("Each numbered WhatsApp part must contain between 3 and 30 stickers.")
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
}
