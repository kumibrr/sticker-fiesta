import SwiftUI
import UIKit
import UniformTypeIdentifiers
import WussatCore

private let stickerFiestaPackType = UTType(exportedAs: "dev.wussat.stickers.pack", conformingTo: .json)
private let accentInk = Color(uiColor: UIColor { traits in
    if traits.userInterfaceStyle == .dark {
        return UIColor(red: 0.478, green: 0.808, blue: 0.675, alpha: 1)
    }
    return UIColor(red: 0.067, green: 0.388, blue: 0.298, alpha: 1)
})

private struct ExportDestination: Identifiable {
    let id: String
    let label: String
    let description: String
    let targetHint: String
    let needsTarget: Bool
}

private let extraDestinations: [ExportDestination] = [
    ExportDestination(id: "whatsapp", label: "WhatsApp (.wastickers)", description: "Split pack archive for Sticker Maker.", targetHint: "", needsTarget: false),
    ExportDestination(id: "imessage", label: "Apple Messages (Xcode Catalog)", description: "Ordered .xcstickers catalog ZIP.", targetHint: "", needsTarget: false),
    ExportDestination(id: "line", label: "LINE Static (Creators Market ZIP)", description: "Static PNG bundle (8, 16, 24, 32, or 40).", targetHint: "", needsTarget: false),
    ExportDestination(id: "line-animated", label: "LINE Animated (APNG ZIP)", description: "Animated APNG bundle (8, 16, or 24).", targetHint: "", needsTarget: false),
    ExportDestination(id: "slack", label: "Slack (Emoji Artwork ZIP)", description: "128×128 PNG/GIF custom emoji artwork.", targetHint: "", needsTarget: false),
    ExportDestination(id: "slack-api", label: "Slack Enterprise (Admin API)", description: "Publish hosted emoji via admin.emoji.add.", targetHint: "https://art.example.com/my-pack", needsTarget: true),
    ExportDestination(id: "teams", label: "Microsoft Teams (Emoji ZIP)", description: "128×128 PNG/GIF custom emoji artwork.", targetHint: "", needsTarget: false),
    ExportDestination(id: "teams-api", label: "Microsoft Teams (Graph Beta API)", description: "Upload tenant custom emoji directly.", targetHint: "emoji_prefix", needsTarget: true),
    ExportDestination(id: "giphy", label: "GIPHY (Upload Artwork ZIP)", description: "512×512 GIF artwork for GIPHY upload.", targetHint: "", needsTarget: false),
    ExportDestination(id: "giphy-api", label: "GIPHY (Direct Upload API)", description: "Upload animated stickers to GIPHY.", targetHint: "tag1,tag2 (or -)", needsTarget: true),
    ExportDestination(id: "viber", label: "Viber (Artwork ZIP)", description: "490×490 PNG artwork in batches of 24.", targetHint: "", needsTarget: false),
    ExportDestination(id: "kakao", label: "KakaoTalk (Artwork ZIP)", description: "360×360 PNG artwork for Emoticon Studio.", targetHint: "", needsTarget: false),
    ExportDestination(id: "wechat", label: "WeChat / Weixin (Artwork ZIP)", description: "240×240 PNG artwork in batches of 24.", targetHint: "", needsTarget: false),
    ExportDestination(id: "snapchat", label: "Snapchat (Sticker Artwork ZIP)", description: "512×512 static PNGs for Scissors.", targetHint: "", needsTarget: false),
    ExportDestination(id: "instagram", label: "Instagram (Cutout Artwork ZIP)", description: "512×512 static PNGs for Stories & Reels.", targetHint: "", needsTarget: false),
    ExportDestination(id: "tiktok", label: "TikTok (DM Sticker ZIP)", description: "512×512 PNG/GIF artwork for TikTok DMs.", targetHint: "", needsTarget: false),
    ExportDestination(id: "google-messages", label: "Google Messages (Photomoji ZIP)", description: "512×512 static PNGs for Photomoji.", targetHint: "", needsTarget: false),
    ExportDestination(id: "files", label: "Portable Backup (ZIP)", description: "Original artwork, cover, and manifest.", targetHint: "", needsTarget: false),
]

