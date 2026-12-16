import CoreTransferable
import FFmpegKitVideo
import ImageIO
import Lottie
import SwiftUI
import UIKit
import UniformTypeIdentifiers
import WebKit
import StickerFiestaCore

private let stickerFiestaPackType = UTType(exportedAs: "dev.stickerfiesta.stickers.pack", conformingTo: .json)

private let fiestaCard = Color(uiColor: UIColor { traits in
    if traits.userInterfaceStyle == .dark {
        return UIColor(red: 0.149, green: 0.118, blue: 0.098, alpha: 1) // #261E19 warm cocoa card
    }
    return UIColor(red: 1.000, green: 1.000, blue: 1.000, alpha: 1)
})

private func fiestaPastelWash(for key: String) -> Color {
    let hash = key.unicodeScalars.reduce(5381) { (($0 << 5) &+ $0) &+ Int($1.value) }
    let index = abs(hash) % 6
    return Color(uiColor: UIColor { traits in
        let isDark = traits.userInterfaceStyle == .dark
        switch index {
        case 0: // Warm Butter / Amber Jewel
            return isDark ? UIColor(red: 0.227, green: 0.184, blue: 0.110, alpha: 1)
                          : UIColor(red: 0.996, green: 0.953, blue: 0.780, alpha: 1)
        case 1: // Soft Lavender / Royal Plum
            return isDark ? UIColor(red: 0.176, green: 0.133, blue: 0.239, alpha: 1)
                          : UIColor(red: 0.929, green: 0.914, blue: 0.996, alpha: 1)
        case 2: // Pom-Pom Blush / Berry Wine
            return isDark ? UIColor(red: 0.239, green: 0.129, blue: 0.192, alpha: 1)
                          : UIColor(red: 0.988, green: 0.906, blue: 0.953, alpha: 1)
        case 3: // Mint Pop / Deep Emerald
            return isDark ? UIColor(red: 0.114, green: 0.204, blue: 0.157, alpha: 1)
                          : UIColor(red: 0.863, green: 0.988, blue: 0.906, alpha: 1)
        case 4: // Sky Confetti / Deep Cobalt
            return isDark ? UIColor(red: 0.110, green: 0.184, blue: 0.239, alpha: 1)
                          : UIColor(red: 0.878, green: 0.949, blue: 0.996, alpha: 1)
        default: // Tangerine Fizz / Warm Copper
            return isDark ? UIColor(red: 0.239, green: 0.161, blue: 0.110, alpha: 1)
                          : UIColor(red: 1.000, green: 0.929, blue: 0.835, alpha: 1)
        }
    })
}

private struct ExportDestination: Identifiable {
    let id: String
    let label: String
    let description: String
    var targetHint: String? = nil

    var providerName: String {
        switch id {
        case "telegram", "telegram-update": "Telegram"
        default: label
        }
    }
}

private let publishDestinations: [ExportDestination] = [
    ExportDestination(id: "telegram", label: "Telegram (Create set)", description: "Enter the Telegram owner’s numeric ID and a new set name.", targetHint: "OWNER_ID/pack_by_bot"),
    ExportDestination(id: "telegram-update", label: "Telegram (Update set)", description: "Enter the Telegram owner’s numeric ID and the existing set name.", targetHint: "OWNER_ID/pack_by_bot"),
    ExportDestination(id: "discord", label: "Discord", description: "Enter a Discord server or channel link, or a server ID.", targetHint: "Server link or ID"),
    ExportDestination(id: "matrix", label: "Matrix", description: "Enter the Matrix room ID and image pack key.", targetHint: "!room:example.org#pack-key"),
    ExportDestination(id: "slack-api", label: "Slack Enterprise", description: "Enter the base URL for the hosted emoji artwork.", targetHint: "https://art.example.com/my-pack"),
    ExportDestination(id: "teams-api", label: "Microsoft Teams", description: "Enter a prefix for the custom emoji names.", targetHint: "emoji_prefix"),
    ExportDestination(id: "giphy-api", label: "GIPHY", description: "Enter tags separated by commas, or enter - to leave them blank.", targetHint: "tag1,tag2 (or -)"),
]

private let fileExports: [ExportDestination] = [
    ExportDestination(id: "signal", label: "Signal Desktop (ZIP)", description: "Sticker artwork and metadata for Signal Desktop."),
    ExportDestination(id: "whatsapp", label: "WhatsApp (.wastickers)", description: "Split pack archive for Sticker Maker."),
    ExportDestination(id: "imessage", label: "iMessage (Xcode Catalog)", description: "Ordered .xcstickers catalog ZIP."),
    ExportDestination(id: "line", label: "LINE Static (Creators Market ZIP)", description: "Static PNG bundle (8, 16, 24, 32, or 40)."),
    ExportDestination(id: "line-animated", label: "LINE Animated (APNG ZIP)", description: "Animated APNG bundle (8, 16, or 24)."),
    ExportDestination(id: "slack", label: "Slack (Emoji Artwork ZIP)", description: "128×128 PNG/GIF custom emoji artwork."),
    ExportDestination(id: "teams", label: "Microsoft Teams (Emoji ZIP)", description: "128×128 PNG/GIF custom emoji artwork."),
    ExportDestination(id: "giphy", label: "GIPHY (Upload Artwork ZIP)", description: "512×512 GIF artwork for GIPHY upload."),
    ExportDestination(id: "viber", label: "Viber (Artwork ZIP)", description: "490×490 PNG artwork in batches of 24."),
    ExportDestination(id: "kakao", label: "KakaoTalk (Artwork ZIP)", description: "360×360 PNG artwork for Emoticon Studio."),
    ExportDestination(id: "wechat", label: "WeChat / Weixin (Artwork ZIP)", description: "240×240 PNG artwork in batches of 24."),
    ExportDestination(id: "snapchat", label: "Snapchat (Sticker Artwork ZIP)", description: "512×512 static PNGs for Scissors."),
    ExportDestination(id: "instagram", label: "Instagram (Cutout Artwork ZIP)", description: "512×512 static PNGs for Stories & Reels."),
    ExportDestination(id: "tiktok", label: "TikTok (DM Sticker ZIP)", description: "512×512 PNG/GIF artwork for TikTok DMs."),
    ExportDestination(id: "google-messages", label: "Google Messages (Photomoji ZIP)", description: "512×512 static PNGs for Photomoji."),
    ExportDestination(id: "files", label: "Portable Backup (ZIP)", description: "Original artwork, cover, and manifest."),
]

private enum AddPackAction {
    case pickFile(provider: String)
    case showCollection(id: String)
}

private enum LibraryDestination: Hashable {
    case settings
    case collection(String)
    case stickers(String)
    case whatsAppImport(String)
    case bulkWhatsAppImport([String])
    case providerDetail(String, String)
}

@MainActor
struct LibraryView: View {
    @ObservedObject var model: LibraryModel
    @Binding var incomingURL: URL?
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase
    @State private var navigationPath: [LibraryDestination] = []
    @State private var showingProviders = false
    @State private var showingFileImporter = false
    @State private var pendingImportProvider = "files"
    @State private var addPackAction: AddPackAction?
    @State private var sendingCollection: StickerCollection?
    @State private var homeConfettiTrigger = 0
    @State private var isSelectingPacks = false
    @State private var selectedPackIDs: Set<String> = []
    @State private var draggingPackID: String?
    @State private var bulkFeedbackTrigger = 0
    @State private var tileFrames: [String: CGRect] = [:]

