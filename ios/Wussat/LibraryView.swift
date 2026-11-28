import SwiftUI
import UIKit
import UniformTypeIdentifiers
import WussatCore

private let stickerFiestaPackType = UTType(exportedAs: "dev.wussat.stickers.pack", conformingTo: .json)

@MainActor
struct LibraryView: View {
    @ObservedObject var model: LibraryModel
    @Environment(\.scenePhase) private var scenePhase
    @State private var link = ""
    @State private var navigationPath: [String] = []
    @State private var showingSettings = false
    @State private var showingFileImporter = false
    @State private var trackAfterConnecting = false
    @FocusState private var editingLink: Bool

    var body: some View {
        NavigationStack(path: $navigationPath) {
            ScrollView {
                VStack(alignment: .leading, spacing: 24) {
                    trackingForm
                    Button {
                        editingLink = false
                        showingFileImporter = true
                    } label: {
                        Label("Import pack file", systemImage: "doc.badge.plus")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.large)
                    .disabled(model.working)
                    SyncStatus(label: model.syncLabel, notice: model.notice)
                    library
                }
                .padding()
                .frame(maxWidth: 640)
                .frame(maxWidth: .infinity)
            }
            .scrollDismissesKeyboard(.interactively)
            .background(Color(uiColor: .systemGroupedBackground))
            .navigationTitle("Sticker Fiesta")
            .navigationDestination(for: String.self) { id in
                CollectionView(model: model, id: id)
            }
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        editingLink = false
                        showingSettings = true
                    } label: {
                        Label("Settings", systemImage: "gearshape")
                    }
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
        .sheet(isPresented: $showingSettings, onDismiss: { trackAfterConnecting = false }) {
            TelegramSettingsView(model: model) {
                let shouldTrack = trackAfterConnecting
                showingSettings = false
                if shouldTrack { track() }
            }
        }
        .alert("Couldn’t complete the action", isPresented: showError) {
            Button("OK", role: .cancel) { model.errorMessage = nil }
        } message: {
            Text(model.errorMessage ?? "")
        }
    }

    private var trackingForm: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Track a Telegram set")
                .font(.title3.bold())
                .accessibilityAddTraits(.isHeader)
            HStack {
                TextField("t.me/addstickers/pack_name", text: $link)
                    .accessibilityLabel("Telegram sticker set link")
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .submitLabel(.go)
                    .focused($editingLink)
                    .onSubmit(track)
                PasteButton(payloadType: String.self) { strings in
                    if let first = strings.first { link = first }
                }
                .accessibilityLabel("Paste Telegram link")
            }
            .padding(10)
            .background(Color(uiColor: .tertiarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10))
            Button(action: track) {
                Text("Track pack")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(model.working || link.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            if !model.connected {
                Text("Sign in with Telegram in Settings to fetch sticker sets.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
        .padding()
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
    }

    private var library: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("Sticker library")
                    .font(.title2.bold())
                    .accessibilityAddTraits(.isHeader)
                Spacer()
                Button("Sync all") {
                    Task { await model.syncAll() }
                }
                .disabled(model.working || !model.connected || model.trackedSets.isEmpty)
            }
            if model.collections.isEmpty {
                Text("Tracked sets and imported files will appear here.")
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding()
                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12))
            }
            ForEach(model.collections, id: \.id) { collection in
                NavigationLink(value: collection.id) {
                    HStack(spacing: 12) {
                        Image(systemName: collection.isFileImport ? "doc" : "square.stack")
                            .font(.title2)
                            .foregroundStyle(Color.accentColor)
                            .accessibilityHidden(true)
                        VStack(alignment: .leading, spacing: 5) {
                            Text(collection.title)
                                .font(.headline)
                                .foregroundStyle(.primary)
                            if collection.parts.isEmpty {
                                Text(collection.lastError == nil ? "Waiting for first sync" : "Sync needs attention")
                                    .font(.subheadline)
                                    .foregroundStyle(.secondary)
                            } else {
                                Text(collectionSummary(collection))
                                    .font(.subheadline)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        Spacer(minLength: 4)
                        Image(systemName: "chevron.forward")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .accessibilityHidden(true)
                    }
                    .padding()
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12))
                }
                .buttonStyle(.plain)
            }
        }
    }

    private var showError: Binding<Bool> {
        Binding {
            !showingSettings && model.errorMessage != nil
        } set: { presented in
            if !presented { model.errorMessage = nil }
        }
    }

    private func importPackFile(_ url: URL) {
        Task {
            if let id = await model.importFile(url) { navigationPath = [id] }
        }
    }

    private func track() {
        guard !model.working else { return }
        let value = link.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty else { return }
        editingLink = false
        if !model.connected {
            trackAfterConnecting = true
            showingSettings = true
            return
        }
        Task {
            if await model.add(value) {
                link = ""
            }
        }
    }

    private func collectionSummary(_ collection: StickerCollection) -> String {
        let count = collection.stickerCount
        let stickers = count == 1 ? "1 sticker" : "\(count) stickers"
        return collection.parts.count <= 1 ? stickers : "\(stickers) · \(collection.parts.count) WhatsApp packs"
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
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding()
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12))
        .task(id: part.revision) {
            let data = await model.cover(part, in: collectionID)
            guard !Task.isCancelled else { return }
            cover = data.flatMap { UIImage(data: $0) }
        }
    }
}

@MainActor
private struct TelegramSettingsView: View {
    @ObservedObject var model: LibraryModel
    let onConnect: () -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @State private var serverInput = ""

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if model.connected {
                        Label("Connected as \(model.connectedAccount ?? "Telegram User")", systemImage: "checkmark.circle.fill")
                            .foregroundStyle(Color.accentColor)
                        if !model.hasBundledServerURL && !model.serverAddress.isEmpty {
                            Text(model.serverAddress)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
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
                        Text("Sign in through the Sticker Fiesta Telegram bot to sync sticker sets. Tap Connect with Telegram, then tap Start in Telegram.")
                        if !model.hasBundledServerURL {
                            TextField("https://stickers.example.com", text: $serverInput)
                                .accessibilityLabel("Sticker Fiesta server address")
                                .keyboardType(.URL)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                                .submitLabel(.go)
                                .onSubmit(connect)
                        }
                        Button(action: connect) {
                            Label("Connect with Telegram", systemImage: "paperplane.fill")
                        }
                        .disabled(model.working || (!model.hasBundledServerURL && serverInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty))
                    }
                    if let error = model.errorMessage {
                        Text(error).foregroundStyle(.secondary)
                    }
                    if let label = model.syncLabel {
                        ProgressView(label)
                    }
                } header: {
                    Text("Telegram sign-in")
                }
                if model.connected {
                    Section {
                        Button("Sign out", role: .destructive) {
                            Task {
                                await model.disconnect()
                                if !model.connected { dismiss() }
                            }
                        }
                        .disabled(model.working)
                    } footer: {
                        Text("Existing packs stay in your library. iOS schedules background checks when it can.")
                    }
                }
            }
            .navigationTitle("Settings")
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

    private func connect() {
        guard !model.working else { return }
        Task {
            if let botURL = await model.startTelegramSignIn(serverInput: serverInput, onConnected: onConnect) {
                openURL(botURL)
            }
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
        } else if let notice {
            Text(notice)
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
    }
}
