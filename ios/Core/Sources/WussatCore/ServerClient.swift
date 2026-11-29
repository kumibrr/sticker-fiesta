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

public struct SendPackResult: Equatable, Sendable {
    public let publishResult: String
    public let downloadURL: URL?
    public let downloadName: String
    public let title: String
    public let stickerCount: Int

    public init(publishResult: String, downloadURL: URL?, downloadName: String, title: String, stickerCount: Int) {
        self.publishResult = publishResult
        self.downloadURL = downloadURL
        self.downloadName = downloadName
        self.title = title
        self.stickerCount = stickerCount
    }
}

public enum ServerURL {
    public static func parse(_ raw: String) throws -> URL {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            throw WussatError.failure("Enter your Sticker Fiesta server address.")
        }
        let candidate = trimmed.contains("://") ? trimmed : "https://\(trimmed)"
        guard var components = URLComponents(string: candidate),
              let scheme = components.scheme?.lowercased(),
              scheme == "https" || scheme == "http",
              let host = components.host, !host.isEmpty else {
            throw WussatError.failure("Enter a valid http:// or https:// server address.")
        }
        guard scheme == "https" || ["localhost", "127.0.0.1", "::1", "[::1]"].contains(host.lowercased()) else {
            throw WussatError.failure("Use an https:// address for a remote Sticker Fiesta server.")
        }
        components.scheme = scheme
        components.query = nil
        components.fragment = nil
        if components.path == "/" { components.path = "" }
        while components.path.hasSuffix("/") {
            components.path.removeLast()
        }
        guard let url = components.url else {
            throw WussatError.failure("Enter a valid http:// or https:// server address.")
        }
        return url
    }
}

public struct StickerFiestaServerClient: StickerFeed {
    private static let session: URLSession = {
        let settings = URLSessionConfiguration.ephemeral
        settings.timeoutIntervalForRequest = 20
        settings.timeoutIntervalForResource = 45
        return URLSession(configuration: settings, delegate: ServerNoRedirects(), delegateQueue: nil)
    }()

    public let baseURL: URL
    public let sessionToken: String?

