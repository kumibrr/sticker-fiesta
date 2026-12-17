import Messages
import UIKit
import StickerFiestaCore

final class MessagesViewController: MSStickerBrowserViewController {
    private let store = MessagesStickerStore.configured()
    private let packBarScroll = UIScrollView()
    private let packBarStack = UIStackView()
    private let emptyStateView = UIStackView()
    private var mountedInScrollView = false
    private var packs: [MessagesStickerStore.Pack] = []
    private var selectedID: String?
    private var stickers: [MSSticker] = []

    override var stickerSize: MSStickerSize { .regular }

    override func viewDidLoad() {
        super.viewDidLoad()
        configurePackBar()
        configureEmptyState()
        reloadPacks()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        reloadPacks()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        let barHeight: CGFloat = packs.count > 1 ? 54 : 0
        packBarScroll.isHidden = packs.count <= 1
        if stickerBrowserView.contentInset.top != barHeight {
            stickerBrowserView.contentInset.top = barHeight
        }
        if !mountedInScrollView, let scrollView = firstScrollView(in: stickerBrowserView) {
            packBarScroll.removeFromSuperview()
            packBarScroll.translatesAutoresizingMaskIntoConstraints = true
            scrollView.addSubview(packBarScroll)
            mountedInScrollView = true
        }
        if mountedInScrollView, let superview = packBarScroll.superview {
            packBarScroll.frame = CGRect(x: 0, y: -barHeight, width: superview.bounds.width, height: barHeight)
        }
    }

    private func firstScrollView(in root: UIView) -> UIScrollView? {
        for subview in root.subviews {
            if let scroll = subview as? UIScrollView { return scroll }
            if let nested = firstScrollView(in: subview) { return nested }
        }
        return nil
    }

    override func numberOfStickers(in stickerBrowserView: MSStickerBrowserView) -> Int {
        stickers.count
    }

    override func stickerBrowserView(_ stickerBrowserView: MSStickerBrowserView, stickerAt index: Int) -> MSSticker {
        stickers[index]
    }

    private func configurePackBar() {
        packBarScroll.showsHorizontalScrollIndicator = false
        packBarScroll.alwaysBounceHorizontal = true
        packBarScroll.backgroundColor = .clear

        packBarStack.axis = .horizontal
        packBarStack.spacing = 8
        packBarStack.alignment = .center
        packBarStack.translatesAutoresizingMaskIntoConstraints = false

        packBarScroll.addSubview(packBarStack)
        NSLayoutConstraint.activate([
            packBarStack.topAnchor.constraint(equalTo: packBarScroll.contentLayoutGuide.topAnchor),
            packBarStack.bottomAnchor.constraint(equalTo: packBarScroll.contentLayoutGuide.bottomAnchor),
            packBarStack.leadingAnchor.constraint(equalTo: packBarScroll.contentLayoutGuide.leadingAnchor, constant: 12),
            packBarStack.trailingAnchor.constraint(equalTo: packBarScroll.contentLayoutGuide.trailingAnchor, constant: -12),
            packBarStack.heightAnchor.constraint(equalTo: packBarScroll.frameLayoutGuide.heightAnchor),
        ])
    }

    private func configureEmptyState() {
        emptyStateView.axis = .vertical
        emptyStateView.alignment = .center
        emptyStateView.spacing = 6
        emptyStateView.isUserInteractionEnabled = false
        emptyStateView.translatesAutoresizingMaskIntoConstraints = false

        let icon = UIImageView(image: UIImage(systemName: "face.smiling"))
        icon.tintColor = .secondaryLabel
        icon.preferredSymbolConfiguration = UIImage.SymbolConfiguration(pointSize: 32, weight: .medium)

        let title = UILabel()
        title.text = "No sticker packs yet"
        title.font = .preferredFont(forTextStyle: .headline)
        title.textColor = .label
        title.textAlignment = .center

        let subtitle = UILabel()
        subtitle.text = "Open Sticker Fiesta, pick a pack, and tap Add next to iMessage."
        subtitle.font = .preferredFont(forTextStyle: .subheadline)
        subtitle.textColor = .secondaryLabel
        subtitle.textAlignment = .center
        subtitle.numberOfLines = 0

        emptyStateView.addArrangedSubview(icon)
        emptyStateView.addArrangedSubview(title)
        emptyStateView.addArrangedSubview(subtitle)
        view.addSubview(emptyStateView)

        NSLayoutConstraint.activate([
            emptyStateView.centerXAnchor.constraint(equalTo: view.safeAreaLayoutGuide.centerXAnchor),
            emptyStateView.centerYAnchor.constraint(equalTo: view.safeAreaLayoutGuide.centerYAnchor),
            emptyStateView.leadingAnchor.constraint(greaterThanOrEqualTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 28),
            emptyStateView.trailingAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -28),
        ])
    }

    private func reloadPacks() {
        guard let store, let loaded = try? store.packs() else {
            packs = []
            stickers = []
            emptyStateView.isHidden = false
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
        guard let store else { return }
        for pack in packs {
            let isSelected = pack.id == selectedID
            let button = UIButton(type: .custom, primaryAction: UIAction { [weak self] _ in
                self?.selectPack(pack.id)
            })
            button.translatesAutoresizingMaskIntoConstraints = false
            button.accessibilityLabel = pack.title
            button.layer.cornerRadius = 11
            button.layer.cornerCurve = .continuous
            button.clipsToBounds = true
            button.backgroundColor = isSelected ? view.tintColor.withAlphaComponent(0.18) : .secondarySystemFill
            button.layer.borderWidth = isSelected ? 2 : 0
            button.layer.borderColor = isSelected ? view.tintColor.cgColor : nil

            let imageView = UIImageView(image: UIImage(contentsOfFile: store.file(for: 0, in: pack).path))
            imageView.contentMode = .scaleAspectFit
            imageView.isUserInteractionEnabled = false
            imageView.translatesAutoresizingMaskIntoConstraints = false
            button.addSubview(imageView)

            NSLayoutConstraint.activate([
                button.widthAnchor.constraint(equalToConstant: 40),
                button.heightAnchor.constraint(equalToConstant: 40),
                imageView.topAnchor.constraint(equalTo: button.topAnchor, constant: 4),
                imageView.bottomAnchor.constraint(equalTo: button.bottomAnchor, constant: -4),
                imageView.leadingAnchor.constraint(equalTo: button.leadingAnchor, constant: 4),
                imageView.trailingAnchor.constraint(equalTo: button.trailingAnchor, constant: -4),
            ])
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
            emptyStateView.isHidden = false
            stickerBrowserView.reloadData()
            return
        }
        stickers = pack.descriptions.enumerated().compactMap { index, description in
            try? MSSticker(contentsOfFileURL: store.file(for: index, in: pack), localizedDescription: description)
        }
        emptyStateView.isHidden = !stickers.isEmpty
        stickerBrowserView.reloadData()
    }
}
