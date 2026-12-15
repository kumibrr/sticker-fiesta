import Messages
import UIKit
import StickerFiestaCore

final class MessagesViewController: MSMessagesAppViewController, MSStickerBrowserViewDataSource {
    private let browser = MSStickerBrowserView(frame: .zero, stickerSize: .regular)
    private let packButton = UIButton(type: .system)
    private let status = UILabel()
    private let store = MessagesStickerStore.configured()
    private var packs: [MessagesStickerStore.Pack] = []
    private var selectedID: String?
    private var stickers: [MSSticker] = []

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        browser.dataSource = self
        packButton.configuration = .tinted()
        packButton.showsMenuAsPrimaryAction = true
        status.font = .preferredFont(forTextStyle: .footnote)
        status.adjustsFontForContentSizeCategory = true
        status.textColor = .secondaryLabel
        status.numberOfLines = 0

        let stack = UIStackView(arrangedSubviews: [packButton, status, browser])
        stack.axis = .vertical
        stack.spacing = 8
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 8),
            stack.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor),
            stack.leadingAnchor.constraint(equalTo: view.layoutMarginsGuide.leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: view.layoutMarginsGuide.trailingAnchor),
        ])
        reloadPacks()
    }

    override func willBecomeActive(with conversation: MSConversation) {
        super.willBecomeActive(with: conversation)
        if isViewLoaded { reloadPacks() }
    }

    func numberOfStickers(in stickerBrowserView: MSStickerBrowserView) -> Int { stickers.count }

    func stickerBrowserView(_ stickerBrowserView: MSStickerBrowserView, stickerAt index: Int) -> MSSticker {
        stickers[index]
    }

    private func reloadPacks() {
        guard let store else {
            showMessage("Enable the shared App Group for Sticker Fiesta and its Messages extension in Xcode.")
            return
        }
        do {
            packs = try store.packs()
            guard let pack = packs.first(where: { $0.id == selectedID }) ?? packs.first else {
                showMessage("Open a pack in Sticker Fiesta and tap Add next to iMessage.")
                return
            }
            showPack(pack, from: store)
        } catch {
            showMessage("Sticker Fiesta’s packs could not be read.")
        }
    }

    private func showPack(_ pack: MessagesStickerStore.Pack, from store: MessagesStickerStore) {
        selectedID = pack.id
        packButton.isHidden = false
        packButton.configuration?.title = pack.title
        packButton.menu = UIMenu(children: packs.map { choice in
            UIAction(title: choice.title, state: choice.id == pack.id ? .on : .off) { [weak self] _ in
                self?.showPack(choice, from: store)
            }
        })

        stickers = pack.descriptions.enumerated().compactMap { index, description in
            try? MSSticker(contentsOfFileURL: store.file(for: index, in: pack), localizedDescription: description)
        }
        status.isHidden = stickers.count == pack.descriptions.count
        status.text = "Some stickers could not be opened. Add the pack to Messages again from Sticker Fiesta."
        browser.reloadData()
    }

    private func showMessage(_ message: String) {
        packButton.isHidden = true
        status.isHidden = false
        status.text = message
        stickers = []
        browser.reloadData()
    }
}
