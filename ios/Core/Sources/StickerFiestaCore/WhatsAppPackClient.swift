import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
#if canImport(CryptoKit)
import CryptoKit
#endif
#if canImport(CommonCrypto)
import CommonCrypto
#endif

public struct WhatsAppCatalogSticker: Sendable {
    public let data: Data
    public let format: String
    public let emoji: String

    public init(data: Data, format: String, emoji: String) {
        self.data = data
        self.format = format
        self.emoji = emoji
    }
}

public struct WhatsAppCatalogPack: Sendable {
    public let packID: String
    public let title: String
    public let publisher: String
    public let stickers: [WhatsAppCatalogSticker]

    public init(packID: String, title: String, publisher: String, stickers: [WhatsAppCatalogSticker]) {
        self.packID = packID
        self.title = title
        self.publisher = publisher
        self.stickers = stickers
    }
}

public struct WhatsAppCatalogRetry: LocalizedError, Sendable {
    public let packID: String

    public init?(packID: String, causedBy error: any Error) {
        guard WhatsAppPackClient.isValidPackID(packID),
              let transport = error as? StickerFiestaError,
              case let .transport(_, code) = transport else { return nil }
        switch code {
        case .notConnectedToInternet, .timedOut, .networkConnectionLost,
             .cannotFindHost, .dnsLookupFailed, .cannotConnectToHost:
            self.packID = packID
        default:
            return nil
        }
    }

    public var errorDescription: String? {
        "Couldn’t load the WhatsApp pack. Check your connection and try again."
    }
}

public enum WhatsAppPackClient {
    private static let catalogHosts: Set<String> = ["wa.me", "api.whatsapp.com", "www.whatsapp.com"]
    private static let session: URLSession = {
        let settings = URLSessionConfiguration.ephemeral
        settings.timeoutIntervalForRequest = 20
        settings.timeoutIntervalForResource = 45
        return URLSession(configuration: settings, delegate: WhatsAppNoRedirects(), delegateQueue: nil)
    }()

    public static func isWhatsAppLink(_ raw: String) -> Bool {
        catalogPackID(raw.trimmingCharacters(in: .whitespacesAndNewlines)) != nil
    }

    private static func catalogPackID(_ raw: String) -> String? {
        let parsed = URL(string: raw)
        let candidate = parsed?.scheme == nil ? URL(string: "https://\(raw)") : parsed
        guard let url = candidate,
              url.scheme?.lowercased() == "https",
              url.user == nil, url.password == nil, url.port == nil,
              let host = url.host?.lowercased(),
              catalogHosts.contains(host) else {
            return nil
        }
        let parts = url.pathComponents.filter { $0 != "/" }
        guard parts.count == 2 && parts[0] == "stickerpack" && isValidPackID(parts[1]) else { return nil }
        return parts[1]
    }

    public static func parsePackID(_ raw: String) throws -> String {
        let reference = try SharedPackLink.reference(from: raw, for: "whatsapp")
        if let id = catalogPackID(reference) { return id }
        if isValidPackID(reference) { return reference }
        throw StickerFiestaError.failure("Enter a WhatsApp https://wa.me/stickerpack/ link.")
    }

    public static func isValidPackID(_ value: String) -> Bool {
        guard !value.isEmpty, value.utf8.count <= 128 else { return false }
        return value.unicodeScalars.allSatisfy { scalar in
            let v = scalar.value
            return (48...57).contains(v) || (65...90).contains(v) || (97...122).contains(v) || v == 45 || v == 95
        }
    }

