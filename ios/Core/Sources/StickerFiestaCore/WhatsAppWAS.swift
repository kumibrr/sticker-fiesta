import Foundation

extension WhatsAppPackClient {
    /// Extracts the Lottie document from a WhatsApp animated sticker.
    public static func unwrapWasToLottieJSON(_ data: Data) throws -> Data {
        try data.withUnsafeBytes { bytes in
            try WhatsAppWAS.lottieJSON(bytes)
        }
    }
}

private enum WhatsAppWAS {
    private static let jsonLimit = 4 * 1024 * 1024

    static func lottieJSON(_ bytes: UnsafeRawBufferPointer) throws -> Data {
        let zip = StickerZIP(bytes: bytes, invalidArchive: StickerFiestaError.failure("The WhatsApp animation archive is invalid."))
        var firstDocument: StickerZIP.Entry?
        var primaryDocument: StickerZIP.Entry?
        for entry in try zip.entries() {
            let name = entry.name.lowercased()
            guard name.hasSuffix(".json") else { continue }
            guard entry.fits(limit: jsonLimit) else {
                throw StickerFiestaError.failure("The WhatsApp animation JSON exceeds 4 MiB.")
            }
            if firstDocument == nil { firstDocument = entry }
            if primaryDocument == nil, name == "animation/animation.json" { primaryDocument = entry }
        }
        guard let entry = primaryDocument ?? firstDocument else {
            throw StickerFiestaError.failure("The WhatsApp animated sticker is missing its Lottie JSON.")
        }
        let json = try zip.extract(entry, limit: jsonLimit)
        guard !json.isEmpty else {
            throw StickerFiestaError.failure("The WhatsApp animation JSON is empty.")
        }
        guard String(data: json, encoding: .utf8) != nil,
              json.withUnsafeBytes(isValidJSONBytes),
              let object = try? JSONSerialization.jsonObject(with: json) as? [String: Any], !object.isEmpty else {
            throw StickerFiestaError.failure("The WhatsApp animation JSON is invalid.")
        }
        return json
    }

    private static func isValidJSONBytes(_ json: UnsafeRawBufferPointer) -> Bool {
        // Foundation accepts trailing commas even when parsing standard JSON.
        var inString = false
        var escaped = false
        var previous: UInt8 = 0
        for byte in json {
            if byte == 0 { return false }
            if inString {
                if escaped { escaped = false }
                else if byte == 0x5c { escaped = true }
                else if byte == 0x22 { inString = false }
                continue
            }
            switch byte {
            case 0x09, 0x0a, 0x0d, 0x20: continue
            case 0x22: inString = true
            case 0x5d, 0x7d:
                if previous == 0x2c { return false }
            default: break
            }
            previous = byte
        }
        return true
    }
}
