import BackgroundTasks
import Combine
import Security
import SwiftUI
import UIKit
import WussatCore

@main
@MainActor
struct WussatApp: App {
    @UIApplicationDelegateAdaptor(WussatDelegate.self) private var delegate
    @StateObject private var model = LibraryModel()

    var body: some Scene {
        WindowGroup {
            LibraryView(model: model)
        }
    }
}

@MainActor
final class WussatDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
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
}

@MainActor
final class LibraryModel: ObservableObject {
    @Published private(set) var collections: [StickerCollection] = []
    @Published private(set) var connected = false
    @Published private(set) var connectedAccount: String?
    @Published private(set) var serverAddress: String = ""
    @Published private(set) var pendingLogin: TelegramLoginChallenge?
    @Published private(set) var syncLabel: String?
    @Published private(set) var notice: String?
    @Published var errorMessage: String?

    private let messagesStore = MessagesStickerStore.configured()
    private let messagesExporter = MessagesExporter()
    private var waitingForCurrentAction: [CheckedContinuation<Void, Never>] = []
    private var loginPollTask: Task<Void, Never>?

    var working: Bool { syncLabel != nil }
    var supportsMessages: Bool { messagesStore != nil }
    var trackedSets: [StickerCollection] { collections.filter { !$0.isFileImport } }
    var hasBundledServerURL: Bool { AppRuntime.bundledServerURL != nil }

    func load() async {
        await reload()
        guard connected, !working else { return }
        let cutoff = Date().addingTimeInterval(-AppRuntime.interval)
        let due = trackedSets.filter { ($0.lastChecked ?? .distantPast) < cutoff }
        if !due.isEmpty {
            _ = await perform("Checking Telegram for updates…") {
                try await self.refresh(due)
            }
        }
    }

    func add(_ link: String) async -> Bool {
        await perform("Preparing the sticker set…") {
            let name = try SetLink.name(from: link)
            let feed = try AppRuntime.feed()
            let library = try AppRuntime.library.get()
            let collection = try await library.track(name)
            _ = try await library.sync(collection.id, from: feed)
            return "Sticker set is ready."
        }
    }

    func importFile(_ url: URL, provider: String = "files") async -> String? {
        let access = url.startAccessingSecurityScopedResource()
        defer { if access { url.stopAccessingSecurityScopedResource() } }
        while working {
            await withCheckedContinuation { waitingForCurrentAction.append($0) }
        }
        var collectionID: String?
        let imported = await perform("Importing the sticker pack…") {
            let library = try AppRuntime.library.get()
            if url.pathExtension.lowercased() == "stickerfiesta" {
                let collection = try await library.importFile(url, provider: provider)
                collectionID = collection.id
                return "Imported \"\(collection.title)\"."
            }
            let rawData = try Data(contentsOf: url)
            if rawData.first == UInt8(ascii: "{") {
                let collection = try await library.importData(rawData, provider: provider)
                collectionID = collection.id
                return "Imported \"\(collection.title)\"."
            }
            let client = try self.makeServerClient()
            let mobileData = try await client.uploadArchiveForMobile(
                filename: url.lastPathComponent.isEmpty ? "upload.zip" : url.lastPathComponent,
                data: rawData
            )
            let effectiveProvider = url.pathExtension.lowercased() == "wastickers" ? "whatsapp" : provider
            let collection = try await library.importData(mobileData, provider: effectiveProvider)
            collectionID = collection.id
            return "Imported \"\(collection.title)\" from \(collection.providerLabel)."
        }
        return imported ? collectionID : nil
    }

    func importWhatsAppLink(_ raw: String) async -> String? {
        var collectionID: String?
        let imported = await perform("Fetching WhatsApp sticker pack…") {
            let library = try AppRuntime.library.get()
            do {
                let catalog = try await WhatsAppPackClient.fetchCatalogPack(raw)
                let collection = try await library.importWhatsAppPack(catalog)
                collectionID = collection.id
                return "Imported \"\(collection.title)\" from WhatsApp."
            } catch {
                if let client = try? self.makeServerClient() {
                    let packData = try await client.fetchMobilePack(source: "whatsapp", reference: raw)
                    let collection = try await library.importData(packData, provider: "whatsapp")
                    collectionID = collection.id
                    return "Imported \"\(collection.title)\" from WhatsApp."
                }
                throw error
            }
        }
        return imported ? collectionID : nil
    }

