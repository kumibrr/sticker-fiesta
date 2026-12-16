import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

public struct AuthenticatedUser: Codable, Equatable, Sendable {
    public let id: Int64
    public let username: String
    public let name: String

    public init(id: Int64, username: String, name: String) {
        self.id = id
        self.username = username
        self.name = name
    }

    public var displayName: String {
        if !username.isEmpty { return "@\(username)" }
        if !name.isEmpty { return name }
        return "Telegram User"
    }
}

public struct TelegramLoginChallenge: Equatable, Sendable {
    public let nonce: String
    public let botUsername: String
    public let botURL: URL
    public let expiresAt: Date

    public init(nonce: String, botUsername: String, botURL: URL, expiresAt: Date) {
        self.nonce = nonce
        self.botUsername = botUsername
        self.botURL = botURL
        self.expiresAt = expiresAt
    }
}

public enum TelegramLoginPollResult: Equatable, Sendable {
    case pending
    case approved(sessionToken: String, user: AuthenticatedUser)
    case expired
}

public struct TrackedBotPack: Equatable, Identifiable, Sendable {
    public let id: Int64
    public let source: String
    public let reference: String
    public let title: String
    public let fromTelegramBot: Bool
    public let stickerCount: Int
    public let coverURL: String?

    public init(id: Int64, source: String, reference: String, title: String, fromTelegramBot: Bool,
                stickerCount: Int = 0, coverURL: String? = nil) {
        self.id = id
        self.source = source
        self.reference = reference
        self.title = title
        self.fromTelegramBot = fromTelegramBot
        self.stickerCount = stickerCount
        self.coverURL = coverURL
    }
}

public struct ServerPublishingDestination: Identifiable, Sendable {
    public let id: String
    public let label: String
    public let description: String
    public let targetHint: String?
    public let configured: Bool
}

public struct ServerFileExportDestination: Identifiable, Sendable {
    public let id: String
    public let label: String
    public let description: String
    public let configured: Bool
}

public struct ServerImportSource: Identifiable, Sendable {
    public let id: String
    public let label: String
    public let description: String
    public let hint: String?
    public let referenceLabel: String?
    public let configured: Bool
}

public struct SendPackResult: Equatable, Sendable {
    public enum Delivery: Equatable, Sendable {
        case publication(URL)
        case report(String)
        case download(URL)
    }

    public struct ExportFile: Equatable, Identifiable, Sendable {
        public let url: URL
        public let name: String
        public let partNumber: Int?
        public let stickerCount: Int?
        public let stickerRange: ClosedRange<Int>?

        public var id: URL { url }

        public var downloadLabel: String {
            guard let partNumber, partNumber > 0 else { return name }
            let label = "Download Part \(partNumber)"
            if let stickerRange {
                return "\(label) · Stickers \(stickerRange.lowerBound)–\(stickerRange.upperBound)"
            }
            guard let stickerCount, stickerCount > 0 else { return label }
            return "\(label) · \(stickerCount) \(stickerCount == 1 ? "sticker" : "stickers")"
        }
    }

    public let publishResult: String
    public let downloadURL: URL?
    public let downloadName: String
    public let title: String
    public let stickerCount: Int
    public let downloads: [ExportFile]
    public let downloadNotice: String?
    public let handoffInstructions: String?

    public var bundleDownloadURL: URL? {
        guard let first = downloads.first, downloadURL != first.url else { return nil }
        return downloadURL
    }

    public var hasDownloadChoices: Bool { downloads.count > 1 || bundleDownloadURL != nil }

    public var publicationURL: URL? {
        guard publishResult.rangeOfCharacter(from: .whitespacesAndNewlines) == nil,
              let components = URLComponents(string: publishResult),
              components.scheme == "https",
              let host = components.host, !host.isEmpty,
              components.user == nil, components.password == nil else { return nil }
        return components.url
    }

    public var delivery: Delivery? {
        if let publicationURL { return .publication(publicationURL) }
        if !publishResult.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return .report(publishResult)
        }
        if let downloadURL { return .download(downloadURL) }
        return nil
    }

    public init(publishResult: String, downloadURL: URL?, downloadName: String, title: String, stickerCount: Int,
                downloads: [ExportFile] = [], downloadNotice: String? = nil, handoffInstructions: String? = nil) {
        self.publishResult = publishResult
        self.downloadURL = downloadURL
        self.downloadName = downloadName
        self.title = title
        self.stickerCount = stickerCount
        self.downloads = downloads
        self.downloadNotice = downloadNotice
        self.handoffInstructions = handoffInstructions
    }
}