    var body: some View {
        NavigationStack(path: $navigationPath) {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    importActions
                    if model.hasUnreadablePacks {
                        Label("Some saved packs couldn’t be opened. Add them again from their original link or file.",
                              systemImage: "exclamationmark.triangle")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    if let retry = model.whatsAppCatalogRetry {
                        WhatsAppRetryAction(retry: retry) { openWhatsAppPack(retry.packID) }
                            .disabled(model.working)
                    }
                    gallerySection
                }
                .padding(.horizontal)
                .padding(.top, 8)
                .padding(.bottom, 24)
                .frame(maxWidth: 640)
                .frame(maxWidth: .infinity)
            }
            .if(!isSelectingPacks) { view in
                view.refreshable {
                    await model.syncAll()
                }
            }
            .background(fiestaCanvas)
            .overlay(alignment: .bottom) {
                if model.working && !model.awaitingFileDecision {
                    HStack(spacing: 8) {
                        ProgressView()
                            .controlSize(.small)
                        Text(model.syncLabel ?? "Syncing…")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.primary)
                            .lineLimit(1)
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(.regularMaterial, in: Capsule())
                    .shadow(color: .black.opacity(0.14), radius: 8, y: 3)
                    .padding(.bottom, 16)
                    .allowsHitTesting(false)
                }
            }
            .sensoryFeedback(.success, trigger: bulkFeedbackTrigger)
            .overlay {
                FullScreenConfettiView(trigger: homeConfettiTrigger, origin: .topLeftLogo)
                    .allowsHitTesting(false)
                    .ignoresSafeArea()
            }
            .sensoryFeedback(.success, trigger: homeConfettiTrigger)
            .navigationTitle("")
            .navigationBarTitleDisplayMode(.inline)
            .navigationDestination(for: LibraryDestination.self) { destination in
                switch destination {
                case .settings:
                    StickerFiestaSettingsView(model: model)
                case .collection(let id):
                    CollectionView(model: model, id: id)
                case .stickers(let id):
                    StickerGallery(model: model, id: id)
                case .whatsAppImport(let id):
                    WhatsAppImportView(model: model, collectionID: id)
                case .bulkWhatsAppImport(let ids):
                    BulkWhatsAppImportView(model: model, collectionIDs: ids)
                case .providerDetail(let id, let provider):
                    PackProviderDetailView(model: model, collectionID: id, provider: provider)
                }
            }
            .toolbar {
                if #available(iOS 26.0, *) {
                    ToolbarItem(placement: .topBarLeading) {
                        homeWordmark
                    }
                    .sharedBackgroundVisibility(.hidden)
                } else {
                    ToolbarItem(placement: .topBarLeading) {
                        homeWordmark
                    }
                }
                if !model.collections.isEmpty {
                    ToolbarItem(placement: .topBarTrailing) {
                        selectionHeaderButton
                    }
                    if #available(iOS 26.0, *) {
                        ToolbarSpacer(.fixed, placement: .topBarTrailing)
                    }
                }
                ToolbarItemGroup(placement: .topBarTrailing) {
                    if isSelectingPacks {
                        selectionConfirmControl
                    } else {
                        Menu {
                            Button {
                                showingProviders = true
                            } label: {
                                Label("Add from a link", systemImage: "link")
                            }
                            Button {
                                pickFile("files")
                            } label: {
                                Label("Import file", systemImage: "doc")
                            }
                        } label: {
                            Label("Add pack", systemImage: "plus")
                        }
                        .disabled(model.working)

                        NavigationLink(value: LibraryDestination.settings) {
                            Label("Settings", systemImage: "gearshape")
                        }
                        .disabled(model.working)
                    }
                }
            }
        }
        .fontDesign(.rounded)
        .animation(.snappy(duration: 0.28), value: isSelectingPacks)
        .onChange(of: model.hasLoadedLibrary ? incomingURL : nil, initial: true) { _, pendingURL in
            guard let url = pendingURL else { return }
            incomingURL = nil
            if let route = ImportActivityAttributes.route(from: url) {
                addPackAction = nil
                showingProviders = false
                sendingCollection = nil
                navigationPath = [.whatsAppImport(route.collectionID)]
                if route.action != .open {
                    Task { await model.handleImportAction(route) }
                }
            } else if let name = telegramPackName(from: url) {
                addPackAction = nil
                showingProviders = false
                sendingCollection = nil
                let targetID = name.lowercased()
                navigationPath = [.collection(targetID)]
                Task {
                    if let id = await model.openTelegramPack(name) {
                        model.markPackSeen(id)
                        if id != targetID {
                            navigationPath = [.collection(id)]
                        }
                    }
                }
            } else if url.isFileURL {
                importPackFile(url, provider: url.pathExtension.lowercased() == "wastickers" ? "whatsapp" : "files")
            } else if WhatsAppPackClient.isWhatsAppLink(url.absoluteString) {
                openWhatsAppPack(url.absoluteString)
            }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active && !showingFileImporter { Task { await model.load() } }
        }
        .task(id: model.collections.map(\.id)) {
            PackCoverCache.shared.prewarm(collections: model.collections, model: model)
        }
        .fileImporter(
            isPresented: $showingFileImporter,
            allowedContentTypes: [stickerFiestaPackType, .zip, .data, .image]
        ) { result in
            switch result {
            case .success(let url):
                let provider = url.pathExtension.lowercased() == "wastickers" ? "whatsapp" : pendingImportProvider
                importPackFile(url, provider: provider)
            case .failure(let error):
                model.errorMessage = error.localizedDescription
            }
        }
        .sheet(isPresented: $showingProviders, onDismiss: {
            guard let action = addPackAction else { return }
            addPackAction = nil
            switch action {
            case .pickFile(let provider):
                pickFile(provider)
            case .showCollection(let id):
                navigationPath = [.collection(id)]
            }
        }) {
            ProvidersSheetView(model: model) { action in
                guard showingProviders else { return }
                addPackAction = action
                showingProviders = false
            }
        }
        .sheet(item: $sendingCollection) { collection in
            SendToProviderSheet(model: model, collection: collection)
        }
        .sheet(isPresented: showFileDecision) {
            Group {
                if model.creatorPackRequest != nil {
                    CreatorPackPicker(model: model)
                } else if model.fileUploadRequest != nil {
                    FileUploadSheet(model: model)
                } else {
                    ProgressView("Preparing sticker pack…")
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
            .interactiveDismissDisabled(model.convertingFileUpload && model.creatorPackRequest == nil)
        }
        .alert("Couldn’t complete the action", isPresented: showError) {
            Button("OK", role: .cancel) { model.errorMessage = nil }
        } message: {
            Text(model.errorMessage ?? "")
        }
    }

    private func openWhatsAppPack(_ reference: String) {
        Task {
            if let id = await model.importWhatsAppLink(reference) {
                navigationPath = [.collection(id)]
            }
        }
    }

    private var homeWordmark: some View {
        HStack(spacing: 6) {
            Image("AppLogo")
                .resizable()
                .scaledToFit()
                .frame(width: 26, height: 26)
            Text("Sticker Fiesta")
                .font(.subheadline.weight(.bold))
                .foregroundStyle(accentInk)
                .lineLimit(1)
                .fixedSize(horizontal: true, vertical: false)
        }
        .fixedSize(horizontal: true, vertical: false)
        .contentShape(Rectangle())
        .onTapGesture {
            homeConfettiTrigger += 1
        }
    }

    private var orderedSelectedIDs: [String] {
        model.collections.map(\.id).filter { selectedPackIDs.contains($0) }
    }

    @ViewBuilder
    private var selectionConfirmControl: some View {
        let ids = orderedSelectedIDs
        if ids.isEmpty {
            if #available(iOS 26.0, *) {
                Button {
                    withAnimation(.snappy(duration: 0.28)) {
                        isSelectingPacks = false
                    }
                } label: {
                    Image(systemName: "checkmark")
                        .font(.body.weight(.bold))
                }
                .buttonStyle(.glassProminent)
                .tint(accentInk)
                .accessibilityLabel("Done selecting")
            } else {
                Button {
                    withAnimation(.snappy(duration: 0.28)) {
                        isSelectingPacks = false
                    }
                } label: {
                    Image(systemName: "checkmark")
                        .font(.body.weight(.bold))
                }
                .tint(accentInk)
                .accessibilityLabel("Done selecting")
            }
        } else {
            if #available(iOS 26.0, *) {
                Menu {
                    Button {
                        withAnimation(.snappy(duration: 0.28)) {
                            selectedPackIDs.removeAll()
                            isSelectingPacks = false
                        }
                        navigationPath.append(.bulkWhatsAppImport(ids))
                    } label: {
                        Label("Add to WhatsApp (\(ids.count))", systemImage: "message.fill")
                    }
                    if model.supportsMessages {
                        Button {
                            Task {
                                let count = await model.addMultipleToMessages(ids)
                                if count > 0 {
                                    bulkFeedbackTrigger += 1
                                    withAnimation(.snappy(duration: 0.28)) {
                                        selectedPackIDs.removeAll()
                                        isSelectingPacks = false
                                    }
                                }
                            }
                        } label: {
                            Label("Add to iMessage (\(ids.count))", systemImage: "bubble.left.and.bubble.right.fill")
                        }
                    }
                    Divider()
                    Button("Done") {
                        withAnimation(.snappy(duration: 0.28)) {
                            selectedPackIDs.removeAll()
                            isSelectingPacks = false
                        }
                    }
                } label: {
                    Image(systemName: "checkmark")
                        .font(.body.weight(.bold))
                }
                .buttonStyle(.glassProminent)
                .tint(accentInk)
                .accessibilityLabel("Import selected packs")
            } else {
                Menu {
                    Button {
                        withAnimation(.snappy(duration: 0.28)) {
                            selectedPackIDs.removeAll()
                            isSelectingPacks = false
                        }
                        navigationPath.append(.bulkWhatsAppImport(ids))
                    } label: {
                        Label("Add to WhatsApp (\(ids.count))", systemImage: "message.fill")
                    }
                    if model.supportsMessages {
                        Button {
                            Task {
                                let count = await model.addMultipleToMessages(ids)
                                if count > 0 {
                                    bulkFeedbackTrigger += 1
                                    withAnimation(.snappy(duration: 0.28)) {
                                        selectedPackIDs.removeAll()
                                        isSelectingPacks = false
                                    }
                                }
                            }
                        } label: {
                            Label("Add to iMessage (\(ids.count))", systemImage: "bubble.left.and.bubble.right.fill")
                        }
                    }
                    Divider()
                    Button("Done") {
                        withAnimation(.snappy(duration: 0.28)) {
                            selectedPackIDs.removeAll()
                            isSelectingPacks = false
                        }
                    }
                } label: {
                    Image(systemName: "checkmark.circle.fill")
                        .font(.title3.weight(.bold))
                }
                .tint(accentInk)
                .accessibilityLabel("Import selected packs")
            }
        }
    }

    private var selectionHeaderButton: some View {
        let title: String = if !isSelectingPacks {
            "Select"
        } else if selectedPackIDs.isEmpty {
            "Select All"
        } else {
            "Deselect All"
        }
        return Button {
            withAnimation(.snappy(duration: 0.28)) {
                if !isSelectingPacks {
                    selectedPackIDs.removeAll()
                    isSelectingPacks = true
                } else if selectedPackIDs.isEmpty {
                    selectedPackIDs = Set(model.collections.map(\.id))
                } else {
                    selectedPackIDs.removeAll()
                }
            }
        } label: {
            Text(title)
                .font(.subheadline.weight(.semibold))
                .fixedSize()
                .contentTransition(.interpolate)
        }
        .disabled(model.working)
    }

    private var importActions: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) {
                libraryHeading.fixedSize()
                Spacer()
                openBotButton.fixedSize()
            }
            VStack(alignment: .leading, spacing: 10) {
                libraryHeading
                openBotButton
            }
        }
        .disabled(model.working)
    }

    private var libraryHeading: some View {
        HStack(spacing: 8) {
            Text("My packs")
                .font(.title2.bold())
            if !model.collections.isEmpty {
                Text(model.collections.count, format: .number)
                    .font(.subheadline.bold())
                    .foregroundStyle(accentInk)
                    .padding(.horizontal, 9)
                    .padding(.vertical, 4)
                    .background(accentInk.opacity(0.12), in: Capsule())
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder
    private var openBotButton: some View {
        let telegramBlue = Color(red: 0.149, green: 0.647, blue: 0.894)
        let action: () -> Void = {
            if let url = model.telegramBotURL {
                openURL(url)
            } else {
                Task {
                    if let url = await model.startTelegramSignIn(serverInput: model.serverAddress, onConnected: {}) {
                        openURL(url)
                    }
                }
            }
        }

        if #available(iOS 26.0, *) {
            Button(action: action) {
                Label("Telegram Bot", systemImage: "paperplane.fill")
                    .font(.body.weight(.semibold))
                    .foregroundStyle(telegramBlue)
            }
            .buttonStyle(.glass)
            .tint(telegramBlue)
        } else {
            Button(action: action) {
                Label("Telegram Bot", systemImage: "paperplane.fill")
                    .font(.body.weight(.semibold))
                    .foregroundStyle(telegramBlue)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
            }
            .buttonStyle(.plain)
            .background(.ultraThinMaterial, in: Capsule())
            .overlay(
                Capsule()
                    .strokeBorder(telegramBlue.opacity(0.28), lineWidth: 1)
            )
        }
    }

    private func pickFile(_ provider: String) {
        pendingImportProvider = provider
        showingFileImporter = true
    }

    private var gallerySection: some View {
        VStack(alignment: .leading, spacing: 14) {
            if model.collections.isEmpty && !model.hasLoadedLibrary {
                ProgressView("Loading saved packs…")
                    .frame(maxWidth: .infinity)
            } else if model.collections.isEmpty {
                if model.hasUnreadablePacks {
                    ContentUnavailableView("Saved packs unavailable", systemImage: "square.stack")
                } else {
                    VStack(spacing: 16) {
                        FiestaMascot()
                        Text("Your first pack starts here")
                            .font(.title2.bold())
                        Text("Paste a pack link or use + to import a file.")
                            .foregroundStyle(.secondary)
                        Button {
                            showingProviders = true
                        } label: {
                            Label("Add from a link", systemImage: "link")
                                .font(.headline)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(fiestaPurple)
                        .disabled(model.working)
                    }
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity)
                    .padding(.top, 48)
                }
            } else {
                let gridColumns = Array(repeating: GridItem(.flexible(), spacing: 12), count: 3)
                LazyVGrid(columns: gridColumns, spacing: 12) {
                    ForEach(model.collections, id: \.id) { collection in
                        let selected = selectedPackIDs.contains(collection.id)
                        PackGridTile(
                            model: model,
                            collection: collection,
                            hasUpdate: model.updatedCollectionIDs.contains(collection.id),
                            isSelecting: isSelectingPacks,
                            isSelected: selected
                        ) {
                            if isSelectingPacks {
                                if selected {
                                    selectedPackIDs.remove(collection.id)
                                } else {
                                    selectedPackIDs.insert(collection.id)
                                }
                            } else {
                                model.markPackSeen(collection.id)
                                navigationPath.append(.collection(collection.id))
                            }
                        }
                        .background(
                            GeometryReader { proxy in
                                Color.clear.onAppear {
                                    tileFrames[collection.id] = proxy.frame(in: .named("packGrid"))
                                }
                                .onChange(of: proxy.frame(in: .named("packGrid"))) { _, frame in
                                    tileFrames[collection.id] = frame
                                }
                            }
                        )
                        .contentShape(.dragPreview, RoundedRectangle(cornerRadius: 16, style: .continuous))
                        .onDrag {
                            draggingPackID = collection.id
                            return NSItemProvider(object: collection.id as NSString)
                        }
                        .onDrop(of: [.text], delegate: PackReorderDropDelegate(
                            targetID: collection.id,
                            draggingID: $draggingPackID,
                            model: model
                        ))
                    }
                }
                .coordinateSpace(name: "packGrid")
                .overlay {
                    TwoFingerPanSelectOverlay { point in
                        if !isSelectingPacks {
                            isSelectingPacks = true
                        }
                        for (id, frame) in tileFrames where frame.contains(point) {
                            selectedPackIDs.insert(id)
                        }
                    }
                }
            }
        }
    }

    private var showError: Binding<Bool> {
        Binding {
            navigationPath.last != .settings && !showingProviders && sendingCollection == nil &&
                !model.awaitingFileDecision && model.errorMessage != nil
        } set: { presented in
            if !presented { model.errorMessage = nil }
        }
    }

    private var showFileDecision: Binding<Bool> {
        Binding {
            !showingProviders && !showingFileImporter && sendingCollection == nil && model.awaitingFileDecision
        } set: { presented in
            guard !presented else { return }
            if model.creatorPackRequest != nil { model.answerCreatorPack(nil) }
            else if model.fileUploadRequest != nil { model.answerFileUpload(false) }
        }
    }

    private func importPackFile(_ url: URL, provider: String) {
        Task {
            if let id = await model.importFile(url, provider: provider) { navigationPath = [.collection(id)] }
        }
    }
}

@MainActor
private struct CreatorPackPicker: View {
    @ObservedObject var model: LibraryModel

    var body: some View {
        NavigationStack {
            List(model.creatorPackRequest?.choices ?? []) { choice in
                Button {
                    model.answerCreatorPack(choice.id)
                } label: {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(choice.label)
                        if let count = choice.stickerCount, count > 0 {
                            Text(count == 1 ? "1 sticker" : "\(count) stickers")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .contentShape(Rectangle())
                }
            }
            .navigationTitle("Choose a pack")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { model.answerCreatorPack(nil) }
                }
            }
        }
    }
}

@MainActor
private struct FileUploadSheet: View {
    @ObservedObject var model: LibraryModel
    @State private var address = ""
    @State private var error: String?

    var body: some View {
        NavigationStack {
            Form {
                if let request = model.fileUploadRequest {
                    Section("File") {
                        Text(request.filename)
                            .textSelection(.enabled)
                        LabeledContent("Size", value: ByteCountFormatter.string(
                            fromByteCount: Int64(request.byteCount), countStyle: .file
                        ))
                    }
                    if let destination = request.displayedDestination {
                        Section {
                            Text(destination)
                                .textSelection(.enabled)
                        } header: {
                            Text("Upload to")
                        } footer: {
                            Text("The full file will be sent for conversion.")
                        }
                        Button("Upload and import") { model.answerFileUpload(true) }
                    } else {
                        Section {
                            TextField("Server address", text: $address, prompt: Text("https://stickers.example.com"))
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                                .keyboardType(.URL)
                                .textContentType(.URL)
                            if let error {
                                Text(error).foregroundStyle(.red)
                            }
                            Button("Save server address") { saveAddress() }
                                .disabled(address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        } header: {
                            Text("Sticker Fiesta server")
                        } footer: {
                            Text("This file needs a server for conversion.")
                        }
                    }
                }
            }
            .navigationTitle("Convert file")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { model.answerFileUpload(false) }
                }
            }
        }
    }

    private func saveAddress() {
        do {
            try model.saveFileUploadServerAddress(address)
            error = nil
        } catch let failure {
            error = failure.localizedDescription
        }
    }
}

@MainActor
private final class PackCoverCache {
    static let shared = PackCoverCache()
    private let memory = NSCache<NSString, CGImage>()
    private let disk = DispatchQueue(label: "dev.stickerfiesta.pack-covers", qos: .utility)
    private var pending: [String: Task<CGImage?, Never>] = [:]

    private init() {
        memory.countLimit = 120
        memory.totalCostLimit = 24 * 1024 * 1024
    }

    private nonisolated static func diskURL(for id: String) -> URL {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return caches.appendingPathComponent("PackCovers", isDirectory: true)
            .appendingPathComponent("\(id).png")
    }

    func cached(for id: String, revision: UUID) -> CGImage? {
        memory.object(forKey: "\(id)-\(revision.uuidString)" as NSString)
    }

    func load(for id: String, revision: UUID, model: LibraryModel) async -> CGImage? {
        let key = "\(id)-\(revision.uuidString)"
        if let hit = memory.object(forKey: key as NSString) { return hit }
        if let task = pending[key] { return await task.value }

        let task = Task<CGImage?, Never> {
            let fromDisk = await Task.detached(priority: .userInitiated) {
                let header = Data(revision.uuidString.utf8)
                guard let data = try? Data(contentsOf: Self.diskURL(for: id)), data.starts(with: header) else {
                    return nil as CGImage?
                }
                return StickerThumbnailLoader.decode(Data(data.dropFirst(header.count)))
            }.value
            if let fromDisk {
                memory.setObject(fromDisk, forKey: key as NSString, cost: fromDisk.bytesPerRow * fromDisk.height)
                return fromDisk
            }

            guard let first = await model.firstStickerURL(in: id),
                  let image = await StickerThumbnailLoader.shared.read(first) else { return nil }
            memory.setObject(image, forKey: key as NSString, cost: image.bytesPerRow * image.height)
            disk.async {
                // Keep one file per collection, with a revision header for older cache entries.
                let url = Self.diskURL(for: id)
                let buffer = NSMutableData()
                guard let encoder = CGImageDestinationCreateWithData(
                    buffer as CFMutableData, UTType.png.identifier as CFString, 1, nil
                ) else { return }
                CGImageDestinationAddImage(encoder, image, nil)
                guard CGImageDestinationFinalize(encoder) else { return }
                var data = Data(revision.uuidString.utf8)
                data.append(buffer as Data)
                try? FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
                try? data.write(to: url, options: .atomic)
            }
            return image
        }
        pending[key] = task
        let image = await task.value
        pending[key] = nil
        return image
    }

    func prewarm(collections: [StickerCollection], model: LibraryModel, limit: Int = 24) {
        let targets = collections.prefix(limit).compactMap { collection -> (String, UUID)? in
            guard let revision = collection.parts.first?.revision else { return nil }
            guard cached(for: collection.id, revision: revision) == nil else { return nil }
            return (collection.id, revision)
        }
        guard !targets.isEmpty else { return }
        Task(priority: .utility) {
            await withTaskGroup(of: Void.self) { group in
                let concurrency = 4
                var next = 0
                while next < min(concurrency, targets.count) {
                    let (id, revision) = targets[next]
                    next += 1
                    group.addTask(priority: .utility) {
                        _ = await self.load(for: id, revision: revision, model: model)
                    }
                }
                while await group.next() != nil, next < targets.count {
                    let (id, revision) = targets[next]
                    next += 1
                    group.addTask(priority: .utility) {
                        _ = await self.load(for: id, revision: revision, model: model)
                    }
                }
            }
        }
    }
}

private extension View {
    @ViewBuilder
    func `if`<Content: View>(_ condition: Bool, transform: (Self) -> Content) -> some View {
        if condition {
            transform(self)
        } else {
            self
        }
    }
}

