import BackgroundTasks
import Combine
import Security
import Sentry
import SwiftUI
import UIKit
import StickerFiestaCore

@main
@MainActor
struct StickerFiestaApp: App {
    @UIApplicationDelegateAdaptor(StickerFiestaDelegate.self) private var delegate
    @StateObject private var model = LibraryModel()
    @State private var incomingURL: URL?

    var body: some Scene {
        WindowGroup {
            Group {
                if model.shouldShowOnboarding {
                    OnboardingView(model: model)
                } else {
                    LibraryView(model: model, incomingURL: $incomingURL)
                }
            }
            .onOpenURL { url in
                incomingURL = url
                if model.shouldShowOnboarding,
                   ImportActivityAttributes.collectionID(from: url) != nil || telegramPackName(from: url) != nil {
                    model.dismissOnboarding()
                }
            }
            .task {
                await model.load()
            }
        }
    }
}

func telegramPackName(from url: URL) -> String? {
    guard url.scheme?.lowercased() == "stickerfiesta", url.host?.lowercased() == "pack" else { return nil }
    let name = url.lastPathComponent
    guard url.pathComponents.count == 2, (try? SetLink.name(from: name)) == name else { return nil }
    return name
}

@MainActor
final class StickerFiestaDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        startErrorReporting()
        BGTaskScheduler.shared.register(forTaskWithIdentifier: AppRuntime.backgroundID, using: nil) { task in
            guard let processing = task as? BGProcessingTask else {
                task.setTaskCompleted(success: false)
                return
            }
            Task { @MainActor in
                AppRuntime.runBackground(processing)
            }
        }
        return true
    }

    private func startErrorReporting() {
        guard let dsn = Bundle.main.object(forInfoDictionaryKey: "StickerFiestaGlitchTipDSN") as? String,
              let url = URLComponents(string: dsn), url.scheme == "https",
              url.host != nil, url.user != nil else { return }

        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String
        let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String
        SentrySDK.start { options in
            options.dsn = dsn
            if let version, let build {
                options.releaseName = "sticker-fiesta-ios@\(version)+\(build)"
            }
            #if DEBUG
            options.environment = "development"
            #else
            options.environment = "production"
            #endif
            options.sendDefaultPii = false
            options.enableAutoSessionTracking = false
            options.enableSwizzling = false
            options.enableCaptureFailedRequests = false
            options.tracesSampleRate = 0
            options.maxBreadcrumbs = 0
            options.attachScreenshot = false
            options.attachViewHierarchy = false
            options.beforeSend = { event in
                event.user = nil
                event.request = nil
                event.serverName = nil
                event.message = nil
                event.extra = nil
                event.breadcrumbs = nil
                event.exceptions?.forEach { $0.value = "Unexpected error" }
                return event
            }
        }
    }
}

@MainActor
final class LibraryModel: ObservableObject {
    struct CreatorPackRequest: Sendable {
        let id = UUID()
        let choices: [ArchivePackChoice]
    }

    struct FileUploadRequest: Sendable {
        let id = UUID()
        let filename: String
        let byteCount: Int
        var destination: URL?

        var displayedDestination: String? {
            guard let destination else { return nil }
            var address = URLComponents(url: destination, resolvingAgainstBaseURL: false)
            address?.user = nil
            address?.password = nil
            return address?.url?.absoluteString ?? "your Sticker Fiesta server"
        }
    }

    @Published private(set) var collections: [StickerCollection] = []
    @Published private(set) var hasUnreadablePacks = false
    @Published private(set) var hasLoadedLibrary = false
    @Published private(set) var connected = false
    @Published private(set) var onboardingDismissed = UserDefaults.standard.bool(forKey: "stickerFiestaOnboardingDismissed")
    @Published private(set) var telegramBotUsername: String? = UserDefaults.standard.string(forKey: "stickerFiestaTelegramBotUsername")
    @Published private(set) var updatedCollectionIDs: Set<String> = Set(UserDefaults.standard.stringArray(forKey: "stickerFiestaUpdatedPacks") ?? [])
    @Published private(set) var connectedAccount: String?
    @Published private(set) var serverAddress: String = ""
    @Published private(set) var pendingLogin: TelegramLoginChallenge?
    @Published private(set) var syncLabel: String?
    @Published private(set) var notice: String?
    @Published private(set) var fileUploadRequest: FileUploadRequest?
    @Published private(set) var creatorPackRequest: CreatorPackRequest?
    @Published private(set) var convertingFileUpload = false
    @Published private(set) var whatsAppCatalogRetry: WhatsAppCatalogRetry?
    @Published var errorMessage: String?

    private lazy var messagesStore = MessagesStickerStore.configured()
    private let messagesExporter = MessagesExporter()
    private var waitingForCurrentAction: [CheckedContinuation<Void, Never>] = []
    private var fileUploadDecision: CheckedContinuation<URL?, Never>?
    private var creatorPackDecision: CheckedContinuation<String?, Never>?
    private var loading = false
    private var startingTelegramSignIn = false
    private var loginPollTask: Task<Void, Never>?

    @Published var messagesPackIDs: Set<String> = []
    @Published var addingToMessagesID: String?
    @Published var pendingWhatsAppCelebrationID: String?
    @Published private(set) var pendingRemotePacks: [TrackedBotPack] = []
    @Published private(set) var remoteCoverImages: [String: CGImage] = [:]
    @Published private(set) var recentlyFinishedRefs: Set<String> = []
    @Published private(set) var savedPackOrder: [String] = UserDefaults.standard.stringArray(forKey: "stickerFiestaPackOrder") ?? []