@MainActor
struct LibraryView: View {
    @ObservedObject var model: LibraryModel
    @Environment(\.scenePhase) private var scenePhase
    @State private var navigationPath: [String] = []
    @State private var showingProviders = false
    @State private var showingFileImporter = false
    @State private var pendingImportProvider = "files"
    @State private var sendingCollection: StickerCollection?

    var body: some View {
        NavigationStack(path: $navigationPath) {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    heroBanner
                    SyncStatus(label: model.syncLabel, notice: model.notice)
                    gallerySection
                }
                .padding(.horizontal)
                .padding(.top, 8)
                .padding(.bottom, 24)
                .frame(maxWidth: 640)
                .frame(maxWidth: .infinity)
            }
            .background(Color(uiColor: .systemGroupedBackground))
            .navigationTitle("Sticker Fiesta")
            .navigationDestination(for: String.self) { id in
                CollectionView(model: model, id: id)
            }
            .toolbar {
                if model.connected && !model.trackedSets.isEmpty {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button {
                            Task { await model.syncAll() }
                        } label: {
                            Label("Sync all", systemImage: "arrow.clockwise")
                        }
                        .disabled(model.working)
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        showingProviders = true
                    } label: {
                        Label("Connect to providers", systemImage: "plus.circle")
                    }
                    .disabled(model.working)
                }
            }
        }
        .task { await model.load() }
        .onOpenURL { url in
            if let id = ImportActivityAttributes.collectionID(from: url) {
                navigationPath = [id]
            } else if url.isFileURL {
                importPackFile(url, provider: url.pathExtension.lowercased() == "wastickers" ? "whatsapp" : "files")
            } else if WhatsAppPackClient.isWhatsAppLink(url.absoluteString) {
                Task { _ = await model.importWhatsAppLink(url.absoluteString) }
            }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active && !showingFileImporter { Task { await model.load() } }
        }
        .fileImporter(
            isPresented: $showingFileImporter,
            allowedContentTypes: [stickerFiestaPackType, .zip, .data, .image]
        ) { result in
            switch result {
            case .success(let url):
                importPackFile(url, provider: pendingImportProvider)
            case .failure(let error):
                model.errorMessage = error.localizedDescription
            }
        }
        .sheet(isPresented: $showingProviders) {
            ProvidersSheetView(model: model) { provider in
                pendingImportProvider = provider
                showingProviders = false
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
                    showingFileImporter = true
                }
            }
        }
        .sheet(item: $sendingCollection) { collection in
            SendToProviderSheet(model: model, collection: collection)
        }
        .alert("Couldn’t complete the action", isPresented: showError) {
            Button("OK", role: .cancel) { model.errorMessage = nil }
        } message: {
            Text(model.errorMessage ?? "")
        }
    }

    private var heroBanner: some View {
        let emerald = Color(red: 0.067, green: 0.388, blue: 0.298)
        return VStack(alignment: .leading, spacing: 14) {
            HStack(alignment: .top, spacing: 12) {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Sticker Gallery")
                        .font(.title3.weight(.bold))
                        .foregroundStyle(.white)
                    Text(heroSubtitle)
                        .font(.subheadline)
                        .foregroundStyle(.white)
                }
                Spacer(minLength: 8)
                Image(systemName: "sparkles.rectangle.stack.fill")
                    .font(.title2)
                    .foregroundStyle(.white)
                    .accessibilityHidden(true)
            }
            Button {
                showingProviders = true
            } label: {
                Label("Connect to providers", systemImage: "link.badge.plus")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(emerald)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 12)
                    .frame(maxWidth: .infinity)
                    .background(Color.white, in: Capsule())
            }
            .buttonStyle(.plain)
            .disabled(model.working)
        }
        .padding(18)
        .background(
            RoundedRectangle(cornerRadius: 24, style: .continuous)
                .fill(LinearGradient(
                    colors: [emerald, Color(red: 0.055, green: 0.330, blue: 0.255)],
                    startPoint: .topLeading, endPoint: .bottomTrailing
                ))
        )
    }

    private var heroSubtitle: String {
        if model.connected {
            return "WhatsApp ready · Telegram signed in as \(model.connectedAccount ?? "User") · Get & send anywhere."
        }
        return "Get & send sticker packs across WhatsApp, Telegram, Signal, Discord & more."
    }

    private var gallerySection: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text("Your sticker packs")
                    .font(.title3.weight(.bold))
                    .accessibilityAddTraits(.isHeader)
                Spacer()
                if !model.collections.isEmpty {
                    Text(model.collections.count == 1 ? "1 pack" : "\(model.collections.count) packs")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
            }

            if model.collections.isEmpty {
                ContentUnavailableView {
                    Label("No Sticker Packs Yet", systemImage: "sparkles.rectangle.stack")
                } description: {
                    Text("Connect to providers to get packs from WhatsApp, Telegram, Signal, Discord, Matrix, or archives — and send them anywhere.")
                } actions: {
                    Button("Connect to providers") {
                        showingProviders = true
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                }
                .padding(.vertical, 24)
                .frame(maxWidth: .infinity)
                .background(
                    Color(uiColor: .secondarySystemGroupedBackground),
                    in: RoundedRectangle(cornerRadius: 22, style: .continuous)
                )
            } else {
                LazyVStack(spacing: 14) {
                    ForEach(model.collections, id: \.id) { collection in
                        GalleryPackCard(
                            model: model,
                            collection: collection,
                            openDetail: { navigationPath.append(collection.id) },
                            openSend: { sendingCollection = collection }
                        )
                    }
                }
            }
        }
    }

    private var showError: Binding<Bool> {
        Binding {
            !showingProviders && sendingCollection == nil && model.errorMessage != nil
        } set: { presented in
            if !presented { model.errorMessage = nil }
        }
    }

    private func importPackFile(_ url: URL, provider: String) {
        Task {
            if let id = await model.importFile(url, provider: provider) { navigationPath = [id] }
        }
    }
}

