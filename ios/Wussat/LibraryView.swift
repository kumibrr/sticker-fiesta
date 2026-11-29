import SwiftUI
import UIKit
import UniformTypeIdentifiers
import WussatCore

private let stickerFiestaPackType = UTType(exportedAs: "dev.wussat.stickers.pack", conformingTo: .json)

@MainActor
struct LibraryView: View {
    @ObservedObject var model: LibraryModel
    @Environment(\.scenePhase) private var scenePhase
    @State private var navigationPath: [String] = []
    @State private var showingProviders = false
    @State private var showingFileImporter = false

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
            } else if url.isFileURL && url.pathExtension.lowercased() == "stickerfiesta" {
                importPackFile(url)
            }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active && !showingFileImporter { Task { await model.load() } }
        }
        .fileImporter(isPresented: $showingFileImporter, allowedContentTypes: [stickerFiestaPackType]) { result in
            switch result {
            case .success(let url):
                importPackFile(url)
            case .failure(let error):
                model.errorMessage = error.localizedDescription
            }
        }
        .sheet(isPresented: $showingProviders) {
            ProvidersSheetView(model: model) {
                showingProviders = false
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
                    showingFileImporter = true
                }
            }
        }
        .alert("Couldn’t complete the action", isPresented: showError) {
            Button("OK", role: .cancel) { model.errorMessage = nil }
        } message: {
            Text(model.errorMessage ?? "")
        }
    }

    private var heroBanner: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(alignment: .top, spacing: 12) {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Sticker Gallery")
                        .font(.title3.weight(.bold))
                        .foregroundStyle(.white)
                    Text(heroSubtitle)
                        .font(.subheadline)
                        .foregroundStyle(.white.opacity(0.86))
                }
                Spacer(minLength: 8)
                Image(systemName: "sparkles.rectangle.stack.fill")
                    .font(.title2)
                    .foregroundStyle(.white.opacity(0.9))
                    .accessibilityHidden(true)
            }
            Button {
                showingProviders = true
            } label: {
                Label("Connect to providers", systemImage: "link.badge.plus")
                    .font(.subheadline.weight(.semibold))
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .buttonBorderShape(.capsule)
            .tint(.white)
            .foregroundStyle(Color.accentColor)
            .controlSize(.large)
            .disabled(model.working)
        }
        .padding(18)
        .background(
            RoundedRectangle(cornerRadius: 24, style: .continuous)
                .fill(Color.accentColor.gradient)
        )
    }

    private var heroSubtitle: String {
        if model.connected {
            return "Telegram signed in as \(model.connectedAccount ?? "User") · Auto-sync"
        }
        return "Link Telegram or import pack files to keep WhatsApp synced."
    }

    private var gallerySection: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text("Tracked packs")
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
                    Text("Connect Telegram or import a .stickerfiesta file to build your WhatsApp sticker gallery.")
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
                        GalleryPackCard(model: model, collection: collection) {
                            navigationPath.append(collection.id)
                        }
                    }
                }
            }
        }
    }

    private var showError: Binding<Bool> {
        Binding {
            !showingProviders && model.errorMessage != nil
        } set: { presented in
            if !presented { model.errorMessage = nil }
        }
    }

    private func importPackFile(_ url: URL) {
        Task {
            if let id = await model.importFile(url) { navigationPath = [id] }
        }
    }
}

@MainActor
private struct GalleryPackCard: View {
    @ObservedObject var model: LibraryModel
    let collection: StickerCollection
    let openDetail: () -> Void
    @State private var previews: [UIImage] = []
    @State private var confirmingRemoval = false

