import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

public enum StickerFormat: String, Codable, Sendable {
    case still, tgs, webm
}

public struct RemoteSticker: Sendable {
    public let fileID: String
    public let uniqueID: String
    public let emoji: String
    public let format: StickerFormat

    public init(fileID: String, uniqueID: String, emoji: String, format: StickerFormat) {
        self.fileID = fileID
        self.uniqueID = uniqueID
        self.emoji = emoji
        self.format = format
    }
}

public struct RemoteSet: Sendable {
    public let title: String
    public let stickers: [RemoteSticker]

    public init(title: String, stickers: [RemoteSticker]) {
        self.title = title
        self.stickers = stickers
    }
}

public protocol StickerFeed: Sendable {
    func fetchSet(_ name: String) async throws -> RemoteSet
    func fetchSticker(_ sticker: RemoteSticker) async throws -> Data
}

public protocol StickerProcessor: Sendable {
    func convert(_ data: Data, format: StickerFormat, animated: Bool) async throws -> Data
    func tray(from sticker: Data) async throws -> Data
}

public enum StickerFiestaError: LocalizedError, Sendable {
    case invalidLink, invalidToken, packMissing, busy, outdated
    case failure(String)
    case transport(String, URLError.Code)

    public var errorDescription: String? {
        switch self {
        case .invalidLink: "Enter a Telegram sticker set link or its short name."
        case .invalidToken: "Enter a valid Telegram bot token from BotFather."
        case .packMissing: "This sticker set is no longer tracked."
        case .busy: "This sticker set is already syncing."
        case .outdated: "The pack changed. Open the latest copy from your library."
        case .failure(let message), .transport(let message, _): message
        }
    }
}

public enum SetLink {
    private static let shortName = try! NSRegularExpression(pattern: "^[A-Za-z0-9_]{1,64}$")
    private static let link = try! NSRegularExpression(
        pattern: #"^(?:(?:https?://)?(?:t\.me|telegram\.me|telegram\.dog)/(?:addstickers|addemoji)/|tg://(?:addstickers|addemoji)\?set=)([A-Za-z0-9_]{1,64})/?(?:[?#&]\S*)?$"#,
        options: .caseInsensitive
    )

    public static func name(from text: String) throws -> String {
        let input = try SharedPackLink.reference(from: text, for: "telegram")
        if isName(input) { return input }
        if let name = name(fromLink: input) { return name }
        throw StickerFiestaError.invalidLink
    }

    static func name(fromLink input: String) -> String? {
        let entire = NSRange(input.startIndex..<input.endIndex, in: input)
        if let match = link.firstMatch(in: input, range: entire),
           let range = Range(match.range(at: 1), in: input) {
            return String(input[range])
        }
        return nil
    }

    static func isName(_ name: String) -> Bool {
        let entire = NSRange(name.startIndex..<name.endIndex, in: name)
        return shortName.firstMatch(in: name, range: entire)?.range == entire
    }
}

public struct TelegramClient: StickerFeed {
    private static let host = URL(string: "https://api.telegram.org")!
    private static let session: URLSession = {
        let settings = URLSessionConfiguration.ephemeral
        settings.timeoutIntervalForRequest = 20
        settings.timeoutIntervalForResource = 45
        return URLSession(configuration: settings, delegate: NoRedirects(), delegateQueue: nil)
    }()

    private let token: String