    private func recordPackOrder(_ keys: [String]) {
        var order = savedPackOrder
        var seen = Set(order)
        var changed = false
        for key in keys where seen.insert(key).inserted {
            order.append(key)
            changed = true
        }
        if changed {
            savedPackOrder = order
            UserDefaults.standard.set(order, forKey: "stickerFiestaPackOrder")
        }
    }

    var working: Bool { syncLabel != nil }
    var awaitingFileDecision: Bool { fileUploadRequest != nil || creatorPackRequest != nil || convertingFileUpload }
    var supportsMessages: Bool { messagesStore != nil }
    var trackedSets: [StickerCollection] { collections.filter { !$0.isFileImport } }
    var hasTrackedSets: Bool { collections.contains { !$0.isFileImport } }
    var hasBundledServerURL: Bool { AppRuntime.bundledServerURL != nil }
    var shouldShowOnboarding: Bool { !connected && !onboardingDismissed }

    var telegramBotURL: URL? {
        guard let username = telegramBotUsername?.trimmingCharacters(in: .whitespacesAndNewlines),
              !username.isEmpty else { return nil }
        return URL(string: "https://t.me/\(username)")
    }

    func saveTelegramBotUsername(_ username: String) {
        let cleaned = username.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "@", with: "")
        guard !cleaned.isEmpty else { return }
        telegramBotUsername = cleaned
        UserDefaults.standard.set(cleaned, forKey: "stickerFiestaTelegramBotUsername")
    }

    func dismissOnboarding() {
        onboardingDismissed = true
        UserDefaults.standard.set(true, forKey: "stickerFiestaOnboardingDismissed")
    }

    func markPackSeen(_ id: String) {
        guard updatedCollectionIDs.remove(id) != nil else { return }
        UserDefaults.standard.set(Array(updatedCollectionIDs), forKey: "stickerFiestaUpdatedPacks")
    }

    private func markPacksUpdated(_ ids: [String]) {
        guard !ids.isEmpty else { return }
        updatedCollectionIDs.formUnion(ids)
        UserDefaults.standard.set(Array(updatedCollectionIDs), forKey: "stickerFiestaUpdatedPacks")
    }

    func syncBotPacks() async {
        guard connected, !working,
              let session = try? AppRuntime.activeSession(),
              let url = session.url else { return }
        let client = StickerFiestaServerClient(baseURL: url, sessionToken: session.sessionToken)
        guard let remotePacks = try? await client.trackedTelegramPacks(),
              let activeSession = try? AppRuntime.activeSession(),
              activeSession.url == url, activeSession.sessionToken == session.sessionToken else { return }
        var existingNames = Set(trackedSets.map { $0.telegramName.lowercased() })
        let missing = remotePacks.filter { existingNames.insert($0.reference.lowercased()).inserted }
        guard !missing.isEmpty else { return }

        recordPackOrder(collections.map { $0.telegramName.lowercased() } + missing.map { $0.reference.lowercased() })
        pendingRemotePacks = missing
        let coverTask = Task { [weak self] in
            await withTaskGroup(of: (String, CGImage?).self) { group in
                for pack in missing {
                    guard let coverPath = pack.coverURL else { continue }
                    let key = pack.reference.lowercased()
                    group.addTask {
                        guard let data = try? await client.fetchCover(path: coverPath),
                              let source = CGImageSourceCreateWithData(data as CFData, nil),
                              let image = CGImageSourceCreateImageAtIndex(source, 0, nil) else {
                            return (key, nil)
                        }
                        return (key, image)
                    }
                }
                for await (key, image) in group {
                    if let image {
                        await MainActor.run {
                            self?.remoteCoverImages[key] = image
                        }
                    }
                }
            }
        }
        defer {
            coverTask.cancel()
            pendingRemotePacks = []
        }

        _ = await perform("Syncing \(missing.count) pack\(missing.count == 1 ? "" : "s")…") {
            let library = try await AppRuntime.library.value
            let concurrency = min(4, missing.count)
            var imported = 0
            try await withThrowingTaskGroup(of: (String, Bool).self) { group in
                var nextIndex = 0

                func enqueue(_ index: Int) {
                    let reference = missing[index].reference
                    group.addTask {
                        try Task.checkCancellation()
                        do {
                            _ = try await library.trackAndSync(reference, from: client)
                            return (reference, true)
                        } catch is CancellationError {
                            throw CancellationError()
                        } catch {
                            return (reference, false)
                        }
                    }
                }

                while nextIndex < concurrency {
                    enqueue(nextIndex)
                    nextIndex += 1
                }

                while let (reference, ok) = try await group.next() {
                    let key = reference.lowercased()
                    if ok {
                        imported += 1
                        await self.reload()
                        self.recentlyFinishedRefs.insert(key)
                        Task { @MainActor [weak self] in
                            try? await Task.sleep(nanoseconds: 700_000_000)
                            self?.recentlyFinishedRefs.remove(key)
                        }
                    }
                    self.pendingRemotePacks.removeAll { $0.reference.lowercased() == key }
                    if nextIndex < missing.count {
                        enqueue(nextIndex)
                        nextIndex += 1
                    }
                }
            }
            return imported > 0 ? "Synced \(imported) new pack\(imported == 1 ? "" : "s") from Telegram bot." : nil
        }
    }

    func load() async {
        guard !loading, !working else { return }
        loading = true
        if !hasLoadedLibrary {
            _ = AppRuntime.library // Initialize the library alongside the disk index and Keychain reads.
            async let warmSession: Void = ServerSessionStore.preload()
            let cached = await Task.detached(priority: .userInitiated) {
                CollectionIndex.read()
            }.value
            if !hasLoadedLibrary, collections.isEmpty, !cached.isEmpty {
                collections = cached
            }
            await warmSession
        }
        await reload()
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.loading = false }
            guard self.connected, !self.working else { return }
            await self.syncBotPacks()
            let cutoff = Date().addingTimeInterval(-AppRuntime.interval)
            let due = self.trackedSets.filter { ($0.lastChecked ?? .distantPast) < cutoff }
            await self.refreshAndMarkUpdates(due)
        }
    }

    func openTelegramPack(_ name: String) async -> String? {
        while working {
            await withCheckedContinuation { waitingForCurrentAction.append($0) }
        }
        if let existing = trackedSets.first(where: { $0.telegramName.caseInsensitiveCompare(name) == .orderedSame }) {
            return existing.id
        }
        return await add(name)
    }

    func add(_ link: String) async -> String? {
        var collectionID: String?
        let imported = await perform("Preparing the sticker set…") {
            let name = try SetLink.name(from: link)
            let feed = try AppRuntime.feed()
            let library = try await AppRuntime.library.value
            let collection = try await library.trackAndSync(name, from: feed)
            collectionID = collection.id
            if let session = try? AppRuntime.activeSession(), let url = session.url {
                let client = StickerFiestaServerClient(baseURL: url, sessionToken: session.sessionToken)
                let title = collection.title
                let count = collection.stickerCount
                Task.detached(priority: .utility) {
                    await client.registerTrackedTelegramPack(reference: name, title: title, stickerCount: count)
                }
            }
            return "Sticker set is ready."
        }
        return imported ? collectionID : nil
    }

    func importFile(_ url: URL, provider: String = "files") async -> String? {
        let access = url.startAccessingSecurityScopedResource()
        defer { if access { url.stopAccessingSecurityScopedResource() } }
        while working {
            await withCheckedContinuation { waitingForCurrentAction.append($0) }
        }
        var collectionID: String?
        let imported = await perform("Importing the sticker pack…") {
            let library = try await AppRuntime.library.value
            let fileExtension = url.pathExtension.lowercased()
            let snapshot: StickerImportSnapshot
            switch try await library.importLocalFile(url, provider: provider) {
            case .imported(let collection):
                collectionID = collection.id
                return "Imported \"\(collection.title)\"."
            case .chooseCreatorPack(let selection):
                guard let id = await chooseCreatorPack(selection.choices) else { return nil }
                let collection = try await library.importCreatorPack(id, from: selection)
                collectionID = collection.id
                return "Imported \"\(collection.title)\"."
            case .needsConversion(let selected):
                snapshot = selected
            }
            guard let destination = await confirmFileUpload(snapshot) else { return nil }
            defer { convertingFileUpload = false }
            try Task.checkCancellation()
            let client = try self.makeServerClient(destination: destination)
            syncLabel = "Uploading to your Sticker Fiesta server…"
            let mobileData = try await client.uploadArchiveForMobile(
                snapshot,
                source: provider == "whatsapp" && fileExtension == "zip" ? "whatsapp" : nil,
                choosePack: { choices in await self.chooseCreatorPack(choices) }
            )
            let collection = try await library.importData(mobileData, provider: provider)
            collectionID = collection.id
            return "Imported \"\(collection.title)\" from \(collection.providerLabel)."
        }
        return imported ? collectionID : nil
    }

    private func chooseCreatorPack(_ choices: [ArchivePackChoice]) async -> String? {
        let request = CreatorPackRequest(choices: choices)
        return await withTaskCancellationHandler {
            await withCheckedContinuation { decision in
                guard !Task.isCancelled else {
                    decision.resume(returning: nil)
                    return
                }
                creatorPackDecision = decision
                creatorPackRequest = request
            }
        } onCancel: { [weak self] in
            Task { @MainActor in
                if self?.creatorPackRequest?.id == request.id { self?.answerCreatorPack(nil) }
            }
        }
    }

    func answerCreatorPack(_ id: String?) {
        let decision = creatorPackDecision
        creatorPackDecision = nil
        creatorPackRequest = nil
        decision?.resume(returning: id)
    }

    private func confirmFileUpload(_ snapshot: StickerImportSnapshot) async -> URL? {
        let visibleName = snapshot.filename.components(separatedBy: CharacterSet.controlCharacters.union(.newlines)).joined()
        let request = FileUploadRequest(
            filename: visibleName.isEmpty ? "Selected file" : String(visibleName.prefix(120)),
            byteCount: snapshot.byteCount,
            destination: (try? makeServerClient())?.baseURL
        )
        return await withTaskCancellationHandler {
            await withCheckedContinuation { decision in
                guard !Task.isCancelled else {
                    decision.resume(returning: nil)
                    return
                }
                fileUploadDecision = decision
                fileUploadRequest = request
            }
        } onCancel: { [weak self] in
            Task { @MainActor in
                if self?.fileUploadRequest?.id == request.id { self?.answerFileUpload(false) }
            }
        }
    }

    func saveFileUploadServerAddress(_ raw: String) throws {
        guard var request = fileUploadRequest, request.destination == nil else { return }
        let address = try ServerURL.parse(raw)
        try applyServerAddress(address)
        request.destination = address
        fileUploadRequest = request
    }

    func answerFileUpload(_ approved: Bool) {
        let destination = approved ? fileUploadRequest?.destination : nil
        if approved && destination == nil { return }
        let decision = fileUploadDecision
        fileUploadDecision = nil
        if destination != nil { convertingFileUpload = true }
        fileUploadRequest = nil
        decision?.resume(returning: destination)
    }

    func importWhatsAppLink(_ raw: String) async -> String? {
        while working {
            await withCheckedContinuation { waitingForCurrentAction.append($0) }
        }
        guard !Task.isCancelled else { return nil }
        var collectionID: String?
        let imported = await perform("Fetching WhatsApp sticker pack…") {
            let packID = try WhatsAppPackClient.parsePackID(raw)
            do {
                let collection = try await importWhatsAppCatalogPack(packID)
                collectionID = collection.id
                return "Imported \"\(collection.title)\" from WhatsApp."
            } catch {
                if let retry = WhatsAppCatalogRetry(packID: packID, causedBy: error) { throw retry }
                throw error
            }
        }
        return imported ? collectionID : nil
    }

    private func importWhatsAppCatalogPack(_ packID: String) async throws -> StickerCollection {
        let library = try await AppRuntime.library.value
        let catalog: WhatsAppCatalogPack
        do {
            catalog = try await WhatsAppPackClient.fetchCatalogPack(packID)
        } catch {
            try Task.checkCancellation()
            guard let client = try? makeServerClient() else { throw error }
            let reference = "https://wa.me/stickerpack/\(packID)"
            let packData = try await client.fetchMobilePack(source: "whatsapp", reference: reference)
            return try await library.importData(packData, provider: "whatsapp")
        }
        return try await library.importWhatsAppPack(catalog)
    }

    func importFromProvider(source: String, reference: String, label: String) async -> String? {
        var collectionID: String?
        let imported = await perform("Getting sticker pack from \(label)…") {
            let reference = try SharedPackLink.reference(from: reference, for: source)
            let client = try self.makeServerClient()
            let packData = try await client.fetchMobilePack(source: source, reference: reference)
            let library = try await AppRuntime.library.value
            let collection = try await library.importData(packData, provider: source)
            collectionID = collection.id
            return "Imported \"\(collection.title)\" from \(collection.providerLabel)."
        }
        return imported ? collectionID : nil
    }

    func prepareBackup(collectionID: String) async -> StickerExportFile? {
        var backup: StickerExportFile?
        let prepared = await perform("Preparing sticker file…") {
            let library = try await AppRuntime.library.value
            backup = try await library.prepareBackup(in: collectionID)
            return nil
        }
        return prepared ? backup : nil
    }

    func importSources() async throws -> [ServerImportSource] {
        try await makeServerClient().importSources()
    }

    func publishingDestinations() async throws -> [ServerPublishingDestination] {
        try await makeServerClient().publishingDestinations()
    }

    func fileExportDestinations() async throws -> [ServerFileExportDestination] {
        try await makeServerClient().fileExportDestinations()
    }

    func sendPack(collectionID: String, receiver: String, target: String, label: String) async -> SendPackResult? {
        var sendResult: SendPackResult?
        let ok = await perform("Sending sticker pack to \(label)…") {
            let client = try self.makeServerClient()
            let library = try await AppRuntime.library.value
            let pack = try await library.prepareTransfer(in: collectionID)
            let result = try await client.sendPack(pack, receiver: receiver, target: target)
            sendResult = result
            ExportedDestinationStore.record(collectionID: collectionID, receiver: receiver, target: target, label: label)
            switch result.delivery {
            case .publication:
                return "Published to \(label)."
            case .report(let message):
                return message
            case .download:
                return result.downloadNotice ?? "\(label) export is ready."
            case nil:
                return nil
            }
        }
        return ok ? sendResult : nil
    }

    func saveServerAddress(_ raw: String) -> Bool {
        guard !working else { return false }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        do {
            let parsed: URL? = trimmed.isEmpty ? nil : try ServerURL.parse(trimmed)
            try applyServerAddress(parsed)
            errorMessage = nil
            notice = parsed == nil ? "Server address cleared." : "Server address saved."
            return true
        } catch {
            errorMessage = error.localizedDescription
            return false
        }
    }

    private func applyServerAddress(_ parsed: URL?) throws {
        let address = AppRuntime.bundledServerURL ?? parsed
        let existing = try ServerSessionStore.read()
        let session = address.flatMap { existing?.url == $0 ? existing : nil }
        if existing != nil, session == nil {
            try ServerSessionStore.remove()
        }

        cancelTelegramSignIn()
        AppRuntime.saveServerURL(parsed)
        serverAddress = address?.absoluteString ?? ""
        connected = session != nil
        connectedAccount = session?.displayName
        AppRuntime.scheduleBackground(enabled: connected && hasTrackedSets)
    }

    private func makeServerClient(destination: URL? = nil) throws -> StickerFiestaServerClient {
        let session = try? ServerSessionStore.read()
        guard let url = destination ?? AppRuntime.serverURL(for: session) else {
            throw StickerFiestaError.failure("Set your Sticker Fiesta server address in Settings.")
        }
        return StickerFiestaServerClient(baseURL: url, sessionToken: session?.url == url ? session?.sessionToken : nil)
    }

    func startTelegramSignIn(serverInput: String, onConnected: @escaping () -> Void) async -> URL? {
        guard !working else { return nil }
        cancelTelegramSignIn()
        errorMessage = nil
        notice = nil
        let targetRaw = AppRuntime.bundledServerURL?.absoluteString ?? serverInput
        let parsedURL: URL
        do {
            parsedURL = try ServerURL.parse(targetRaw)
        } catch {
            errorMessage = error.localizedDescription
            return nil
        }

        startingTelegramSignIn = true
        syncLabel = "Starting Telegram sign-in…"
        defer {
            startingTelegramSignIn = false
            finishCurrentAction()
        }
        let client = StickerFiestaServerClient(baseURL: parsedURL)
        do {
            let challenge = try await client.startTelegramLogin()
            guard startingTelegramSignIn, !Task.isCancelled else { return nil }
            saveTelegramBotUsername(challenge.botUsername)
            pendingLogin = challenge
            beginPollingLogin(client: client, challenge: challenge, onConnected: onConnected)
            return challenge.botURL
        } catch {
            if startingTelegramSignIn, !Task.isCancelled { errorMessage = error.localizedDescription }
            return nil
        }
    }

    func cancelTelegramSignIn() {
        startingTelegramSignIn = false
        loginPollTask?.cancel()
        loginPollTask = nil
        pendingLogin = nil
    }

    private func beginPollingLogin(client: StickerFiestaServerClient, challenge: TelegramLoginChallenge,
                                   onConnected: @escaping () -> Void) {
        loginPollTask?.cancel()
        loginPollTask = Task { [weak self] in
            guard let self else { return }
            polling: while !Task.isCancelled && Date() < challenge.expiresAt {
                do {
                    let result = try await client.pollTelegramLogin(nonce: challenge.nonce)
                    try Task.checkCancellation()
                    guard Date() < challenge.expiresAt else { break }
                    switch result {
                    case .pending:
                        try await Task.sleep(for: .seconds(min(1.5, challenge.expiresAt.timeIntervalSinceNow)))
                    case .approved(let token, let user):
                        self.pendingLogin = nil
                        self.loginPollTask = nil
                        do {
                            try ServerSessionStore.store(ServerSession(
                                serverURL: client.baseURL.absoluteString,
                                sessionToken: token,
                                displayName: user.displayName
                            ))
                        } catch {
                            self.errorMessage = error.localizedDescription
                            return
                        }
                        if !self.hasBundledServerURL { AppRuntime.saveServerURL(client.baseURL) }
                        self.notice = "Signed in as \(user.displayName)."
                        await self.reload()
                        onConnected()
                        return
                    case .expired:
                        break polling
                    }
                } catch is CancellationError {
                    return
                } catch {
                    let remaining = challenge.expiresAt.timeIntervalSinceNow
                    guard remaining > 0 else { break }
                    try? await Task.sleep(for: .seconds(min(2, remaining)))
                }
            }
            guard !Task.isCancelled else { return }
            self.pendingLogin = nil
            self.loginPollTask = nil
            self.errorMessage = "Sign-in expired. Tap Connect with Telegram to try again."
        }
    }

    func disconnect() async {
        cancelTelegramSignIn()
        _ = await perform("Signing out…") {
            if let existing = try? AppRuntime.activeSession(), let url = existing.url {
                try? await StickerFiestaServerClient(baseURL: url, sessionToken: existing.sessionToken).logout()
            }
            try ServerSessionStore.remove()
            return "Signed out of Telegram."
        }
    }

    func deleteAccount() async {
        _ = await perform("Deleting account…") {
            let existing = try AppRuntime.activeSession()
            guard let existing, let url = existing.url else {
                throw StickerFiestaError.failure("Sign in with Telegram first.")
            }
            try await StickerFiestaServerClient(baseURL: url, sessionToken: existing.sessionToken).deleteAccount()
            try ServerSessionStore.remove()
            return "Account deleted."
        }
    }

    func syncAll() async {
        await syncBotPacks()
        await refreshAndMarkUpdates(trackedSets)
    }

    private func refreshAndMarkUpdates(_ candidates: [StickerCollection]) async {
        guard !candidates.isEmpty, !working else { return }
        let before = Dictionary(uniqueKeysWithValues: candidates.map { ($0.id, ($0.stickerCount, $0.parts.map(\.revision))) })
        _ = await perform("Checking Telegram for updates…") {
            try await self.refresh(candidates)
        }
        let changed = collections.compactMap { item -> String? in
            guard let prev = before[item.id] else { return nil }
            return (item.stickerCount != prev.0 || item.parts.map(\.revision) != prev.1) ? item.id : nil
        }
        markPacksUpdated(changed)
    }

    func sync(_ id: String) async {
        let before = collections.first { $0.id == id }.map { ($0.stickerCount, $0.parts.map(\.revision)) }
        _ = await perform("Refreshing the sticker set…") {
            let feed = try AppRuntime.feed()
            let library = try await AppRuntime.library.value
            _ = try await library.sync(id, from: feed)
            var updated: [String] = []
            if let messagesStore = self.messagesStore,
               (try? messagesStore.packs().contains(where: { $0.id == id })) == true,
               let source = try? await library.stickerSources(in: id) {
                try await self.messagesExporter.publish(id: id, title: source.title, stickers: source.stickers,
                                                        to: messagesStore)
                updated.append("Messages")
            }
            let destinations = ExportedDestinationStore.destinations(for: id)
            if !destinations.isEmpty, let client = try? self.makeServerClient() {
                let pack = try await library.prepareTransfer(in: id)
                for destination in destinations {
                    _ = try await client.sendPack(pack, receiver: destination.receiver, target: destination.target)
                    updated.append(destination.label)
                }
            }
            if updated.isEmpty {
                return "Sticker set checked."
            }
            return "Synced and updated \(updated.joined(separator: ", "))."
        }
        if let before, let collection = collections.first(where: { $0.id == id }),
           collection.stickerCount != before.0 || collection.parts.map(\.revision) != before.1 {
            markPacksUpdated([id])
        }
    }

    func remove(_ id: String) async {
        _ = await perform("Removing the sticker pack…") {
            try await AppRuntime.library.value.remove(id)
            try self.messagesStore?.remove(id)
            ExportedDestinationStore.remove(collectionID: id)
            return "Sticker pack removed from Sticker Fiesta."
        }
    }

    func recreate(_ id: String) async {
        guard let existing = collections.first(where: { $0.id == id }), !existing.isFileImport else { return }
        let telegramName = existing.telegramName
        _ = await perform("Recreating the sticker pack…") {
            let feed = try AppRuntime.feed()
            let library = try await AppRuntime.library.value
            let hadMessages = (try? self.messagesStore?.packs().contains(where: { $0.id == id })) == true
            try await library.remove(id)
            let recreated = try await library.trackAndSync(telegramName, from: feed)
            if hadMessages, let messagesStore = self.messagesStore,
               let source = try? await library.stickerSources(in: recreated.id) {
                try await self.messagesExporter.publish(id: recreated.id, title: source.title, stickers: source.stickers,
                                                        to: messagesStore)
            }
            return "Sticker pack recreated."
        }
    }

    @discardableResult
    func addToMessages(_ id: String) async -> Bool {
        guard let messagesStore, addingToMessagesID == nil else { return false }
        addingToMessagesID = id
        errorMessage = nil
        defer { addingToMessagesID = nil }
        do {
            let library = try await AppRuntime.library.value
            let source = try await library.stickerSources(in: id)
            try await messagesExporter.publish(id: id, title: source.title, stickers: source.stickers,
                                               to: messagesStore)
            messagesPackIDs.insert(id)
            return true
        } catch is CancellationError {
            return false
        } catch {
            errorMessage = error.localizedDescription
            return false
        }
    }

    func cover(_ part: StickerPack, in id: String) async -> Data? {
        try? await AppRuntime.library.value.cover(for: part, in: id)
    }

    func stickerSources(in id: String) async throws -> [StickerSource] {
        let library = try await AppRuntime.library.value
        return try await library.stickerSources(in: id).stickers
    }

    func firstStickerURL(in id: String) async -> URL? {
        let stickers = try? await stickerSources(in: id)
        return stickers?.first?.url
    }

    func previewStickers(in id: String, limit: Int = 4) async -> [Data] {
        guard let library = try? await AppRuntime.library.value else { return [] }
        if let source = try? await library.stickerSources(in: id) {
            let images = await Task.detached(priority: .userInitiated) {
                var images: [Data] = []
                var seen: Set<URL> = []
                for item in source.stickers {
                    guard images.count < limit else { break }
                    guard seen.insert(item.url).inserted else { continue }
                    if let bytes = try? Data(contentsOf: item.url) {
                        images.append(bytes)
                    }
                }
                return images
            }.value
            if !images.isEmpty { return images }
        }
        if let collection = collections.first(where: { $0.id == id }),
           let firstPart = collection.parts.first,
           let coverData = try? await library.cover(for: firstPart, in: id) {
            return [coverData]
        }
        return []
    }

    func open(_ part: StickerPack, in id: String) async {
        _ = await perform("Opening the pack in WhatsApp…") {
            let library = try await AppRuntime.library.value
            let destination = URL(string: "whatsapp://stickerPack")!
            guard UIApplication.shared.canOpenURL(destination) else {
                throw StickerFiestaError.failure("Install WhatsApp on this iPhone and try again.")
            }

            let handoff = try await library.prepareWhatsAppHandoff(part, in: id)
            let coverData: Data? = if let firstPart = handoff.collection.parts.first {
                try? await library.cover(for: firstPart, in: id)
            } else {
                nil
            }
            let started = ImportLiveActivity.startIfNeeded(for: handoff.collection, iconData: coverData)
            let pasteboard = UIPasteboard.general
            pasteboard.setItems([["net.whatsapp.third-party.sticker-pack": handoff.payload]], options: [
                .localOnly: true,
                .expirationDate: Date().addingTimeInterval(60)
            ])
            let pasteboardChange = pasteboard.changeCount
            let opened = await withCheckedContinuation { continuation in
                UIApplication.shared.open(destination, options: [:]) { opened in
                    continuation.resume(returning: opened)
                }
            }
            if !opened {
                if pasteboard.changeCount == pasteboardChange { pasteboard.items = [] }
                await ImportLiveActivity.cancelStart(started)
            }
            try await library.completeWhatsAppHandoff(handoff, didOpen: opened)
            guard opened else {
                throw StickerFiestaError.failure("WhatsApp could not open the sticker importer.")
            }

            // WhatsApp handles confirmation after it opens and supplies no completion result.
            return nil
        }
    }

    func handleImportAction(_ route: ImportActivityAttributes.Route) async {
        guard let collection = collections.first(where: { $0.id == route.collectionID }) else { return }
        switch route.action {
        case .open:
            return
        case .retry:
            guard let part = collection.parts.last(where: { $0.opened && !$0.confirmed })
                ?? collection.parts.last(where: { $0.confirmed })
                ?? collection.parts.first else { return }
            await open(part, in: collection.id)
        case .next:
            if let opened = collection.parts.first(where: { $0.opened && !$0.confirmed }) {
                await setImportConfirmation(opened, in: collection.id, confirmed: true)
            }
            guard let updated = collections.first(where: { $0.id == route.collectionID }) else { return }
            if let nextPart = updated.parts.first(where: { !$0.confirmed }) {
                await open(nextPart, in: updated.id)
            } else if updated.stickerCount > 0 {
                pendingWhatsAppCelebrationID = updated.id
            }
        }
    }

    func setImportConfirmation(_ part: StickerPack, in id: String, confirmed: Bool) async {
        _ = await perform("Saving import progress…") {
            let library = try await AppRuntime.library.value
            let updated = try await library.recordConfirmation(part, in: id, confirmed: confirmed)
            if !confirmed {
                let coverData: Data? = if let firstPart = updated.parts.first {
                    try? await library.cover(for: firstPart, in: id)
                } else {
                    nil
                }
                _ = ImportLiveActivity.startIfNeeded(for: updated, iconData: coverData)
            }
            return nil
        }
    }

    private func refresh(_ candidates: [StickerCollection]) async throws -> String {
        let library = try await AppRuntime.library.value
        let feed = try AppRuntime.feed()
        let failures = try await AppRuntime.sync(candidates, library: library, feed: feed)
        guard failures == 0 else {
            throw StickerFiestaError.failure("\(failures) of \(candidates.count) sticker sets could not sync.")
        }
        return "Tracked sets checked."
    }

    private func reload() async {
        defer { if !hasLoadedLibrary { hasLoadedLibrary = true } }
        do {
            let library = try await AppRuntime.library.value
            let snapshot = try await library.snapshot()
            collections = snapshot.collections
            CollectionIndex.write(snapshot.collections)
            let unreadable = !snapshot.unreadableIDs.isEmpty
            if hasUnreadablePacks != unreadable { hasUnreadablePacks = unreadable }
            if let messagesStore {
                let ids = Set((try? messagesStore.packs())?.map(\.id) ?? [])
                if messagesPackIDs != ids { messagesPackIDs = ids }
            }
            let session = try ServerSessionStore.read()
            let url = AppRuntime.serverURL(for: session)
            let address = url?.absoluteString ?? ""
            let isConnected = url != nil && session?.url == url
            let account = isConnected ? session?.displayName : nil
            if serverAddress != address { serverAddress = address }
            if connected != isConnected { connected = isConnected }
            if connectedAccount != account { connectedAccount = account }
            let shouldSchedule = connected && hasTrackedSets
            Task(priority: .utility) {
                await ImportLiveActivity.refresh(from: library)
                await MainActor.run {
                    AppRuntime.scheduleBackground(enabled: shouldSchedule)
                }
            }
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    private func finishCurrentAction() {
        syncLabel = nil
        let waiting = waitingForCurrentAction
        waitingForCurrentAction.removeAll()
        for continuation in waiting { continuation.resume() }
    }

    private func perform(_ label: String, operation: () async throws -> String?) async -> Bool {
        guard !working else { return false }
        syncLabel = label
        notice = nil
        errorMessage = nil
        whatsAppCatalogRetry = nil
        defer { finishCurrentAction() }
        do {
            notice = try await operation()
            await reload()
            return true
        } catch is CancellationError {
            await reload()
            return false
        } catch let retry as WhatsAppCatalogRetry {
            await reload()
            whatsAppCatalogRetry = retry
            return false
        } catch {
            await reload()
            errorMessage = error.localizedDescription
            return false
        }
    }
}

private enum CollectionIndex {
    private static let writes = DispatchQueue(label: "dev.stickerfiesta.collection-index", qos: .utility)

    private static var url: URL? {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first?
            .appendingPathComponent("collections-index.json")
    }

    static func read() -> [StickerCollection] {
        guard let url, let data = try? Data(contentsOf: url) else { return [] }
        return (try? JSONDecoder().decode([StickerCollection].self, from: data)) ?? []
    }

    static func write(_ collections: [StickerCollection]) {
        writes.async {
            guard let url, let data = try? JSONEncoder().encode(collections) else { return }
            try? data.write(to: url, options: .atomic)
        }
    }
}

private struct ServerSession: Codable, Sendable {
    let serverURL: String
    let sessionToken: String
    let displayName: String

    var url: URL? { try? ServerURL.parse(serverURL) }
}

@MainActor
private enum ServerSessionStore {
    private enum Cache {
        case unloaded
        case loaded(ServerSession?)
    }

    private static var cache = Cache.unloaded
    private nonisolated static var query: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "dev.stickerfiesta.stickers",
            kSecAttrAccount as String: "telegram-session"
        ]
    }

    static func preload() async {
        guard case .unloaded = cache else { return }
        let result = await Task.detached(priority: .userInitiated) {
            Result { try readKeychain() }
        }.value
        if case .unloaded = cache, case .success(let session) = result {
            cache = .loaded(session)
        }
    }

    static func read() throws -> ServerSession? {
        if case .loaded(let session) = cache { return session }
        let session = try readKeychain()
        cache = .loaded(session)
        return session
    }

    private nonisolated static func readKeychain() throws -> ServerSession? {
        var request = query
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = result as? Data,
              let session = try? JSONDecoder().decode(ServerSession.self, from: data) else {
            throw StickerFiestaError.failure("Could not read your Telegram session from Keychain.")
        }
        return session
    }

    static func store(_ session: ServerSession) throws {
        let data = try JSONEncoder().encode(session)
        let attributes = [kSecValueData as String: data]
        var status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if status == errSecItemNotFound {
            var item = query
            item[kSecValueData as String] = data
            item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            status = SecItemAdd(item as CFDictionary, nil)
        }
        guard status == errSecSuccess else {
            throw StickerFiestaError.failure("Could not save your Telegram session to Keychain.")
        }
        cache = .loaded(session)
    }

    static func remove() throws {
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw StickerFiestaError.failure("Could not remove your Telegram session from Keychain.")
        }
        cache = .loaded(nil)
    }
}