public enum ServerURL {
    public static func parse(_ raw: String) throws -> URL {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            throw StickerFiestaError.failure("Enter your Sticker Fiesta server address.")
        }
        let candidate = trimmed.contains("://") ? trimmed : "https://\(trimmed)"
        guard var components = URLComponents(string: candidate),
              let scheme = components.scheme?.lowercased(),
              scheme == "https" || scheme == "http",
              let host = components.host, !host.isEmpty else {
            throw StickerFiestaError.failure("Enter a valid http:// or https:// server address.")
        }
        guard scheme == "https" || ["localhost", "127.0.0.1", "::1", "[::1]"].contains(host.lowercased()) else {
            throw StickerFiestaError.failure("Use an https:// address for a remote Sticker Fiesta server.")
        }
        components.scheme = scheme
        components.query = nil
        components.fragment = nil
        if components.path == "/" { components.path = "" }
        while components.path.hasSuffix("/") {
            components.path.removeLast()
        }
        guard let url = components.url else {
            throw StickerFiestaError.failure("Enter a valid http:// or https:// server address.")
        }
        return url
    }
}

public struct StickerFiestaServerClient: StickerFeed {
    private static let session = makeSession(requestTimeout: 20, resourceTimeout: 45, cacheCapacity: 32 * 1024 * 1024)
    private static let packTransferDelegate = ServerSessionDelegate()
    private static let packTransferSession = makeSession(requestTimeout: 180, resourceTimeout: 240,
                                                         delegate: packTransferDelegate)
    private static let publishUnconfirmed = "Publishing could not be confirmed. Check the destination before trying again."
    private static let unsupportedSize = "The server returned a file outside the supported size range."

    private static func makeSession(requestTimeout: TimeInterval, resourceTimeout: TimeInterval,
                                    cacheCapacity: Int = 0,
                                    delegate: ServerSessionDelegate = ServerSessionDelegate()) -> URLSession {
        let settings = URLSessionConfiguration.ephemeral
        settings.timeoutIntervalForRequest = requestTimeout
        settings.timeoutIntervalForResource = resourceTimeout
        settings.httpMaximumConnectionsPerHost = 8
        // Keep cacheable sticker responses in memory and leave freshness and Vary handling to URLSession.
        settings.urlCache = cacheCapacity > 0
            ? URLCache(memoryCapacity: cacheCapacity, diskCapacity: 0, diskPath: nil)
            : nil
        return URLSession(configuration: settings, delegate: delegate, delegateQueue: nil)
    }

    public let baseURL: URL
    public let sessionToken: String?

