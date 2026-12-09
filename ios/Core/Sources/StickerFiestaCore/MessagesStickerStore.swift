import Foundation

public struct MessagesStickerStore: Sendable {
    public struct Pack: Codable, Equatable, Sendable {
        public let id: String
        public let title: String
        public let descriptions: [String]
        fileprivate let revision: UUID
        fileprivate let previousRevision: UUID?
    }

    static let fileSizeLimit = 500_000
    private static let pngSignature: [UInt8] = [137, 80, 78, 71, 13, 10, 26, 10]
    private let root: URL

    public init(root: URL) {
        self.root = root
    }

    #if os(iOS)
    public static func configured() -> Self? {
        guard let group = Bundle.main.object(forInfoDictionaryKey: "StickerFiestaMessagesAppGroup") as? String,
              !group.isEmpty,
              let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group) else {
            return nil
        }
        return Self(root: container.appendingPathComponent("Messages Stickers", isDirectory: true))
    }
    #endif

    public func packs() throws -> [Pack] {
        let directories: [URL]
        do {
            directories = try FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil,
                                                                       options: [.skipsHiddenFiles])
        } catch CocoaError.fileReadNoSuchFile {
            return []
        }
        var packs: [Pack] = []
        packs.reserveCapacity(directories.count)
        for directory in directories {
            let id = directory.lastPathComponent
            guard StickerLibrary.isCollectionID(id) else { continue }
            if let pack = try read(id, in: directory) { packs.append(pack) }
        }
        return packs.sorted { $0.title.localizedStandardCompare($1.title) == .orderedAscending }
    }

    public func file(for index: Int, in pack: Pack) -> URL {
        directory(pack.id, revision: pack.revision).appendingPathComponent("\(index).png")
    }

    /// Called by the containing app. The extension reads the index only after every image is ready.
    public func publish(id: String, title: String, stickerCount: Int,
                        makeSticker: (Int) throws -> (image: Data, description: String)) throws {
        guard StickerLibrary.isCollectionID(id), stickerCount > 0 else { throw StickerFiestaError.packMissing }
        let previous = try read(id, in: directory(id))
        let revision = UUID()
        let staging = directory(id, revision: revision)
        try FileManager.default.createDirectory(at: staging, withIntermediateDirectories: true)
        var published = false
        defer {
            if !published { try? FileManager.default.removeItem(at: staging) }
        }

        var descriptions: [String] = []
        descriptions.reserveCapacity(min(stickerCount, 500))
        for index in 0..<stickerCount {
            try Task.checkCancellation()
            let sticker = try makeSticker(index)
            guard sticker.image.count < Self.fileSizeLimit, sticker.image.starts(with: Self.pngSignature) else {
                throw StickerFiestaError.failure("Sticker \(index + 1) exceeds Messages’ image size or format limits.")
            }
            try sticker.image.write(to: staging.appendingPathComponent("\(index).png"))
            descriptions.append(String(String.UnicodeScalarView(sticker.description.unicodeScalars.prefix(150))))
        }
        try Task.checkCancellation()

        let pack = Pack(id: id, title: title, descriptions: descriptions, revision: revision,
                        previousRevision: previous?.revision)
        try JSONEncoder().encode(pack).write(to: directory(id).appendingPathComponent("index.json"), options: .atomic)
        published = true
        // The open Messages browser can still hold URLs from the previous index.
        if let obsolete = previous?.previousRevision {
            try? FileManager.default.removeItem(at: directory(id, revision: obsolete))
        }
    }

    public func remove(_ id: String) throws {
        guard StickerLibrary.isCollectionID(id) else { throw StickerFiestaError.packMissing }
        let path = directory(id)
        guard FileManager.default.fileExists(atPath: path.path) else { return }
        let removed = root.appendingPathComponent(".removed-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.moveItem(at: path, to: removed)
        try? FileManager.default.removeItem(at: removed)
    }

    private func read(_ id: String, in directory: URL) throws -> Pack? {
        let index = directory.appendingPathComponent("index.json")
        do {
            let pack = try JSONDecoder().decode(Pack.self, from: Data(contentsOf: index))
            guard pack.id == id else { throw CocoaError(.fileReadCorruptFile) }
            return pack
        } catch CocoaError.fileReadNoSuchFile {
            return nil
        }
    }

    private func directory(_ id: String) -> URL {
        root.appendingPathComponent(id, isDirectory: true)
    }

    private func directory(_ id: String, revision: UUID) -> URL {
        directory(id).appendingPathComponent(revision.uuidString, isDirectory: true)
    }
}