private struct TwoFingerPanSelectOverlay: UIViewRepresentable {
    let onTouch: (CGPoint) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onTouch: onTouch) }

    func makeUIView(context: Context) -> AnchorView {
        let view = AnchorView()
        view.backgroundColor = .clear
        view.isUserInteractionEnabled = false
        view.coordinator = context.coordinator
        return view
    }

    func updateUIView(_ uiView: AnchorView, context: Context) {
        context.coordinator.onTouch = onTouch
    }

    final class AnchorView: UIView {
        weak var coordinator: Coordinator?
        private weak var attachedHost: UIView?
        private var panGesture: UIPanGestureRecognizer?

        override func didMoveToWindow() {
            super.didMoveToWindow()
            if window == nil {
                if let pan = panGesture { attachedHost?.removeGestureRecognizer(pan) }
                attachedHost = nil
                panGesture = nil
                return
            }
            guard panGesture == nil, let coordinator else { return }
            var host: UIView? = superview
            while let current = host, !(current is UIScrollView) {
                host = current.superview
            }
            let targetView = host ?? superview
            guard let targetView else { return }
            let pan = UIPanGestureRecognizer(target: coordinator, action: #selector(Coordinator.handlePan(_:)))
            pan.minimumNumberOfTouches = 2
            pan.maximumNumberOfTouches = 2
            pan.cancelsTouchesInView = false
            pan.delegate = coordinator
            targetView.addGestureRecognizer(pan)
            attachedHost = targetView
            panGesture = pan
            coordinator.anchorView = self
            coordinator.scrollView = targetView as? UIScrollView
        }
    }

    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        var onTouch: (CGPoint) -> Void
        weak var anchorView: UIView?
        weak var scrollView: UIScrollView?
        init(onTouch: @escaping (CGPoint) -> Void) { self.onTouch = onTouch }

        @objc func handlePan(_ gesture: UIPanGestureRecognizer) {
            switch gesture.state {
            case .began:
                scrollView?.isScrollEnabled = false
                if let anchorView {
                    onTouch(gesture.location(in: anchorView))
                }
            case .changed:
                guard let anchorView else { return }
                onTouch(gesture.location(in: anchorView))
                if let scrollView {
                    let inScroll = gesture.location(in: scrollView)
                    let visibleTop = scrollView.contentOffset.y + scrollView.adjustedContentInset.top
                    let visibleBottom = scrollView.contentOffset.y + scrollView.bounds.height - scrollView.adjustedContentInset.bottom
                    let edgeMargin: CGFloat = 88
                    let maxOffset = max(-scrollView.adjustedContentInset.top,
                                        scrollView.contentSize.height - scrollView.bounds.height + scrollView.adjustedContentInset.bottom)
                    let minOffset = -scrollView.adjustedContentInset.top
                    if inScroll.y > visibleBottom - edgeMargin {
                        let nextY = min(maxOffset, scrollView.contentOffset.y + 10)
                        scrollView.setContentOffset(CGPoint(x: scrollView.contentOffset.x, y: nextY), animated: false)
                    } else if inScroll.y < visibleTop + edgeMargin {
                        let nextY = max(minOffset, scrollView.contentOffset.y - 10)
                        scrollView.setContentOffset(CGPoint(x: scrollView.contentOffset.x, y: nextY), animated: false)
                    }
                }
            case .ended, .cancelled, .failed:
                scrollView?.isScrollEnabled = true
            default:
                break
            }
        }

        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                               shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer) -> Bool {
            if let scrollView, otherGestureRecognizer === scrollView.panGestureRecognizer {
                return false
            }
            return true
        }
    }
}

@MainActor
private struct PackReorderDropDelegate: DropDelegate {
    let targetID: String
    @Binding var draggingID: String?
    let model: LibraryModel

    func dropEntered(info: DropInfo) {
        guard let sourceID = draggingID, sourceID != targetID else { return }
        withAnimation(.snappy(duration: 0.22)) {
            model.movePack(from: sourceID, to: targetID)
        }
    }

    func dropUpdated(info: DropInfo) -> DropProposal? {
        DropProposal(operation: .move)
    }

    func performDrop(info: DropInfo) -> Bool {
        draggingID = nil
        return true
    }
}

@MainActor
private struct PackGridTile: View {
    let model: LibraryModel
    let collection: StickerCollection
    let hasUpdate: Bool
    let isSelecting: Bool
    let isSelected: Bool
    let onLongPress: () -> Void
    let onTap: () -> Void
    @State private var cover: CGImage?
    @State private var coverRevision: UUID?
    @State private var iMessageFeedbackTrigger = 0

    init(model: LibraryModel, collection: StickerCollection, hasUpdate: Bool,
         isSelecting: Bool = false, isSelected: Bool = false,
         onLongPress: @escaping () -> Void = {}, onTap: @escaping () -> Void) {
        self.model = model
        self.collection = collection
        self.hasUpdate = hasUpdate
        self.isSelecting = isSelecting
        self.isSelected = isSelected
        self.onLongPress = onLongPress
        self.onTap = onTap
        let revision = collection.parts.first?.revision
        let cached = revision.flatMap {
            PackCoverCache.shared.cached(for: collection.id, revision: $0)
        }
        _cover = State(initialValue: cached)
        _coverRevision = State(initialValue: cached == nil ? nil : revision)
    }

    var body: some View {
        VStack(spacing: 6) {
                ZStack(alignment: .topTrailing) {
                    ZStack(alignment: .bottom) {
                        RoundedRectangle(cornerRadius: 16, style: .continuous)
                            .fill(fiestaPastelWash(for: collection.id).gradient)
                        if let cover, coverRevision == collection.parts.first?.revision {
                            Image(decorative: cover, scale: 1)
                                .resizable()
                                .scaledToFit()
                                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                        } else {
                            Image(systemName: "sparkles.rectangle.stack")
                                .font(.title2)
                                .foregroundStyle(.secondary)
                                .frame(maxWidth: .infinity, maxHeight: .infinity)
                        }
                    }
                    .aspectRatio(1, contentMode: .fit)
                    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 16, style: .continuous)
                            .strokeBorder(isSelected ? accentInk : Color.primary.opacity(0.08),
                                          lineWidth: isSelected ? 2.5 : 1)
                    )

                    if isSelecting {
                        Image(systemName: isSelected ? "checkmark.circle.fill" : "circle")
                            .font(.title3.weight(.semibold))
                            .foregroundStyle(isSelected ? accentInk : Color.secondary)
                            .background(Circle().fill(Color(.systemBackground).opacity(0.85)))
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                            .padding(6)
                    } else if hasUpdate {
                        Text("New")
                            .font(.system(size: 10, weight: .bold))
                            .foregroundStyle(Color(red: 0.20, green: 0.02, blue: 0.12))
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(fiestaPomPomPink, in: Capsule())
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                            .padding(6)
                    }

                    SourceAppBadge(provider: collection.providerLabel)
                        .scaleEffect(0.75, anchor: .topTrailing)
                        .padding(6)
                }

                Text(collection.title)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.primary)
                    .lineLimit(1)
            }
        .contentShape(Rectangle())
        .onTapGesture { onTap() }
        .accessibilityAddTraits(.isButton)
        .task(id: collection.parts.first?.revision) {
            guard let revision = collection.parts.first?.revision, coverRevision != revision else { return }
            guard let image = await PackCoverCache.shared.load(for: collection.id, revision: revision, model: model),
                  !Task.isCancelled else { return }
            cover = image
            coverRevision = revision
        }
    }
}

@MainActor
private struct GalleryPackCard: View {
    @ObservedObject var model: LibraryModel
    let collection: StickerCollection
    let iconNamespace: Namespace.ID
    let openDetail: () -> Void
    let openSend: () -> Void
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var previews: [UIImage] = []
    @State private var confirmingRemoval = false

    private let mosaicColumns = [GridItem(.adaptive(minimum: 56, maximum: 84), spacing: 8)]

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(alignment: .top, spacing: 10) {
                Button(action: openDetail) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(collection.title)
                            .font(.headline)
                            .foregroundStyle(.primary)
                            .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 2)
                        Text(summaryText)
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)

                SourceAppBadge(provider: collection.providerLabel)
            }

            let slotCount = min(4, max(1, collection.stickerCount))
            NavigationLink(value: LibraryDestination.stickers(collection.id)) {
                HStack(spacing: 8) {
                    ForEach(0..<slotCount, id: \.self) { index in
                        ZStack {
                            RoundedRectangle(cornerRadius: 10)
                                .fill(fiestaTile)
                            if index < previews.count {
                                let img = Image(uiImage: previews[index])
                                    .resizable()
                                    .scaledToFit()
                                    .padding(6)
                                if index == 0 {
                                    img.matchedGeometryEffect(id: "pack-icon-\(collection.id)", in: iconNamespace)
                                } else {
                                    img.transition(.opacity.combined(with: .scale(scale: 0.92)))
                                }
                            } else if index == 0 {
                                Color.clear
                                    .matchedGeometryEffect(id: "pack-icon-\(collection.id)", in: iconNamespace)
                            }
                        }
                        .frame(height: 64)
                        .frame(maxWidth: .infinity)
                        .accessibilityHidden(true)
                    }
                }
                .animation(.easeOut(duration: 0.25), value: previews.count)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("View stickers in \(collection.title)")

            if let error = collection.lastError, !error.isEmpty {
                Label(error, systemImage: "exclamationmark.triangle.fill")
                    .font(.footnote)
                    .foregroundStyle(.red)
                    .lineLimit(2)
            }

            if collection.whatsAppResumePartID != nil {
                NavigationLink(value: LibraryDestination.whatsAppImport(collection.id)) {
                    VStack(alignment: .leading, spacing: 3) {
                        Label(collection.needsWhatsAppRevisionReview ? "Review WhatsApp update" : "Resume WhatsApp import",
                              systemImage: "arrow.up.forward.app")
                            .font(.subheadline.weight(.semibold))
                        Text("\(collection.confirmedStickerCount) of \(collection.stickerCount) stickers added")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.borderless)
                .tint(accentInk)
            }

            let footer = dynamicTypeSize.isAccessibilitySize
                ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
                : AnyLayout(HStackLayout(spacing: 10))
            footer {
                if !collection.parts.isEmpty {
                    if !dynamicTypeSize.isAccessibilitySize {
                        Spacer(minLength: 8)
                    }
                    HStack(spacing: 8) {
                        if !collection.isFileImport {
                            Button {
                                Task { await model.sync(collection.id) }
                            } label: {
                                Label("Sync", systemImage: "arrow.clockwise")
                                    .frame(minHeight: 32)
                            }
                            .buttonStyle(.bordered)
                            .tint(accentInk)
                            .buttonBorderShape(.capsule)
                            .accessibilityLabel("Sync \(collection.title)")
                            .disabled(model.working || !model.connected)
                        }
                        Button(action: openSend) {
                            Text("Send to…")
                                .foregroundStyle(.white)
                                .frame(minHeight: 32)
                        }
                        .buttonStyle(.borderedProminent)
                        .buttonBorderShape(.capsule)
                        .disabled(model.working)
                    }
                }
            }
        }
        .padding(16)
        .background(
            fiestaCard,
            in: RoundedRectangle(cornerRadius: 22, style: .continuous)
        )
        .task(id: "\(collection.id)-\(collection.stickerCount)-\(collection.parts.map(\.revision.uuidString).joined())") {
            let rawImages = await model.previewStickers(in: collection.id, limit: 4)
            let images = await Task.detached(priority: .userInitiated) {
                rawImages.compactMap { StickerThumbnailLoader.decode($0) }
            }.value
            guard !Task.isCancelled else { return }
            previews = images.map { UIImage(cgImage: $0) }
        }
        .confirmationDialog(
            collection.isFileImport ? "Remove \(collection.title)?" : "Stop tracking \(collection.title)?",
            isPresented: $confirmingRemoval,
            titleVisibility: .visible
        ) {
            Button(collection.isFileImport ? "Remove pack" : "Stop tracking", role: .destructive) {
                Task { await model.remove(collection.id) }
            }
        } message: {
            Text("Sticker Fiesta removes its local copies. Any copy already added to WhatsApp or Messages stays there.")
        }
    }

    private var providerSymbol: String {
        switch collection.effectiveProvider {
        case "whatsapp": return "message.fill"
        case "telegram": return "paperplane.fill"
        case "signal": return "bubble.left.and.bubble.right.fill"
        case "discord": return "headphones"
        case "matrix": return "square.grid.3x3.fill"
        case "slack", "teams", "teams-api": return "building.2.fill"
        default: return "doc.fill"
        }
    }

    private var summaryText: String {
        if collection.parts.isEmpty {
            return collection.lastError == nil ? "Waiting for first sync" : "Needs attention"
        }
        let kind = collection.parts.first?.animated == true ? "Animated" : "Static"
        if collection.parts.count > 1 {
            return "\(collection.stickerCount) stickers · \(collection.parts.count) parts · \(kind)"
        }
        return "\(collection.stickerCount) stickers · \(kind)"
    }
}

private enum PackImportSource: String, CaseIterable {
    case telegram, whatsapp, signal, discord, matrix, slack
    case teams = "teams-api"

    var details: (name: String, example: String, hint: String, isLink: Bool) {
        switch self {
        case .telegram:
            ("Telegram", "t.me/addstickers/pack_name", "Sticker Fiesta checks tracked sets for updates.", true)
        case .whatsapp:
            ("WhatsApp", "https://wa.me/stickerpack/…", "Paste a public pack link or pick a WhatsApp pack archive.", true)
        case .signal:
            ("Signal", "https://signal.art/addstickers/#pack_id=…", "Copy the share link from a Signal sticker pack.", true)
        case .discord:
            ("Discord", "https://discord.com/channels/…", "Enter a server ID or paste a server, channel, or message link to get the server’s stickers. Use SERVER_ID/STICKER_ID to select specific stickers.", false)
        case .matrix:
            ("Matrix", "matrix:!room:example.org#pack-key", "Enter the room and image pack key.", false)
        case .slack:
            ("Slack", "emoji1,emoji2 or all", "Enter emoji names separated by commas, or enter all.", false)
        case .teams:
            ("Microsoft Teams", "emoji1,emoji2", "Enter the names of the custom emoji separated by commas.", false)
        }
    }
}

private struct ImportSourceOption: Identifiable {
    let id: String
    let label: String
    let example: String
    let instructions: String
    let referenceLabel: String
    let isLink: Bool
    let configured: Bool

    init(_ id: String, entry: ServerImportSource? = nil) {
        let builtIn = PackImportSource(rawValue: id)?.details
        self.id = id
        label = builtIn?.name ?? entry?.label ?? id
        example = builtIn?.example ?? entry?.hint ?? ""
        instructions = builtIn?.hint ?? entry?.description ?? ""
        isLink = builtIn?.isLink ?? false
        referenceLabel = builtIn.map { $0.isLink ? "Pack link" : "Pack reference" }
            ?? entry?.referenceLabel ?? "Pack reference"
        configured = id == PackImportSource.whatsapp.rawValue || entry?.configured != false
    }
}

@MainActor
private struct ProvidersSheetView: View {
    private enum SourceCatalog {
        case builtIn
        case checking
        case unavailable
        case server([ServerImportSource])
    }

    @ObservedObject var model: LibraryModel
    let onFinish: (AddPackAction) -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var sourceID = PackImportSource.telegram.rawValue
    @State private var references: [String: String] = [:]
    @State private var catalog: SourceCatalog = .builtIn

    private var sourceOptions: [ImportSourceOption] {
        guard case .server(let entries) = catalog else {
            return PackImportSource.allCases.map { ImportSourceOption($0.rawValue) }
        }
        let dedicatedIDs = [PackImportSource.telegram.rawValue, PackImportSource.whatsapp.rawValue]
        let dedicated = dedicatedIDs.map { id in ImportSourceOption(id, entry: entries.first { $0.id == id }) }
        let options = dedicated + entries.filter { !dedicatedIDs.contains($0.id) }.map { ImportSourceOption($0.id, entry: $0) }
        return options.filter(\.configured) + options.filter { !$0.configured }
    }

    private var selectedSource: ImportSourceOption {
        sourceOptions.first { $0.id == sourceID } ?? ImportSourceOption(PackImportSource.telegram.rawValue)
    }

    private var checkingCatalog: Bool {
        if case .checking = catalog { return true }
        return false
    }

