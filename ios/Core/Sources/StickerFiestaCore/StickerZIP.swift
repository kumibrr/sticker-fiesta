import Foundation
import StickerFiestaZlib

/// A read-only ZIP view. Entries are validated against the central and local
/// headers and are decompressed only when a caller supplies a size limit.
struct StickerZIP {
    struct Entry {
        let name: String
        fileprivate let nameBytes: Range<Int>
        fileprivate let flags: Int
        fileprivate let method: Int
        fileprivate let checksum: UInt32
        let uncompressedSize: Int
        fileprivate let payload: Range<Int>

        func fits(limit: Int) -> Bool {
            uncompressedSize <= limit && payload.count <= limit
        }
    }

    let bytes: UnsafeRawBufferPointer

    let invalidArchive: StickerFiestaError

    func entries() throws -> [Entry] {
        let end = try endOfDirectory()
        let directory = Int(word(at: end + 16))
        let entryCount = halfWord(at: end + 10)
        guard halfWord(at: end + 4) == 0, halfWord(at: end + 6) == 0,
              halfWord(at: end + 8) == entryCount, directory <= end,
              Int(word(at: end + 12)) == end - directory,
              entryCount <= (end - directory) / 46 else {
            throw invalidArchive
        }

        var cursor = directory
        var entries: [Entry] = []
        entries.reserveCapacity(entryCount)
        for _ in 0..<entryCount {
            guard end - cursor >= 46, word(at: cursor) == 0x02014b50, halfWord(at: cursor + 34) == 0 else {
                throw invalidArchive
            }
            let nameStart = cursor + 46
            let nameEnd = nameStart + halfWord(at: cursor + 28)
            let next = nameEnd + halfWord(at: cursor + 30) + halfWord(at: cursor + 32)
            guard next <= end else { throw invalidArchive }
            let nameBytes = bytes[nameStart..<nameEnd]
            // ZIP path separators are ASCII bytes, independent of the filename encoding.
            guard !nameBytes.isEmpty, nameBytes.first != 0x2f,
                  !nameBytes.contains(where: { $0 == 0 || $0 == 0x5c || $0 == 0x3a }),
                  !nameBytes.split(separator: 0x2f).contains(where: { $0.elementsEqual([0x2e, 0x2e]) }) else {
                throw invalidArchive
            }
            let flags = halfWord(at: cursor + 8)
            let method = halfWord(at: cursor + 10)
            let checksum = word(at: cursor + 16)
            let compressedSize = Int(word(at: cursor + 20))
            let uncompressedSize = Int(word(at: cursor + 24))
            let local = Int(word(at: cursor + 42))
            guard directory - local >= 30, word(at: local) == 0x04034b50,
                  halfWord(at: local + 6) == flags, halfWord(at: local + 8) == method else {
                throw invalidArchive
            }
            let localName = local + 30
            let localNameEnd = localName + halfWord(at: local + 26)
            let dataStart = localNameEnd + halfWord(at: local + 28)
            guard dataStart <= directory, compressedSize <= directory - dataStart,
                  nameBytes.elementsEqual(bytes[localName..<localNameEnd]) else {
                throw invalidArchive
            }
            // When a data descriptor is used, the central directory supplies the sizes and CRC.
            if flags & 8 == 0 {
                guard word(at: local + 14) == checksum, Int(word(at: local + 18)) == compressedSize,
                      Int(word(at: local + 22)) == uncompressedSize else {
                    throw invalidArchive
                }
            }
            entries.append(Entry(name: String(decoding: nameBytes, as: UTF8.self), nameBytes: nameStart..<nameEnd, flags: flags,
                                 method: method, checksum: checksum, uncompressedSize: uncompressedSize,
                                 payload: dataStart..<(dataStart + compressedSize)))
            cursor = next
        }
        guard cursor == end else { throw invalidArchive }
        return entries
    }

    func hasUTF8Name(_ entry: Entry) -> Bool {
        entry.name.utf8.elementsEqual(bytes[entry.nameBytes])
    }

    func comment(limit: Int) -> Data? {
        guard let end = try? endOfDirectory() else { return nil }
        let length = halfWord(at: end + 20)
        guard (1...limit).contains(length) else { return nil }
        return Data(UnsafeRawBufferPointer(rebasing: bytes.suffix(length)))
    }

    private func endOfDirectory() throws -> Int {
        let last = bytes.count - 22
        guard last >= 0 else { throw invalidArchive }
        let first = max(0, last - 65_535)
        for offset in stride(from: last, through: first, by: -1) {
            if word(at: offset) == 0x06054b50, halfWord(at: offset + 20) == last - offset {
                return offset
            }
        }
        throw invalidArchive
    }

    func extract(_ entry: Entry, limit: Int) throws -> Data {
        // Allow deflate options, data descriptors, and UTF-8 names.
        guard entry.fits(limit: limit), entry.flags & ~0x080e == 0 else {
            throw invalidArchive
        }
        let compressed = UnsafeRawBufferPointer(rebasing: bytes[entry.payload])
        let data: Data
        switch entry.method {
        case 0:
            guard compressed.count == entry.uncompressedSize, checksum(compressed) == entry.checksum else {
                throw invalidArchive
            }
            return Data(compressed)
        case 8:
            data = try inflateRawDeflate(compressed, size: entry.uncompressedSize)
        default:
            throw invalidArchive
        }
        guard data.withUnsafeBytes(checksum) == entry.checksum else { throw invalidArchive }
        return data
    }

    private func checksum(_ buffer: UnsafeRawBufferPointer) -> UInt32 {
        UInt32(crc32(0, buffer.bindMemory(to: Bytef.self).baseAddress, uInt(buffer.count)))
    }

    private func inflateRawDeflate(_ compressed: UnsafeRawBufferPointer, size: Int) throws -> Data {
        var stream = z_stream()
        guard stickerfiesta_inflate_raw_init(&stream) == Z_OK else {
            throw invalidArchive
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
            throw invalidArchive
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