    func importFromProvider(source: String, reference: String, label: String) async -> String? {
        var collectionID: String?
        let imported = await perform("Getting sticker pack from \(label)…") {
            let client = try self.makeServerClient()
            let packData = try await client.fetchMobilePack(source: source, reference: reference)
            let library = try AppRuntime.library.get()
            let collection = try await library.importData(packData, provider: source)
            collectionID = collection.id
            return "Imported \"\(collection.title)\" from \(collection.providerLabel)."
        }
        return imported ? collectionID : nil
    }

    func sendPack(collectionID: String, receiver: String, target: String, label: String) async -> SendPackResult? {
        var sendResult: SendPackResult?
        let ok = await perform("Sending sticker pack to \(label)…") {
            let client = try self.makeServerClient()
            let library = try AppRuntime.library.get()
            let packData = try await library.exportPackData(in: collectionID)
            let title = self.collections.first(where: { $0.id == collectionID })?.title ?? "Sticker pack"
            let result = try await client.sendPack(packData: packData, receiver: receiver, target: target, title: title)
            sendResult = result
            if !result.publishResult.isEmpty {
                return "Sent to \(label): \(result.publishResult)"
            }
            return "\(label) export is ready."
        }
        return ok ? sendResult : nil
    }

    func saveServerAddress(_ raw: String) -> Bool {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty {
            UserDefaults.standard.removeObject(forKey: "stickerFiestaServerURL")
            serverAddress = AppRuntime.bundledServerURL?.absoluteString ?? ""
            notice = "Server address cleared."
            return true
        }
        do {
            let parsed = try ServerURL.parse(trimmed)
            UserDefaults.standard.set(parsed.absoluteString, forKey: "stickerFiestaServerURL")
            serverAddress = parsed.absoluteString
            notice = "Server address saved."
            return true
        } catch {
            errorMessage = error.localizedDescription
            return false
        }
    }

    private func makeServerClient() throws -> StickerFiestaServerClient {
        let candidate = AppRuntime.bundledServerURL?.absoluteString
            ?? (serverAddress.isEmpty ? (UserDefaults.standard.string(forKey: "stickerFiestaServerURL") ?? "") : serverAddress)
        guard !candidate.isEmpty else {
            throw WussatError.failure("Set your Sticker Fiesta server address in Providers to use this provider.")
        }
        let parsed = try ServerURL.parse(candidate)
        let session = try? ServerSessionStore.read()
        return StickerFiestaServerClient(baseURL: parsed, sessionToken: session?.sessionToken)
    }

    func startTelegramSignIn(serverInput: String, onConnected: @escaping () -> Void) async -> URL? {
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

        syncLabel = "Starting Telegram sign-in…"
        let client = StickerFiestaServerClient(baseURL: parsedURL)
        do {
            let challenge = try await client.startTelegramLogin()
            syncLabel = nil
            pendingLogin = challenge
            serverAddress = parsedURL.absoluteString
            beginPollingLogin(client: client, challenge: challenge, onConnected: onConnected)
            return challenge.botURL
        } catch {
            syncLabel = nil
            errorMessage = error.localizedDescription
            return nil
        }
    }

    func cancelTelegramSignIn() {
        loginPollTask?.cancel()
        loginPollTask = nil
        pendingLogin = nil
    }