    public static func fetchCatalogPack(_ rawLink: String) async throws -> WhatsAppCatalogPack {
        let packID = try parsePackID(rawLink)
        var components = URLComponents(string: "https://static.whatsapp.net/sticker")!
        components.queryItems = [
            URLQueryItem(name: "lottie", value: "1"),
            URLQueryItem(name: "cat", value: "sticker_pack_data"),
            URLQueryItem(name: "id", value: packID),
            URLQueryItem(name: "lg", value: "en"),
        ]
        let metaData = try await fetchData(url: components.url!, limit: 2 * 1024 * 1024)
        guard let rows = try? JSONDecoder().decode([CatalogPackResponse].self, from: metaData),
              rows.count == 1 else {
            throw StickerFiestaError.failure("WhatsApp did not return a single public catalog pack.")
        }
        let meta = rows[0]
        guard meta.stickerPackID == packID else {
            throw StickerFiestaError.failure("WhatsApp returned a different catalog pack.")
        }
        guard !meta.stickers.isEmpty, meta.stickers.count <= 200 else {
            throw StickerFiestaError.failure("WhatsApp did not return a valid sticker list.")
        }

        var stickers: [WhatsAppCatalogSticker] = []
        for item in meta.stickers {
            try Task.checkCancellation()
            guard item.directPath.hasPrefix("/v/"),
                  !item.directPath.contains("#"),
                  !item.directPath.contains("\\"),
                  let mediaURL = URL(string: "https://mmg.whatsapp.net" + item.directPath) else {
                throw StickerFiestaError.failure("WhatsApp did not provide a usable sticker path.")
            }
            let format: String
            switch item.mimetype {
            case "image/webp": format = "webp"
            case "application/was": format = "was"
            default: throw StickerFiestaError.failure("WhatsApp returned an unsupported sticker format.")
            }
            guard let mediaKey = Data(base64Encoded: item.mediaKey), mediaKey.count == 32,
                  let fileHash = Data(base64Encoded: item.fileHash), fileHash.count == 32,
                  let encHash = Data(base64Encoded: item.encFileHash), encHash.count == 32 else {
                throw StickerFiestaError.failure("WhatsApp did not supply valid media integrity metadata.")
            }
            let encrypted = try await fetchData(url: mediaURL, limit: 4 * 1024 * 1024)
            guard encrypted.count > 10, sha256(encrypted) == encHash else {
                throw StickerFiestaError.failure("WhatsApp sticker ciphertext failed integrity verification.")
            }
            let plaintext = try decryptMedia(encrypted: encrypted, mediaKey: mediaKey)
            guard sha256(plaintext) == fileHash else {
                throw StickerFiestaError.failure("WhatsApp sticker failed plaintext integrity verification.")
            }
            let emoji = item.emojis?.first?.trimmingCharacters(in: .whitespacesAndNewlines)
            stickers.append(WhatsAppCatalogSticker(
                data: plaintext,
                format: format,
                emoji: (emoji?.isEmpty == false) ? emoji! : "🙂"
            ))
        }

        let title = meta.name.trimmingCharacters(in: .whitespacesAndNewlines)
        let publisher = (meta.publisher ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return WhatsAppCatalogPack(
            packID: packID,
            title: title.isEmpty ? "WhatsApp Pack" : title,
            publisher: publisher.isEmpty ? "Sticker Fiesta" : publisher,
            stickers: stickers
        )
    }

    public static func decryptMedia(encrypted: Data, mediaKey: Data) throws -> Data {
        #if canImport(CryptoKit) && canImport(CommonCrypto)
        guard encrypted.count > 10 else {
            throw StickerFiestaError.failure("WhatsApp returned truncated sticker media.")
        }
        let derived = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: mediaKey),
            salt: Data(repeating: 0, count: 32),
            info: Data("WhatsApp Image Keys".utf8),
            outputByteCount: 80
        )
        let keys = derived.withUnsafeBytes { Data($0) }
        let iv = keys.subdata(in: 0..<16)
        let cipherKey = keys.subdata(in: 16..<48)
        let macKey = keys.subdata(in: 48..<80)
        let ciphertext = encrypted.subdata(in: 0..<(encrypted.count - 10))
        let tag = encrypted.subdata(in: (encrypted.count - 10)..<encrypted.count)

        var hmac = HMAC<SHA256>(key: SymmetricKey(data: macKey))
        hmac.update(data: iv)
        hmac.update(data: ciphertext)
        let computed = Data(hmac.finalize()).prefix(10)
        guard computed == tag else {
            throw StickerFiestaError.failure("WhatsApp sticker authentication failed.")
        }

        let outputCapacity = ciphertext.count + kCCBlockSizeAES128
        var output = Data(count: outputCapacity)
        var outputLength: size_t = 0
        let status = output.withUnsafeMutableBytes { outPtr in
            ciphertext.withUnsafeBytes { inPtr in
                cipherKey.withUnsafeBytes { keyPtr in
                    iv.withUnsafeBytes { ivPtr in
                        CCCrypt(
                            CCOperation(kCCDecrypt),
                            CCAlgorithm(kCCAlgorithmAES),
                            CCOptions(kCCOptionPKCS7Padding),
                            keyPtr.baseAddress, cipherKey.count,
                            ivPtr.baseAddress,
                            inPtr.baseAddress, ciphertext.count,
                            outPtr.baseAddress, outputCapacity,
                            &outputLength
                        )
                    }
                }
            }
        }
        guard status == kCCSuccess else {
            throw StickerFiestaError.failure("WhatsApp sticker decryption failed.")
        }
        output.count = outputLength
        return output
        #else
        throw StickerFiestaError.failure("Direct WhatsApp catalog decryption requires Apple CryptoKit/CommonCrypto.")
        #endif
    }

    private static func sha256(_ data: Data) -> Data {
        #if canImport(CryptoKit)
        return Data(SHA256.hash(data: data))
        #else
        return Data()
        #endif
    }

    private static func fetchData(url: URL, limit: Int) async throws -> Data {
        let data: Data
        let response: URLResponse
        do {
            (data, response) = try await session.data(from: url)
        } catch {
            try Task.checkCancellation()
            let message = "Could not reach WhatsApp to fetch the sticker pack."
            if let network = error as? URLError { throw StickerFiestaError.transport(message, network.code) }
            throw StickerFiestaError.failure(message)
        }
        guard let http = response as? HTTPURLResponse, http.statusCode == 200 else {
            throw StickerFiestaError.failure("WhatsApp could not serve that public sticker pack.")
        }
        guard !data.isEmpty, data.count <= limit else {
            throw StickerFiestaError.failure("WhatsApp returned an invalid sticker payload size.")
        }
        return data
    }
}

private final class WhatsAppNoRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

private struct CatalogPackResponse: Decodable {
    let stickerPackID: String
    let name: String
    let publisher: String?
    let stickers: [CatalogStickerItem]

    enum CodingKeys: String, CodingKey {
        case stickerPackID = "sticker-pack-id"
        case name
        case publisher
        case stickers
    }
}

private struct CatalogStickerItem: Decodable {
    let directPath: String
    let mimetype: String
    let mediaKey: String
    let fileHash: String
    let encFileHash: String
    let emojis: [String]?

    enum CodingKeys: String, CodingKey {
        case directPath = "direct-path"
        case mimetype
        case mediaKey = "media-key"
        case fileHash = "file-hash"
        case encFileHash = "enc-file-hash"
        case emojis
    }
}