@MainActor
private enum AppRuntime {
    static let backgroundID = "\(Bundle.main.bundleIdentifier ?? "com.kumibrr.stickerfiesta").refresh"
    static let interval: TimeInterval = 6 * 60 * 60
    private static let serverURLKey = "stickerFiestaServerURL"
    static let defaultPublicServerURL = URL(string: "https://sticker-fiesta-api.fly.dev")!
    static let bundledServerURL: URL? = {
        guard let raw = Bundle.main.object(forInfoDictionaryKey: "StickerFiestaServerURL") as? String else {
            return nil
        }
        return try? ServerURL.parse(raw)
    }()
    static let library = Task.detached(priority: .userInitiated) {
        try makeLibrary()
    }

    private nonisolated static func makeLibrary() throws -> StickerLibrary {
        let support = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                                  appropriateFor: nil, create: true)
        var directory = support.appendingPathComponent("Sticker Library", isDirectory: true)
        let library = try StickerLibrary(root: directory, processor: StickerMedia())
        var resources = URLResourceValues()
        resources.isExcludedFromBackup = true
        try directory.setResourceValues(resources)
        return library
    }

    static func serverURL(for session: ServerSession?) -> URL? {
        if let saved = UserDefaults.standard.string(forKey: serverURLKey),
           let parsed = try? ServerURL.parse(saved) {
            return parsed
        }
        return bundledServerURL ?? session?.url ?? defaultPublicServerURL
    }

    static func saveServerURL(_ url: URL?) {
        UserDefaults.standard.set(url?.absoluteString, forKey: serverURLKey)
    }

    static func activeSession() throws -> ServerSession? {
        guard let session = try ServerSessionStore.read(),
              let url = session.url, url == serverURL(for: session) else { return nil }
        return session
    }

    static func feed() throws -> any StickerFeed {
        if let session = try activeSession(), let url = session.url {
            return StickerFiestaServerClient(baseURL: url, sessionToken: session.sessionToken)
        }
        guard let url = serverURL(for: nil) else {
            throw StickerFiestaError.failure("Configure a server in Settings first.")
        }
        return StickerFiestaServerClient(baseURL: url, sessionToken: "")
    }

    static func sync(_ sources: [StickerCollection], library: StickerLibrary,
                     feed: any StickerFeed) async throws -> Int {
        var failures = 0
        for source in sources {
            try Task.checkCancellation()
            do {
                _ = try await library.sync(source.id, from: feed)
            } catch is CancellationError {
                throw CancellationError()
            } catch StickerFiestaError.busy {
                continue
            } catch {
                failures += 1
            }
        }
        return failures
    }

    static func scheduleBackground(enabled: Bool) {
        let scheduler = BGTaskScheduler.shared
        if !enabled {
            scheduler.cancel(taskRequestWithIdentifier: backgroundID)
            return
        }
        BGTaskScheduler.shared.getPendingTaskRequests { requests in
            Task { @MainActor in
                guard !requests.contains(where: { $0.identifier == backgroundID }),
                      (try? activeSession()) != nil else { return }
                let request = BGProcessingTaskRequest(identifier: backgroundID)
                request.earliestBeginDate = Date().addingTimeInterval(interval)
                request.requiresNetworkConnectivity = true
                do {
                    try BGTaskScheduler.shared.submit(request)
                } catch {
                    // Manual checks and refresh on launch still work when background work is unavailable.
                }
            }
        }
    }

    static func runBackground(_ processing: BGProcessingTask) {
        let task = Task {
            do {
                async let warmSession: Void = ServerSessionStore.preload()
                let library = try await Self.library.value
                let sources = try await library.collections().filter { !$0.isFileImport }
                await warmSession
                let session = try activeSession()
                scheduleBackground(enabled: session != nil && !sources.isEmpty)
                guard let session, let url = session.url, !sources.isEmpty else {
                    processing.setTaskCompleted(success: true)
                    return
                }
                let client = StickerFiestaServerClient(baseURL: url, sessionToken: session.sessionToken)
                let failures = try await sync(sources, library: library, feed: client)
                await ImportLiveActivity.refresh(from: library)
                processing.setTaskCompleted(success: failures == 0)
            } catch {
                processing.setTaskCompleted(success: false)
            }
        }
        processing.expirationHandler = { task.cancel() }
    }
}

