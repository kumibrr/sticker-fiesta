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
    @Published private(set) var syncLabel: String?
    @Published private(set) var notice: String?
    @Published var errorMessage: String?

    private let messagesStore = MessagesStickerStore.configured()
    private let messagesExporter = MessagesExporter()
    private var waitingForCurrentAction: [CheckedContinuation<Void, Never>] = []

    var working: Bool { syncLabel != nil }
    var supportsMessages: Bool { messagesStore != nil }
    var trackedSets: [StickerCollection] { collections.filter { !$0.isFileImport } }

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

    func importFile(_ url: URL) async -> String? {
        let access = url.startAccessingSecurityScopedResource()
        defer { if access { url.stopAccessingSecurityScopedResource() } }
        while working {
            await withCheckedContinuation { waitingForCurrentAction.append($0) }
        }
        var collectionID: String?
        let imported = await perform("Importing the sticker pack…") {
            let library = try AppRuntime.library.get()
            let collection = try await library.importFile(url)
            collectionID = collection.id
            return "Sticker pack is ready."
        }
        return imported ? collectionID : nil
    }

    func setToken(_ token: String) async -> Bool {
        await perform("Checking the Telegram token…") {
            let client = try TelegramClient(token: token)
            try await client.checkToken()
            try BotToken.store(token.trimmingCharacters(in: .whitespacesAndNewlines))
            return "Telegram bot connected."
        }
    }

    func disconnect() async {
        _ = await perform("Disconnecting Telegram…") {
            try BotToken.remove()
            return "Telegram bot disconnected."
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
            connected = try BotToken.read() != nil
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

private enum BotToken {
    private static let query: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: "dev.wussat.stickers",
        kSecAttrAccount as String: "telegram-bot"
    ]

    static func read() throws -> String? {
        var request = query
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = result as? Data,
              let token = String(data: data, encoding: .utf8) else {
            throw WussatError.failure("Could not read the Telegram token from Keychain.")
        }
        return token
    }

    static func store(_ token: String) throws {
        let data = Data(token.utf8)
        let attributes = [kSecValueData as String: data]
        var status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if status == errSecItemNotFound {
            var item = query
            item[kSecValueData as String] = data
            item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            status = SecItemAdd(item as CFDictionary, nil)
        }
        guard status == errSecSuccess else {
            throw WussatError.failure("Could not save the Telegram token to Keychain.")
        }
    }

    static func remove() throws {
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw WussatError.failure("Could not remove the Telegram token from Keychain.")
        }
    }
}

@MainActor
private enum AppRuntime {
    static let backgroundID = "dev.wussat.stickers.refresh"
    static let interval: TimeInterval = 6 * 60 * 60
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

    static func feed() throws -> TelegramClient {
        guard let token = try BotToken.read() else {
            throw WussatError.failure("Connect a Telegram bot in Settings first.")
        }
        return try TelegramClient(token: token)
    }

    static func sync(_ sources: [StickerCollection], library: StickerLibrary,
                     feed: TelegramClient) async throws -> Int {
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
                      (try? BotToken.read()) != nil else { return }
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
                let token = try BotToken.read()
                scheduleBackground(enabled: token != nil && !sources.isEmpty)
                guard let token, !sources.isEmpty else {
                    processing.setTaskCompleted(success: true)
                    return
                }
                let client = try TelegramClient(token: token)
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
