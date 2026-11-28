import Foundation

/// Reads the WebP container and can wrap a still picture in WhatsApp's animated format.
public struct StickerWebP {
    private struct Chunk {
        let name: String
        let offset: Int
        let length: Int

        var payload: Int { offset + 8 }
        var end: Int { payload + length + length % 2 }
    }

    private let bytes: [UInt8]
    private let chunks: [Chunk]
    private static let side = 512
    private static let animatedLimit = 500 * 1024

    public init?(_ data: Data) {
        let bytes = [UInt8](data)
        guard bytes.count >= 12,
              Self.tag(bytes, at: 0) == "RIFF",
              Self.tag(bytes, at: 8) == "WEBP",
              Self.read(bytes, from: 4, count: 4) == bytes.count - 8 else {
            return nil
        }

        var chunks: [Chunk] = []
        var offset = 12
        while offset + 8 <= bytes.count {
            let length = Self.read(bytes, from: offset + 4, count: 4)
            let chunk = Chunk(name: Self.tag(bytes, at: offset), offset: offset, length: length)
            guard chunk.end <= bytes.count else { return nil }
            chunks.append(chunk)
            offset = chunk.end
        }
        guard offset == bytes.count, !chunks.isEmpty else { return nil }
        self.bytes = bytes
        self.chunks = chunks
    }

    var isAnimated: Bool {
        guard let header = chunks.first, header.name == "VP8X", header.length == 10 else { return false }
        return bytes[header.payload] & 0x02 != 0
    }

    public var isStill: Bool {
        !isAnimated && chunks.filter { $0.name == "VP8 " || $0.name == "VP8L" }.count == 1
    }

    var isValidStaticSticker: Bool {
        guard isStill, let image = chunks.first(where: { $0.name == "VP8 " || $0.name == "VP8L" }),
              !chunks.contains(where: { $0.name == "ANIM" || $0.name == "ANMF" }),
              hasDimensions(image, width: Self.side, height: Self.side) else { return false }
        if let header = chunks.first, header.name == "VP8X" {
            return header.length == 10 && number(header.payload + 4, 3) + 1 == Self.side
                && number(header.payload + 7, 3) + 1 == Self.side
        }
        return true
    }

    public var isValidAnimation: Bool {
        guard let frames = animationFrames() else { return false }
        return frames.count >= 2
    }

    var animationTiming: (delaysMS: [Int], loopCount: Int)? {
        guard let frames = animationFrames(), frames.count >= 2,
              let header = chunks.first(where: { $0.name == "ANIM" }) else { return nil }
        return (frames.map { number($0.payload + 12, 3) }, number(header.payload + 4, 2))
    }

    private func animationFrames() -> [Chunk]? {
        guard bytes.count <= Self.animatedLimit, isAnimated, let header = chunks.first,
              number(header.payload + 4, 3) + 1 == Self.side,
              number(header.payload + 7, 3) + 1 == Self.side else { return nil }

        var frames: [Chunk] = []
        var duration = 0
        var hasAnimationHeader = false
        for chunk in chunks.dropFirst() {
            switch chunk.name {
            case "ANIM":
                guard chunk.length == 6, !hasAnimationHeader else { return nil }
                hasAnimationHeader = true
            case "ANMF":
                guard hasAnimationHeader, chunk.length >= 24 else { return nil }
                let x = number(chunk.payload, 3) * 2
                let y = number(chunk.payload + 3, 3) * 2
                let width = number(chunk.payload + 6, 3) + 1
                let height = number(chunk.payload + 9, 3) + 1
                let frameDuration = number(chunk.payload + 12, 3)
                guard x + width <= Self.side, y + height <= Self.side, frameDuration >= 8,
                      hasFrameImage(chunk, width: width, height: height) else { return nil }
                duration += frameDuration
                guard duration <= 10_000 else { return nil }
                frames.append(chunk)
            default:
                continue
            }
        }
        return hasAnimationHeader && !frames.isEmpty ? frames : nil
    }

    private func hasFrameImage(_ frame: Chunk, width: Int, height: Int) -> Bool {
        let end = frame.payload + frame.length
        var offset = frame.payload + 16
        var foundImage = false
        while offset + 8 <= end {
            let chunk = Chunk(name: Self.tag(bytes, at: offset), offset: offset,
                              length: number(offset + 4, 4))
            guard chunk.end <= end else { return false }
            if chunk.name == "VP8 " || chunk.name == "VP8L" {
                guard !foundImage, hasDimensions(chunk, width: width, height: height) else { return false }
                foundImage = true
            }
            offset = chunk.end
        }
        return foundImage && offset == end
    }