    public init(baseURL: URL, sessionToken: String? = nil) {
        self.baseURL = baseURL
        self.sessionToken = sessionToken?.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    public func publishingDestinations() async throws -> [ServerPublishingDestination] {
        let data = try await providerCatalog()
        return try Self.decodePublishingDestinations(data)
    }

    public func fileExportDestinations() async throws -> [ServerFileExportDestination] {
        let data = try await providerCatalog()
        return try Self.decodeFileExportDestinations(data)
    }

    public func importSources() async throws -> [ServerImportSource] {
        let data = try await providerCatalog()
        return try Self.decodeImportSources(data)
    }

    private func providerCatalog() async throws -> Data {
        let request = makeRequest(path: "/api/providers", method: "GET", authenticated: false)
        return try await send(request, limit: 1024 * 1024)
    }

    static func decodePublishingDestinations(_ data: Data) throws -> [ServerPublishingDestination] {
        let entries = try decodeProviderEntries(data, at: \.receivers).filter { $0.category == "publish" }
        return normalizedProviders(entries).map { id, label, entry in
            ServerPublishingDestination(id: id, label: label, description: entry.description ?? "",
                                        targetHint: nonEmptyText(entry.targetHint), configured: entry.configured ?? true)
        }
    }

    static func decodeFileExportDestinations(_ data: Data) throws -> [ServerFileExportDestination] {
        let entries = try decodeProviderEntries(data, at: \.receivers).filter { entry in
            let category = nonEmptyText(entry.category) ?? "download"
            return entry.id != "mobile" && (category == "download" || category == "whatsapp")
        }
        return normalizedProviders(entries).map { id, label, entry in
            ServerFileExportDestination(id: id, label: label, description: entry.description ?? "",
                                        configured: entry.configured ?? true)
        }
    }

    static func decodeImportSources(_ data: Data) throws -> [ServerImportSource] {
        let entries = try decodeProviderEntries(data, at: \.sources)
        return normalizedProviders(entries).map { id, label, entry in
            ServerImportSource(id: id, label: label, description: entry.description ?? "",
                               hint: nonEmptyText(entry.hint), referenceLabel: nonEmptyText(entry.referenceLabel),
                               configured: entry.configured ?? true)
        }
    }

    private static func decodeProviderEntries(_ data: Data,
        at key: KeyPath<ProviderCatalogResponse, [ProviderCatalogResponse.Entry]?>
    ) throws -> [ProviderCatalogResponse.Entry] {
        let catalog = try? JSONDecoder().decode(ProviderCatalogResponse.self, from: data)
        guard let entries = catalog?[keyPath: key] else {
            throw StickerFiestaError.failure("The Sticker Fiesta server returned an invalid provider catalog.")
        }
        return entries
    }

    private static func nonEmptyText(_ text: String?) -> String? {
        guard let value = text?.trimmingCharacters(in: .whitespacesAndNewlines), !value.isEmpty else { return nil }
        return value
    }

    private static func normalizedProviders(_ entries: [ProviderCatalogResponse.Entry])
        -> [(id: String, label: String, entry: ProviderCatalogResponse.Entry)] {
        var seen = Set<String>()
        let providers = entries.compactMap { entry -> (String, String, ProviderCatalogResponse.Entry)? in
            guard let id = entry.id,
                  id.range(of: #"\A[a-z0-9][a-z0-9_-]{0,63}\z"#, options: .regularExpression) != nil,
                  let label = nonEmptyText(entry.label), seen.insert(id).inserted else { return nil }
            return (id, label, entry)
        }
        return providers.filter { $0.2.configured != false } + providers.filter { $0.2.configured == false }
    }

    public func startTelegramLogin() async throws -> TelegramLoginChallenge {
        var request = makeRequest(path: "/api/auth/telegram/start", method: "POST", authenticated: false)
        request.setValue("0", forHTTPHeaderField: "Content-Length")
        let data = try await send(request, limit: 64 * 1024)
        guard let response = try? JSONDecoder().decode(StartLoginResponse.self, from: data),
              let botURL = URL(string: response.botURL),
              !response.nonce.isEmpty else {
            throw StickerFiestaError.failure("The Sticker Fiesta server returned an invalid login challenge.")
        }
        return TelegramLoginChallenge(
            nonce: response.nonce,
            botUsername: response.botUsername,
            botURL: botURL,
            expiresAt: Date(timeIntervalSince1970: TimeInterval(response.expiresAt))
        )
    }

    public func pollTelegramLogin(nonce: String) async throws -> TelegramLoginPollResult {
        let request = makeRequest(
            path: "/api/auth/telegram/poll",
            query: [URLQueryItem(name: "nonce", value: nonce)],
            method: "GET",
            authenticated: false
        )
        let data = try await send(request, limit: 64 * 1024)
        guard let response = try? JSONDecoder().decode(PollLoginResponse.self, from: data) else {
            throw StickerFiestaError.failure("The Sticker Fiesta server returned an unexpected sign-in response.")
        }
        switch response.status {
        case "pending":
            return .pending
        case "approved":
            guard let token = response.sessionToken, !token.isEmpty, let user = response.user else {
                throw StickerFiestaError.failure("The Sticker Fiesta server returned an incomplete sign-in session.")
            }
            return .approved(sessionToken: token, user: user)
        default:
            return .expired
        }
    }

    public func checkSession() async throws -> AuthenticatedUser {
        let request = makeRequest(path: "/api/auth/me", method: "GET", authenticated: true)
        let data = try await send(request, limit: 64 * 1024)
        guard let response = try? JSONDecoder().decode(MeResponse.self, from: data) else {
            throw StickerFiestaError.failure("The Sticker Fiesta server returned an unexpected account response.")
        }
        return response.user
    }

    public func logout() async throws {
        var request = makeRequest(path: "/api/auth/logout", method: "POST", authenticated: true)
        request.setValue("0", forHTTPHeaderField: "Content-Length")
        _ = try await send(request, limit: 64 * 1024)
    }

    public func deleteAccount() async throws {
        let request = makeRequest(path: "/api/auth/account", method: "DELETE", authenticated: true)
        _ = try await send(request, limit: 64 * 1024)
    }

    public func trackedTelegramPacks() async throws -> [TrackedBotPack] {
        let request = makeRequest(path: "/api/tracked", method: "GET", authenticated: true)
        let data = try await send(request, limit: 512 * 1024)
        struct TrackedResponse: Decodable {
            struct Item: Decodable {
                let id: Int64
                let source: String
                let reference: String
                let title: String
                let from_telegram_bot: Bool?
                let sticker_count: Int?
                let cover_url: String?
            }
            let items: [Item]
        }
        guard let decoded = try? JSONDecoder().decode(TrackedResponse.self, from: data) else {
            throw StickerFiestaError.failure("The Sticker Fiesta server returned an unexpected tracked pack list.")
        }
        return decoded.items
            .filter { $0.source == "telegram" && SetLink.isName($0.reference) }
            .map {
                TrackedBotPack(
                    id: $0.id,
                    source: $0.source,
                    reference: $0.reference,
                    title: $0.title,
                    fromTelegramBot: $0.from_telegram_bot ?? false,
                    stickerCount: $0.sticker_count ?? 0,
                    coverURL: $0.cover_url
                )
            }
    }

    public func fetchCover(path: String) async throws -> Data {
        let request = makeRequest(path: path, method: "GET", authenticated: true)
        return try await send(request, limit: 512 * 1024)
    }

    public func registerTrackedTelegramPack(reference: String, title: String? = nil, stickerCount: Int? = nil) async {
        struct Payload: Encodable {
            let reference: String
            let title: String?
            let sticker_count: Int?
        }
        guard let body = try? JSONEncoder().encode(Payload(reference: reference, title: title, sticker_count: stickerCount)) else {
            return
        }
        var request = makeRequest(path: "/api/tracked/register", method: "POST", authenticated: true)
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = body
        _ = try? await send(request, limit: 64 * 1024)
    }

    public func fetchSet(_ name: String) async throws -> RemoteSet {
        guard SetLink.isName(name) else { throw StickerFiestaError.invalidLink }
        let request = makeRequest(path: "/api/telegram/sticker-set/\(name)", method: "GET", authenticated: true)
        let data = try await send(request, limit: 1024 * 1024)
        guard let result = try? JSONDecoder().decode(ProxySetResponse.self, from: data) else {
            throw StickerFiestaError.failure("The Sticker Fiesta server returned an unexpected sticker set.")
        }
        guard !result.stickers.isEmpty, result.stickers.count <= 200 else {
            throw StickerFiestaError.failure("Telegram returned an invalid sticker count.")
        }
        let title = result.title.trimmingCharacters(in: .whitespacesAndNewlines)
        let stickers = try result.stickers.map { sticker in
            guard !sticker.fileID.isEmpty, sticker.fileID.utf8.count <= 512,
                  !sticker.uniqueID.isEmpty, sticker.uniqueID.utf8.count <= 96 else {
                throw StickerFiestaError.failure("Telegram returned incomplete sticker information.")
            }
            return RemoteSticker(
                fileID: sticker.fileID,
                uniqueID: sticker.uniqueID,
                emoji: sticker.emoji ?? "",
                format: sticker.format
            )
        }
        return RemoteSet(title: title.isEmpty ? name : title, stickers: stickers)
    }

    public func fetchSticker(_ sticker: RemoteSticker) async throws -> Data {
        let request = makeRequest(
            path: "/api/telegram/file",
            query: [URLQueryItem(name: "file_id", value: sticker.fileID)],
            method: "GET",
            authenticated: true
        )
        return try await send(request, limit: 2 * 1024 * 1024)
    }

    public func fetchMobilePack(source: String, reference: String, title: String = "") async throws -> Data {
        var request = makeRequest(path: "/api/convert", method: "POST", authenticated: true)
        var body: [String: String] = [
            "source": source,
            "reference": reference,
            "receiver": "mobile",
        ]
        if !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            body["title"] = title.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        let encoded = try JSONEncoder().encode(body)
        request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        request.setValue(String(encoded.count), forHTTPHeaderField: "Content-Length")
        request.httpBody = encoded
        let responseData = try await send(request, limit: 1024 * 1024, over: Self.packTransferSession)
        return try await downloadFirstExportFile(from: responseData)
    }

    public func uploadArchiveForMobile(_ archive: StickerImportSnapshot, title: String = "",
                                       source: String? = nil,
                                       choosePack: (@Sendable ([ArchivePackChoice]) async -> String?)? = nil) async throws -> Data {
        defer { withExtendedLifetime(archive) {} }
        let filename = archive.filename.trimmingCharacters(in: .whitespacesAndNewlines)
        var query = [
            URLQueryItem(name: "filename", value: filename.isEmpty ? "upload.zip" : filename),
            URLQueryItem(name: "receiver", value: "mobile"),
        ]
        let trimmedTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedTitle.isEmpty { query.append(URLQueryItem(name: "title", value: trimmedTitle)) }
        if let source { query.append(URLQueryItem(name: "source", value: source)) }
        func submit(selection: String? = nil) async throws -> Data {
            var parameters = query
            let awaitingChoice = choosePack != nil && selection == nil
            if awaitingChoice { parameters.append(URLQueryItem(name: "hold_for_selection", value: "1")) }
            if let selection { parameters.append(URLQueryItem(name: "selection", value: selection)) }
            return try await upload(archive.fileURL, byteCount: archive.byteCount, query: parameters,
                                    handlesArchiveSelection: awaitingChoice)
        }

        let responseData: Data
        do {
            responseData = try await submit()
        } catch ArchiveUploadResponseError.choose(let selection) {
            guard let choosePack, let id = await choosePack(selection.choices) else { throw CancellationError() }
            try Task.checkCancellation()
            guard selection.choices.contains(where: { $0.id == id }) else {
                throw StickerFiestaError.failure("The selected pack is not in this archive.")
            }
            if let token = selection.token, !token.isEmpty {
                do {
                    let result = try await selectUploadedArchive(id, token: token, title: trimmedTitle)
                    return try await downloadFirstExportFile(from: result)
                } catch ArchiveUploadResponseError.expired {
                    // The temporary server upload expired. The approved local snapshot is still available.
                }
            }
            responseData = try await submit(selection: id)
        }
        return try await downloadFirstExportFile(from: responseData)
    }

    private func selectUploadedArchive(_ id: String, token: String, title: String) async throws -> Data {
        var request = makeRequest(path: "/api/upload/select", method: "POST", authenticated: true)
        let body = try JSONEncoder().encode([
            "upload_token": token, "selection": id, "receiver": "mobile", "title": title,
        ])
        request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        request.setValue(String(body.count), forHTTPHeaderField: "Content-Length")
        request.httpBody = body
        return try await send(request, limit: 1024 * 1024, over: Self.packTransferSession, handlesArchiveSelection: true)
    }

    public func sendPack(_ pack: StickerExportFile, receiver: String, target: String = "") async throws -> SendPackResult {
        defer { withExtendedLifetime(pack) {} }
        var query = [
            URLQueryItem(name: "filename", value: "pack.stickerfiesta"),
            URLQueryItem(name: "receiver", value: receiver),
        ]
        let trimmedTarget = target.trimmingCharacters(in: .whitespacesAndNewlines)
        let publishing = !trimmedTarget.isEmpty
        if publishing { query.append(URLQueryItem(name: "target", value: trimmedTarget)) }
        let trimmedTitle = pack.title.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedTitle.isEmpty { query.append(URLQueryItem(name: "title", value: trimmedTitle)) }
        let responseData = try await upload(pack.url, byteCount: pack.byteCount, query: query, publishing: publishing)
        return try decodeSendResult(responseData, title: trimmedTitle, publishing: publishing)
    }

    func decodeSendResult(_ responseData: Data, title: String, publishing: Bool) throws -> SendPackResult {
        guard let export = try? JSONDecoder().decode(ExportPayloadResponse.self, from: responseData) else {
            throw StickerFiestaError.failure(publishing ? Self.publishUnconfirmed : "The Sticker Fiesta server returned an unexpected send response.")
        }
        let publish = (export.publishResult ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if publishing && publish.isEmpty { throw StickerFiestaError.failure(Self.publishUnconfirmed) }
        let titleText = Self.nonEmptyText(export.title) ?? Self.nonEmptyText(title) ?? "Sticker pack"
        let count = export.stickerCount ?? 0
        let partCount = export.receiver == "whatsapp" ? export.partCount ?? 0 : 0
        let ranges = export.partRanges ?? []
        let hasPartRanges = partCount > 1 && ranges.count == partCount
        let defaultName = "\(titleText).zip"
        var seen = Set<URL>()
        let downloads = (export.files ?? []).compactMap { file -> SendPackResult.ExportFile? in
            guard let url = exportURL(file.url), seen.insert(url).inserted else { return nil }
            let name = Self.nonEmptyText(file.downloadName) ?? Self.nonEmptyText(file.name) ?? defaultName
            let part = file.partNumber ?? 0
            let range = hasPartRanges && part > 0 && part <= ranges.count
                ? ranges[part - 1].matching(count: file.stickerCount, total: count) : nil
            return SendPackResult.ExportFile(url: url, name: name, partNumber: file.partNumber,
                                             stickerCount: file.stickerCount, stickerRange: range)
        }
        let notice: String?
        if export.files != nil, partCount > 1, downloads.count < partCount {
            notice = "\(downloads.count) of \(partCount) parts are available."
        } else if (export.missingFileCount ?? 0) > 0 {
            notice = "Some export files are unavailable."
        } else {
            notice = nil
        }
        let bundle = notice == nil ? exportURL(export.bundleURL) : nil
        let downloadURL = bundle ?? downloads.first?.url
        let handoff = downloadURL == nil ? nil : Self.nonEmptyText(export.handoff)
        let unzip = bundle != nil && !hasPartRanges ? "If you download the combined ZIP, unzip it first. " : ""
        let result = SendPackResult(
            publishResult: publish,
            downloadURL: downloadURL,
            downloadName: bundle == nil ? downloads.first?.name ?? defaultName : defaultName,
            title: titleText,
            stickerCount: count,
            downloads: downloads,
            downloadNotice: notice,
            handoffInstructions: handoff.map { unzip + $0 }
        )
        guard result.delivery != nil else {
            throw StickerFiestaError.failure(notice == nil ? "The server did not return a file to download."
                                      : "The export files are unavailable. Export the pack again.")
        }
        return result
    }

    private func exportURL(_ raw: String?) -> URL? {
        guard let path = Self.nonEmptyText(raw), let link = URLComponents(string: path),
              link.user == nil, link.password == nil else { return nil }
        if let scheme = link.scheme?.lowercased() {
            guard ["http", "https"].contains(scheme), let host = link.host, !host.isEmpty else { return nil }
            return link.url
        }
        guard path.hasPrefix("/"), !path.hasPrefix("//"), link.host == nil,
              var base = URLComponents(url: baseURL, resolvingAgainstBaseURL: false) else { return nil }
        let prefix = base.percentEncodedPath.hasSuffix("/") ? String(base.percentEncodedPath.dropLast()) : base.percentEncodedPath
        base.percentEncodedPath = prefix + link.percentEncodedPath
        base.percentEncodedQuery = link.percentEncodedQuery
        base.percentEncodedFragment = link.percentEncodedFragment
        return base.url
    }

    private func upload(_ file: URL, byteCount: Int, query: [URLQueryItem], publishing: Bool = false,
                        handlesArchiveSelection: Bool = false) async throws -> Data {
        var request = makeRequest(path: "/api/upload", query: query, method: "POST", authenticated: true)
        request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        request.setValue(String(byteCount), forHTTPHeaderField: "Content-Length")
        return try await send(request, limit: 1024 * 1024, over: Self.packTransferSession,
                              publishing: publishing, uploading: file, handlesArchiveSelection: handlesArchiveSelection)
    }

    private func downloadFirstExportFile(from responseData: Data) async throws -> Data {
        guard let export = try? JSONDecoder().decode(ExportPayloadResponse.self, from: responseData),
              let path = export.files?.first?.url, path.hasPrefix("/"), !path.hasPrefix("//"),
              let url = exportURL(path) else {
            throw StickerFiestaError.failure("The server did not produce a mobile pack file.")
        }
        let request = URLRequest(url: url)
        return try await send(request, limit: StickerPackFile.maxFileSize, over: Self.packTransferSession,
                              downloadToFile: true)
    }

    private func makeRequest(path: String, query: [URLQueryItem] = [], method: String,
                             authenticated: Bool) -> URLRequest {
        var components = URLComponents(url: baseURL, resolvingAgainstBaseURL: false)!
        let normalizedBase = components.path.hasSuffix("/") ? String(components.path.dropLast()) : components.path
        components.path = normalizedBase + path
        if !query.isEmpty {
            components.queryItems = query
            // The server parses query items as form data, where an unescaped plus is a space.
            components.percentEncodedQuery = components.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        }
        var request = URLRequest(url: components.url!)
        request.httpMethod = method
        if authenticated, let sessionToken, !sessionToken.isEmpty {
            request.setValue("Bearer \(sessionToken)", forHTTPHeaderField: "Authorization")
        }
        return request
    }

    private func send(_ request: URLRequest, limit: Int, over session: URLSession = Self.session,
                      publishing: Bool = false, downloadToFile: Bool = false, uploading file: URL? = nil,
                      handlesArchiveSelection: Bool = false) async throws -> Data {
        var request = request
        request.timeoutInterval = session.configuration.timeoutIntervalForRequest
        let unconfirmed = publishing ? Self.publishUnconfirmed : nil
        let data: Data
        let response: URLResponse
        do {
            if let file {
                (data, response) = try await session.upload(for: request, fromFile: file)
            } else if downloadToFile {
                (data, response) = try await download(request, limit: limit)
            } else {
                (data, response) = try await session.data(for: request)
            }
        } catch let error as StickerFiestaError {
            try Task.checkCancellation()
            throw error
        } catch {
            try Task.checkCancellation()
            if let unconfirmed { throw StickerFiestaError.failure(unconfirmed) }
            let message = "Could not reach the Sticker Fiesta server. Check your connection and try again."
            if let network = error as? URLError { throw StickerFiestaError.transport(message, network.code) }
            throw StickerFiestaError.failure(message)
        }
        guard let http = response as? HTTPURLResponse else {
            throw StickerFiestaError.failure(unconfirmed ?? "The Sticker Fiesta server returned an unexpected response.")
        }
        if http.statusCode == 401 {
            throw StickerFiestaError.failure("To sign in, open Add from a link and choose Telegram as the source.")
        }
        if http.statusCode >= 500, let unconfirmed { throw StickerFiestaError.failure(unconfirmed) }
        guard http.statusCode == 200 else {
            if handlesArchiveSelection, data.count <= limit,
               let error = ArchiveUploadResponseError.decode(status: http.statusCode, data: data) {
                throw error
            }
            if let errorBody = try? JSONDecoder().decode(ServerErrorResponse.self, from: data),
               let message = errorBody.error, !message.isEmpty {
                throw StickerFiestaError.failure(message)
            }
            throw StickerFiestaError.failure(unconfirmed ?? "The Sticker Fiesta server could not complete the request.")
        }
        guard !data.isEmpty, data.count <= limit else {
            throw StickerFiestaError.failure(unconfirmed ?? Self.unsupportedSize)
        }
        return data
    }

    private func download(_ request: URLRequest, limit: Int) async throws -> (Data, URLResponse) {
        let files = FileManager.default
        let file = files.temporaryDirectory.appendingPathComponent("StickerFiesta-\(UUID().uuidString).download")
        guard files.createFile(atPath: file.path, contents: nil, attributes: [.posixPermissions: 0o600]) else {
            throw CocoaError(.fileWriteUnknown)
        }
        defer { try? files.removeItem(at: file) }
        let output = try FileHandle(forWritingTo: file)
        defer { try? output.close() }
        let download = PackDownload(output: output, limit: limit, sizeError: Self.unsupportedSize)
        let response = try await download.load(request, over: Self.packTransferSession, delegate: Self.packTransferDelegate)
        try Task.checkCancellation()
        return (try Data(contentsOf: file, options: .mappedIfSafe), response)
    }
}

private final class ServerSessionDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var downloads: [Int: PackDownload] = [:]

    func register(_ download: PackDownload, for task: URLSessionDataTask) {
        lock.withLock { downloads[task.taskIdentifier] = download }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        let download = lock.withLock { downloads[dataTask.taskIdentifier] }
        let allowed = download?.accepts(response) ?? true
        completionHandler(allowed ? .allow : .cancel)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        let download = lock.withLock { downloads[dataTask.taskIdentifier] }
        download?.receive(data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let download = lock.withLock { downloads.removeValue(forKey: task.taskIdentifier) }
        download?.complete(response: task.response, error: error)
    }
}

private final class PackDownload: @unchecked Sendable {
    private let output: FileHandle
    private let limit: Int
    private let sizeError: String
    private let lock = NSLock()
    private var task: URLSessionDataTask?
    private var cancelled = false
    private var completion: CheckedContinuation<URLResponse, Error>?
    private var bytesWritten = 0

    init(output: FileHandle, limit: Int, sizeError: String) {
        self.output = output
        self.limit = limit
        self.sizeError = sizeError
    }

    func load(_ request: URLRequest, over session: URLSession, delegate: ServerSessionDelegate) async throws -> URLResponse {
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                lock.withLock {
                    if cancelled {
                        continuation.resume(throwing: CancellationError())
                        return
                    }
                    completion = continuation
                    let task = session.dataTask(with: request)
                    self.task = task
                    delegate.register(self, for: task)
                    task.resume()
                }
            }
        } onCancel: {
            self.finish(.failure(CancellationError()), cancelTask: true)
        }
    }

    func accepts(_ response: URLResponse) -> Bool {
        guard response.expectedContentLength <= Int64(limit) else {
            finish(.failure(StickerFiestaError.failure(sizeError)))
            return false
        }
        return true
    }

    func receive(_ data: Data) {
        let failure = lock.withLock { () -> Error? in
            guard completion != nil else { return nil }
            guard data.count <= limit - bytesWritten else { return StickerFiestaError.failure(sizeError) }
            do {
                try output.write(contentsOf: data)
                bytesWritten += data.count
                return nil
            } catch {
                return error
            }
        }
        if let failure { finish(.failure(failure), cancelTask: true) }
    }

    func complete(response: URLResponse?, error: Error?) {
        if let error {
            finish(.failure(error))
        } else if let response {
            finish(.success(response))
        } else {
            finish(.failure(URLError(.badServerResponse)))
        }
    }

    private func finish(_ result: Result<URLResponse, Error>, cancelTask: Bool = false) {
        let (pending, task) = lock.withLock {
            if cancelTask { cancelled = true }
            let pending = completion
            let task = self.task
            completion = nil
            self.task = nil
            return (pending, task)
        }
        if cancelTask { task?.cancel() }
        pending?.resume(with: result)
    }
}

private struct StartLoginResponse: Decodable {
    let nonce: String
    let botUsername: String
    let botURL: String
    let expiresAt: Int