    private let mosaicColumns = Array(repeating: GridItem(.flexible(), spacing: 8), count: 4)

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            // Top header (tap opens full collection detail)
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
                                    .foregroundStyle(Color.accentColor)
                            }
                        }
                        .frame(height: 64)
                    }
                }
                .padding(8)
                .background(
                    Color(uiColor: .tertiarySystemGroupedBackground),
                    in: RoundedRectangle(cornerRadius: 16, style: .continuous)
                )
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Open \(collection.title)")

            if let error = collection.lastError {
                Label(error, systemImage: "exclamationmark.triangle.fill")
                    .font(.footnote)
                    .foregroundStyle(.red)
            }

            // Footer: Source metadata + Quick Action
            HStack(spacing: 10) {
                Label(sourceMeta, systemImage: collection.isFileImport ? "doc.fill" : "paperplane.fill")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
                Spacer(minLength: 4)
                if collection.parts.count == 1, let single = collection.parts.first {
                    Button("Add to WhatsApp") {
                        Task { await model.open(single, in: collection.id) }
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .controlSize(.small)
                    .disabled(model.working)
                } else if collection.parts.count > 1 {
                    Button(action: openDetail) {
                        Text("Import \(collection.parts.count) parts")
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
        .task(id: previewTaskKey) {
            let items = await model.previewStickers(in: collection.id, limit: 4)
            guard !Task.isCancelled else { return }
            previews = items.compactMap { UIImage(data: $0) }
        }
        .confirmationDialog(
            collection.isFileImport ? "Remove this pack?" : "Stop tracking this set?",
            isPresented: $confirmingRemoval,
            titleVisibility: .visible
        ) {
            Button(collection.isFileImport ? "Remove pack" : "Stop tracking", role: .destructive) {
                Task { await model.remove(collection.id) }
            }
        } message: {
            Text("You can manage any imported copies in WhatsApp.")
        }
    }

    private var previewTaskKey: String {
        let revisions = collection.parts.map(\.revision.uuidString).joined(separator: ",")
        return "\(collection.id):\(revisions)"
    }

    private var summaryText: String {
        if collection.parts.isEmpty {
            return collection.lastError == nil ? "Waiting for first sync" : "Sync needs attention"
        }
        let animated = collection.parts.contains(where: \.animated)
        let kind = animated ? "Animated" : "Static"
        let count = collection.stickerCount
        let stickers = count == 1 ? "1 sticker" : "\(count) stickers"
        return collection.parts.count > 1
            ? "\(stickers) · \(collection.parts.count) parts · \(kind)"
            : "\(stickers) · \(kind)"
    }

    private var sourceMeta: String {
        let base = collection.isFileImport ? "Pack file" : "Telegram"
        if let checked = collection.lastChecked {
            return "\(base) · \(checked.formatted(.relative(presentation: .named)))"
        }
        return base
    }
}

@MainActor
private struct ProvidersSheetView: View {
    @ObservedObject var model: LibraryModel
    let onImportFile: () -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @State private var serverInput = ""
    @State private var telegramLink = ""

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if model.connected {
                        Label("Connected as \(model.connectedAccount ?? "Telegram User")",
                              systemImage: "checkmark.circle.fill")
                            .foregroundStyle(Color.accentColor)
                        if !model.hasBundledServerURL && !model.serverAddress.isEmpty {
                            Text(model.serverAddress)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                        HStack {
                            TextField("t.me/addstickers/pack_name", text: $telegramLink)
                                .accessibilityLabel("Telegram sticker set link")
                                .keyboardType(.URL)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                                .submitLabel(.go)
                                .onSubmit(trackTelegram)
                            PasteButton(payloadType: String.self) { strings in
                                if let first = strings.first { telegramLink = first }
                            }
                            .accessibilityLabel("Paste Telegram link")
                        }
                        Button(action: trackTelegram) {
                            Label("Track Telegram pack", systemImage: "plus.circle.fill")
                        }
                        .disabled(model.working || telegramLink.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    } else if let pending = model.pendingLogin {
                        ProgressView("Waiting for confirmation in @\(pending.botUsername)…")
                        Text("Tap Start in Telegram to finish signing in, then return to Sticker Fiesta.")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                        Button("Open Telegram again") {
                            openURL(pending.botURL)
                        }
                        Button("Cancel sign-in", role: .cancel) {
                            model.cancelTelegramSignIn()
                        }
                    } else {
                        Text("Sign in through the Sticker Fiesta Telegram bot to sync sticker sets directly to WhatsApp.")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                        if !model.hasBundledServerURL {
                            TextField("https://stickers.example.com", text: $serverInput)
                                .accessibilityLabel("Sticker Fiesta server address")
                                .keyboardType(.URL)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                                .submitLabel(.go)
                                .onSubmit(connectTelegram)
                        }
                        Button(action: connectTelegram) {
                            Label("Connect with Telegram", systemImage: "paperplane.fill")
                        }
                        .disabled(model.working || (!model.hasBundledServerURL && serverInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty))
                    }
                    if let error = model.errorMessage {
                        Text(error)
                            .font(.footnote)
                            .foregroundStyle(.red)
                    }
                    if let label = model.syncLabel {
                        ProgressView(label)
                    }
                } header: {
                    Text("Telegram")
                }

                Section {
                    Button(action: onImportFile) {
                        Label("Import .stickerfiesta file", systemImage: "doc.badge.plus")
                    }
                    .disabled(model.working)
                } header: {
                    Text("Pack files & other providers")
                } footer: {
                    Text("Import packs exported from Discord, Signal, Matrix, Slack, Teams, or local artwork using Sticker Fiesta.")
                }

                if model.connected {
                    Section {
                        Button("Sign out of Telegram", role: .destructive) {
                            Task {
                                await model.disconnect()
                            }
                        }
                        .disabled(model.working)
                    } footer: {
                        Text("Existing packs stay in your gallery. iOS schedules background checks when it can.")
                    }
                }
            }
            .navigationTitle("Connect to providers")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Done") {
                        model.cancelTelegramSignIn()
                        model.errorMessage = nil
                        dismiss()
                    }
                    .disabled(model.working)
                }
            }
            .onAppear {
                if serverInput.isEmpty {
                    serverInput = model.serverAddress
                }
            }
        }
        .interactiveDismissDisabled(model.working)
    }

    private func connectTelegram() {
        guard !model.working else { return }
        Task {
            if let botURL = await model.startTelegramSignIn(serverInput: serverInput, onConnected: {}) {
                openURL(botURL)
            }
        }
    }

    private func trackTelegram() {
        let value = telegramLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty, !model.working else { return }
        Task {
            if await model.add(value) {
                telegramLink = ""
                dismiss()
            }
        }
    }
}