private struct ExportedDestination: Codable, Equatable {
    let receiver: String
    let target: String
    let label: String
}

private enum ExportedDestinationStore {
    private static let key = "stickerFiestaExportedDestinations"

    static func destinations(for collectionID: String) -> [ExportedDestination] {
        readAll()[collectionID] ?? []
    }

    static func record(collectionID: String, receiver: String, target: String, label: String) {
        let trimmedTarget = target.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedTarget.isEmpty else { return }
        let updatableReceiver: String
        switch receiver {
        case "telegram", "telegram-update":
            updatableReceiver = "telegram-update"
        case "matrix":
            updatableReceiver = "matrix"
        default:
            return
        }
        var all = readAll()
        var list = all[collectionID] ?? []
        let entry = ExportedDestination(receiver: updatableReceiver, target: trimmedTarget, label: label)
        if let existing = list.firstIndex(where: { $0.receiver == entry.receiver && $0.target == entry.target }) {
            list[existing] = entry
        } else {
            list.append(entry)
        }
        all[collectionID] = list
        writeAll(all)
    }

    static func remove(collectionID: String) {
        var all = readAll()
        guard all.removeValue(forKey: collectionID) != nil else { return }
        writeAll(all)
    }

    private static func readAll() -> [String: [ExportedDestination]] {
        guard let data = UserDefaults.standard.data(forKey: key),
              let decoded = try? JSONDecoder().decode([String: [ExportedDestination]].self, from: data) else {
            return [:]
        }
        return decoded
    }

    private static func writeAll(_ value: [String: [ExportedDestination]]) {
        guard let data = try? JSONEncoder().encode(value) else { return }
        UserDefaults.standard.set(data, forKey: key)
    }
}