    var body: some View {
        NavigationStack {
            Form {
                Picker("Source", selection: $sourceID) {
                    ForEach(sourceOptions) { option in
                        Text(option.configured ? option.label : option.label + " · Setup required").tag(option.id)
                    }
                }
                .pickerStyle(.menu)
                .disabled(model.working || model.pendingLogin != nil)

                if checkingCatalog {
                    ProgressView("Checking import sources…")
                } else if case .unavailable = catalog {
                    Text("Could not check provider availability. Showing built-in sources.")
                        .foregroundStyle(.secondary)
                }

                if !selectedSource.configured {
                    Section {
                        Text("Ask your Sticker Fiesta server operator to configure \(selectedSource.label) before importing.")
                            .foregroundStyle(.secondary)
                        if !model.hasBundledServerURL { settingsLink("Server settings") }
                    }
                } else if sourceID == PackImportSource.telegram.rawValue && !model.connected {
                    settingsLink("Connect with Telegram")
                } else if sourceID != PackImportSource.whatsapp.rawValue && model.serverAddress.isEmpty {
                    settingsLink("Set server address")
                } else {
                    importSection(for: selectedSource)
                }

                if sourceID == PackImportSource.whatsapp.rawValue, let retry = model.whatsAppCatalogRetry {
                    Section {
                        WhatsAppRetryAction(retry: retry) {
                            importPack(from: selectedSource, reference: retry.packID)
                        }
                        .disabled(model.working)
                    }
                }

                ExportFeedback(model: model)
            }
            .navigationTitle("Add a pack")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                }
            }
        }
        .task(id: model.serverAddress) { await loadSourceCatalog() }
    }

    private func settingsLink(_ label: String) -> some View {
        NavigationLink(label) { StickerFiestaSettingsView(model: model) }
            .disabled(model.working)
    }

    private func loadSourceCatalog() async {
        guard !model.serverAddress.isEmpty else {
            showCatalog(.builtIn)
            return
        }
        showCatalog(.checking)
        do {
            let entries = try await model.importSources()
            try Task.checkCancellation()
            showCatalog(.server(entries))
        } catch {
            if !Task.isCancelled { showCatalog(.unavailable) }
        }
    }

    private func showCatalog(_ catalog: SourceCatalog) {
        self.catalog = catalog
        if !sourceOptions.contains(where: { $0.id == sourceID }) {
            sourceID = PackImportSource.telegram.rawValue
        }
    }

    private func importSection(for selected: ImportSourceOption) -> some View {
        let isWhatsApp = selected.id == PackImportSource.whatsapp.rawValue
        let reference = Binding {
            references[selected.id, default: ""]
        } set: { value in
            references[selected.id] = value
        }
        let value = reference.wrappedValue.trimmingCharacters(in: .whitespacesAndNewlines)
        return Section {
            TextField(selected.referenceLabel, text: reference, prompt: Text(selected.example))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(selected.isLink ? .URL : .default)
                .textContentType(selected.isLink ? .URL : nil)
                .id(selected.id)
            Button("Import pack") { importPack(from: selected, reference: value) }
                .disabled(value.isEmpty || (checkingCatalog && !isWhatsApp))

            if isWhatsApp {
                Button {
                    onFinish(.pickFile(provider: selected.id))
                } label: {
                    Label("Import WhatsApp archive", systemImage: "doc.zipper")
                }
            }
        } footer: {
            if !selected.instructions.isEmpty { Text(selected.instructions) }
        }
        .disabled(model.working)
    }

    private func importPack(from source: ImportSourceOption, reference: String) {
        Task {
            let id: String?
            switch PackImportSource(rawValue: source.id) {
            case .telegram:
                id = await model.add(reference)
            case .whatsapp:
                id = await model.importWhatsAppLink(reference)
            default:
                id = await model.importFromProvider(source: source.id, reference: reference, label: source.label)
            }
            if let id { onFinish(.showCollection(id: id)) }
        }
    }
}

@MainActor
private struct StickerFiestaSettingsView: View {
    @ObservedObject var model: LibraryModel
    @Environment(\.openURL) private var openURL
    @State private var serverInput = ""
    @State private var confirmingAccountDeletion = false
    @State private var showingPrivacyPolicy = false
    @State private var notice: String?

    private var needsServerAddress: Bool {
        !model.hasBundledServerURL && serverInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        Form {
            ExportFeedback(model: model)
            if let notice, model.errorMessage == nil, !model.working {
                Section { Text(notice).foregroundStyle(.secondary) }
            }
            telegramAccount
            if !model.hasBundledServerURL { serverSettings }
            Section {
                Button("Privacy policy") { showingPrivacyPolicy = true }
            }
        }
        .scrollContentBackground(.hidden)
        .background(fiestaCanvas)
        .navigationTitle("Settings")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { serverInput = model.serverAddress }
        .onChange(of: model.serverAddress) { _, value in serverInput = value }
        .onChange(of: model.notice) { _, value in notice = value }
        .onDisappear { model.cancelTelegramSignIn() }
        .sheet(isPresented: $showingPrivacyPolicy) { PrivacyPolicySheet() }
        .alert("Delete Sticker Fiesta account?", isPresented: $confirmingAccountDeletion) {
            Button("Cancel", role: .cancel) {}
            Button("Delete account", role: .destructive) {
                Task { await model.deleteAccount() }
            }
        } message: {
            Text("This removes linked sign-ins, tracked packs, and exports from the server. Packs saved on this device stay here.")
        }
    }

    private var telegramAccount: some View {
        Section("Telegram account") {
            if model.connected {
                LabeledContent("Signed in as", value: model.connectedAccount ?? "Telegram user")
                Button("Sign out") {
                    Task { await model.disconnect() }
                }
                .disabled(model.working)
                Button("Delete account", role: .destructive) {
                    confirmingAccountDeletion = true
                }
                .disabled(model.working)
            } else if let challenge = model.pendingLogin {
                Text("Tap Start in @\(challenge.botUsername) in Telegram, then return here.")
                    .foregroundStyle(.secondary)
                Button("Open Telegram again") { openURL(challenge.botURL) }
                Button("Cancel sign-in", role: .cancel) { model.cancelTelegramSignIn() }
            } else {
                if needsServerAddress {
                    Text("Enter your Sticker Fiesta server address below to sign in.")
                        .foregroundStyle(.secondary)
                }
                Button("Connect with Telegram") {
                    Task {
                        if let botURL = await model.startTelegramSignIn(serverInput: serverInput, onConnected: {}) {
                            openURL(botURL)
                        }
                    }
                }
                .disabled(model.working || needsServerAddress)
            }
        }
    }

    private var serverSettings: some View {
        Section {
            TextField("Server address", text: $serverInput, prompt: Text("https://stickers.example.com"))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(.URL)
                .textContentType(.URL)
            Button("Save server address") {
                if model.saveServerAddress(serverInput) {
                    serverInput = model.serverAddress
                }
            }
        } header: {
            Text("Sticker Fiesta Server")
        } footer: {
            Text("Public WhatsApp pack links and local pack files can work without a server.")
        }
        .disabled(model.working || model.pendingLogin != nil)
    }

}

@MainActor
private struct PrivacyPolicySheet: View {
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Group {
                if let policy = Bundle.main.url(forResource: "PrivacyPolicy", withExtension: "html") {
                    PrivacyPolicyDocument(url: policy)
                } else {
                    ContentUnavailableView("Privacy policy unavailable", systemImage: "doc.text")
                }
            }
            .navigationTitle("Privacy policy")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                }
            }
        }
    }
}

private struct PrivacyPolicyDocument: UIViewRepresentable {
    let url: URL

    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.defaultWebpagePreferences.allowsContentJavaScript = false
        let view = WKWebView(frame: .zero, configuration: configuration)
        view.loadFileURL(url, allowingReadAccessTo: url)
        return view
    }

    func updateUIView(_ view: WKWebView, context: Context) {}
}

@MainActor
private struct SendToProviderSheet: View {
    @ObservedObject var model: LibraryModel
    let collection: StickerCollection
    @Environment(\.dismiss) private var dismiss

    private var currentCollection: StickerCollection? {
        model.collections.first { $0.id == collection.id }
    }

    private var parts: [StickerPack] { currentCollection?.parts ?? [] }

    var body: some View {
        NavigationStack {
            Form {
                ExportFeedback(model: model)
                Section("On this iPhone") {
                    if parts.count == 1, let part = parts.first {
                        WhatsAppPartActions(model: model, collectionID: collection.id, part: part)
                    } else if !parts.isEmpty {
                        NavigationLink("Add to WhatsApp") {
                            WhatsAppImportView(model: model, collectionID: collection.id)
                        }
                        .disabled(model.working)
                    }

                    if model.supportsMessages {
                        Button {
                            Task {
                                if await model.addToMessages(collection.id) { dismiss() }
                            }
                        } label: {
                            Label("Add to Messages", systemImage: "message.badge.filled.fill")
                        }
                        .disabled(model.working)
                    }
                }

                Section {
                    NavigationLink("Publish to a provider") {
                        PublishDestinationList(model: model, collectionID: collection.id)
                    }
                    NavigationLink("Export a file") {
                        FileExportList(model: model, collectionID: collection.id)
                    }
                }
                .disabled(model.working)
            }
            .navigationTitle("Send \(collection.title)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                }
            }
        }
    }
}

@MainActor
private struct PublishDestinationList: View {
    private enum Options {
        case loading
        case needsServer
        case builtIn(String)
        case server([ServerPublishingDestination])
    }

    @ObservedObject var model: LibraryModel
    let collectionID: String
    @State private var options: Options = .loading

    var body: some View {
        List {
            switch options {
            case .loading:
                ProgressView("Checking publishing destinations…")
            case .needsServer:
                NavigationLink("Set server address") { StickerFiestaSettingsView(model: model) }
            case .builtIn(let note):
                Section {
                    ForEach(publishDestinations) { destinationLink($0) }
                } footer: {
                    Text(note)
                }
            case .server(let destinations):
                ForEach(destinations.filter(\.configured)) { entry in
                    let destination = publishDestinations.first(where: { $0.id == entry.id }) ??
                        ExportDestination(id: entry.id, label: entry.label, description: entry.description,
                                          targetHint: entry.targetHint)
                    destinationLink(destination)
                }
                let needsSetup = destinations.filter { !$0.configured }
                if !needsSetup.isEmpty {
                    Section {
                        ForEach(needsSetup) { entry in
                            Text(publishDestinations.first(where: { $0.id == entry.id })?.label ?? entry.label)
                                .foregroundStyle(.secondary)
                        }
                    } header: {
                        Text("Setup required")
                    } footer: {
                        Text("Ask your Sticker Fiesta server operator to configure these providers.")
                    }
                } else if destinations.isEmpty {
                    Text("This Sticker Fiesta server lists no publishing destinations.")
                        .foregroundStyle(.secondary)
                }
            }
        }
        .navigationTitle("Publish to a provider")
        .navigationBarTitleDisplayMode(.inline)
        .task(id: model.serverAddress) { await loadDestinations() }
    }

    private func destinationLink(_ destination: ExportDestination) -> some View {
        NavigationLink(destination.label) {
            PublishDestinationForm(model: model, destination: destination, collectionID: collectionID)
        }
        .disabled(model.working)
    }

    private func loadDestinations() async {
        guard !model.serverAddress.isEmpty else {
            options = .needsServer
            return
        }
        options = .loading
        do {
            let destinations = try await model.publishingDestinations()
            try Task.checkCancellation()
            options = .server(destinations)
        } catch {
            if !Task.isCancelled {
                options = .builtIn("Could not check provider availability. Showing built-in destinations.")
            }
        }
    }
}

@MainActor
private struct FileExportList: View {
    private enum ConversionOptions {
        case loading
        case builtIn
        case server([ServerFileExportDestination])
    }

    @ObservedObject var model: LibraryModel
    let collectionID: String
    @State private var conversionOptions: ConversionOptions = .loading
    @State private var result: SendPackResult?
    @State private var provider = ""

    var body: some View {
        ScrollViewReader { reader in
            List {
                ExportFeedback(model: model)
                    .id("export-feedback")
                if let result {
                    ProviderSendResultSection(result: result, provider: provider)
                        .id("export-result")
                }
                Section("Convert for another app") {
                    conversionRows
                }
            }
            .onChange(of: model.working) { _, working in
                if working { reader.scrollTo("export-feedback", anchor: .top) }
            }
            .onChange(of: model.errorMessage) { _, error in
                if error != nil { reader.scrollTo("export-feedback", anchor: .top) }
            }
            .onChange(of: result) { _, result in
                if result != nil { reader.scrollTo("export-result", anchor: .top) }
            }
        }
        .navigationTitle("Export a file")
        .navigationBarTitleDisplayMode(.inline)
        .task(id: model.serverAddress) { await loadConversionOptions() }
    }

    @ViewBuilder
    private var conversionRows: some View {
        if model.serverAddress.isEmpty {
            NavigationLink("Set server address") { StickerFiestaSettingsView(model: model) }
        } else {
            switch conversionOptions {
            case .loading:
                ProgressView("Checking export formats…")
            case .builtIn:
                Text("Could not check the server. Showing built-in formats.")
                    .foregroundStyle(.secondary)
                ForEach(fileExports) { conversionButton($0) }
            case .server(let destinations):
                if destinations.isEmpty {
                    Text("This Sticker Fiesta server lists no conversion formats.")
                        .foregroundStyle(.secondary)
                }
                ForEach(destinations) { entry in
                    let builtIn = fileExports.first { $0.id == entry.id }
                    let destination = ExportDestination(id: entry.id, label: builtIn?.label ?? entry.label,
                        description: entry.description.isEmpty ? builtIn?.description ?? "" : entry.description)
                    conversionButton(destination, configured: entry.configured)
                }
            }
        }
    }

    private func conversionButton(_ destination: ExportDestination, configured: Bool = true) -> some View {
        Button {
            result = nil
            Task {
                if let response = await model.sendPack(collectionID: collectionID, receiver: destination.id,
                                                       target: "", label: destination.providerName) {
                    provider = destination.providerName
                    result = response
                }
            }
        } label: {
            VStack(alignment: .leading, spacing: 3) {
                Text(destination.label)
                    .foregroundStyle(configured ? .primary : .secondary)
                if !configured {
                    Text("Setup required")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                } else if !destination.description.isEmpty {
                    Text(destination.description)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
            }
        }
        .disabled(!configured || model.working)
    }

    private func loadConversionOptions() async {
        conversionOptions = .loading
        guard !model.serverAddress.isEmpty else { return }
        do {
            let destinations = try await model.fileExportDestinations()
            try Task.checkCancellation()
            conversionOptions = .server(destinations)
        } catch {
            if !Task.isCancelled { conversionOptions = .builtIn }
        }
    }
}

@MainActor
private struct PublishDestinationForm: View {
    @ObservedObject var model: LibraryModel
    let destination: ExportDestination
    let collectionID: String
    @State private var target = ""
    @State private var result: SendPackResult?
    @FocusState private var editingTarget: Bool

    var body: some View {
        let value = target.trimmingCharacters(in: .whitespacesAndNewlines)
        ScrollViewReader { reader in
            Form {
                ExportFeedback(model: model)
                    .id("publish-feedback")
                if let result {
                    ProviderSendResultSection(result: result, provider: destination.providerName)
                        .id("publish-result")
                }
                Section {
                    TextField("Destination", text: $target, prompt: Text(destination.targetHint ?? ""))
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .focused($editingTarget)
                    Button("Publish") {
                        editingTarget = false
                        result = nil
                        Task {
                            result = await model.sendPack(collectionID: collectionID, receiver: destination.id,
                                                          target: value, label: destination.providerName)
                        }
                    }
                    .disabled(value.isEmpty)
                } footer: {
                    if !destination.description.isEmpty { Text(destination.description) }
                }
                .disabled(model.working)
            }
            .onChange(of: model.working) { _, working in
                if working || model.errorMessage != nil {
                    reader.scrollTo("publish-feedback", anchor: .top)
                }
            }
            .onChange(of: result) { _, result in
                if result != nil { reader.scrollTo("publish-result", anchor: .top) }
            }
        }
        .navigationTitle(destination.label)
        .navigationBarTitleDisplayMode(.inline)
    }
}

private struct ProviderSendResultSection: View {
    let result: SendPackResult
    let provider: String

    private var hasNumberedParts: Bool {
        result.downloads.contains { ($0.partNumber ?? 0) > 0 }
    }