@MainActor
private struct CollectionView: View {
    @ObservedObject var model: LibraryModel
    let id: String
    @Environment(\.dismiss) private var dismiss
    @State private var confirmingRemoval = false

    private var collection: StickerCollection? {
        model.collections.first { $0.id == id }
    }

    private var removalTitle: String { collection?.isFileImport == true ? "Remove pack" : "Stop tracking" }

    private var removalQuestion: String {
        collection?.isFileImport == true ? "Remove this pack?" : "Stop tracking this set?"
    }

    var body: some View {
        Group {
            if let collection {
                let next = collection.parts.first { !$0.confirmed }
                ScrollView {
                    VStack(alignment: .leading, spacing: 16) {
                        details(collection)
                        SyncStatus(label: model.syncLabel, notice: model.notice)
                        importActions(collection, next: next)
                        if model.supportsMessages && !collection.parts.isEmpty {
                            Button("Add to Messages", systemImage: "message") {
                                Task { await model.addToMessages(id) }
                            }
                            .buttonStyle(.bordered)
                            .buttonBorderShape(.capsule)
                            .controlSize(.large)
                            .disabled(model.working)
                        }
                        ForEach(collection.parts, id: \.id) { part in
                            StickerPackRow(model: model, part: part, collectionID: id,
                                           tracksProgress: collection.stickerCount > 30,
                                           showActions: collection.parts.count > 1 && part.id != next?.id)
                        }
                    }
                    .padding()
                    .frame(maxWidth: 640)
                    .frame(maxWidth: .infinity)
                }
            } else {
                ContentUnavailableView("Set unavailable", systemImage: "square.stack")
            }
        }
        .background(Color(uiColor: .systemGroupedBackground))
        .navigationTitle(collection?.title ?? "Sticker set")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                if let collection {
                    Menu {
                        if !collection.isFileImport {
                            Button("Sync now", systemImage: "arrow.clockwise") {
                                Task { await model.sync(id) }
                            }
                            .disabled(!model.connected)
                        }
                        Button(removalTitle, systemImage: "trash", role: .destructive) {
                            confirmingRemoval = true
                        }
                    } label: {
                        Label("Set options", systemImage: "ellipsis.circle")
                    }
                    .disabled(model.working)
                }
            }
        }
        .confirmationDialog(removalQuestion, isPresented: $confirmingRemoval, titleVisibility: .visible) {
            Button(removalTitle, role: .destructive) {
                Task {
                    await model.remove(id)
                    if !model.collections.contains(where: { $0.id == id }) { dismiss() }
                }
            }
        } message: {
            Text("You can manage any imported copies in WhatsApp.")
        }
    }

    private func details(_ collection: StickerCollection) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            if collection.isFileImport {
                Text("Imported from a file")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            } else {
                Text("@\(collection.telegramName)")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .textSelection(.enabled)
            }
            if let checked = collection.lastChecked {
                Text("Checked \(checked.formatted(.relative(presentation: .named)))")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            if let error = collection.lastError {
                Label(error, systemImage: "exclamationmark.circle")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            if collection.retiredParts {
                Text("Remove any obsolete parts from WhatsApp if they’re still listed.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
    }

    @ViewBuilder
    private func importActions(_ collection: StickerCollection, next: StickerPack?) -> some View {
        if let first = collection.parts.first {
            if collection.parts.count == 1 {
                primaryButton("Add to WhatsApp") { Task { await model.open(first, in: id) } }
                Text("Confirm the import in WhatsApp.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            } else {
                let imported = collection.confirmedStickerCount
                ProgressView(value: Double(imported), total: Double(collection.stickerCount)) {
                    Text("\(imported) of \(collection.stickerCount) stickers imported")
                        .font(.headline)
                }
                if let next {
                    if next.opened {
                        primaryButton("Mark this part as imported") { Task { await model.confirmImport(next, in: id) } }
                        Button("Open this part again in WhatsApp") {
                            Task { await model.open(next, in: id) }
                        }
                        .disabled(model.working)
                    } else {
                        primaryButton("Open next part") { Task { await model.open(next, in: id) } }
                    }
                    Text("Add each part in WhatsApp, then return here to mark it as imported.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                } else {
                    Label("All parts imported", systemImage: "checkmark.circle.fill")
                        .font(.headline)
                        .foregroundStyle(Color.accentColor)
                }
            }
        } else if collection.lastError == nil {
            Text("The pack will appear here after its first sync.")
                .foregroundStyle(.secondary)
        }
    }

    private func primaryButton(_ label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(label)
                .frame(maxWidth: .infinity)
        }
        .buttonStyle(.borderedProminent)
        .buttonBorderShape(.capsule)
        .controlSize(.large)
        .disabled(model.working)
    }
}

@MainActor
private struct StickerPackRow: View {
    @ObservedObject var model: LibraryModel
    let part: StickerPack
    let collectionID: String
    let tracksProgress: Bool
    let showActions: Bool
    @State private var cover: UIImage?

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                Group {
                    if let cover {
                        Image(uiImage: cover)
                            .resizable()
                            .scaledToFit()
                    } else {
                        Image(systemName: part.animated ? "play.square" : "square.on.square")
                            .foregroundStyle(Color.accentColor)
                    }
                }
                .frame(width: 44, height: 44)
                .accessibilityHidden(true)

                VStack(alignment: .leading, spacing: 3) {
                    Text(part.title)
                        .font(.headline)
                    Text("\(part.stickerCount) stickers · \(part.animated ? "Animated" : "Static")")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                    if part.confirmed {
                        Label("Imported", systemImage: "checkmark.circle.fill")
                            .font(.footnote)
                            .foregroundStyle(Color.accentColor)
                    } else if part.opened {
                        Label(tracksProgress ? "Awaiting confirmation" : "Opened in WhatsApp",
                              systemImage: "arrow.up.right.square")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }
            }
            if showActions {
                VStack(alignment: .leading, spacing: 8) {
                    if part.opened && !part.confirmed {
                        Button("Mark as imported") {
                            Task { await model.confirmImport(part, in: collectionID) }
                        }
                        .accessibilityHint(part.title)
                    }
                    Button(part.opened ? "Open again" : "Add to WhatsApp") {
                        Task { await model.open(part, in: collectionID) }
                    }
                    .accessibilityHint(part.title)
                }
                .disabled(model.working)
                .buttonStyle(.bordered)
                .buttonBorderShape(.capsule)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding()
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .task(id: part.revision) {
            let data = await model.cover(part, in: collectionID)
            guard !Task.isCancelled else { return }
            cover = data.flatMap { UIImage(data: $0) }
        }
    }
}

private struct SyncStatus: View {
    let label: String?
    let notice: String?

    var body: some View {
        if let label {
            ProgressView(label)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .background(
                    Color(uiColor: .secondarySystemGroupedBackground),
                    in: RoundedRectangle(cornerRadius: 14, style: .continuous)
                )
        } else if let notice {
            Text(notice)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(
                    Color(uiColor: .secondarySystemGroupedBackground),
                    in: RoundedRectangle(cornerRadius: 14, style: .continuous)
                )
        }
    }
}