    enum CodingKeys: String, CodingKey {
        case nonce
        case botUsername = "bot_username"
        case botURL = "bot_url"
        case expiresAt = "expires_at"
    }
}

private struct PollLoginResponse: Decodable {
    let status: String
    let sessionToken: String?
    let user: AuthenticatedUser?

    enum CodingKeys: String, CodingKey {
        case status
        case sessionToken = "session_token"
        case user
    }
}

private struct MeResponse: Decodable {
    let user: AuthenticatedUser
}

private struct ServerErrorResponse: Decodable {
    let error: String?
    let uploadExpired: Bool?

    private enum CodingKeys: String, CodingKey {
        case error
        case uploadExpired = "upload_expired"
    }
}

enum ArchiveUploadResponseError: Error {
    struct Selection: Decodable, Sendable {
        let choices: [ArchivePackChoice]
        let token: String?

        private enum CodingKeys: String, CodingKey {
            case choices = "pack_choices"
            case token = "upload_token"
        }
    }

    case choose(Selection)
    case expired

    static func decode(status: Int, data: Data) -> Self? {
        let decoder = JSONDecoder()
        if status == 404, (try? decoder.decode(ServerErrorResponse.self, from: data))?.uploadExpired == true {
            return .expired
        }
        guard status == 422, let selection = try? decoder.decode(Selection.self, from: data),
              !selection.choices.isEmpty,
              Set(selection.choices.map(\.id)).count == selection.choices.count,
              selection.choices.allSatisfy({ !$0.id.isEmpty && !$0.label.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty })
        else { return nil }
        return .choose(selection)
    }
}

private struct ProxySetResponse: Decodable {
    let title: String
    let stickers: [ProxyStickerResponse]
}

private struct ProxyStickerResponse: Decodable {
    let fileID: String
    let uniqueID: String
    let emoji: String?
    let isAnimated: Bool
    let isVideo: Bool