    private func beginPollingLogin(client: StickerFiestaServerClient, challenge: TelegramLoginChallenge,
                                   onConnected: @escaping () -> Void) {
        loginPollTask?.cancel()
        loginPollTask = Task { [weak self] in
            guard let self else { return }
            while !Task.isCancelled {
                do {
                    let result = try await client.pollTelegramLogin(nonce: challenge.nonce)
                    switch result {
                    case .pending:
                        try await Task.sleep(for: .seconds(1.5))
                    case .approved(let token, let user):
                        try ServerSessionStore.store(ServerSession(
                            serverURL: client.baseURL.absoluteString,
                            sessionToken: token,
                            displayName: user.displayName
                        ))
                        self.pendingLogin = nil
                        self.loginPollTask = nil
                        self.notice = "Signed in as \(user.displayName)."
                        await self.reload()
                        onConnected()
                        return
                    case .expired:
                        self.pendingLogin = nil
                        self.loginPollTask = nil
                        self.errorMessage = "Sign-in expired. Tap Connect with Telegram to try again."
                        return
                    }
                } catch is CancellationError {
                    return
                } catch {
                    try? await Task.sleep(for: .seconds(2))
                }
            }
        }
    }

    func disconnect() async {
        cancelTelegramSignIn()
        _ = await perform("Signing out…") {
            if let existing = try? ServerSessionStore.read(),
               let url = URL(string: existing.serverURL) {
                try? await StickerFiestaServerClient(baseURL: url, sessionToken: existing.sessionToken).logout()
            }
            try ServerSessionStore.remove()
            return "Signed out of Telegram."
        }
    }

    func syncAll() async {
        let candidates = trackedSets
        guard !candidates.isEmpty else { return }
        _ = await perform("Checking Telegram for updates…") {
            try await self.refresh(candidates)
        }
    }

    func sync(_ id: String) async {
        _ = await perform("Refreshing the sticker set…") {
            let feed = try AppRuntime.feed()
            let library = try AppRuntime.library.get()
            _ = try await library.sync(id, from: feed)
            return "Sticker set checked."
        }
    }

    func remove(_ id: String) async {
        _ = await perform("Removing the sticker pack…") {
            try await AppRuntime.library.get().remove(id)
            try self.messagesStore?.remove(id)
            return "Sticker pack removed from Sticker Fiesta."
        }
    }

    func addToMessages(_ id: String) async {
        guard let messagesStore else { return }
        _ = await perform("Preparing stickers for Messages…") {
            let library = try AppRuntime.library.get()
            let source = try await library.stickerSources(in: id)
            try await self.messagesExporter.publish(id: id, title: source.title, stickers: source.stickers,
                                                    to: messagesStore)
            return "Open Sticker Fiesta from the + menu in a Messages conversation."
        }
    }

    func cover(_ part: StickerPack, in id: String) async -> Data? {
        try? await AppRuntime.library.get().cover(for: part, in: id)
    }

    func previewStickers(in id: String, limit: Int = 4) async -> [Data] {
        guard let library = try? AppRuntime.library.get() else { return [] }
        if let source = try? await library.stickerSources(in: id) {
            var images: [Data] = []
            var seen: Set<URL> = []
            for item in source.stickers {
                guard images.count < limit else { break }
                guard seen.insert(item.url).inserted else { continue }
                if let bytes = try? Data(contentsOf: item.url) {
                    images.append(bytes)
                }
            }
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
            let library = try AppRuntime.library.get()
            let destination = URL(string: "whatsapp://stickerPack")!
            guard UIApplication.shared.canOpenURL(destination) else {
                throw WussatError.failure("Install WhatsApp on this iPhone and try again.")
            }

            let payload = try await library.payload(for: part, in: id)
            let collection = try await library.collections().first { $0.id == id }
            let started = collection.flatMap { ImportLiveActivity.startIfNeeded(for: $0) }
            let pasteboard = UIPasteboard.general
            pasteboard.setItems([["net.whatsapp.third-party.sticker-pack": payload]], options: [
                .localOnly: true,
                .expirationDate: Date().addingTimeInterval(60)
            ])
            let pasteboardChange = pasteboard.changeCount
            let opened = await withCheckedContinuation { continuation in
                UIApplication.shared.open(destination, options: [:]) { opened in
                    continuation.resume(returning: opened)
                }
            }
            guard opened else {
                if pasteboard.changeCount == pasteboardChange { pasteboard.items = [] }
                await ImportLiveActivity.cancelStart(started)
                throw WussatError.failure("WhatsApp could not open the sticker importer.")
            }

            // WhatsApp handles confirmation after it opens and supplies no completion result.
            try await library.recordHandoff(part, in: id)
            return nil
        }
    }

