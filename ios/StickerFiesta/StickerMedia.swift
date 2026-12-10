import CoreGraphics
import FFmpegKitVideo
import Foundation
import ImageIO
import Lottie
import QuartzCore
import UniformTypeIdentifiers
import StickerFiestaCore

struct StickerMedia: StickerProcessor {
    private static let stickerSize = 512
    private static let traySize = 96
    private static let staticLimit = 100_000
    private static let animatedLimit = 500_000
    private static let trayLimit = 50_000
    private static let maxDurationMS = 10_000
    private static let vectorRenderRate = 24
    private static let sRGBColorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
    private static let ffmpegOptions = [
        "-y", "-nostdin", "-hide_banner", "-loglevel", "error", "-filter_threads", "2",
        "-max_alloc", "67108864", "-protocol_whitelist", "file", "-threads", "2",
        "-max_pixels", "4194304",
    ]

    func convert(_ data: Data, format: StickerFormat, animated: Bool) async throws -> Data {
        try Task.checkCancellation()
        let limit = (format == .tgs ? 4 : 2) * 1024 * 1024
        guard (1...limit).contains(data.count) else { throw MediaError.unreadable }

        let stillImage: CGImage?
        if format == .still {
            let picture = try image(data)
            if picture.width == Self.stickerSize, picture.height == Self.stickerSize,
               data.count <= Self.staticLimit, let webP = StickerWebP(data), webP.isStill {
                guard animated else { return data }
                guard let held = webP.holdingStill() else { throw MediaError.encoding }
                return held
            }
            stillImage = picture
        } else {
            guard animated else { throw MediaError.needsAnimatedPack }
            stillImage = nil
        }

        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(
            "stickerfiesta-media-\(UUID().uuidString)", isDirectory: true
        )
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: folder) }

        switch format {
        case .still:
            guard let stillImage else { throw MediaError.unreadable }
            let still = try encodeStill(stillImage, in: folder)
            guard animated else { return still }
            guard let result = StickerWebP(still)?.holdingStill() else { throw MediaError.encoding }
            return result
        case .tgs:
            let lottieJSON = data.starts(with: [0x1f, 0x8b]) ? StickerFiestaNativeMedia.inflateStickerGzip(data) : data
            guard let json = lottieJSON,
                  let animation = try? JSONDecoder().decode(LottieAnimation.self, from: json) else {
                throw MediaError.invalidVector
            }
            let (duration, count) = try await renderTGS(animation, in: folder)
            let input = [
                "-f", "image2", "-framerate", "\(count * 1_000)/\(duration)",
                "-start_number", "0", "-i", folder.appendingPathComponent("frame-%04d.png").path,
            ]
            return try encodeAnimation(input: input, minimumFPS: (2_000 + duration - 1) / duration, in: folder)
        case .webm:
            let video = folder.appendingPathComponent("source.webm")
            try data.write(to: video)
            // The native FFmpeg VP9 decoder ignores WebM's optional alpha plane.
            return try encodeAnimation(input: ["-c:v", "libvpx-vp9", "-f", "matroska", "-i", video.path], in: folder)
        }
    }

    func tray(from sticker: Data) async throws -> Data {
        try Task.checkCancellation()
        let picture = try image(sticker)
        let icon = try fit(picture, size: Self.traySize)
        let data = try png(icon)
        guard data.count <= Self.trayLimit else { throw MediaError.trayTooLarge }
        return data
    }

    private func encodeStill(_ original: CGImage, in folder: URL) throws -> Data {
        let input = folder.appendingPathComponent("still.png")
        let output = folder.appendingPathComponent("still.webp")
        let square = try fit(original, size: Self.stickerSize)
        let settings: [(lossless: Bool, quality: Int, resolution: Int)] = [
            (true, 100, 512), (false, 88, 512), (false, 72, 512), (false, 52, 512),
            (false, 32, 512), (false, 12, 512), (false, 32, 384), (false, 32, 256), (false, 22, 128),
        ]
        var lastResolution: Int?
        for setting in settings {
            try Task.checkCancellation()
            if setting.resolution != lastResolution {
                let picture = setting.resolution == Self.stickerSize ? square :
                    try fit(fit(square, size: setting.resolution), size: Self.stickerSize)
                try writePNG(picture, to: input)
                lastResolution = setting.resolution
            }
            let arguments = [
                "-f", "image2", "-i", input.path, "-frames:v", "1",
                "-c:v", "libwebp", "-lossless", setting.lossless ? "1" : "0",
                "-pix_fmt", setting.lossless ? "bgra" : "yuva420p",
                "-quality", "\(setting.quality)", "-compression_level", "4", "-f", "webp", output.path,
            ]
            try encode(arguments)
            if let result = try readFile(output, atMost: Self.staticLimit), StickerWebP(result)?.isStill == true {
                return result
            }
        }
        throw MediaError.stickerTooLarge
    }

    private func encodeAnimation(input: [String], minimumFPS: Int = 1, in folder: URL) throws -> Data {
        let output = folder.appendingPathComponent("animation.webp")
        let settings: [(fps: Int, quality: Int, resolution: Int)] = [
            (24, 82, 512), (18, 70, 512), (12, 54, 512), (8, 34, 512),
            (6, 24, 384), (4, 16, 256), (4, 8, 192), (4, 4, 128),
        ]
        for setting in settings {
            try Task.checkCancellation()
            let size = setting.resolution
            let fps = max(setting.fps, minimumFPS)
            var filter = "fps=\(fps),format=rgba,scale=\(size):\(size)"
                + ":force_original_aspect_ratio=decrease:force_divisible_by=2:flags=lanczos,"
                + "pad=\(size):\(size):(ow-iw)/2:(oh-ih)/2:color=black@0"
            if size != Self.stickerSize {
                filter += ",scale=512:512:flags=lanczos"
            }
            let arguments = input + [
                "-map", "0:v:0", "-an", "-sn", "-dn", "-t", "10",
                "-vf", filter + ",format=yuva420p", "-c:v", "libwebp_anim", "-loop", "0",
                "-quality", "\(setting.quality)", "-compression_level", "4", "-f", "webp", output.path,
            ]
            try encode(arguments)
            guard let result = try readFile(output, atMost: Self.animatedLimit),
                  let container = StickerWebP(result) else { continue }
            if container.isValidAnimation { return result }
            if let held = container.repeatOnlyFrame() { return held }
            if container.isStill {
                let picture = try image(result)
                let normalized: Data
                if result.count <= Self.staticLimit, picture.width == Self.stickerSize, picture.height == Self.stickerSize {
                    normalized = result
                } else {
                    normalized = try encodeStill(picture, in: folder)
                }
                if let held = StickerWebP(normalized)?.holdingStill() {
                    return held
                }
            }
        }
        throw MediaError.stickerTooLarge
    }

    private func encode(_ arguments: [String]) throws {
        let success = StickerFiestaNativeMedia.runFFmpeg(Self.ffmpegOptions + arguments)
        try Task.checkCancellation()
        guard success else { throw MediaError.encoding }
    }

    private func readFile(_ url: URL, atMost limit: Int) throws -> Data? {
        let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
        let count = (attributes[.size] as? NSNumber)?.intValue ?? 0
        guard count > 0, count <= limit else { return nil }
        return try Data(contentsOf: url)
    }

    @MainActor
    private func renderTGS(_ animation: LottieAnimation, in folder: URL) async throws -> (duration: Int, count: Int) {
        let milliseconds = animation.duration * 1_000
        let bounds = animation.bounds
        guard milliseconds.isFinite, milliseconds >= 16, milliseconds <= Double(Self.maxDurationMS),
              bounds.width.isFinite, bounds.height.isFinite,
              (1 ... 1_024).contains(bounds.width), (1 ... 1_024).contains(bounds.height) else {
            throw MediaError.invalidVector
        }

        let duration = Int(milliseconds.rounded())
        let frameCount = max(2, Int((milliseconds * Double(Self.vectorRenderRate) / 1_000).rounded()))
        let layer = LottieAnimationLayer(
            animation: animation,
            imageProvider: VectorImages(),
            configuration: LottieConfiguration(renderingEngine: .mainThread)
        )
        layer.anchorPoint = .zero
        layer.position = .zero
        layer.bounds = CGRect(origin: .zero, size: bounds.size)
        layer.contentsScale = 1
        layer.layoutIfNeeded()

        let side = CGFloat(Self.stickerSize)
        let scale = side / max(bounds.width, bounds.height)
        let x = (side - bounds.width * scale) / 2
        let y = (side - bounds.height * scale) / 2
        let context = try canvas(size: Self.stickerSize)
        let canvasRect = CGRect(x: 0, y: 0, width: Self.stickerSize, height: Self.stickerSize)
        for frame in 0 ..< frameCount {
            try Task.checkCancellation()
            let picture = try autoreleasepool {
                context.saveGState()
                defer { context.restoreGState() }
                context.clear(canvasRect)
                // Core Animation draws with its origin in the upper left on iOS.
                context.translateBy(x: x, y: side - y)
                context.scaleBy(x: scale, y: -scale)
                CATransaction.begin()
                CATransaction.setDisableActions(true)
                layer.currentProgress = CGFloat(frame) / CGFloat(frameCount)
                layer.forceDisplayUpdate()
                layer.render(in: context)
                CATransaction.commit()
                guard let picture = context.makeImage() else { throw MediaError.invalidVector }
                return picture
            }
            let file = folder.appendingPathComponent(String(format: "frame-%04d.png", frame))
            try await writeFrame(picture, to: file)
        }
        return (duration, frameCount)
    }

    private struct VectorImages: AnimationImageProvider {
        func imageForAsset(asset: ImageAsset) -> CGImage? { nil }
    }

    private func image(_ data: Data) throws -> CGImage {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any],
              let width = properties[kCGImagePropertyPixelWidth as String] as? Int,
              let height = properties[kCGImagePropertyPixelHeight as String] as? Int,
              (1 ... 2_048).contains(width), (1 ... 2_048).contains(height),
              let picture = CGImageSourceCreateImageAtIndex(source, 0, nil) else {
            throw MediaError.unreadable
        }
        return picture
    }

    private func canvas(size: Int) throws -> CGContext {
        guard let context = CGContext(
            data: nil, width: size, height: size, bitsPerComponent: 8,
            bytesPerRow: size * 4, space: Self.sRGBColorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else {
            throw MediaError.encoding
        }
        context.clear(CGRect(x: 0, y: 0, width: size, height: size))
        return context
    }

    private func fit(_ image: CGImage, size: Int) throws -> CGImage {
        let context = try canvas(size: size)
        context.interpolationQuality = .high
        let side = CGFloat(size)
        let scale = side / CGFloat(max(image.width, image.height))
        let width = CGFloat(image.width) * scale
        let height = CGFloat(image.height) * scale
        context.draw(image, in: CGRect(x: (side - width) / 2, y: (side - height) / 2, width: width, height: height))
        guard let result = context.makeImage() else { throw MediaError.encoding }
        return result
    }

    private func writeFrame(_ image: CGImage, to url: URL) async throws {
        try Task.checkCancellation()
        try autoreleasepool {
            try writePNG(image, to: url)
        }
    }

    private func writePNG(_ image: CGImage, to url: URL) throws {
        guard let encoder = CGImageDestinationCreateWithURL(url as CFURL, UTType.png.identifier as CFString, 1, nil) else {
            throw MediaError.encoding
        }
        try encodePNG(image, with: encoder)
    }

    private func png(_ image: CGImage) throws -> Data {
        let result = NSMutableData()
        guard let encoder = CGImageDestinationCreateWithData(result as CFMutableData, UTType.png.identifier as CFString, 1, nil) else {
            throw MediaError.encoding
        }
        try encodePNG(image, with: encoder)
        return result as Data
    }

    private func encodePNG(_ image: CGImage, with encoder: CGImageDestination) throws {
        CGImageDestinationAddImage(encoder, image, nil)
        guard CGImageDestinationFinalize(encoder) else { throw MediaError.encoding }
    }

    private enum MediaError: LocalizedError {
        case unreadable
        case invalidVector
        case needsAnimatedPack
        case encoding
        case stickerTooLarge
        case trayTooLarge

        var errorDescription: String? {
            switch self {
            case .unreadable: "This sticker’s image could not be decoded."
            case .invalidVector: "This Telegram vector animation could not be rendered."
            case .needsAnimatedPack: "This sticker requires an animated WhatsApp pack."
            case .encoding: "This sticker could not be converted to WebP."
            case .stickerTooLarge: "This sticker could not fit within WhatsApp’s size or animation limits."
            case .trayTooLarge: "The pack icon exceeded WhatsApp’s 50 KB limit."
            }
        }
    }
}
