import Foundation
import StickerFiestaCore

actor MessagesExporter {
    func publish(id: String, title: String, stickers: [StickerSource], to store: MessagesStickerStore) async throws {
        guard !stickers.isEmpty else {
            try store.publish(id: id, title: title, stickerCount: 0) { _ in
                throw StickerFiestaError.packMissing
            }
            return
        }

        let concurrency = min(stickers.count, max(2, min(4, ProcessInfo.processInfo.activeProcessorCount)))
        var converted = [(image: Data, description: String)?](repeating: nil, count: stickers.count)

        try await withThrowingTaskGroup(of: (Int, Data, String).self) { group in
            var nextIndex = 0

            func enqueue(_ index: Int) {
                let url = stickers[index].url
                let emoji = stickers[index].emojis.joined(separator: " ")
                group.addTask {
                    try Task.checkCancellation()
                    let image: Data
                    do {
                        let raw = try Data(contentsOf: url)
                        image = try MessagesStickerImage.convert(raw)
                    } catch is CancellationError {
                        throw CancellationError()
                    } catch {
                        throw StickerFiestaError.failure("Sticker \(index + 1) could not be added to Messages. \(error.localizedDescription)")
                    }
                    return (index, image, "Sticker \(index + 1), \(emoji)")
                }
            }

            while nextIndex < concurrency {
                enqueue(nextIndex)
                nextIndex += 1
            }

            while let (index, image, description) = try await group.next() {
                converted[index] = (image, description)
                if nextIndex < stickers.count {
                    enqueue(nextIndex)
                    nextIndex += 1
                }
            }
        }

        try Task.checkCancellation()
        try store.publish(id: id, title: title, stickerCount: stickers.count) { index in
            guard let item = converted[index] else {
                throw StickerFiestaError.failure("Sticker \(index + 1) could not be added to Messages.")
            }
            return item
        }
    }
}
