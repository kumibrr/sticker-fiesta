import Foundation
import WussatZlib

extension WhatsAppPackClient {
    /// Extracts the Lottie document from a WhatsApp animated sticker without writing archive paths to disk.
    public static func unwrapWasToLottieJSON(_ data: Data) throws -> Data {
        try data.withUnsafeBytes { bytes in
            try WhatsAppWAS(bytes: bytes).lottieJSON()
        }
    }
}

private struct WhatsAppWAS {
    private static let jsonLimit = 4 * 1024 * 1024
    private static let invalidArchive = WussatError.failure("The WhatsApp animation archive is invalid.")

    private struct Entry {
        let method: Int
        let checksum: UInt32
        let uncompressedSize: Int
        let payload: Range<Int>
    }

    let bytes: UnsafeRawBufferPointer

    func lottieJSON() throws -> Data {
        let end = try endOfDirectory()
        let directory = Int(word(at: end + 16))
        let entryCount = halfWord(at: end + 10)
        guard halfWord(at: end + 4) == 0, halfWord(at: end + 6) == 0,
              halfWord(at: end + 8) == entryCount, directory <= end,
              Int(word(at: end + 12)) == end - directory else {
            throw Self.invalidArchive
        }

        var cursor = directory
        var firstJSON: Entry?
        var animationJSON: Entry?
        for _ in 0..<entryCount {
            guard end - cursor >= 46, word(at: cursor) == 0x02014b50, halfWord(at: cursor + 34) == 0 else {
                throw Self.invalidArchive
            }
            let nameStart = cursor + 46
            let nameEnd = nameStart + halfWord(at: cursor + 28)
            let next = nameEnd + halfWord(at: cursor + 30) + halfWord(at: cursor + 32)
            guard next <= end else { throw Self.invalidArchive }
            let nameBytes = bytes[nameStart..<nameEnd]
            // ZIP path separators are ASCII bytes, independent of the filename encoding.
            guard !nameBytes.isEmpty, nameBytes.first != 0x2f,
                  !nameBytes.contains(where: { $0 == 0 || $0 == 0x5c || $0 == 0x3a }),
                  !nameBytes.split(separator: 0x2f).contains(where: { $0.elementsEqual([0x2e, 0x2e]) }) else {
                throw Self.invalidArchive
            }
            let lowercasedName = String(decoding: nameBytes, as: UTF8.self).lowercased()
            let isJSON = lowercasedName.hasSuffix(".json")
            let compressedSize = Int(word(at: cursor + 20))
            let uncompressedSize = Int(word(at: cursor + 24))
            if isJSON && (compressedSize > Self.jsonLimit || uncompressedSize > Self.jsonLimit) {
                throw WussatError.failure("The WhatsApp animation JSON exceeds 4 MiB.")
            }

            let flags = halfWord(at: cursor + 8)
            let method = halfWord(at: cursor + 10)
            let checksum = word(at: cursor + 16)
            let local = Int(word(at: cursor + 42))
            guard directory - local >= 30, word(at: local) == 0x04034b50,
                  halfWord(at: local + 6) == flags, halfWord(at: local + 8) == method else {
                throw Self.invalidArchive
            }
            let localName = local + 30
            let localNameEnd = localName + halfWord(at: local + 26)
            let dataStart = localNameEnd + halfWord(at: local + 28)
            guard dataStart <= directory, compressedSize <= directory - dataStart,
                  nameBytes.elementsEqual(bytes[localName..<localNameEnd]) else {
                throw Self.invalidArchive
            }
            // When a data descriptor is used, the central directory supplies the sizes and CRC.
            if flags & 8 == 0 {
                guard word(at: local + 14) == checksum, Int(word(at: local + 18)) == compressedSize,
                      Int(word(at: local + 22)) == uncompressedSize else {
                    throw Self.invalidArchive
                }
            }
            if isJSON {
                // Allow deflate options, data descriptors, and UTF-8 names.
                guard flags & ~0x080e == 0 else { throw Self.invalidArchive }
                let entry = Entry(method: method, checksum: checksum, uncompressedSize: uncompressedSize,
                                  payload: dataStart..<(dataStart + compressedSize))
                if firstJSON == nil { firstJSON = entry }
                if lowercasedName == "animation/animation.json", animationJSON == nil { animationJSON = entry }
            }
            cursor = next
        }
        guard cursor == end else { throw Self.invalidArchive }
        guard let entry = animationJSON ?? firstJSON else {
            throw WussatError.failure("The WhatsApp animated sticker is missing its Lottie JSON.")
        }
        return try extractJSON(entry)
    }