    public init(baseURL: URL, sessionToken: String? = nil) {
        self.baseURL = baseURL
        self.sessionToken = sessionToken?.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    public func startTelegramLogin() async throws -> TelegramLoginChallenge {
        var request = makeRequest(path: "/api/auth/telegram/start", method: "POST", authenticated: false)
        request.setValue("0", forHTTPHeaderField: "Content-Length")
        let data = try await send(request, limit: 64 * 1024)
        guard let response = try? JSONDecoder().decode(StartLoginResponse.self, from: data),
              let botURL = URL(string: response.botURL),
              !response.nonce.isEmpty else {
            throw WussatError.failure("The Sticker Fiesta server returned an invalid login challenge.")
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
            throw WussatError.failure("The Sticker Fiesta server returned an unexpected sign-in response.")
        }
        switch response.status {
        case "pending":
            return .pending
        case "approved":
            guard let token = response.sessionToken, !token.isEmpty, let user = response.user else {
                throw WussatError.failure("The Sticker Fiesta server returned an incomplete sign-in session.")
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
            throw WussatError.failure("The Sticker Fiesta server returned an unexpected account response.")
        }
        return response.user
    }

    public func logout() async throws {
        var request = makeRequest(path: "/api/auth/logout", method: "POST", authenticated: true)
        request.setValue("0", forHTTPHeaderField: "Content-Length")
        _ = try await send(request, limit: 64 * 1024)
    }

    public func fetchSet(_ name: String) async throws -> RemoteSet {
        guard SetLink.isName(name) else { throw WussatError.invalidLink }
        let request = makeRequest(path: "/api/telegram/sticker-set/\(name)", method: "GET", authenticated: true)
        let data = try await send(request, limit: 1024 * 1024)
        guard let result = try? JSONDecoder().decode(ProxySetResponse.self, from: data) else {
            throw WussatError.failure("The Sticker Fiesta server returned an unexpected sticker set.")
        }
        guard !result.stickers.isEmpty, result.stickers.count <= 200 else {
            throw WussatError.failure("Telegram returned an invalid sticker count.")
        }
        let title = result.title.trimmingCharacters(in: .whitespacesAndNewlines)
        let stickers = try result.stickers.map { sticker in
            guard !sticker.fileID.isEmpty, sticker.fileID.utf8.count <= 512,
                  !sticker.uniqueID.isEmpty, sticker.uniqueID.utf8.count <= 96 else {
                throw WussatError.failure("Telegram returned incomplete sticker information.")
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
        let responseData = try await send(request, limit: 1024 * 1024)
        return try await downloadFirstExportFile(from: responseData)
    }

    public func uploadArchiveForMobile(filename: String, data: Data, title: String = "",
                                       source: String? = nil) async throws -> Data {
        let safeName = filename.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "upload.zip" : filename
        var query = [
            URLQueryItem(name: "filename", value: safeName),
            URLQueryItem(name: "receiver", value: "mobile"),
        ]
        let trimmedTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedTitle.isEmpty { query.append(URLQueryItem(name: "title", value: trimmedTitle)) }
        if let source { query.append(URLQueryItem(name: "source", value: source)) }
        var request = makeRequest(path: "/api/upload", query: query, method: "POST", authenticated: true)
        request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        request.setValue(String(data.count), forHTTPHeaderField: "Content-Length")
        request.httpBody = data
        let responseData = try await send(request, limit: 1024 * 1024)
        return try await downloadFirstExportFile(from: responseData)
    }

    public func sendPack(packData: Data, receiver: String, target: String = "", title: String = "") async throws -> SendPackResult {
        var query = [
            URLQueryItem(name: "filename", value: "pack.stickerfiesta"),
            URLQueryItem(name: "receiver", value: receiver),
        ]
        let trimmedTarget = target.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedTarget.isEmpty { query.append(URLQueryItem(name: "target", value: trimmedTarget)) }
        let trimmedTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedTitle.isEmpty { query.append(URLQueryItem(name: "title", value: trimmedTitle)) }
        var request = makeRequest(path: "/api/upload", query: query, method: "POST", authenticated: true)
        request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        request.setValue(String(packData.count), forHTTPHeaderField: "Content-Length")
        request.httpBody = packData
        let responseData = try await send(request, limit: 1024 * 1024)
        guard let export = try? JSONDecoder().decode(ExportPayloadResponse.self, from: responseData) else {
            throw WussatError.failure("The Sticker Fiesta server returned an unexpected send response.")
        }
        let publish = (export.publishResult ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let titleText = export.title ?? (trimmedTitle.isEmpty ? "Sticker pack" : trimmedTitle)
        let count = export.stickerCount ?? 0
        var downloadPath = (export.bundleURL ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        var downloadName = "\(titleText).zip"
        if downloadPath.isEmpty, let first = export.files?.first {
            downloadPath = first.url.trimmingCharacters(in: .whitespacesAndNewlines)
            downloadName = first.downloadName ?? first.name
        }
        let downloadURL: URL?
        if downloadPath.isEmpty {
            downloadURL = nil
        } else if downloadPath.hasPrefix("http://") || downloadPath.hasPrefix("https://") {
            downloadURL = URL(string: downloadPath)
        } else {
            var components = URLComponents(url: baseURL, resolvingAgainstBaseURL: false)
            let normalizedBase = (components?.path.hasSuffix("/") == true) ? String(components!.path.dropLast()) : (components?.path ?? "")
            components?.path = normalizedBase + downloadPath
            downloadURL = components?.url
        }
        return SendPackResult(
            publishResult: publish,
            downloadURL: downloadURL,
            downloadName: downloadName,
            title: titleText,
            stickerCount: count
        )
    }

    private func downloadFirstExportFile(from responseData: Data) async throws -> Data {
        guard let export = try? JSONDecoder().decode(ExportPayloadResponse.self, from: responseData),
              let first = export.files?.first,
              first.url.hasPrefix("/") else {
            throw WussatError.failure("The server did not produce a mobile pack file.")
        }
        let request = makeRequest(path: first.url, method: "GET", authenticated: false)
        return try await send(request, limit: StickerPackFile.maxFileSize)
    }

    private func makeRequest(path: String, query: [URLQueryItem] = [], method: String,
                             authenticated: Bool) -> URLRequest {
        var components = URLComponents(url: baseURL, resolvingAgainstBaseURL: false)!
        let normalizedBase = components.path.hasSuffix("/") ? String(components.path.dropLast()) : components.path
        components.path = normalizedBase + path
        if !query.isEmpty { components.queryItems = query }
        var request = URLRequest(url: components.url!)
        request.httpMethod = method
        if authenticated, let sessionToken, !sessionToken.isEmpty {
            request.setValue("Bearer \(sessionToken)", forHTTPHeaderField: "Authorization")
        }
        return request
    }

    private func send(_ request: URLRequest, limit: Int) async throws -> Data {
        let data: Data
        let response: URLResponse
        do {
            (data, response) = try await Self.session.data(for: request)
        } catch {
            try Task.checkCancellation()
            throw WussatError.failure("Could not reach the Sticker Fiesta server. Check your connection and try again.")
        }
        guard let http = response as? HTTPURLResponse else {
            throw WussatError.failure("The Sticker Fiesta server returned an unexpected response.")
        }
        if http.statusCode == 401 {
            throw WussatError.failure("Your Telegram session expired. Connect with Telegram in Settings.")
        }
        guard http.statusCode == 200 else {
            if let errorBody = try? JSONDecoder().decode(ServerErrorResponse.self, from: data),
               let message = errorBody.error, !message.isEmpty {
                throw WussatError.failure(message)
            }
            throw WussatError.failure("The Sticker Fiesta server could not complete the request.")
        }
        guard !data.isEmpty, data.count <= limit else {
            throw WussatError.failure("The server returned a file outside the supported size range.")
        }
        return data
    }
}

private final class ServerNoRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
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

private struct ExportFileEntry: Decodable {
    let name: String
    let downloadName: String?
    let url: String

    enum CodingKeys: String, CodingKey {
        case name
        case downloadName = "download_name"
        case url
    }
}

private struct ExportPayloadResponse: Decodable {
    let title: String?
    let stickerCount: Int?
    let publishResult: String?
    let bundleURL: String?
    let files: [ExportFileEntry]?

    enum CodingKeys: String, CodingKey {
        case title
        case stickerCount = "sticker_count"
        case publishResult = "publish_result"
        case bundleURL = "bundle_url"
        case files
    }
}
