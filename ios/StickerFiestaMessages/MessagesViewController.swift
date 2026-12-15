import Messages
import UIKit
import StickerFiestaCore

final class MessagesViewController: MSStickerBrowserViewController {
    private let store = MessagesStickerStore.configured()
    private let packBarScroll = UIScrollView()
    private let packBarStack = UIStackView()
    private let packBarContainer = UIVisualEffectView(effect: UIBlurEffect(style: .systemChromeMaterial))
    private var packs: [MessagesStickerStore.Pack] = []
    private var selectedID: String?
    private var stickers: [MSSticker] = []

    override var stickerSize: MSStickerSize { .regular }

    override func viewDidLoad() {
        super.viewDidLoad()
        configurePackBar()
        reloadPacks()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        reloadPacks()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        let barHeight: CGFloat = packs.count > 1 ? 48 : 0
        packBarContainer.isHidden = packs.count <= 1
        if stickerBrowserView.contentInset.top != barHeight {
            stickerBrowserView.contentInset.top = barHeight
            stickerBrowserView.verticalScrollIndicatorInsets.top = barHeight
        }
    }

    override func numberOfStickers(in stickerBrowserView: MSStickerBrowserView) -> Int {
        stickers.count
    }

    override func stickerBrowserView(_ stickerBrowserView: MSStickerBrowserView, stickerAt index: Int) -> MSSticker {
        stickers[index]
    }

    private func configurePackBar() {
        packBarContainer.translatesAutoresizingMaskIntoConstraints = false
        packBarScroll.translatesAutoresizingMaskIntoConstraints = false
        packBarScroll.showsHorizontalScrollIndicator = false
        packBarScroll.alwaysBounceHorizontal = true

        packBarStack.axis = .horizontal
        packBarStack.spacing = 8
        packBarStack.alignment = .center
        packBarStack.translatesAutoresizingMaskIntoConstraints = false

        packBarScroll.addSubview(packBarStack)
        packBarContainer.contentView.addSubview(packBarScroll)
        view.addSubview(packBarContainer)

        NSLayoutConstraint.activate([
            packBarContainer.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            packBarContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            packBarContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            packBarContainer.heightAnchor.constraint(equalToConstant: 48),

            packBarScroll.topAnchor.constraint(equalTo: packBarContainer.contentView.topAnchor),
            packBarScroll.bottomAnchor.constraint(equalTo: packBarContainer.contentView.bottomAnchor),
            packBarScroll.leadingAnchor.constraint(equalTo: packBarContainer.contentView.leadingAnchor),
            packBarScroll.trailingAnchor.constraint(equalTo: packBarContainer.contentView.trailingAnchor),

            packBarStack.topAnchor.constraint(equalTo: packBarScroll.contentLayoutGuide.topAnchor),
            packBarStack.bottomAnchor.constraint(equalTo: packBarScroll.contentLayoutGuide.bottomAnchor),
            packBarStack.leadingAnchor.constraint(equalTo: packBarScroll.contentLayoutGuide.leadingAnchor, constant: 12),
            packBarStack.trailingAnchor.constraint(equalTo: packBarScroll.contentLayoutGuide.trailingAnchor, constant: -12),
            packBarStack.heightAnchor.constraint(equalTo: packBarScroll.frameLayoutGuide.heightAnchor),
        ])
    }

    private func reloadPacks() {
        guard let store, let loaded = try? store.packs() else {
            packs = []
            stickers = []
            rebuildPackBar()
            stickerBrowserView.reloadData()
            return
        }
        packs = loaded
        if let selectedID, !packs.contains(where: { $0.id == selectedID }) {
            self.selectedID = nil
        }
        if selectedID == nil, let first = packs.first {
            selectedID = first.id
        }
        rebuildPackBar()
        loadStickers(from: store)
        view.setNeedsLayout()
    }

    private func rebuildPackBar() {
        for subview in packBarStack.arrangedSubviews {
            packBarStack.removeArrangedSubview(subview)
            subview.removeFromSuperview()
        }
        for pack in packs {
            let isSelected = pack.id == selectedID
            var config = isSelected ? UIButton.Configuration.filled() : UIButton.Configuration.tinted()
            config.cornerStyle = .capsule
            config.buttonSize = .small
            config.title = pack.title
            config.contentInsets = NSDirectionalEdgeInsets(top: 6, leading: 12, bottom: 6, trailing: 12)
            let button = UIButton(configuration: config, primaryAction: UIAction { [weak self] _ in
                self?.selectPack(pack.id)
            })
            packBarStack.addArrangedSubview(button)
        }
    }

    private func selectPack(_ id: String) {
        guard selectedID != id, let store else { return }
        selectedID = id
        rebuildPackBar()
        loadStickers(from: store)
        stickerBrowserView.setContentOffset(CGPoint(x: 0, y: -stickerBrowserView.contentInset.top), animated: false)
    }

    private func loadStickers(from store: MessagesStickerStore) {
        guard let pack = packs.first(where: { $0.id == selectedID }) ?? packs.first else {
            stickers = []
            stickerBrowserView.reloadData()
            return
        }
        stickers = pack.descriptions.enumerated().compactMap { index, description in
            try? MSSticker(contentsOfFileURL: store.file(for: index, in: pack), localizedDescription: description)
        }
        stickerBrowserView.reloadData()
    }
}