    var format: StickerFormat { isAnimated ? .tgs : (isVideo ? .webm : .still) }

    enum CodingKeys: String, CodingKey {
        case fileID = "file_id"
        case uniqueID = "file_unique_id"
        case emoji
        case isAnimated = "is_animated"
        case isVideo = "is_video"
    }
}

private struct ProviderCatalogResponse: Decodable {
    let sources: [Entry]?
    let receivers: [Entry]?

    struct Entry: Decodable {
        let id: String?
        let label: String?
        let category: String?
        let description: String?
        let targetHint: String?
        let hint: String?
        let referenceLabel: String?
        let configured: Bool?

        enum CodingKeys: String, CodingKey {
            case id, label, category, description, hint, configured
            case targetHint = "target_hint"
            case referenceLabel = "reference_label"
        }
    }
}

private struct ExportFileEntry: Decodable {
    let name: String?
    let downloadName: String?
    let url: String?
    let partNumber: Int?
    let stickerCount: Int?

    enum CodingKeys: String, CodingKey {
        case name
        case downloadName = "download_name"
        case partNumber = "part_number"
        case stickerCount = "sticker_count"
        case url
    }
}

private struct ExportPartRange: Decodable {
    let first: Int
    let last: Int

    func matching(count: Int?, total: Int) -> ClosedRange<Int>? {
        guard first > 0, last >= first, last <= total, last - first + 1 == count else { return nil }
        return first...last
    }
}

private struct ExportPayloadResponse: Decodable {
    let title: String?
    let stickerCount: Int?
    let receiver: String?
    let partCount: Int?
    let partRanges: [ExportPartRange]?
    let missingFileCount: Int?
    let handoff: String?
    let publishResult: String?
    let bundleURL: String?
    let files: [ExportFileEntry]?

    enum CodingKeys: String, CodingKey {
        case title, receiver, handoff
        case stickerCount = "sticker_count"
        case partCount = "part_count"
        case partRanges = "part_ranges"
        case missingFileCount = "missing_file_count"
        case publishResult = "publish_result"
        case bundleURL = "bundle_url"
        case files
    }
}