@MainActor
private struct GalleryPackCard: View {
    @ObservedObject var model: LibraryModel
    let collection: StickerCollection
    let openDetail: () -> Void
    let openSend: () -> Void
    @State private var previews: [UIImage] = []
    @State private var confirmingRemoval = false

    private let mosaicColumns = Array(repeating: GridItem(.flexible(), spacing: 8), count: 4)

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(alignment: .top, spacing: 10) {
                Button(action: openDetail) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(collection.title)
                            .font(.headline)
                            .foregroundStyle(.primary)
                            .lineLimit(2)
                        Text(summaryText)
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)

                Menu {
                    Button("Send to provider…", systemImage: "paperplane", action: openSend)
                    Button("View details", systemImage: "rectangle.grid.2x2", action: openDetail)
                    if !collection.isFileImport {
                        Button("Sync now", systemImage: "arrow.clockwise") {
                            Task { await model.sync(collection.id) }
                        }
                        .disabled(!model.connected)
                    }
                    Button(collection.isFileImport ? "Remove pack" : "Stop tracking",
                           systemImage: "trash", role: .destructive) {
                        confirmingRemoval = true
                    }
                } label: {
                    Image(systemName: "ellipsis.circle.fill")
                        .font(.title3)
                        .symbolRenderingMode(.hierarchical)
                        .foregroundStyle(.secondary)
                }
                .disabled(model.working)
            }

            // 4-Sticker Visual Mosaic
            Button(action: openDetail) {
                LazyVGrid(columns: mosaicColumns, spacing: 8) {
                    ForEach(0..<4, id: \.self) { index in
                        ZStack {
                            RoundedRectangle(cornerRadius: 12, style: .continuous)
                                .fill(Color(uiColor: .secondarySystemGroupedBackground))
                                .opacity(index < previews.count ? 1 : 0.35)
                            if index < previews.count {
                                Image(uiImage: previews[index])
                                    .resizable()
                                    .scaledToFit()
                                    .padding(6)
                            } else if index == 0 && previews.isEmpty {
                                Image(systemName: collection.parts.first?.animated == true ? "play.square" : "square.stack")
                                    .font(.title3)
                                    .foregroundStyle(accentInk)
                            }
                        }
                        .aspectRatio(1, contentMode: .fit)
                    }
                }
                .padding(8)
                .background(
                    Color(uiColor: .tertiarySystemGroupedBackground),
                    in: RoundedRectangle(cornerRadius: 16, style: .continuous)
                )
            }
            .buttonStyle(.plain)

            if let error = collection.lastError, !error.isEmpty {
                Label(error, systemImage: "exclamationmark.triangle.fill")
                    .font(.footnote)
                    .foregroundStyle(.red)
                    .lineLimit(2)
            }

            HStack(spacing: 10) {
                Label("From \(collection.providerLabel)", systemImage: providerSymbol)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
                Spacer(minLength: 8)
                if !collection.parts.isEmpty {
                    Button(action: openSend) {
                        Text("Send to…").foregroundStyle(.white)
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .controlSize(.small)
                    .disabled(model.working)
                }
            }
        }
        .padding(16)
        .background(
            Color(uiColor: .secondarySystemGroupedBackground),
            in: RoundedRectangle(cornerRadius: 22, style: .continuous)
        )
        .task(id: "\(collection.id)-\(collection.stickerCount)-\(collection.parts.map(\.revision.uuidString).joined())") {
            let rawImages = await model.previewStickers(in: collection.id, limit: 4)
            previews = rawImages.compactMap(UIImage.init(data:))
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

@MainActor
private struct ProvidersSheetView: View {
    @ObservedObject var model: LibraryModel
    let onPickFile: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL

    @State private var whatsappLink = ""
    @State private var telegramLink = ""
    @State private var signalLink = ""
    @State private var discordRef = ""
    @State private var matrixRef = ""
    @State private var slackRef = ""
    @State private var teamsRef = ""
    @State private var serverInput = ""

    private var needsServerAddress: Bool {
        !model.hasBundledServerURL && serverInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        NavigationStack {
            Form {
                // 1. WhatsApp (Get & Send)
                Section {
                    HStack {
                        Label("WhatsApp", systemImage: "message.fill")
                            .font(.headline)
                        Spacer()
                        CapabilityBadge(text: "Get & Send")
                    }
                    TextField("https://wa.me/stickerpack/...", text: $whatsappLink)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                        .textContentType(.URL)
                    HStack {
                        Button("Get from WhatsApp") {
                            let value = whatsappLink.trimmingCharacters(in: .whitespacesAndNewlines)
                            Task {
                                if await model.importWhatsAppLink(value) != nil {
                                    whatsappLink = ""
                                    dismiss()
                                }
                            }
                        }
                        .buttonStyle(.borderedProminent)
                        .buttonBorderShape(.capsule)
                        .disabled(model.working || whatsappLink.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                        Spacer()

                        Button(".wastickers / ZIP") {
                            onPickFile("whatsapp")
                        }
                        .buttonStyle(.bordered)
                        .tint(accentInk)
                        .buttonBorderShape(.capsule)
                        .disabled(model.working)
                    }
                } footer: {
                    Text("Paste a public WhatsApp sticker pack share link or pick a .wastickers / chat export file. Direct send to WhatsApp is ready on every pack.")
                }

                // 2. Telegram (Get & Send)
                Section {
                    HStack {
                        Label("Telegram", systemImage: "paperplane.fill")
                            .font(.headline)
                        Spacer()
                        CapabilityBadge(text: model.connected ? "Connected" : "Get & Send", highlighted: model.connected)
                    }

                    if model.connected {
                        LabeledContent("Account", value: model.connectedAccount ?? "Signed in")
                        TextField("t.me/addstickers/pack_name", text: $telegramLink)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                            .textContentType(.URL)
                        HStack {
                            Button("Get from Telegram") {
                                let value = telegramLink
                                Task {
                                    if await model.add(value) {
                                        telegramLink = ""
                                        dismiss()
                                    }
                                }
                            }
                            .buttonStyle(.borderedProminent)
                            .buttonBorderShape(.capsule)
                            .disabled(model.working || telegramLink.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                            Spacer()

                            Button("Sign out", role: .destructive) {
                                Task { await model.disconnect() }
                            }
                            .buttonStyle(.bordered)
                            .buttonBorderShape(.capsule)
                            .disabled(model.working)
                        }
                    } else if let challenge = model.pendingLogin {
                        Text("Tap Start in @\(challenge.botUsername) in Telegram, then return here.")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                        Button("Open Telegram again") { openURL(challenge.botURL) }
                            .buttonStyle(.borderedProminent)
                            .buttonBorderShape(.capsule)
                        Button("Cancel sign-in", role: .cancel) { model.cancelTelegramSignIn() }
                            .buttonStyle(.bordered)
                            .tint(accentInk)
                            .buttonBorderShape(.capsule)
                    } else {
                        if needsServerAddress {
                            Text("Set your Sticker Fiesta server address below to sign in with Telegram.")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                        Button("Connect with Telegram") {
                            Task {
                                if let botURL = await model.startTelegramSignIn(serverInput: serverInput, onConnected: {}) {
                                    openURL(botURL)
                                }
                            }
                        }
                        .buttonStyle(.borderedProminent)
                        .buttonBorderShape(.capsule)
                        .disabled(model.working || needsServerAddress)
                    }
                } footer: {
                    Text("Track & auto-sync Telegram sticker sets, or publish any pack in your gallery to Telegram via Send to…")
                }

                // 3. Signal (Get & Send)
                Section {
                    HStack {
                        Label("Signal", systemImage: "bubble.left.and.bubble.right.fill")
                            .font(.headline)
                        Spacer()
                        CapabilityBadge(text: "Get & Send")
                    }
                    TextField("https://signal.art/addstickers/#pack_id=...", text: $signalLink)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                    Button("Get from Signal") {
                        let ref = signalLink.trimmingCharacters(in: .whitespacesAndNewlines)
                        Task {
                            if await model.importFromProvider(source: "signal", reference: ref, label: "Signal") != nil {
                                signalLink = ""
                                dismiss()
                            }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .disabled(model.working || signalLink.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                } footer: {
                    Text("Import packs from Signal share links or export Signal Desktop creator ZIP bundles.")
                }

                // 4. iMessage (Send directly on iOS)
                if model.supportsMessages {
                    Section {
                        HStack {
                            Label("Apple Messages (iMessage)", systemImage: "message.badge.filled.fill")
                                .font(.headline)
                            Spacer()
                            CapabilityBadge(text: "Send ready", highlighted: true)
                        }
                        Text("Use Send to… on any pack card to publish stickers directly to your iMessage drawer.")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                }

                // 5. Discord (Get & Send)
                Section {
                    HStack {
                        Label("Discord", systemImage: "headphones")
                            .font(.headline)
                        Spacer()
                        CapabilityBadge(text: "Get & Send")
                    }
                    TextField("SERVER_ID or SERVER_ID/STICKER_ID,...", text: $discordRef)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("Get from Discord") {
                        let ref = discordRef.trimmingCharacters(in: .whitespacesAndNewlines)
                        Task {
                            if await model.importFromProvider(source: "discord", reference: ref, label: "Discord") != nil {
                                discordRef = ""
                                dismiss()
                            }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .disabled(model.working || discordRef.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }

                // 6. Matrix (Get & Send)
                Section {
                    HStack {
                        Label("Matrix", systemImage: "square.grid.3x3.fill")
                            .font(.headline)
                        Spacer()
                        CapabilityBadge(text: "Get & Send")
                    }
                    TextField("matrix:!room:example.org#pack-key", text: $matrixRef)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("Get from Matrix") {
                        let ref = matrixRef.trimmingCharacters(in: .whitespacesAndNewlines)
                        Task {
                            if await model.importFromProvider(source: "matrix", reference: ref, label: "Matrix") != nil {
                                matrixRef = ""
                                dismiss()
                            }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .disabled(model.working || matrixRef.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }

                // 7. Slack & Microsoft Teams (Get & Send)
                Section {
                    HStack {
                        Label("Slack & Microsoft Teams", systemImage: "building.2.fill")
                            .font(.headline)
                        Spacer()
                        CapabilityBadge(text: "Get & Send")
                    }
                    HStack {
                        TextField("Slack: emoji1,emoji2 or all", text: $slackRef)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        Button("Get") {
                            let ref = slackRef.trimmingCharacters(in: .whitespacesAndNewlines)
                            Task {
                                if await model.importFromProvider(source: "slack", reference: ref, label: "Slack") != nil {
                                    slackRef = ""
                                    dismiss()
                                }
                            }
                        }
                        .disabled(model.working || slackRef.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    HStack {
                        TextField("Teams: emoji1,emoji2", text: $teamsRef)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        Button("Get") {
                            let ref = teamsRef.trimmingCharacters(in: .whitespacesAndNewlines)
                            Task {
                                if await model.importFromProvider(source: "teams-api", reference: ref, label: "Microsoft Teams") != nil {
                                    teamsRef = ""
                                    dismiss()
                                }
                            }
                        }
                        .disabled(model.working || teamsRef.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                }

                // 8. Files & Archives
                Section {
                    HStack {
                        Label("Files & Archives", systemImage: "doc.zipper")
                            .font(.headline)
                        Spacer()
                        CapabilityBadge(text: "Get & Send")
                    }
                    Button {
                        onPickFile("files")
                    } label: {
                        Label("Import .stickerfiesta, .wastickers, or ZIP", systemImage: "square.and.arrow.down")
                    }
                    .disabled(model.working)
                }

                // 9. Sticker Fiesta Server URL
                if !model.hasBundledServerURL {
                    Section {
                        TextField("https://stickers.example.com", text: $serverInput)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                            .textContentType(.URL)
                        Button("Save server address") {
                            if model.saveServerAddress(serverInput) {
                                serverInput = model.serverAddress
                            }
                        }
                        .disabled(model.working)
                    } header: {
                        Text("Sticker Fiesta Server")
                    } footer: {
                        Text("Used for Telegram, Signal, Discord, Matrix, Slack, Teams, and cross-platform exports. Direct WhatsApp links and .stickerfiesta files also work without a server.")
                    }
                }

                if let error = model.errorMessage {
                    Section {
                        Label(error, systemImage: "exclamationmark.triangle.fill")
                            .foregroundStyle(.red)
                    }
                }
            }
            .navigationTitle("Providers")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                }
            }
        }
        .onAppear { serverInput = model.serverAddress }
        .onDisappear { model.cancelTelegramSignIn() }
    }
}

@MainActor
private struct SendToProviderSheet: View {
    @ObservedObject var model: LibraryModel
    let collection: StickerCollection
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL

    @State private var telegramTarget = ""
    @State private var discordTarget = ""
    @State private var matrixTarget = ""
    @State private var pendingExtra: ExportDestination?
    @State private var extraTargetInput = ""
    @State private var readyDownload: SendPackResult?

    private var parts: [StickerPack] {
        model.collections.first { $0.id == collection.id }?.parts ?? []
    }

    private var telegramTargetMissing: Bool {
        telegramTarget.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        NavigationStack {
            Form {
                // Direct on-device destinations
                Section {
                    ForEach(parts) { part in
                        VStack(alignment: .leading, spacing: 8) {
                            Button {
                                Task { await model.open(part, in: collection.id) }
                            } label: {
                                HStack {
                                    if parts.count == 1 {
                                        Label("Add to WhatsApp", systemImage: "message.fill")
                                    } else {
                                        Label("Add \(part.title) to WhatsApp", systemImage: "message.fill")
                                    }
                                    Spacer()
                                    if parts.count == 1 {
                                        CapabilityBadge(text: "Direct", highlighted: true)
                                    }
                                }
                                .foregroundStyle(accentInk)
                            }
                            .buttonStyle(.borderless)
                            .disabled(model.working)

                            WhatsAppPartStatus(model: model, collectionID: collection.id, part: part)
                        }
                    }

                    if model.supportsMessages {
                        Button {
                            Task {
                                await model.addToMessages(collection.id)
                                dismiss()
                            }
                        } label: {
                            HStack {
                                Label("Add to iMessage", systemImage: "message.badge.filled.fill")
                                    .foregroundStyle(accentInk)
                                Spacer()
                                CapabilityBadge(text: "Direct", highlighted: true)
                            }
                        }
                        .disabled(model.working)
                    }
                } header: {
                    Text("Direct on iPhone")
                } footer: {
                    Text("After adding a part in WhatsApp, return here and tap Mark added.")
                }

                // Publish to online providers
                Section {
                    TextField("OWNER_ID/pack_by_bot", text: $telegramTarget)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("Telegram (Create set)") {
                        send(receiver: "telegram", target: telegramTarget, label: "Telegram")
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .controlSize(.small)
                    .disabled(model.working || telegramTargetMissing)

                    Button("Telegram (Update set)") {
                        send(receiver: "telegram-update", target: telegramTarget, label: "Telegram")
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .controlSize(.small)
                    .disabled(model.working || telegramTargetMissing)

                    Button {
                        send(receiver: "signal", target: "", label: "Signal")
                    } label: {
                        Label("Export for Signal Desktop (ZIP)", systemImage: "bubble.left.and.bubble.right.fill")
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .controlSize(.small)
                    .disabled(model.working)

                    HStack {
                        TextField("Discord SERVER_ID", text: $discordTarget)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        Button("Discord") {
                            send(receiver: "discord", target: discordTarget, label: "Discord")
                        }
                        .buttonStyle(.borderedProminent)
                        .buttonBorderShape(.capsule)
                        .controlSize(.small)
                        .disabled(model.working || discordTarget.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }

                    HStack {
                        TextField("!room:example.org#pack-key", text: $matrixTarget)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        Button("Matrix") {
                            send(receiver: "matrix", target: matrixTarget, label: "Matrix")
                        }
                        .buttonStyle(.borderedProminent)
                        .buttonBorderShape(.capsule)
                        .controlSize(.small)
                        .disabled(model.working || matrixTarget.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                } header: {
                    Text("Publish & Sync Providers")
                }

                // More platforms
                Section {
                    ForEach(extraDestinations) { dest in
                        Button {
                            if dest.needsTarget {
                                extraTargetInput = ""
                                pendingExtra = dest
                            } else {
                                send(receiver: dest.id, target: "", label: dest.label)
                            }
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(dest.label)
                                    .foregroundStyle(.primary)
                                Text(dest.description)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .disabled(model.working)
                    }
                } header: {
                    Text("More Platforms & Exports")
                }

                if let error = model.errorMessage {
                    Section {
                        Label(error, systemImage: "exclamationmark.triangle.fill")
                            .foregroundStyle(.red)
                    }
                }
            }
            .navigationTitle("Send \(collection.title)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                }
            }
        }
        .sheet(item: $pendingExtra) { dest in
            NavigationStack {
                Form {
                    Section {
                        TextField(dest.targetHint, text: $extraTargetInput)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                    } header: {
                        Text("Destination")
                    } footer: {
                        Text(dest.description)
                    }
                }
                .navigationTitle(dest.label)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("Cancel") { pendingExtra = nil }
                    }
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("Send") {
                            let target = extraTargetInput
                            pendingExtra = nil
                            send(receiver: dest.id, target: target, label: dest.label)
                        }
                        .disabled(extraTargetInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                }
            }
            .presentationDetents([.medium])
        }
        .alert("Export ready", isPresented: Binding(
            get: { readyDownload != nil },
            set: { if !$0 { readyDownload = nil } }
        )) {
            if let url = readyDownload?.downloadURL {
                Button("Download") {
                    openURL(url)
                    readyDownload = nil
                    dismiss()
                }
            }
            Button("Close", role: .cancel) { readyDownload = nil }
        } message: {
            if let result = readyDownload {
                Text("\"\(result.title)\" (\(result.stickerCount) stickers) is ready as \(result.downloadName).")
            }
        }
    }

    private func send(receiver: String, target: String, label: String) {
        Task {
            if let result = await model.sendPack(
                collectionID: collection.id,
                receiver: receiver,
                target: target,
                label: label
            ) {
                if result.downloadURL != nil && result.publishResult.isEmpty {
                    readyDownload = result
                } else {
                    dismiss()
                }
            }
        }
    }
}

private struct CapabilityBadge: View {
    let text: String
    var highlighted = false
    var systemImage: String? = nil

    var body: some View {
        Group {
            if let systemImage {
                Label(text, systemImage: systemImage)
            } else {
                Text(text)
            }
        }
        .font(.caption2.weight(.semibold))
        .padding(.horizontal, 9)
        .padding(.vertical, 4)
        .background(
            highlighted ? Color.accentColor : Color.accentColor.opacity(0.14),
            in: Capsule()
        )
        .foregroundStyle(highlighted ? .white : accentInk)
    }
}

@MainActor
private struct WhatsAppPartStatus: View {
    @ObservedObject var model: LibraryModel
    let collectionID: String
    let part: StickerPack

    var body: some View {
        if part.confirmed {
            CapabilityBadge(text: "Added", systemImage: "checkmark.circle.fill")
        } else if part.opened {
            Button("Mark added") {
                Task { await model.confirmImport(part, in: collectionID) }
            }
            .buttonStyle(.borderedProminent)
            .buttonBorderShape(.capsule)
            .controlSize(.small)
            .disabled(model.working)
        }
    }
}

@MainActor
private struct CollectionView: View {
    @ObservedObject var model: LibraryModel
    let id: String
    @Environment(\.dismiss) private var dismiss
    @State private var confirmingRemoval = false
    @State private var showingSend = false

    private var collection: StickerCollection? {
        model.collections.first { $0.id == id }
    }

    var body: some View {
        Group {
            if let collection {
                List {
                    Section {
                        SyncStatus(label: model.syncLabel, notice: model.notice)
                        if let error = collection.lastError, !error.isEmpty {
                            Text(error).foregroundStyle(.red)
                        }
                        if collection.retiredParts {
                            Text("Older sticker parts were replaced. Remove them in WhatsApp if they are still listed.")
                                .foregroundStyle(.secondary)
                        }
                        if let checked = collection.lastChecked {
                            LabeledContent("Updated", value: checked.formatted(date: .abbreviated, time: .shortened))
                        }
                        LabeledContent("Source", value: collection.providerLabel)
                        LabeledContent("Stickers", value: "\(collection.stickerCount)")
                    }

                    if !collection.parts.isEmpty {
                        Section {
                            Button {
                                showingSend = true
                            } label: {
                                Label("Send to any provider…", systemImage: "paperplane.fill")
                            }
                            .disabled(model.working)

                            if model.supportsMessages {
                                Button {
                                    Task { await model.addToMessages(collection.id) }
                                } label: {
                                    Label("Add to iMessage", systemImage: "message.badge.filled.fill")
                                }
                                .disabled(model.working)
                            }
                        } header: {
                            Text("Send Pack")
                        }
                    }

                    Section {
                        ForEach(collection.parts) { part in
                            PackRow(model: model, collectionID: collection.id, part: part)
                        }
                    } header: {
                        Text(collection.parts.count > 1 ? "WhatsApp Parts" : "WhatsApp Direct")
                    } footer: {
                        Text("WhatsApp limits each pack to 30 stickers. After adding each part in WhatsApp, return here and tap Mark added.")
                    }

                    Section {
                        if !collection.isFileImport {
                            Button("Sync now", systemImage: "arrow.clockwise") {
                                Task { await model.sync(collection.id) }
                            }
                            .disabled(model.working || !model.connected)
                        }
                        Button(collection.isFileImport ? "Remove pack" : "Stop tracking",
                               systemImage: "trash", role: .destructive) {
                            confirmingRemoval = true
                        }
                        .disabled(model.working)
                    }
                }
                .listStyle(.insetGrouped)
                .navigationTitle(collection.title)
                .sheet(isPresented: $showingSend) {
                    SendToProviderSheet(model: model, collection: collection)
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
            } else {
                ContentUnavailableView("Pack Unavailable", systemImage: "sparkles.rectangle.stack")
            }
        }
    }
}

@MainActor
private struct PackRow: View {
    @ObservedObject var model: LibraryModel
    let collectionID: String
    let part: StickerPack
    @State private var cover: UIImage?

    var body: some View {
        HStack(spacing: 12) {
            Group {
                if let cover {
                    Image(uiImage: cover)
                        .resizable()
                        .scaledToFit()
                } else {
                    Image(systemName: part.animated ? "play.square" : "square.stack")
                        .foregroundStyle(accentInk)
                }
            }
            .frame(width: 44, height: 44)
            .background(Color(uiColor: .tertiarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))

            VStack(alignment: .leading, spacing: 2) {
                Text(part.title).font(.headline)
                Text("\(part.stickerCount) stickers · \(part.animated ? "Animated" : "Static")")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                WhatsAppPartStatus(model: model, collectionID: collectionID, part: part)
            }
            Spacer()
            Button(part.opened ? "Re-add" : "Add") {
                Task { await model.open(part, in: collectionID) }
            }
            .buttonStyle(.borderedProminent)
            .buttonBorderShape(.capsule)
            .controlSize(.small)
            .disabled(model.working)
        }
        .task(id: part.revision) {
            if let data = await model.cover(part, in: collectionID) {
                cover = UIImage(data: data)
            }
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
            .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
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