    private func endOfDirectory() throws -> Int {
        let last = bytes.count - 22
        guard last >= 0 else { throw Self.invalidArchive }
        let first = max(0, last - 65_535)
        for offset in stride(from: last, through: first, by: -1) {
            if word(at: offset) == 0x06054b50, halfWord(at: offset + 20) == last - offset {
                return offset
            }
        }
        throw Self.invalidArchive
    }

    private func extractJSON(_ entry: Entry) throws -> Data {
        guard entry.uncompressedSize > 0, !entry.payload.isEmpty else {
            throw WussatError.failure("The WhatsApp animation JSON is empty.")
        }
        let compressed = UnsafeRawBufferPointer(rebasing: bytes[entry.payload])
        let json: Data
        switch entry.method {
        case 0:
            guard compressed.count == entry.uncompressedSize else { throw Self.invalidArchive }
            json = Data(compressed)
        case 8:
            json = try inflateRawDeflate(compressed, size: entry.uncompressedSize)
        default:
            throw Self.invalidArchive
        }
        let checksum = json.withUnsafeBytes { buffer in
            crc32(0, buffer.bindMemory(to: Bytef.self).baseAddress, uInt(buffer.count))
        }
        guard checksum == entry.checksum else { throw Self.invalidArchive }
        guard let text = String(data: json, encoding: .utf8), !text.utf8.contains(0),
              let object = try? JSONSerialization.jsonObject(with: json) as? [String: Any], !object.isEmpty,
              !hasTrailingComma(text) else {
            throw WussatError.failure("The WhatsApp animation JSON is invalid.")
        }
        return json
    }

    private func hasTrailingComma(_ json: String) -> Bool {
        // Foundation accepts trailing commas even when parsing standard JSON.
        var inString = false
        var escaped = false
        var previous: UInt8 = 0
        for byte in json.utf8 {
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
                if previous == 0x2c { return true }
            default: break
            }
            previous = byte
        }
        return false
    }

    private func inflateRawDeflate(_ compressed: UnsafeRawBufferPointer, size: Int) throws -> Data {
        var stream = z_stream()
        guard wussat_inflate_raw_init(&stream) == Z_OK else {
            throw Self.invalidArchive
        }
        defer { inflateEnd(&stream) }
        stream.next_in = UnsafeMutablePointer(mutating: compressed.bindMemory(to: Bytef.self).baseAddress)
        stream.avail_in = uInt(compressed.count)
        // A spare byte lets zlib finish at the declared size and detect extra output.
        var output = Data(count: size + 1)
        let result = output.withUnsafeMutableBytes { buffer in
            stream.next_out = buffer.bindMemory(to: Bytef.self).baseAddress
            stream.avail_out = uInt(buffer.count)
            return inflate(&stream, Z_FINISH)
        }
        guard result == Z_STREAM_END, stream.avail_in == 0, stream.total_out == size else {
            throw Self.invalidArchive
        }
        output.count = size
        return output
    }

    private func halfWord(at offset: Int) -> Int {
        Int(UInt16(littleEndian: bytes.loadUnaligned(fromByteOffset: offset, as: UInt16.self)))
    }

    private func word(at offset: Int) -> UInt32 {
        UInt32(littleEndian: bytes.loadUnaligned(fromByteOffset: offset, as: UInt32.self))
    }
}
