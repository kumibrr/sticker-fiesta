import Messages
import UIKit
import StickerFiestaCore

final class MessagesViewController: MSStickerBrowserViewController {
    private let store = MessagesStickerStore.configured()
    private var stickers: [MSSticker] = []

    override var stickerSize: MSStickerSize { .regular }

    override func viewDidLoad() {
        super.viewDidLoad()
        reloadPacks()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        reloadPacks()
    }

    override func numberOfStickers(in stickerBrowserView: MSStickerBrowserView) -> Int {
        stickers.count
    }

    override func stickerBrowserView(_ stickerBrowserView: MSStickerBrowserView, stickerAt index: Int) -> MSSticker {
        stickers[index]
    }

    private func reloadPacks() {
        guard let store, let packs = try? store.packs() else {
            stickers = []
            stickerBrowserView.reloadData()
            return
        }
        stickers = packs.flatMap { pack in
            pack.descriptions.enumerated().compactMap { index, description in
                try? MSSticker(contentsOfFileURL: store.file(for: index, in: pack), localizedDescription: description)
            }
        }
        stickerBrowserView.reloadData()
    }
}