    func confirmImport(_ part: StickerPack, in id: String) async {
        _ = await perform("Saving import progress…") {
            let library = try AppRuntime.library.get()
            try await library.recordConfirmation(part, in: id)
            return nil
        }
    }

    private func refresh(_ candidates: [StickerCollection]) async throws -> String {
        let library = try AppRuntime.library.get()
        let feed = try AppRuntime.feed()
        let failures = try await AppRuntime.sync(candidates, library: library, feed: feed)
        guard failures == 0 else {
            throw WussatError.failure("\(failures) of \(candidates.count) sticker sets could not sync.")
        }
        return "Tracked sets checked."
    }

    private func reload() async {
        do {
            let library = try AppRuntime.library.get()
            collections = try await library.collections()
            await ImportLiveActivity.refresh(from: library)
            let session = try ServerSessionStore.read()
            connected = session != nil
            connectedAccount = session?.displayName
            if let session {
                serverAddress = session.serverURL
            } else if let bundled = AppRuntime.bundledServerURL {
                serverAddress = bundled.absoluteString
            } else if let saved = UserDefaults.standard.string(forKey: "stickerFiestaServerURL"), !saved.isEmpty {
                serverAddress = saved
            }
            AppRuntime.scheduleBackground(enabled: connected && !trackedSets.isEmpty)
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    private func perform(_ label: String, operation: () async throws -> String?) async -> Bool {
        guard !working else { return false }
        syncLabel = label
        notice = nil
        errorMessage = nil
        defer {
            syncLabel = nil
            let waiting = waitingForCurrentAction
            waitingForCurrentAction.removeAll()
            for continuation in waiting { continuation.resume() }
        }
        do {
            notice = try await operation()
            await reload()
            return true
        } catch is CancellationError {
            await reload()
            return false
        } catch {
            await reload()
            errorMessage = error.localizedDescription
            return false
        }
    }
}

private struct ServerSession: Codable {
    let serverURL: String
    let sessionToken: String
    let displayName: String
}

private enum ServerSessionStore {
    private static let query: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: "dev.wussat.stickers",
        kSecAttrAccount as String: "telegram-session"
    ]

    static func read() throws -> ServerSession? {
        var request = query
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = result as? Data,
              let session = try? JSONDecoder().decode(ServerSession.self, from: data) else {
            throw WussatError.failure("Could not read your Telegram session from Keychain.")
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
            throw WussatError.failure("Could not save your Telegram session to Keychain.")
        }
    }

    static func remove() throws {
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw WussatError.failure("Could not remove your Telegram session from Keychain.")
        }
    }
}

@MainActor
private enum AppRuntime {
    static let backgroundID = "dev.wussat.stickers.refresh"
    static let interval: TimeInterval = 6 * 60 * 60
    static let bundledServerURL: URL? = {
        guard let raw = Bundle.main.object(forInfoDictionaryKey: "StickerFiestaServerURL") as? String else {
            return nil
        }
        return try? ServerURL.parse(raw)
    }()
    static let library: Result<StickerLibrary, Error> = Result {
        let support = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                                  appropriateFor: nil, create: true)
        var directory = support.appendingPathComponent("Sticker Library", isDirectory: true)
        let library = try StickerLibrary(root: directory, processor: StickerMedia())
        var resources = URLResourceValues()
        resources.isExcludedFromBackup = true
        try directory.setResourceValues(resources)
        return library
    }

    static func feed() throws -> any StickerFeed {
        guard let session = try ServerSessionStore.read(),
              let url = URL(string: session.serverURL) else {
            throw WussatError.failure("Sign in with Telegram in Settings first.")
        }
        return StickerFiestaServerClient(baseURL: url, sessionToken: session.sessionToken)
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
            } catch WussatError.busy {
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
                      (try? ServerSessionStore.read()) != nil else { return }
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
                let library = try Self.library.get()
                let sources = try await library.collections().filter { !$0.isFileImport }
                let session = try ServerSessionStore.read()
                scheduleBackground(enabled: session != nil && !sources.isEmpty)
                guard let session, let url = URL(string: session.serverURL), !sources.isEmpty else {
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
