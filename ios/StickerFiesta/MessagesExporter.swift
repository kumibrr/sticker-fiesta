import Foundation
import StickerFiestaCore

actor MessagesExporter {
    func publish(id: String, title: String, stickers: [StickerSource], to store: MessagesStickerStore) throws {
        try store.publish(id: id, title: title, stickerCount: stickers.count) { index in
            let sticker = stickers[index]
            let image: Data
            do {
                image = try MessagesStickerImage.convert(Data(contentsOf: sticker.url))
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                throw StickerFiestaError.failure("Sticker \(index + 1) could not be added to Messages. \(error.localizedDescription)")
            }
            let emoji = sticker.emojis.joined(separator: " ")
            return (image, "Sticker \(index + 1), \(emoji)")
        }
    }
}
