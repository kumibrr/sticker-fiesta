import Foundation
#if canImport(ImageIO)
import ImageIO
#endif

public final class StickerImportSnapshot: Sendable {
    public let filename: String
    public let byteCount: Int
    let fileURL: URL

    fileprivate init(filename: String, byteCount: Int, fileURL: URL) {
        self.filename = filename
        self.byteCount = byteCount
        self.fileURL = fileURL
    }

    deinit { try? FileManager.default.removeItem(at: fileURL) }
}

struct StickerPackFile: Decodable {
    struct Sticker: Decodable {
        let data: Data
        let emojis: [String]

        var handoffEmojis: [String] { emojis.isEmpty ? ["🙂"] : emojis }
    }

    let schema: Int
    let id: String
    let title: String
    let publisher: String?
    let animated: Bool
    let cover: Data
    let stickers: [Sticker]

    var collectionID: String { "file_" + id }

    static let maxFileSize = 128 * 1024 * 1024

    static func isCollectionID(_ id: String) -> Bool {
        id.hasPrefix("file_") && isIdentifier(id.dropFirst(5))
    }

    static func stageLocalContents(_ url: URL) throws -> StickerImportSnapshot {
        guard url.isFileURL else { throw StickerFiestaError.failure("Select a local sticker file.") }
        #if canImport(Darwin)
        var coordinationError: NSError?
        var result: Result<StickerImportSnapshot, Error>?
        NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &coordinationError) { readableURL in
            result = Result { try copyContents(readableURL, filename: url.lastPathComponent) }
        }
        if let coordinationError { throw coordinationError }
        guard let result else { throw StickerFiestaError.failure("The sticker pack file could not be opened.") }
        return try result.get()
        #else
        return try copyContents(url, filename: url.lastPathComponent)
        #endif
    }

    static func parse(_ data: Data) throws -> Self {
        try checkSize(data.count)
        guard let pack = try? JSONDecoder().decode(Self.self, from: data) else {
            throw StickerFiestaError.failure("The file is not a valid Sticker Fiesta pack.")
        }
        guard pack.schema == 1 else {
            throw StickerFiestaError.failure("This Sticker Fiesta pack version is unsupported.")
        }
        guard isIdentifier(pack.id), validText(pack.title, limit: 128),
              validText(pack.publisher ?? "", limit: 128, allowEmpty: true),
              (1...500).contains(pack.stickers.count) else {
            throw StickerFiestaError.failure("The sticker pack metadata is invalid.")
        }
        guard validCover(pack.cover) else {
            throw StickerFiestaError.failure("The sticker pack cover must be a 96 × 96 PNG within 50 KB.")
        }

        let stickerLimit = pack.animated ? 500_000 : 100_000
        for (index, sticker) in pack.stickers.enumerated() {
            try Task.checkCancellation()
            guard (1...stickerLimit).contains(sticker.data.count), let webP = StickerWebP(sticker.data),
                  (pack.animated ? webP.isValidAnimation : webP.isValidStaticSticker) else {
                throw StickerFiestaError.failure("Sticker \(index + 1) is not a valid 512 × 512 WhatsApp WebP.")
            }
            guard sticker.emojis.count <= 3, sticker.emojis.allSatisfy({ validText($0, limit: 32) }) else {
                throw StickerFiestaError.failure("Sticker \(index + 1) has invalid emoji metadata.")
            }
        }
        return pack
    }

    private static func isIdentifier(_ id: some StringProtocol) -> Bool {
        id.utf8.count == 64 && id.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    static func validText(_ value: String, limit: Int, allowEmpty: Bool = false) -> Bool {
        let scalars = value.unicodeScalars
        return scalars.count <= limit && (allowEmpty || !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            && scalars.allSatisfy { $0.value >= 32 && $0.value != 127 }
    }

    static func validCover(_ data: Data) -> Bool {
        let header: [UInt8] = [137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82,
                               0, 0, 0, 96, 0, 0, 0, 96]
        let end: [UInt8] = [0, 0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130]
        guard (45...50_000).contains(data.count), data.starts(with: header),
              data.suffix(end.count).elementsEqual(end) else { return false }
        #if canImport(ImageIO)
        guard let image = CGImageSourceCreateWithData(data as CFData, nil),
              CGImageSourceGetCount(image) == 1, CGImageSourceGetStatus(image) == .statusComplete,
              CGImageSourceCreateImageAtIndex(image, 0, nil) != nil else { return false }
        #endif
        return true
    }

    private static func checkSize(_ size: Int) throws {
        guard (1...maxFileSize).contains(size) else {
            throw StickerFiestaError.failure("The sticker pack file is empty or exceeds 128 MiB.")
        }
    }

    private static func copyContents(_ url: URL, filename: String) throws -> StickerImportSnapshot {
        let values = try url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey])
        guard values.isRegularFile == true, let size = values.fileSize else {
            throw StickerFiestaError.failure("The sticker pack must be a regular file.")
        }
        try checkSize(size)
        let files = FileManager.default
        let copy = files.temporaryDirectory.appendingPathComponent("StickerFiesta-\(UUID().uuidString).selection")
        var complete = false
        defer { if !complete { try? files.removeItem(at: copy) } }
        try Data().write(to: copy)
        let input = try FileHandle(forReadingFrom: url)
        defer { try? input.close() }
        let output = try FileHandle(forWritingTo: copy)
        defer { try? output.close() }
        var count = 0
        while let block = try input.read(upToCount: 64 * 1024), !block.isEmpty {
            try Task.checkCancellation()
            try checkSize(count + block.count)
            try output.write(contentsOf: block)
            count += block.count
        }
        try checkSize(count)
        complete = true
        return StickerImportSnapshot(filename: filename, byteCount: count, fileURL: copy)
    }
}