    var body: some View {
        switch result.delivery {
        case .publication(let url):
            Section("Published to \(provider)") {
                Text(result.title)
                Link(destination: url) {
                    Label("Open in \(provider)", systemImage: "arrow.up.forward.app")
                }
                downloadLinks(singleLabel: "Download export")
            }
        case .report(let message):
            Section("Response from \(provider)") {
                Text(message)
                    .textSelection(.enabled)
                downloadLinks(singleLabel: "Download export")
            }
        case .download:
            Section(result.downloadNotice == nil ? "Export ready" : "Available downloads") {
                if !result.hasDownloadChoices && !hasNumberedParts {
                    Text(result.downloadName)
                        .textSelection(.enabled)
                }
                if result.stickerCount > 0, result.downloadNotice == nil {
                    Text("\(result.stickerCount) \(result.stickerCount == 1 ? "sticker" : "stickers")")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                downloadLinks(singleLabel: "Download")
            }
        case nil:
            EmptyView()
        }
    }

    @ViewBuilder
    private func downloadLinks(singleLabel: String) -> some View {
        if let notice = result.downloadNotice {
            Text(notice)
                .font(.subheadline)
                .foregroundStyle(.secondary)
        }
        if let instructions = result.handoffInstructions {
            Text(instructions)
                .font(.subheadline)
                .foregroundStyle(.secondary)
        }
        if let bundle = result.bundleDownloadURL {
            Link(destination: bundle) {
                Label("Download all (ZIP)", systemImage: "arrow.down.circle")
            }
            DisclosureGroup(hasNumberedParts ? "Individual parts" : "Individual files") {
                individualDownloads
            }
        } else if result.hasDownloadChoices || hasNumberedParts {
            individualDownloads
        } else if let url = result.downloadURL {
            Link(destination: url) {
                Label(singleLabel, systemImage: "arrow.down.circle")
            }
        }
    }

    private var individualDownloads: some View {
        ForEach(result.downloads) { file in
            Link(destination: file.url) {
                Label(file.downloadLabel, systemImage: "arrow.down.circle")
            }
        }
    }
}

@MainActor
private struct ExportFeedback: View {
    @ObservedObject var model: LibraryModel

    var body: some View {
        if let error = model.errorMessage {
            Section {
                Label(error, systemImage: "exclamationmark.triangle.fill")
                    .foregroundStyle(.red)
            }
        } else if let label = model.syncLabel {
            Section {
                ProgressView(label)
            }
        }
    }
}

@MainActor
private struct WhatsAppImportView: View {
    @ObservedObject var model: LibraryModel
    let collectionID: String
    @State private var handledInitialScroll = false
    @State private var confettiTrigger = 0

    private var collection: StickerCollection? {
        model.collections.first { $0.id == collectionID }
    }

    private var isWhatsAppComplete: Bool {
        guard let collection, collection.stickerCount > 0 else { return false }
        return collection.confirmedStickerCount >= collection.stickerCount
    }

