import Foundation
#if canImport(ImageIO)
import ImageIO
#endif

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

    private static let maxFileSize = 128 * 1024 * 1024

    static func isCollectionID(_ id: String) -> Bool {
        id.hasPrefix("file_") && isIdentifier(id.dropFirst(5))
    }

    static func read(_ url: URL) throws -> Self {
        guard url.isFileURL, url.pathExtension.lowercased() == "stickerfiesta" else {
            throw WussatError.failure("Select a .stickerfiesta file.")
        }
        #if canImport(Darwin)
        var coordinationError: NSError?
        var result: Result<Self, Error>?
        NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &coordinationError) { readableURL in
            result = Result { try parse(readContents(readableURL)) }
        }
        if let coordinationError { throw coordinationError }
        guard let result else { throw WussatError.failure("The sticker pack file could not be opened.") }
        return try result.get()
        #else
        return try parse(readContents(url))
        #endif
    }

    private static func parse(_ data: Data) throws -> Self {
        try checkSize(data.count)
        guard let pack = try? JSONDecoder().decode(Self.self, from: data) else {
            throw WussatError.failure("The file is not a valid Sticker Fiesta pack.")
        }
        guard pack.schema == 1 else {
            throw WussatError.failure("This Sticker Fiesta pack version is unsupported.")
        }
        guard isIdentifier(pack.id), validText(pack.title, limit: 128),
              validText(pack.publisher ?? "", limit: 128, allowEmpty: true),
              (1...500).contains(pack.stickers.count) else {
            throw WussatError.failure("The sticker pack metadata is invalid.")
        }
        guard validCover(pack.cover) else {
            throw WussatError.failure("The sticker pack cover must be a 96 × 96 PNG within 50 KB.")
        }

        let stickerLimit = pack.animated ? 500_000 : 100_000
        for (index, sticker) in pack.stickers.enumerated() {
            try Task.checkCancellation()
            guard (1...stickerLimit).contains(sticker.data.count), let webP = StickerWebP(sticker.data),
                  (pack.animated ? webP.isValidAnimation : webP.isValidStaticSticker) else {
                throw WussatError.failure("Sticker \(index + 1) is not a valid 512 × 512 WhatsApp WebP.")
            }
            guard sticker.emojis.count <= 3, sticker.emojis.allSatisfy({ validText($0, limit: 32) }) else {
                throw WussatError.failure("Sticker \(index + 1) has invalid emoji metadata.")
            }
        }
        return pack
    }

    private static func isIdentifier(_ id: some StringProtocol) -> Bool {
        id.utf8.count == 64 && id.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    private static func validText(_ value: String, limit: Int, allowEmpty: Bool = false) -> Bool {
        let scalars = value.unicodeScalars
        return scalars.count <= limit && (allowEmpty || !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            && scalars.allSatisfy { $0.value >= 32 && $0.value != 127 }
    }

    private static func validCover(_ data: Data) -> Bool {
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
            throw WussatError.failure("The sticker pack file is empty or exceeds 128 MiB.")
        }
    }

    private static func readContents(_ url: URL) throws -> Data {
        let values = try url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey])
        guard values.isRegularFile == true, let size = values.fileSize else {
            throw WussatError.failure("The sticker pack must be a regular file.")
        }
        try checkSize(size)
        return try Data(contentsOf: url, options: .mappedIfSafe)
    }
}