    public init(token: String) throws {
        let trimmed = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.range(of: #"^[0-9]{1,20}:[A-Za-z0-9_-]{10,128}$"#, options: .regularExpression)
                == trimmed.startIndex..<trimmed.endIndex else {
            throw StickerFiestaError.invalidToken
        }
        self.token = trimmed
    }

    public func checkToken() async throws {
        let bot: Bot = try await call("getMe")
        guard bot.isBot else { throw StickerFiestaError.invalidToken }
    }

    public func fetchSet(_ name: String) async throws -> RemoteSet {
        guard SetLink.isName(name) else { throw StickerFiestaError.invalidLink }
        let result: SetResponse = try await call("getStickerSet", body: ["name": name])
        guard !result.stickers.isEmpty, result.stickers.count <= 200 else {
            throw StickerFiestaError.failure("Telegram returned an invalid sticker count.")
        }
        let title = result.title.trimmingCharacters(in: .whitespacesAndNewlines)
        let stickers = try result.stickers.map { sticker in
            guard !sticker.fileID.isEmpty, sticker.fileID.utf8.count <= 512,
                  !sticker.uniqueID.isEmpty, sticker.uniqueID.utf8.count <= 96 else {
                throw StickerFiestaError.failure("Telegram returned incomplete sticker information.")
            }
            return RemoteSticker(fileID: sticker.fileID, uniqueID: sticker.uniqueID,
                                 emoji: sticker.emoji ?? "", format: sticker.format)
        }
        return RemoteSet(title: title.isEmpty ? name : title, stickers: stickers)
    }

    public func fetchSticker(_ sticker: RemoteSticker) async throws -> Data {
        let file: FileResponse = try await call("getFile", body: ["file_id": sticker.fileID])
        guard let path = file.path, path.utf8.count <= 1024 else {
            throw StickerFiestaError.failure("Telegram could not prepare the sticker file.")
        }
        let segments = path.components(separatedBy: "/")
        guard segments.allSatisfy({ part in
            part != "." && part != ".." &&
                part.range(of: #"^[A-Za-z0-9_.-]+$"#, options: .regularExpression) == part.startIndex..<part.endIndex
        }) else {
            throw StickerFiestaError.failure("Telegram supplied an invalid sticker file path.")
        }
        let base = Self.host.appendingPathComponent("file").appendingPathComponent("bot" + token)
        let location = segments.reduce(base) { $0.appendingPathComponent($1) }
        return try await receive(URLRequest(url: location), limit: 2 * 1024 * 1024, method: nil)
    }

    private func call<T: Decodable>(_ method: String, body: [String: String] = [:]) async throws -> T {
        let url = Self.host.appendingPathComponent("bot" + token).appendingPathComponent(method)
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONEncoder().encode(body)
        let data = try await receive(request, limit: 1024 * 1024, method: method)
        guard let response = try? JSONDecoder().decode(Envelope<T>.self, from: data) else {
            throw StickerFiestaError.failure("Telegram returned an unexpected response.")
        }
        guard response.ok, let result = response.result else {
            throw Self.serviceError(response.errorCode ?? 0, method: method)
        }
        return result
    }

    private func receive(_ request: URLRequest, limit: Int, method: String?) async throws -> Data {
        let data: Data
        let response: URLResponse
        do {
            (data, response) = try await Self.session.data(for: request)
        } catch {
            try Task.checkCancellation()
            throw StickerFiestaError.failure("Could not reach Telegram. Check your connection and try again.")
        }
        guard let http = response as? HTTPURLResponse else {
            throw StickerFiestaError.failure("Telegram returned an unexpected response.")
        }
        guard http.statusCode == 200 else { throw Self.serviceError(http.statusCode, method: method) }
        guard !data.isEmpty, data.count <= limit else {
            throw StickerFiestaError.failure("Telegram returned a file outside the supported size range.")
        }
        return data
    }

    private static func serviceError(_ code: Int, method: String?) -> StickerFiestaError {
        if code == 401 || (code == 404 && method != nil) { return .invalidToken }
        if code == 400 && method == "getStickerSet" {
            return .failure("Telegram could not find this set. Check the pack link.")
        }
        if code == 429 { return .failure("Telegram is limiting requests. Try again in a moment.") }
        return .failure("Telegram could not complete the request. Try again shortly.")
    }
}

private final class NoRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

private struct Envelope<T: Decodable>: Decodable {
    let ok: Bool
    let result: T?
    let errorCode: Int?
    enum CodingKeys: String, CodingKey { case ok, result; case errorCode = "error_code" }
}

private struct Bot: Decodable {
    let isBot: Bool
    enum CodingKeys: String, CodingKey { case isBot = "is_bot" }
}

private struct FileResponse: Decodable {
    let path: String?
    enum CodingKeys: String, CodingKey { case path = "file_path" }
}

private struct SetResponse: Decodable {
    let title: String
    let stickers: [StickerResponse]
}

private struct StickerResponse: Decodable {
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