    var body: some View {
        let resumePart = collection?.whatsAppResumePartID
        ScrollViewReader { reader in
            Form {
                ExportFeedback(model: model)
                if let collection {
                    Section {
                        Text(collection.title)
                            .font(.headline)
                        if collection.needsWhatsAppRevisionReview {
                            Text("This pack changed during import. Open and confirm the updated stickers.")
                                .foregroundStyle(.secondary)
                            if collection.retiredParts {
                                Text("Remove any older parts that are still listed in WhatsApp.")
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                    WhatsAppPartsSection(model: model, collection: collection)
                } else if model.hasLoadedLibrary {
                    ContentUnavailableView("Pack Unavailable", systemImage: "sparkles.rectangle.stack")
                } else {
                    ProgressView("Opening pack…")
                }
            }
            .task(id: collection?.id) {
                guard !handledInitialScroll, collection != nil else { return }
                await Task.yield()
                guard !Task.isCancelled else { return }
                handledInitialScroll = true
                if let resumePart {
                    reader.scrollTo(resumePart, anchor: .center)
                }
            }
            .onChange(of: collection?.confirmedPartCount) { previous, current in
                guard let previous, let current, current > previous,
                      let collection, collection.parts.count > 1 else { return }
                if let resumePart {
                    reader.scrollTo(resumePart, anchor: .center)
                } else {
                    reader.scrollTo(WhatsAppPartsSection.progressRowID, anchor: .top)
                }
            }
        }
        .navigationTitle("Add to WhatsApp")
        .navigationBarTitleDisplayMode(.inline)
        .overlay {
            FullScreenConfettiView(trigger: confettiTrigger)
                .allowsHitTesting(false)
                .ignoresSafeArea()
        }
        .sensoryFeedback(.success, trigger: confettiTrigger)
        .onChange(of: isWhatsAppComplete) { wasComplete, isNowComplete in
            if !wasComplete && isNowComplete {
                confettiTrigger += 1
            }
        }
        .onAppear {
            if model.pendingWhatsAppCelebrationID == collectionID {
                model.pendingWhatsAppCelebrationID = nil
                confettiTrigger += 1
            }
        }
        .onChange(of: model.pendingWhatsAppCelebrationID) { _, pendingID in
            if pendingID == collectionID {
                model.pendingWhatsAppCelebrationID = nil
                confettiTrigger += 1
            }
        }
    }
}

@MainActor
private struct BulkWhatsAppImportView: View {
    @ObservedObject var model: LibraryModel
    let collectionIDs: [String]
    @State private var confettiTrigger = 0

    private var selectedCollections: [StickerCollection] {
        collectionIDs.compactMap { id in model.collections.first { $0.id == id } }
    }

    private var isAllComplete: Bool {
        !selectedCollections.isEmpty && selectedCollections.allSatisfy {
            $0.stickerCount > 0 && $0.confirmedStickerCount >= $0.stickerCount
        }
    }

    var body: some View {
        Form {
            ExportFeedback(model: model)
            if selectedCollections.isEmpty {
                ContentUnavailableView("No packs selected", systemImage: "square.stack")
            } else {
                ForEach(selectedCollections, id: \.id) { collection in
                    if !collection.parts.isEmpty {
                        Section(collection.title) {
                            ForEach(Array(collection.parts.enumerated()), id: \.element.id) { index, part in
                                HStack(spacing: 12) {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(collection.parts.count > 1 ? "Part \(index + 1)" : collection.title)
                                            .font(.subheadline.weight(.semibold))
                                        Text(part.confirmed ? "Added" : "\(part.stickerCount) stickers")
                                            .font(.caption)
                                            .foregroundStyle(part.confirmed ? Color.green : Color.secondary)
                                    }
                                    Spacer()
                                    if part.confirmed {
                                        Image(systemName: "checkmark.circle.fill")
                                            .foregroundStyle(.green)
                                    } else {
                                        Button("Add") {
                                            Task { await model.open(part, in: collection.id) }
                                        }
                                        .buttonStyle(.borderedProminent)
                                        .buttonBorderShape(.capsule)
                                        .controlSize(.small)
                                        .tint(Color(red: 0.145, green: 0.827, blue: 0.400))
                                        .disabled(model.working)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("Add \(selectedCollections.count) Packs to WhatsApp")
        .navigationBarTitleDisplayMode(.inline)
        .overlay {
            FullScreenConfettiView(trigger: confettiTrigger)
                .allowsHitTesting(false)
                .ignoresSafeArea()
        }
        .sensoryFeedback(.success, trigger: confettiTrigger)
        .onChange(of: isAllComplete) { wasComplete, isNowComplete in
            if !wasComplete && isNowComplete {
                confettiTrigger += 1
            }
        }
    }
}

@MainActor
private struct WhatsAppPartsSection: View {
    static let progressRowID = "whatsapp-import-progress"

    @ObservedObject var model: LibraryModel
    let collection: StickerCollection
    @Environment(\.openURL) private var openURL

    private var isMultipart: Bool { collection.parts.count > 1 }

    private func providerBrandColor(_ provider: String) -> Color {
        switch provider.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "telegram":
            return Color(red: 0.165, green: 0.671, blue: 0.933)
        case "whatsapp":
            return Color(red: 0.145, green: 0.827, blue: 0.400)
        case "signal":
            return Color(red: 0.227, green: 0.463, blue: 0.941)
        case "discord":
            return Color(red: 0.345, green: 0.396, blue: 0.949)
        case "messages", "apple messages", "imessage":
            return Color(red: 0.204, green: 0.780, blue: 0.349)
        default:
            return accentInk
        }
    }

    var body: some View {
        let partRanges = collection.whatsAppPartRanges
        Section {
            if collection.retiredParts || collection.needsWhatsAppRevisionReview {
                HStack(alignment: .center, spacing: 10) {
                    Image(systemName: "info.circle.fill")
                        .foregroundStyle(accentInk)
                    Text("If WhatsApp kept an older copy, delete it in WhatsApp → Stickers → My Stickers.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Spacer(minLength: 4)
                    if let url = URL(string: "whatsapp://") {
                        Button("Open") {
                            openURL(url)
                        }
                        .font(.caption.weight(.semibold))
                        .buttonStyle(.bordered)
                        .controlSize(.mini)
                    }
                }
                .padding(.vertical, 2)
            }
            if isMultipart {
                let added = collection.confirmedStickerCount
                let total = max(1, collection.stickerCount)
                let progress = min(max(Double(added) / Double(total), 0), 1)
                VStack(alignment: .leading, spacing: 8) {
                    Text("\(added) of \(collection.stickerCount) stickers added")
                        .font(.subheadline.weight(.medium))
                        .monospacedDigit()
                        .contentTransition(.numericText())
                        .animation(.easeInOut(duration: 0.25), value: added)

                    GeometryReader { geo in
                        let sourceColor = providerBrandColor(collection.provider ?? "telegram")
                        let targetColor = providerBrandColor("whatsapp")
                        ZStack(alignment: .leading) {
                            Capsule()
                                .fill(targetColor.opacity(0.2))
                                .frame(height: 8)
                            Capsule()
                                .fill(
                                    LinearGradient(
                                        colors: [sourceColor, targetColor],
                                        startPoint: .leading,
                                        endPoint: .trailing
                                    )
                                )
                                .frame(width: max(8, geo.size.width * progress), height: 8)
                                .animation(.easeInOut(duration: 0.35), value: progress)
                        }
                    }
                    .frame(height: 8)
                }
                .padding(.vertical, 4)
                .id(Self.progressRowID)
            }
            ForEach(Array(collection.parts.enumerated()), id: \.element.id) { index, part in
                PackRow(model: model, collectionID: collection.id, part: part,
                        title: isMultipart ? "Part \(index + 1)" : part.title,
                        stickerCount: partRanges[index].count,
                        stickerRange: isMultipart ? partRanges[index] : nil)
                    .id(part.id)
            }
        } header: {
            Text(isMultipart ? "WhatsApp parts" : "WhatsApp")
        } footer: {
            if collection.parts.contains(where: { !$0.confirmed }) {
                Text("After adding a pack in WhatsApp, return here and tap Mark added.")
            }
        }
    }
}

@MainActor
private struct WhatsAppPartStatusControl: View {
    @ObservedObject var model: LibraryModel
    let collectionID: String
    let part: StickerPack

    var body: some View {
        HStack(spacing: 8) {
            if part.confirmed {
                Button("Undo") {
                    Task { await model.setImportConfirmation(part, in: collectionID, confirmed: false) }
                }
                .font(.subheadline)
                .buttonStyle(.borderless)
                .accessibilityLabel(Text("Undo confirmation for \(part.title)"))
                Image(systemName: "checkmark.circle.fill")
                    .font(.title3)
                    .foregroundStyle(.green)
                    .accessibilityLabel("Added")
            } else if part.opened {
                Button("Mark added") {
                    Task { await model.setImportConfirmation(part, in: collectionID, confirmed: true) }
                }
                .font(.subheadline.weight(.semibold))
                .buttonStyle(.borderedProminent)
                .controlSize(.small)
                .accessibilityHint(part.title)
            }
        }
        .frame(height: 34, alignment: .trailing)
        .animation(.easeInOut(duration: 0.2), value: part.confirmed)
        .disabled(model.working)
    }
}

private enum ConfettiOrigin {
    case progressBar
    case topLeftLogo
}

private struct FullScreenConfettiView: UIViewRepresentable {
    let trigger: Int
    var origin: ConfettiOrigin = .progressBar

    func makeUIView(context: Context) -> ConfettiEmitterUIView {
        let view = ConfettiEmitterUIView()
        view.origin = origin
        return view
    }

    func updateUIView(_ uiView: ConfettiEmitterUIView, context: Context) {
        uiView.origin = origin
        if trigger > 0 && context.coordinator.lastTrigger != trigger {
            context.coordinator.lastTrigger = trigger
            uiView.fire()
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    final class Coordinator {
        var lastTrigger = 0
    }
}

private final class ConfettiEmitterUIView: UIView {
    private let emitter = CAEmitterLayer()
    var origin: ConfettiOrigin = .progressBar {
        didSet { updateEmitterPosition() }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isUserInteractionEnabled = false
        backgroundColor = .clear
        emitter.emitterShape = .point
        emitter.birthRate = 0
        layer.addSublayer(emitter)
    }

    required init?(coder: NSCoder) { fatalError() }

    override func layoutSubviews() {
        super.layoutSubviews()
        emitter.frame = bounds
        updateEmitterPosition()
    }

    private func updateEmitterPosition() {
        switch origin {
        case .progressBar:
            emitter.emitterPosition = CGPoint(x: bounds.width - 36, y: 155)
        case .topLeftLogo:
            emitter.emitterPosition = CGPoint(x: 32, y: safeAreaInsets.top + 22)
        }
    }

    func fire() {
        let colors: [UIColor] = [
            UIColor(red: 0.486, green: 0.227, blue: 0.929, alpha: 1),
            UIColor(red: 1.0, green: 0.78, blue: 0.16, alpha: 1),
            UIColor(red: 0.96, green: 0.34, blue: 0.56, alpha: 1),
            UIColor(red: 0.16, green: 0.78, blue: 0.48, alpha: 1),
            UIColor(red: 0.18, green: 0.66, blue: 0.98, alpha: 1),
            UIColor(red: 1.0, green: 0.50, blue: 0.18, alpha: 1),
        ]
        let baseAngle: CGFloat = switch origin {
        case .progressBar: -2.0 * CGFloat.pi / 3.0
        case .topLeftLogo: CGFloat.pi / 4.0
        }
        emitter.emitterCells = colors.enumerated().map { idx, color in
            let cell = CAEmitterCell()
            cell.birthRate = 26
            cell.lifetime = 2.6
            cell.lifetimeRange = 0.7
            cell.velocity = 320
            cell.velocityRange = 150
            cell.emissionLongitude = baseAngle
            cell.emissionRange = CGFloat.pi / 2.4
            cell.yAcceleration = 360
            cell.xAcceleration = 0
            cell.spin = 4.0
            cell.spinRange = 7.0
            cell.scale = 0.9
            cell.scaleRange = 0.7
            cell.alphaSpeed = -0.32
            cell.color = color.cgColor
            cell.contents = Self.confettiImage(variant: idx % 3).cgImage
            return cell
        }
        emitter.beginTime = CACurrentMediaTime()
        emitter.birthRate = 1
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { [weak self] in
            self?.emitter.birthRate = 0
        }
    }

    private static func confettiImage(variant: Int) -> UIImage {
        let size: CGSize = switch variant {
        case 0: CGSize(width: 12, height: 6)
        case 1: CGSize(width: 8, height: 8)
        default: CGSize(width: 10, height: 5)
        }
        return UIGraphicsImageRenderer(size: size).image { _ in
            UIColor.white.setFill()
            if variant == 1 {
                UIBezierPath(ovalIn: CGRect(origin: .zero, size: size)).fill()
            } else {
                UIBezierPath(roundedRect: CGRect(origin: .zero, size: size), cornerRadius: 1.5).fill()
            }
        }
    }
}

@MainActor
private struct WhatsAppPartActions: View {
    @ObservedObject var model: LibraryModel
    let collectionID: String
    let part: StickerPack

    private let whatsAppGreen = Color(red: 0.145, green: 0.827, blue: 0.400)

    var body: some View {
        Button {
            Task { await model.open(part, in: collectionID) }
        } label: {
            Label("Add to WhatsApp", systemImage: "plus")
                .font(.subheadline.weight(.semibold))
                .frame(maxWidth: .infinity)
                .padding(.vertical, 10)
                .foregroundStyle(part.opened ? whatsAppGreen : .white)
                .background(
                    part.opened ? whatsAppGreen.opacity(0.14) : whatsAppGreen,
                    in: RoundedRectangle(cornerRadius: 12, style: .continuous)
                )
        }
        .buttonStyle(.plain)
        .accessibilityHint(part.title)
        .disabled(model.working)
    }
}

@MainActor
private struct SourceAppBadge: View {
    let provider: String

    private var brandAssetName: String? {
        let lower = provider.lowercased()
        if lower.contains("telegram") { return "BrandTelegram" }
        if lower.contains("whatsapp") { return "BrandWhatsApp" }
        if lower.contains("signal") { return "BrandSignal" }
        if lower.contains("discord") { return "BrandDiscord" }
        if lower.contains("messages") { return "BrandMessages" }
        return nil
    }

    var body: some View {
        Group {
            if let brandAssetName {
                Image(brandAssetName)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 30, height: 30)
                    .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
            } else {
                ZStack {
                    RoundedRectangle(cornerRadius: 7, style: .continuous)
                        .fill(Color(red: 0.90, green: 0.62, blue: 0.14).opacity(0.18))
                        .frame(width: 30, height: 30)
                    Image(systemName: "folder.fill")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(Color(red: 0.90, green: 0.62, blue: 0.14))
                }
            }
        }
        .accessibilityLabel("Source: \(provider)")
    }
}

private struct PackProviderDetailView: View {
    @ObservedObject var model: LibraryModel
    let collectionID: String
    let provider: String
    @State private var confettiTrigger = 0

    private var collection: StickerCollection? {
        model.collections.first { $0.id == collectionID }
    }

    private var isWhatsAppComplete: Bool {
        guard let collection, provider == "whatsapp", collection.stickerCount > 0 else { return false }
        return collection.confirmedStickerCount >= collection.stickerCount
    }

    var body: some View {
        Group {
            if let collection {
                List {
                    if provider == "whatsapp" {
                        if collection.retiredParts {
                            Section {
                                Text("Older sticker parts were replaced. Remove them in WhatsApp if they are still listed.")
                                    .foregroundStyle(.secondary)
                            }
                        }
                        if !collection.parts.isEmpty {
                            WhatsAppPartsSection(model: model, collection: collection)
                        }
                        Section("About WhatsApp") {
                            Text("WhatsApp limits each sticker pack to 30 stickers, so larger packs are split into numbered parts.")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    } else if provider == "messages" {
                        Section("iMessage") {
                            Button {
                                Task { await model.addToMessages(collection.id) }
                            } label: {
                                Label("Add or update in iMessage", systemImage: "message.badge.filled.fill")
                            }
                            .disabled(model.working)
                            Text("Stickers appear directly in the Sticker Fiesta drawer inside iMessage.")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                .listStyle(.insetGrouped)
                .navigationTitle(provider == "whatsapp" ? "WhatsApp" : "iMessage")
                .navigationBarTitleDisplayMode(.inline)
                .overlay {
                    FullScreenConfettiView(trigger: confettiTrigger)
                        .allowsHitTesting(false)
                        .ignoresSafeArea()
                }
                .sensoryFeedback(.success, trigger: confettiTrigger)
                .onChange(of: isWhatsAppComplete) { wasComplete, isNowComplete in
                    if !wasComplete && isNowComplete {
                        confettiTrigger += 1
                    }
                }
            } else {
                ContentUnavailableView("Pack Unavailable", systemImage: "sparkles.rectangle.stack")
            }
        }
    }
}

private struct CollectionView: View {
    @ObservedObject var model: LibraryModel
    let id: String
    @Environment(\.dismiss) private var dismiss
    @State private var confirmingRemoval = false
    @State private var previews: [CGImage] = []
    @State private var coverImage: CGImage?
    @State private var coverRevision: UUID?
    @State private var iMessageFeedbackTrigger = 0

    private var collection: StickerCollection? {
        model.collections.first { $0.id == id }
    }

    var body: some View {
        Group {
            if let collection {
                List {
                    Section {
                        VStack(alignment: .leading, spacing: 14) {
                            HStack(alignment: .center, spacing: 14) {
                                ZStack(alignment: .bottom) {
                                    RoundedRectangle(cornerRadius: 18, style: .continuous)
                                        .fill(fiestaPastelWash(for: collection.id).gradient)
                                    if let revision = collection.parts.first?.revision,
                                       let image = (coverRevision == revision ? coverImage : nil)
                                        ?? PackCoverCache.shared.cached(for: collection.id, revision: revision) {
                                        Image(decorative: image, scale: 1)
                                            .resizable()
                                            .scaledToFit()
                                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                                    } else {
                                        Image(systemName: "sparkles.rectangle.stack")
                                            .font(.title2)
                                            .foregroundStyle(.secondary)
                                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                                    }
                                }
                                .frame(width: 78, height: 78)
                                .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(collection.title)
                                        .font(.title2.weight(.bold))
                                        .fixedSize(horizontal: false, vertical: true)
                                        .accessibilityAddTraits(.isHeader)
                                    HStack(spacing: 5) {
                                        SourceAppBadge(provider: collection.providerLabel)
                                            .scaleEffect(0.6)
                                            .frame(width: 18, height: 18)
                                            .accessibilityHidden(true)
                                        Text(collection.providerLabel)
                                    }
                                    .font(.subheadline.weight(.medium))
                                    .foregroundStyle(.secondary)
                                }
                            }

                            if !previews.isEmpty {
                                HStack(spacing: 6) {
                                    ForEach(previews.indices, id: \.self) { index in
                                        Image(decorative: previews[index], scale: 1)
                                            .resizable()
                                            .scaledToFit()
                                            .frame(maxWidth: 54, maxHeight: 54)
                                    }
                                }
                                .frame(maxWidth: .infinity)
                                .padding(8)
                                .background(fiestaPastelWash(for: collection.id).opacity(0.55),
                                            in: RoundedRectangle(cornerRadius: 16))
                                .accessibilityHidden(true)
                            }

                            Group {
                                if let date = collection.lastChecked {
                                    Text("Updated \(date.formatted(date: .abbreviated, time: .shortened))")
                                } else {
                                    Text("Not synced")
                                }
                            }
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        }
                        .padding(.vertical, 4)

                        if let error = collection.lastError, !error.isEmpty {
                            Text(error).foregroundStyle(.red)
                        }
                        if !collection.parts.isEmpty {
                            NavigationLink(value: LibraryDestination.stickers(id)) {
                                Label {
                                    Text(collection.stickerCount == 1 ? "View 1 sticker" : "View \(collection.stickerCount) stickers")
                                        .font(.headline)
                                } icon: {
                                    Image(systemName: "square.grid.3x3.fill")
                                }
                                .foregroundStyle(accentInk)
                            }
                        }
                    }

                    if !collection.parts.isEmpty {
                        Section {
                            NavigationLink(value: LibraryDestination.providerDetail(id, "whatsapp")) {
                                HStack(spacing: 12) {
                                    SourceAppBadge(provider: "WhatsApp")
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text("WhatsApp")
                                            .font(.body)
                                        Text(whatsAppSummary(collection))
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }

                            if model.supportsMessages {
                                let isInMessages = model.messagesPackIDs.contains(collection.id)
                                let isAdding = model.addingToMessagesID == collection.id
                                HStack(spacing: 12) {
                                    SourceAppBadge(provider: "Messages")
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text("iMessage")
                                            .font(.body)
                                        Text(isInMessages ? "Open + → Sticker Fiesta in Messages" : "iMessage app")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                    Spacer(minLength: 8)
                                    Button {
                                        Task {
                                            if await model.addToMessages(collection.id) {
                                                iMessageFeedbackTrigger += 1
                                            }
                                        }
                                    } label: {
                                        Group {
                                            if isAdding {
                                                ProgressView()
                                                    .controlSize(.small)
                                                    .tint(isInMessages ? accentInk : .white)
                                                    .frame(minWidth: 44)
                                            } else {
                                                HStack(spacing: 4) {
                                                    Image(systemName: isInMessages ? "arrow.clockwise" : "plus")
                                                        .font(.caption.weight(.bold))
                                                    Text(isInMessages ? "Update" : "Add")
                                                        .font(.subheadline.weight(.semibold))
                                                }
                                            }
                                        }
                                        .padding(.horizontal, 12)
                                        .padding(.vertical, 6)
                                        .background(isInMessages ? accentInk.opacity(0.14) : accentInk, in: Capsule())
                                        .foregroundStyle(isInMessages ? accentInk : .white)
                                    }
                                    .buttonStyle(.borderless)
                                    .disabled(isAdding || model.working)
                                }
                                .sensoryFeedback(.success, trigger: iMessageFeedbackTrigger)
                            }

                            NavigationLink {
                                FileExportList(model: model, collectionID: collection.id)
                            } label: {
                                Label {
                                    Text("Export a file")
                                        .foregroundStyle(model.working ? Color.secondary : .primary)
                                } icon: {
                                    Image(systemName: "square.and.arrow.up")
                                        .foregroundStyle(model.working ? Color.secondary : accentInk)
                                }
                                .opacity(model.working ? 0.45 : 1)
                            }
                            .disabled(model.working)
                        } header: {
                            Text("Send to")
                        }
                    }

                    Section {
                        if !collection.isFileImport {
                            let syncDisabled = model.working || !model.connected
                            Button {
                                Task { await model.sync(collection.id) }
                            } label: {
                                Label("Sync now", systemImage: "arrow.clockwise")
                                    .foregroundStyle(syncDisabled ? Color.secondary : accentInk)
                                    .opacity(syncDisabled ? 0.45 : 1)
                            }
                            .disabled(syncDisabled)

                            Button {
                                Task {
                                    await model.recreate(collection.id)
                                    StickerThumbnailLoader.shared.clear()
                                }
                            } label: {
                                Label("Recreate sticker pack", systemImage: "arrow.triangle.2.circlepath")
                                    .foregroundStyle(syncDisabled ? Color.secondary : accentInk)
                                    .opacity(syncDisabled ? 0.45 : 1)
                            }
                            .disabled(syncDisabled)
                        }
                        Button(role: .destructive) {
                            confirmingRemoval = true
                        } label: {
                            Label(collection.isFileImport ? "Remove pack" : "Stop tracking", systemImage: "trash")
                                .foregroundStyle(.red)
                        }
                        .tint(.red)
                    }
                }
                .listStyle(.insetGrouped)
                .scrollContentBackground(.hidden)
                .background(fiestaCanvas)
                .overlay(alignment: .topLeading) {
                    if model.working {
                        HStack(spacing: 6) {
                            ProgressView()
                                .controlSize(.small)
                            Text("Syncing the pack")
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.secondary)
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 4)
                        .background(.ultraThinMaterial, in: Capsule())
                        .padding(.leading, 16)
                        .padding(.top, 4)
                        .allowsHitTesting(false)
                    }
                }
                .navigationTitle("")
                .navigationBarTitleDisplayMode(.inline)
                .task(id: collection.parts.first?.revision) {
                    if let revision = collection.parts.first?.revision, coverRevision != revision,
                       let image = await PackCoverCache.shared.load(for: collection.id, revision: revision, model: model),
                       !Task.isCancelled {
                        coverImage = image
                        coverRevision = revision
                    }
                    guard !Task.isCancelled else { return }
                    previews = []
                    if let sources = try? await model.stickerSources(in: collection.id), !Task.isCancelled {
                        var images: [CGImage] = []
                        for sticker in sources.prefix(5) {
                            if let image = await StickerThumbnailLoader.shared.read(sticker.url) {
                                images.append(image)
                            }
                            guard !Task.isCancelled else { return }
                        }
                        previews = images
                        StickerThumbnailLoader.shared.prewarm(urls: sources.map(\.url), limit: 24)
                    }
                }
                .confirmationDialog(
                    collection.isFileImport ? "Remove \(collection.title)?" : "Stop tracking \(collection.title)?",
                    isPresented: $confirmingRemoval,
                    titleVisibility: .visible
                ) {
                    Button(collection.isFileImport ? "Remove pack" : "Stop tracking", role: .destructive) {
                        Task {
                            await model.remove(collection.id)
                            dismiss()
                        }
                    }
                } message: {
                    Text("Sticker Fiesta removes its local copies. Any copy already added to WhatsApp or Messages stays there.")
                }
            } else if model.working {
                VStack(alignment: .leading, spacing: 16) {
                    HStack(spacing: 6) {
                        ProgressView()
                            .controlSize(.small)
                        Text("Syncing the pack")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.secondary)
                    }
                    .padding(.horizontal)
                    .padding(.top, 12)
                    Spacer()
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                .background(fiestaCanvas)
                .navigationTitle(id)
                .navigationBarTitleDisplayMode(.inline)
            } else {
                ContentUnavailableView("Pack Unavailable", systemImage: "sparkles.rectangle.stack")
            }
        }
    }

    private func whatsAppSummary(_ collection: StickerCollection) -> String {
        let added = collection.confirmedStickerCount
        let total = collection.stickerCount
        if added == 0 { return "Ready to add" }
        if added >= total { return "Added to WhatsApp" }
        return "\(added) of \(total) stickers added"
    }
}

@MainActor
private struct StickerGallery: View {
    @ObservedObject var model: LibraryModel
    let id: String
    @State private var stickers: [StickerSource]?
    @State private var expandedSelection: ExpandedStickerSelection?
    @State private var copyToast: String?
    @State private var copyToastTask: Task<Void, Never>?
    @State private var copyFeedbackTrigger = 0

    private struct ExpandedStickerSelection: Identifiable, Equatable {
        let id = UUID()
        let index: Int
    }

    private struct Revision: Equatable {
        let stickerCount: Int
        let parts: [UUID]
    }

    private let columns = [GridItem(.adaptive(minimum: 88), spacing: 10)]

    var body: some View {
        Group {
            if let collection = model.collections.first(where: { $0.id == id }) {
                gallery
                    .navigationTitle(collection.title)
                    .overlay(alignment: .bottom) {
                        if let copyToast {
                            Label(copyToast, systemImage: "checkmark.circle.fill")
                                .font(.subheadline.weight(.semibold))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 16)
                                .padding(.vertical, 10)
                                .background(Color.accentColor, in: Capsule())
                                .shadow(color: .black.opacity(0.18), radius: 10, y: 4)
                                .padding(.bottom, 20)
                                .transition(.move(edge: .bottom).combined(with: .opacity))
                                .allowsHitTesting(false)
                        }
                    }
                    .animation(.spring(response: 0.3, dampingFraction: 0.8), value: copyToast)
                    .sensoryFeedback(.success, trigger: copyFeedbackTrigger)
                    .sheet(item: $expandedSelection) { selection in
                        if let stickers, !stickers.isEmpty {
                            StickerPreviewSheet(
                                stickers: stickers,
                                initialIndex: min(max(selection.index, 0), stickers.count - 1),
                                packTitle: collection.title
                            )
                        }
                    }
                    .task(id: Revision(stickerCount: collection.stickerCount, parts: collection.parts.map(\.revision))) {
                        let updated = (try? await model.stickerSources(in: id)) ?? []
                        guard !Task.isCancelled else { return }
                        stickers = updated
                        StickerThumbnailLoader.shared.prewarm(urls: updated.map(\.url))
                    }
            } else {
                ContentUnavailableView("Pack unavailable", systemImage: "square.stack")
            }
        }
        .navigationBarTitleDisplayMode(.inline)
    }

    private func showCopyToast(_ message: String) {
        copyFeedbackTrigger += 1
        copyToastTask?.cancel()
        copyToast = message
        copyToastTask = Task {
            try? await Task.sleep(for: .seconds(1.6))
            guard !Task.isCancelled else { return }
            copyToast = nil
        }
    }

    @ViewBuilder
    private var gallery: some View {
        if let stickers, !stickers.isEmpty {
            ScrollView {
                LazyVGrid(columns: columns, spacing: 10) {
                    ForEach(stickers.indices, id: \.self) { index in
                        let sticker = stickers[index]
                        StickerThumbnail(
                            sticker: sticker,
                            onExpand: {
                                expandedSelection = ExpandedStickerSelection(index: index)
                            },
                            onCopied: { message in
                                showCopyToast(message)
                            }
                        )
                        .id(sticker.url)
                        .accessibilityLabel("Sticker \(index + 1) of \(stickers.count)")
                        .accessibilityValue(sticker.emojis.joined(separator: " "))
                    }
                }
                .padding()
                .frame(maxWidth: 640)
                .frame(maxWidth: .infinity)
            }
            .background(fiestaCanvas)
        } else if stickers != nil {
            ContentUnavailableView("Stickers unavailable", systemImage: "photo.on.rectangle")
        } else {
            ProgressView("Loading stickers…")
        }
    }
}

private struct DraggableSticker: Transferable, Sendable {
    let url: URL
    let isAnimated: Bool

    static var transferRepresentation: some TransferRepresentation {
        DataRepresentation(exportedContentType: .png) { sticker in
            try await StickerTransferExporter.shared.pngData(for: sticker.url)
        }
        DataRepresentation(exportedContentType: .gif) { sticker in
            try await StickerTransferExporter.shared.gifData(for: sticker.url)
        }
        .exportingCondition { $0.isAnimated }
        DataRepresentation(exportedContentType: .webP) { sticker in
            try Data(contentsOf: sticker.url)
        }
    }
}

private enum StickerTransferError: Error {
    case unreadable
    case encodeFailed
}

private actor StickerTransferExporter {
    static let shared = StickerTransferExporter()

    private let pngCache = NSCache<NSURL, NSData>()
    private let gifCache = NSCache<NSURL, NSData>()

    private init() {
        pngCache.countLimit = 40
        pngCache.totalCostLimit = 32 * 1024 * 1024
        gifCache.countLimit = 40
        gifCache.totalCostLimit = 32 * 1024 * 1024
    }

    func pngData(for url: URL) async throws -> Data {
        if let cached = pngCache.object(forKey: url as NSURL) {
            return cached as Data
        }
        let data = try await Task.detached(priority: .userInitiated) { () throws -> Data in
            let raw = try Data(contentsOf: url)
            guard let source = CGImageSourceCreateWithData(raw as CFData, nil) else {
                throw StickerTransferError.unreadable
            }
            let count = CGImageSourceGetCount(source)
            if count > 1 {
                if let apng = try? MessagesStickerImage.convert(raw) {
                    return apng
                }
                return try Self.encodeAPNG(from: source, count: count)
            }
            guard let frame = CGImageSourceCreateImageAtIndex(source, 0, nil) else {
                throw StickerTransferError.unreadable
            }
            let out = NSMutableData()
            guard let dest = CGImageDestinationCreateWithData(out as CFMutableData, UTType.png.identifier as CFString, 1, nil) else {
                throw StickerTransferError.encodeFailed
            }
            CGImageDestinationAddImage(dest, frame, nil)
            guard CGImageDestinationFinalize(dest) else {
                throw StickerTransferError.encodeFailed
            }
            return out as Data
        }.value
        pngCache.setObject(data as NSData, forKey: url as NSURL, cost: data.count)
        return data
    }

    func gifData(for url: URL) async throws -> Data {
        if let cached = gifCache.object(forKey: url as NSURL) {
            return cached as Data
        }
        let data = try await Task.detached(priority: .userInitiated) { () throws -> Data in
            guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else {
                throw StickerTransferError.unreadable
            }
            let count = CGImageSourceGetCount(source)
            guard count > 0 else { throw StickerTransferError.unreadable }
            return try Self.encodeGIF(from: source, count: count)
        }.value
        gifCache.setObject(data as NSData, forKey: url as NSURL, cost: data.count)
        return data
    }

    func copyToPasteboard(url: URL, gifOnly: Bool = false) async -> Bool {
        let isAnimated: Bool = await Task.detached(priority: .userInitiated) {
            guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return false }
            return CGImageSourceGetCount(source) > 1
        }.value

        if gifOnly && isAnimated {
            guard let gif = try? await gifData(for: url) else { return false }
            await MainActor.run {
                UIPasteboard.general.setItems([[UTType.gif.identifier: gif]])
            }
            return true
        }

        let png = try? await pngData(for: url)
        let gif = isAnimated ? (try? await gifData(for: url)) : nil
        let webp = try? Data(contentsOf: url)

        var item: [String: Any] = [:]
        if let png { item[UTType.png.identifier] = png }
        if let gif { item[UTType.gif.identifier] = gif }
        if let webp { item[UTType.webP.identifier] = webp }
        guard !item.isEmpty else { return false }

        await MainActor.run {
            UIPasteboard.general.setItems([item])
        }
        return true
    }

    private static func encodeAPNG(from source: CGImageSource, count: Int) throws -> Data {
        let maxFrames = 60
        let strideStep = max(1, (count + maxFrames - 1) / maxFrames)
        let indices = Array(stride(from: 0, to: count, by: strideStep))
        let thumbOptions: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: 384,
            kCGImageSourceShouldCacheImmediately: true,
        ]
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out as CFMutableData, UTType.png.identifier as CFString, indices.count, nil) else {
            throw StickerTransferError.encodeFailed
        }
        CGImageDestinationSetProperties(
            dest,
            [kCGImagePropertyPNGDictionary as String: [kCGImagePropertyAPNGLoopCount as String: 0]] as CFDictionary
        )
        for index in indices {
            try autoreleasepool {
                guard let frame = CGImageSourceCreateThumbnailAtIndex(source, index, thumbOptions as CFDictionary) else {
                    throw StickerTransferError.unreadable
                }
                let delay = StickerThumbnailLoader.frameDelay(source, at: index) * Double(strideStep)
                let frameProps: [String: Any] = [
                    kCGImagePropertyPNGDictionary as String: [
                        kCGImagePropertyAPNGDelayTime as String: delay,
                        kCGImagePropertyAPNGUnclampedDelayTime as String: delay,
                    ]
                ]
                CGImageDestinationAddImage(dest, frame, frameProps as CFDictionary)
            }
        }
        guard CGImageDestinationFinalize(dest) else {
            throw StickerTransferError.encodeFailed
        }
        return out as Data
    }

    private static func encodeGIF(from source: CGImageSource, count: Int) throws -> Data {
        let maxFrames = 60
        let strideStep = max(1, (count + maxFrames - 1) / maxFrames)
        let indices = Array(stride(from: 0, to: count, by: strideStep))
        let thumbOptions: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: 320,
            kCGImageSourceShouldCacheImmediately: true,
        ]
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out as CFMutableData, UTType.gif.identifier as CFString, indices.count, nil) else {
            throw StickerTransferError.encodeFailed
        }
        CGImageDestinationSetProperties(
            dest,
            [kCGImagePropertyGIFDictionary as String: [kCGImagePropertyGIFLoopCount as String: 0]] as CFDictionary
        )
        for index in indices {
            try autoreleasepool {
                guard let frame = CGImageSourceCreateThumbnailAtIndex(source, index, thumbOptions as CFDictionary) else {
                    throw StickerTransferError.unreadable
                }
                let delay = StickerThumbnailLoader.frameDelay(source, at: index) * Double(strideStep)
                let frameProps: [String: Any] = [
                    kCGImagePropertyGIFDictionary as String: [
                        kCGImagePropertyGIFDelayTime as String: delay,
                        kCGImagePropertyGIFUnclampedDelayTime as String: delay,
                    ]
                ]
                CGImageDestinationAddImage(dest, frame, frameProps as CFDictionary)
            }
        }
        guard CGImageDestinationFinalize(dest) else {
            throw StickerTransferError.encodeFailed
        }
        return out as Data
    }
}

@MainActor
private struct StickerPreviewSheet: View {
    let stickers: [StickerSource]
    let packTitle: String
    @Environment(\.dismiss) private var dismiss
    @State private var currentIndex: Int
    @State private var copiedKind: String?
    @State private var copiedResetTask: Task<Void, Never>?
    @State private var copyFeedbackTrigger = 0
    @State private var isCopying = false

    init(stickers: [StickerSource], initialIndex: Int, packTitle: String) {
        self.stickers = stickers
        self.packTitle = packTitle
        _currentIndex = State(initialValue: initialIndex)
    }

    private var currentSticker: StickerSource {
        stickers[min(max(currentIndex, 0), stickers.count - 1)]
    }

    private func copyCurrentSticker() {
        guard !isCopying else { return }
        isCopying = true
        let url = currentSticker.url
        Task {
            let ok = await StickerTransferExporter.shared.copyToPasteboard(url: url, gifOnly: false)
            isCopying = false
            if ok {
                copyFeedbackTrigger += 1
                copiedResetTask?.cancel()
                copiedKind = "sticker"
                copiedResetTask = Task {
                    try? await Task.sleep(for: .seconds(1.6))
                    guard !Task.isCancelled else { return }
                    copiedKind = nil
                }
            }
        }
    }

    var body: some View {
        let sticker = currentSticker
        let isAnimated = StickerThumbnailLoader.shared.cachedIsAnimated(sticker.url)
        let draggable = DraggableSticker(url: sticker.url, isAnimated: isAnimated)
        NavigationStack {
            TabView(selection: $currentIndex) {
                ForEach(stickers.indices, id: \.self) { index in
                    ExpandedStickerPage(sticker: stickers[index])
                        .tag(index)
                }
            }
            .tabViewStyle(.page(indexDisplayMode: .never))
            .background(fiestaCanvas.ignoresSafeArea())
            .navigationTitle("\(currentIndex + 1) of \(stickers.count)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItemGroup(placement: .topBarLeading) {
                    ShareLink(item: draggable, preview: SharePreview("Sticker")) {
                        Image(systemName: "square.and.arrow.up")
                    }
                    .accessibilityLabel("Share sticker")

                    Button {
                        copyCurrentSticker()
                    } label: {
                        Image(systemName: copiedKind == "sticker" ? "checkmark" : "doc.on.doc")
                    }
                    .disabled(isCopying)
                    .accessibilityLabel(copiedKind == "sticker" ? "Copied" : "Copy sticker")
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                        .fontWeight(.semibold)
                }
            }
            .sensoryFeedback(.success, trigger: copyFeedbackTrigger)
            .onChange(of: currentIndex) { _, _ in
                copiedKind = nil
            }
        }
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
    }
}

@MainActor
private struct ExpandedStickerPage: View {
    let sticker: StickerSource
    @State private var thumbnail: CGImage?
    @State private var animatedImage: UIImage?
    @State private var lottieAnimation: LottieAnimation?

    init(sticker: StickerSource) {
        self.sticker = sticker
        _thumbnail = State(initialValue: StickerThumbnailLoader.shared.cached(sticker.url))
        _animatedImage = State(initialValue: StickerThumbnailLoader.shared.cachedAnimation(sticker.url))
        _lottieAnimation = State(initialValue: StickerThumbnailLoader.shared.cachedLottie(sticker.url))
    }

    private var isAnimated: Bool {
        lottieAnimation != nil || animatedImage != nil || StickerThumbnailLoader.shared.cachedIsAnimated(sticker.url)
    }

    var body: some View {
        VStack(spacing: 12) {
            Spacer(minLength: 8)
            ZStack {
                if let thumbnail {
                    let image = Image(decorative: thumbnail, scale: 1, orientation: .up)
                    let draggable = DraggableSticker(url: sticker.url, isAnimated: isAnimated)
                    Group {
                        if let lottieAnimation {
                            LottieStickerView(animation: lottieAnimation)
                        } else if let animatedImage {
                            AnimatedStickerImageView(image: animatedImage)
                        } else {
                            image
                                .resizable()
                                .scaledToFit()
                        }
                    }
                    .allowsHitTesting(false)
                    .frame(width: 260, height: 260, alignment: .bottom)
                    .background(fiestaCard, in: RoundedRectangle(cornerRadius: 24, style: .continuous))
                    .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
                    .contentShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
                    .contentShape(.dragPreview, RoundedRectangle(cornerRadius: 24, style: .continuous))
                    .draggable(draggable) {
                        image
                            .resizable()
                            .scaledToFit()
                            .frame(width: 120, height: 120)
                    }
                } else {
                    ProgressView()
                        .frame(width: 260, height: 260)
                        .background(fiestaCard, in: RoundedRectangle(cornerRadius: 24, style: .continuous))
                }
            }

            if !sticker.emojis.isEmpty {
                Text(sticker.emojis.joined(separator: " "))
                    .font(.title3)
            }
            Spacer(minLength: 4)
        }
        .padding(.horizontal)
        .task(id: sticker.url) {
            if thumbnail == nil {
                if let hit = StickerThumbnailLoader.shared.cached(sticker.url) {
                    thumbnail = hit
                } else if let loaded = await StickerThumbnailLoader.shared.read(sticker.url), !Task.isCancelled {
                    thumbnail = loaded
                }
            }
            if lottieAnimation == nil {
                if let hit = StickerThumbnailLoader.shared.cachedLottie(sticker.url) {
                    lottieAnimation = hit
                } else if let loaded = await StickerThumbnailLoader.shared.readLottie(sticker.url), !Task.isCancelled {
                    lottieAnimation = loaded
                }
            }
            guard lottieAnimation == nil else { return }
            if animatedImage == nil {
                if let hit = StickerThumbnailLoader.shared.cachedAnimation(sticker.url) {
                    animatedImage = hit
                } else if let loaded = await StickerThumbnailLoader.shared.readAnimation(sticker.url), !Task.isCancelled {
                    animatedImage = loaded
                }
            }
        }
    }
}

@MainActor
private struct ExpandedStickerActionBar: View {
    let sticker: StickerSource
    let copiedKind: String?
    let isCopying: Bool
    let onCopy: (_ gifOnly: Bool) -> Void
    @State private var thumbnail: CGImage?
    @State private var isAnimated: Bool

    init(sticker: StickerSource, copiedKind: String?, isCopying: Bool, onCopy: @escaping (_ gifOnly: Bool) -> Void) {
        self.sticker = sticker
        self.copiedKind = copiedKind
        self.isCopying = isCopying
        self.onCopy = onCopy
        _thumbnail = State(initialValue: StickerThumbnailLoader.shared.cached(sticker.url))
        _isAnimated = State(initialValue: StickerThumbnailLoader.shared.cachedIsAnimated(sticker.url))
    }

    var body: some View {
        let draggable = DraggableSticker(url: sticker.url, isAnimated: isAnimated)
        HStack(spacing: 10) {
            Button {
                onCopy(false)
            } label: {
                Label(
                    copiedKind == "sticker" ? "Copied" : "Copy",
                    systemImage: copiedKind == "sticker" ? "checkmark" : "doc.on.doc"
                )
                .font(.subheadline.weight(.semibold))
                .frame(maxWidth: .infinity)
                .padding(.vertical, 12)
            }
            .buttonStyle(.borderedProminent)
            .clipShape(Capsule())
            .disabled(isCopying)

            if isAnimated {
                Button {
                    onCopy(true)
                } label: {
                    Label(
                        copiedKind == "gif" ? "Copied GIF" : "Copy GIF",
                        systemImage: copiedKind == "gif" ? "checkmark" : "sparkles.rectangle.stack"
                    )
                    .font(.subheadline.weight(.semibold))
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 12)
                }
                .buttonStyle(.bordered)
                .clipShape(Capsule())
                .disabled(isCopying)
            }

            if let thumbnail {
                ShareLink(
                    item: draggable,
                    preview: SharePreview("Sticker", image: Image(decorative: thumbnail, scale: 1, orientation: .up))
                ) {
                    Image(systemName: "square.and.arrow.up")
                        .font(.subheadline.weight(.semibold))
                        .padding(.horizontal, 16)
                        .padding(.vertical, 12)
                }
                .buttonStyle(.bordered)
                .clipShape(Capsule())
                .accessibilityLabel("Share sticker")
            }
        }
        .task(id: sticker.url) {
            if thumbnail == nil {
                thumbnail = await StickerThumbnailLoader.shared.read(sticker.url)
            }
            isAnimated = StickerThumbnailLoader.shared.cachedIsAnimated(sticker.url)
        }
    }
}

@MainActor
private struct LottieStickerView: UIViewRepresentable {
    let animation: LottieAnimation

    func makeUIView(context: Context) -> LottieAnimationView {
        let view = LottieAnimationView(animation: animation)
        view.isUserInteractionEnabled = false
        view.contentMode = .scaleAspectFit
        view.loopMode = .loop
        view.backgroundBehavior = .pauseAndRestore
        view.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        view.setContentCompressionResistancePriority(.defaultLow, for: .vertical)
        view.setContentHuggingPriority(.defaultLow, for: .horizontal)
        view.setContentHuggingPriority(.defaultLow, for: .vertical)
        view.play()
        return view
    }

    func updateUIView(_ uiView: LottieAnimationView, context: Context) {
        uiView.isUserInteractionEnabled = false
        if uiView.animation !== animation {
            uiView.animation = animation
            uiView.play()
        } else if !uiView.isAnimationPlaying {
            uiView.play()
        }
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: LottieAnimationView, context: Context) -> CGSize? {
        CGSize(
            width: proposal.width ?? 88,
            height: proposal.height ?? 88
        )
    }
}

@MainActor
private struct AnimatedStickerImageView: UIViewRepresentable {
    let image: UIImage

    func makeUIView(context: Context) -> UIImageView {
        let view = UIImageView()
        view.isUserInteractionEnabled = false
        view.contentMode = .scaleAspectFit
        view.clipsToBounds = true
        view.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        view.setContentCompressionResistancePriority(.defaultLow, for: .vertical)
        view.setContentHuggingPriority(.defaultLow, for: .horizontal)
        view.setContentHuggingPriority(.defaultLow, for: .vertical)
        view.image = image
        return view
    }

    func updateUIView(_ uiView: UIImageView, context: Context) {
        uiView.isUserInteractionEnabled = false
        if uiView.image !== image {
            uiView.image = image
        }
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: UIImageView, context: Context) -> CGSize? {
        CGSize(
            width: proposal.width ?? 88,
            height: proposal.height ?? 88
        )
    }
}

@MainActor
private struct StickerThumbnail: View {
    let sticker: StickerSource
    let onExpand: () -> Void
    let onCopied: (String) -> Void
    @State private var thumbnail: CGImage?
    @State private var animatedImage: UIImage?
    @State private var lottieAnimation: LottieAnimation?

    init(sticker: StickerSource, onExpand: @escaping () -> Void, onCopied: @escaping (String) -> Void) {
        self.sticker = sticker
        self.onExpand = onExpand
        self.onCopied = onCopied
        _thumbnail = State(initialValue: StickerThumbnailLoader.shared.cached(sticker.url))
        _animatedImage = State(initialValue: StickerThumbnailLoader.shared.cachedAnimation(sticker.url))
        _lottieAnimation = State(initialValue: StickerThumbnailLoader.shared.cachedLottie(sticker.url))
    }

    private var isAnimated: Bool {
        lottieAnimation != nil || animatedImage != nil || StickerThumbnailLoader.shared.cachedIsAnimated(sticker.url)
    }

    var body: some View {
        Group {
            if let thumbnail {
                let image = Image(decorative: thumbnail, scale: 1, orientation: .up)
                let draggable = DraggableSticker(url: sticker.url, isAnimated: isAnimated)
                ZStack {
                    Group {
                        if let lottieAnimation {
                            LottieStickerView(animation: lottieAnimation)
                        } else if let animatedImage {
                            AnimatedStickerImageView(image: animatedImage)
                        } else {
                            image
                                .resizable()
                                .scaledToFit()
                        }
                    }
                    .allowsHitTesting(false)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .contentShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                .contentShape(.contextMenuPreview, RoundedRectangle(cornerRadius: 12, style: .continuous))
                .contentShape(.dragPreview, RoundedRectangle(cornerRadius: 12, style: .continuous))
                .onTapGesture {
                    onExpand()
                }
                .draggable(draggable) {
                    image
                        .resizable()
                        .scaledToFit()
                        .frame(width: 96, height: 96)
                }
                .contextMenu {
                    Button {
                        onExpand()
                    } label: {
                        Label("Expand", systemImage: "arrow.up.left.and.arrow.down.right")
                    }
                    Button {
                        copySticker(gifOnly: false)
                    } label: {
                        Label("Copy sticker", systemImage: "doc.on.doc")
                    }
                    if isAnimated {
                        Button {
                            copySticker(gifOnly: true)
                        } label: {
                            Label("Copy as GIF", systemImage: "sparkles.rectangle.stack")
                        }
                    }
                    ShareLink(item: draggable, preview: SharePreview("Sticker", image: image)) {
                        Label("Share", systemImage: "square.and.arrow.up")
                    }
                } preview: {
                    Group {
                        if let lottieAnimation {
                            LottieStickerView(animation: lottieAnimation)
                        } else if let animatedImage {
                            AnimatedStickerImageView(image: animatedImage)
                        } else {
                            image
                                .resizable()
                                .scaledToFit()
                        }
                    }
                    .allowsHitTesting(false)
                    .frame(width: 240, height: 240, alignment: .bottom)
                    .background(fiestaCard)
                }
            } else {
                Image(systemName: "photo")
                    .foregroundStyle(.secondary)
            }
        }
        .frame(height: 88)
        .frame(maxWidth: .infinity)
        .background(fiestaCard,
                    in: RoundedRectangle(cornerRadius: 12))
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .accessibilityElement(children: .ignore)
        .accessibilityAddTraits(.isButton)
        .task(id: sticker.url) {
            if thumbnail == nil, let hit = StickerThumbnailLoader.shared.cached(sticker.url) {
                thumbnail = hit
            }
            if thumbnail == nil {
                let image = await StickerThumbnailLoader.shared.read(sticker.url)
                if !Task.isCancelled { thumbnail = image }
            }
            if lottieAnimation == nil {
                if let hit = StickerThumbnailLoader.shared.cachedLottie(sticker.url) {
                    lottieAnimation = hit
                } else if let loaded = await StickerThumbnailLoader.shared.readLottie(sticker.url), !Task.isCancelled {
                    lottieAnimation = loaded
                }
            }
            guard lottieAnimation == nil else { return }
            if animatedImage == nil, let hit = StickerThumbnailLoader.shared.cachedAnimation(sticker.url) {
                animatedImage = hit
            } else if animatedImage == nil {
                let animation = await StickerThumbnailLoader.shared.readAnimation(sticker.url)
                if !Task.isCancelled { animatedImage = animation }
            }
        }
    }

    private func copySticker(gifOnly: Bool) {
        let url = sticker.url
        Task {
            let ok = await StickerTransferExporter.shared.copyToPasteboard(url: url, gifOnly: gifOnly)
            if ok {
                onCopied(gifOnly ? "GIF copied" : "Sticker copied")
            }
        }
    }
}

@MainActor
private final class StickerThumbnailLoader {
    static let shared = StickerThumbnailLoader()
    private let cache = NSCache<NSURL, CGImage>()
    private let animationCache = NSCache<NSURL, UIImage>()
    private let lottieCache = NSCache<NSURL, LottieAnimation>()
    private var animatedFlags: [URL: Bool] = [:]
    private var pending: [URL: Task<(CGImage?, Bool), Never>] = [:]
    private var pendingAnimations: [URL: Task<UIImage?, Never>] = [:]
    private var pendingLotties: [URL: Task<LottieAnimation?, Never>] = [:]

    private init() {
        cache.countLimit = 400
        cache.totalCostLimit = 48 * 1024 * 1024
        animationCache.countLimit = 80
        animationCache.totalCostLimit = 48 * 1024 * 1024
        lottieCache.countLimit = 120
    }

    func cached(_ url: URL) -> CGImage? {
        cache.object(forKey: url as NSURL)
    }

    func cachedAnimation(_ url: URL) -> UIImage? {
        animationCache.object(forKey: url as NSURL)
    }

    func cachedLottie(_ url: URL) -> LottieAnimation? {
        lottieCache.object(forKey: url as NSURL)
    }

    func cachedIsAnimated(_ url: URL) -> Bool {
        if let flag = animatedFlags[url] { return flag }
        return lottieCache.object(forKey: url as NSURL) != nil || animationCache.object(forKey: url as NSURL) != nil
    }

    func clear() {
        cache.removeAllObjects()
        animationCache.removeAllObjects()
        lottieCache.removeAllObjects()
        animatedFlags.removeAll()
    }

    func readLottie(_ url: URL) async -> LottieAnimation? {
        if let hit = cachedLottie(url) { return hit }
        if let task = pendingLotties[url] { return await task.value }
        let tgsURL = url.deletingPathExtension().appendingPathExtension("tgs")
        let task = Task.detached(priority: .utility) { () -> LottieAnimation? in
            guard FileManager.default.fileExists(atPath: tgsURL.path),
                  let raw = try? Data(contentsOf: tgsURL) else { return nil }
            let json = raw.starts(with: [0x1f, 0x8b]) ? StickerFiestaNativeMedia.inflateStickerGzip(raw) : raw
            guard let json else { return nil }
            return try? JSONDecoder().decode(LottieAnimation.self, from: json)
        }
        pendingLotties[url] = task
        let animation = await task.value
        if let animation {
            lottieCache.setObject(animation, forKey: url as NSURL)
            animatedFlags[url] = true
        }
        pendingLotties[url] = nil
        return animation
    }

    func read(_ url: URL) async -> CGImage? {
        if let hit = cached(url) { return hit }
        if let task = pending[url] { return await task.value.0 }
        let task = Task.detached(priority: .userInitiated) { () -> (CGImage?, Bool) in
            guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return (nil, false) }
            let animated = CGImageSourceGetCount(source) > 1
            return (Self.decode(source), animated)
        }
        pending[url] = task
        let (image, animated) = await task.value
        animatedFlags[url] = animated || (animatedFlags[url] ?? false)
        if let image {
            cache.setObject(image, forKey: url as NSURL, cost: image.bytesPerRow * image.height)
        }
        pending[url] = nil
        return image
    }

    func readAnimation(_ url: URL) async -> UIImage? {
        if let hit = cachedAnimation(url) { return hit }
        if let task = pendingAnimations[url] { return await task.value }
        let task = Task.detached(priority: .utility) { () -> UIImage? in
            guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return nil }
            return Self.decodeAnimation(source)
        }
        pendingAnimations[url] = task
        let animation = await task.value
        if let animation {
            let frames = animation.images?.count ?? 1
            let cost = Int(animation.size.width * animation.size.height) * 4 * frames
            animationCache.setObject(animation, forKey: url as NSURL, cost: max(cost, 1))
            animatedFlags[url] = true
        }
        pendingAnimations[url] = nil
        return animation
    }

    func prewarm(urls: [URL], limit: Int = 60) {
        let missing = urls.prefix(limit).filter { cached($0) == nil && pending[$0] == nil }
        guard !missing.isEmpty else { return }
        Task(priority: .utility) {
            await withTaskGroup(of: Void.self) { group in
                let concurrency = 4
                var next = 0
                while next < min(concurrency, missing.count) {
                    let url = missing[next]
                    next += 1
                    group.addTask(priority: .utility) {
                        _ = await self.read(url)
                    }
                }
                while await group.next() != nil, next < missing.count {
                    let url = missing[next]
                    next += 1
                    group.addTask(priority: .utility) {
                        _ = await self.read(url)
                    }
                }
            }
        }
    }

    nonisolated static func decode(_ data: Data) -> CGImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        return decode(source)
    }

    private nonisolated static func decode(_ source: CGImageSource) -> CGImage? {
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: 256,
            kCGImageSourceShouldCacheImmediately: true,
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }

    private nonisolated static func decodeAnimation(_ source: CGImageSource) -> UIImage? {
        let count = CGImageSourceGetCount(source)
        guard count > 1 else { return nil }
        let maxFrames = 60
        let strideStep = max(1, (count + maxFrames - 1) / maxFrames)
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: 256,
            kCGImageSourceShouldCacheImmediately: true,
        ]
        var frames: [UIImage] = []
        frames.reserveCapacity(min(count, maxFrames))
        var totalDuration: TimeInterval = 0
        var index = 0
        while index < count {
            if let cgImage = CGImageSourceCreateThumbnailAtIndex(source, index, options as CFDictionary) {
                frames.append(UIImage(cgImage: cgImage))
                totalDuration += frameDelay(source, at: index) * Double(strideStep)
            }
            index += strideStep
        }
        guard frames.count > 1 else { return nil }
        return UIImage.animatedImage(with: frames, duration: max(totalDuration, 0.1))
    }

    nonisolated static func frameDelay(_ source: CGImageSource, at index: Int) -> TimeInterval {
        guard let props = CGImageSourceCopyPropertiesAtIndex(source, index, nil) as? [CFString: Any] else {
            return 0.08
        }
        let dictionaries: [(CFString, CFString, CFString)] = [
            (kCGImagePropertyWebPDictionary, kCGImagePropertyWebPUnclampedDelayTime, kCGImagePropertyWebPDelayTime),
            (kCGImagePropertyGIFDictionary, kCGImagePropertyGIFUnclampedDelayTime, kCGImagePropertyGIFDelayTime),
            (kCGImagePropertyPNGDictionary, kCGImagePropertyAPNGUnclampedDelayTime, kCGImagePropertyAPNGDelayTime),
        ]
        for (dictKey, unclampedKey, delayKey) in dictionaries {
            if let dict = props[dictKey] as? [CFString: Any] {
                if let unclamped = dict[unclampedKey] as? Double, unclamped > 0 {
                    return max(unclamped, 0.02)
                }
                if let delay = dict[delayKey] as? Double, delay > 0 {
                    return max(delay, 0.02)
                }
            }
        }
        return 0.08
    }
}

@MainActor
private struct PackRow: View {
    @ObservedObject var model: LibraryModel
    let collectionID: String
    let part: StickerPack
    let title: String
    let stickerCount: Int
    let stickerRange: Range<Int>?
    @State private var cover: CGImage?

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .top, spacing: 12) {
                Group {
                    if let cover {
                        Image(decorative: cover, scale: 1)
                            .resizable()
                            .scaledToFit()
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                    } else {
                        Image(systemName: part.animated ? "play.square" : "square.stack")
                            .foregroundStyle(accentInk)
                    }
                }
                .frame(width: 44, height: 44)
                .background(fiestaTile, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                .accessibilityHidden(true)

                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(.headline)
                    stickerSummary
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                .accessibilityElement(children: .combine)

                Spacer(minLength: 8)

                WhatsAppPartStatusControl(model: model, collectionID: collectionID, part: part)
            }
            WhatsAppPartActions(model: model, collectionID: collectionID, part: part)
        }
        .task(id: part.revision) {
            let data = await model.cover(part, in: collectionID)
            let image = await Task.detached(priority: .userInitiated) {
                data.flatMap { StickerThumbnailLoader.decode($0) }
            }.value
            if !Task.isCancelled { cover = image }
        }
    }

    private var stickerSummary: Text {
        if let stickerRange, !stickerRange.isEmpty {
            return Text("Stickers \(stickerRange.lowerBound + 1)–\(stickerRange.upperBound)")
        }
        return Text(stickerCount == 1 ? "1 sticker" : "\(stickerCount) stickers")
    }
}

private struct WhatsAppRetryAction: View {
    let retry: WhatsAppCatalogRetry
    let action: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(retry.localizedDescription)
                .font(.subheadline)
            Button("Retry download", action: action)
                .buttonStyle(.bordered)
        }
    }
}

private struct SyncStatus: View {
    let label: String?
    let notice: String?

    var body: some View {
        if let label {
            HStack(spacing: 10) {
                ProgressView()
                Text(label).font(.subheadline)
                Spacer()
            }
            .padding(12)
            .background(fiestaCard, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        } else if let notice {
            Label(notice, systemImage: "checkmark.circle.fill")
                .font(.subheadline)
                .foregroundStyle(accentInk)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(12)
                .background(Color.accentColor.opacity(0.12), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        }
    }
}
