#if canImport(ImageIO) && canImport(CoreGraphics) && canImport(UniformTypeIdentifiers)
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

public enum MessagesStickerImage {
    public static func convert(_ webP: Data) throws -> Data {
        guard let container = StickerWebP(webP),
              let source = CGImageSourceCreateWithData(webP as CFData, nil) else { throw ConversionError.decode }
        let timing = container.animationTiming
        let frameCount = timing?.delaysMS.count ?? 1
        guard (container.isStill || timing != nil), CGImageSourceGetCount(source) == frameCount else {
            throw ConversionError.decode
        }

        for size in [408, 360, 300] {
            try Task.checkCancellation()
            let result = NSMutableData()
            guard let destination = CGImageDestinationCreateWithData(result as CFMutableData, UTType.png.identifier as CFString,
                                                                      frameCount, nil) else {
                throw ConversionError.encode
            }
            if let timing {
                let properties = [kCGImagePropertyPNGDictionary as String: [kCGImagePropertyAPNGLoopCount as String: timing.loopCount]]
                CGImageDestinationSetProperties(destination, properties as CFDictionary)
            }

            for index in 0..<frameCount {
                try Task.checkCancellation()
                try autoreleasepool {
                    let options = [kCGImageSourceShouldCache as String: false] as CFDictionary
                    guard let picture = CGImageSourceCreateImageAtIndex(source, index, options),
                          picture.width == 512, picture.height == 512 else { throw ConversionError.decode }
                    let frame = try sized(picture, side: size)
                    let properties: CFDictionary? = timing.map { timing in
                        let seconds = Double(timing.delaysMS[index]) / 1_000
                        return [kCGImagePropertyPNGDictionary as String: [
                            kCGImagePropertyAPNGDelayTime as String: seconds,
                            kCGImagePropertyAPNGUnclampedDelayTime as String: seconds,
                        ]] as CFDictionary
                    }
                    CGImageDestinationAddImage(destination, frame, properties)
                }
            }

            guard CGImageDestinationFinalize(destination) else { throw ConversionError.encode }
            if result.length >= MessagesStickerStore.fileSizeLimit { continue }

            let data = result as Data
            guard let encoded = CGImageSourceCreateWithData(data as CFData, nil),
                  CGImageSourceGetCount(encoded) == frameCount else { throw ConversionError.encode }
            return data
        }
        if let timing {
            for (side, stride) in [(300, 2), (300, 3), (240, 2), (240, 3), (180, 3), (180, 4)] {
                if let data = try encode(source: source, timing: timing, frameCount: frameCount, side: side, stride: stride) {
                    return data
                }
            }
            for side in [300, 240, 180] {
                if let data = try encode(source: source, timing: nil, frameCount: 1, side: side, stride: 1) {
                    return data
                }
            }
        } else {
            for side in [240, 180] {
                if let data = try encode(source: source, timing: nil, frameCount: 1, side: side, stride: 1) {
                    return data
                }
            }
        }
        throw ConversionError.size
    }

    private static func encode(source: CGImageSource, timing: StickerWebP.AnimationTiming?, frameCount: Int,
                               side: Int, stride: Int) throws -> Data? {
        try Task.checkCancellation()
        var indices: [Int] = []
        var delaysMS: [Int] = []
        var index = 0
        while index < frameCount {
            indices.append(index)
            if let timing {
                let end = min(index + stride, frameCount)
                delaysMS.append((index..<end).reduce(0) { $0 + timing.delaysMS[$1] })
            }
            index += stride
        }

        let result = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(result as CFMutableData, UTType.png.identifier as CFString,
                                                                  indices.count, nil) else {
            throw ConversionError.encode
        }
        if let timing {
            let properties = [kCGImagePropertyPNGDictionary as String: [kCGImagePropertyAPNGLoopCount as String: timing.loopCount]]
            CGImageDestinationSetProperties(destination, properties as CFDictionary)
        }

        for (outIndex, sourceIndex) in indices.enumerated() {
            try Task.checkCancellation()
            try autoreleasepool {
                let options = [kCGImageSourceShouldCache as String: false] as CFDictionary
                guard let picture = CGImageSourceCreateImageAtIndex(source, sourceIndex, options),
                      picture.width == 512, picture.height == 512 else { throw ConversionError.decode }
                let frame = try sized(picture, side: side)
                let properties: CFDictionary? = timing == nil ? nil : [kCGImagePropertyPNGDictionary as String: [
                    kCGImagePropertyAPNGDelayTime as String: Double(delaysMS[outIndex]) / 1_000,
                    kCGImagePropertyAPNGUnclampedDelayTime as String: Double(delaysMS[outIndex]) / 1_000,
                ]] as CFDictionary
                CGImageDestinationAddImage(destination, frame, properties)
            }
        }

        guard CGImageDestinationFinalize(destination) else { throw ConversionError.encode }
        if result.length >= MessagesStickerStore.fileSizeLimit { return nil }

        let data = result as Data
        guard let encoded = CGImageSourceCreateWithData(data as CFData, nil),
              CGImageSourceGetCount(encoded) == indices.count else { throw ConversionError.encode }
        return data
    }

    private static func sized(_ image: CGImage, side: Int) throws -> CGImage {
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let context = CGContext(data: nil, width: side, height: side, bitsPerComponent: 8,
                                      bytesPerRow: side * 4, space: space,
                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else {
            throw ConversionError.encode
        }
        context.interpolationQuality = .high
        context.setBlendMode(.copy)
        context.draw(image, in: CGRect(x: 0, y: 0, width: side, height: side))
        guard let scaled = context.makeImage() else { throw ConversionError.encode }
        return scaled
    }

    private enum ConversionError: LocalizedError {
        case decode, encode, size

        var errorDescription: String? {
            switch self {
            case .decode: "The WebP image or its animation could not be decoded."
            case .encode: "The PNG image or its animation could not be encoded."
            case .size: "The sticker could not fit within Messages’ 500 KB limit."
            }
        }
    }
}
#endif