    private func hasDimensions(_ image: Chunk, width: Int, height: Int) -> Bool {
        let start = image.payload
        if image.name == "VP8L" {
            guard image.length > 5, bytes[start] == 0x2f else { return false }
            let header = number(start + 1, 4)
            return header >> 29 == 0 && (header & 0x3fff) + 1 == width && ((header >> 14) & 0x3fff) + 1 == height
        }
        guard image.length > 10, bytes[start] & 1 == 0, bytes[start + 3] == 0x9d,
              bytes[start + 4] == 0x01, bytes[start + 5] == 0x2a else { return false }
        return (number(start + 6, 2) & 0x3fff) == width && (number(start + 8, 2) & 0x3fff) == height
    }

    /// libwebp can coalesce still-looking animations into one physical frame.
    public func repeatOnlyFrame() -> Data? {
        guard let frames = animationFrames(), frames.count == 1, let frame = frames.first else { return nil }
        let encodedFrame = bytes[frame.offset ..< frame.end]
        guard bytes.count + encodedFrame.count <= Self.animatedLimit else { return nil }

        var result = bytes
        result.insert(contentsOf: encodedFrame, at: frame.end)
        let duration = number(frame.payload + 12, 3)
        let first = max(8, duration / 2)
        Self.set(&result, result.count - 8, at: 4, count: 4)
        Self.set(&result, first, at: frame.payload + 12, count: 3)
        Self.set(&result, max(8, duration - first), at: frame.end + 20, count: 3)
        result[frame.end + 23] |= 0x02
        return Data(result)
    }

    /// Put two identical frames in the animation without recompressing the picture.
    public func holdingStill() -> Data? {
        guard isStill else { return nil }

        var profile: [UInt8] = []
        var image: [UInt8] = []
        var flags = 0x02
        for chunk in chunks {
            switch chunk.name {
            case "ALPH":
                flags |= 0x10
                image.append(contentsOf: bytes[chunk.offset ..< chunk.end])
            case "VP8 ", "VP8L":
                if chunk.name == "VP8L", chunk.length >= 5, bytes[chunk.payload + 4] & 0x10 != 0 {
                    flags |= 0x10
                }
                image.append(contentsOf: bytes[chunk.offset ..< chunk.end])
            case "ICCP":
                flags |= 0x20
                profile.append(contentsOf: bytes[chunk.offset ..< chunk.end])
            default:
                continue
            }
        }

        var output = Array("RIFF".utf8) + [0, 0, 0, 0] + "WEBP".utf8
        Self.writeHeader(&output, "VP8X", length: 10)
        Self.write(&output, flags, count: 4)
        Self.write(&output, Self.side - 1, count: 3)
        Self.write(&output, Self.side - 1, count: 3)
        output.append(contentsOf: profile)
        Self.writeHeader(&output, "ANIM", length: 6)
        Self.write(&output, 0, count: 6)

        for _ in 0 ..< 2 {
            Self.writeHeader(&output, "ANMF", length: 16 + image.count)
            Self.write(&output, 0, count: 6)
            Self.write(&output, Self.side - 1, count: 3)
            Self.write(&output, Self.side - 1, count: 3)
            Self.write(&output, 1_000, count: 3)
            // Replace instead of blending, so partial transparency stays intact.
            output.append(0x02)
            output.append(contentsOf: image)
        }

        guard output.count <= Self.animatedLimit else { return nil }
        Self.set(&output, output.count - 8, at: 4, count: 4)
        return Data(output)
    }

    private func number(_ offset: Int, _ count: Int) -> Int {
        Self.read(bytes, from: offset, count: count)
    }

    private static func tag(_ bytes: [UInt8], at offset: Int) -> String {
        String(decoding: bytes[offset ..< offset + 4], as: UTF8.self)
    }

    private static func read(_ bytes: [UInt8], from offset: Int, count: Int) -> Int {
        (0 ..< count).reduce(0) { value, index in value | Int(bytes[offset + index]) << (8 * index) }
    }

    private static func writeHeader(_ bytes: inout [UInt8], _ name: String, length: Int) {
        bytes.append(contentsOf: name.utf8)
        write(&bytes, length, count: 4)
    }

    private static func write(_ bytes: inout [UInt8], _ value: Int, count: Int) {
        for index in 0 ..< count {
            bytes.append(UInt8(truncatingIfNeeded: value >> (8 * index)))
        }
    }

    private static func set(_ bytes: inout [UInt8], _ value: Int, at offset: Int, count: Int) {
        for index in 0 ..< count {
            bytes[offset + index] = UInt8(truncatingIfNeeded: value >> (8 * index))
        }
    }
}
