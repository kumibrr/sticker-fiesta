import ActivityKit
import Foundation
import ImageIO
import StickerFiestaCore
import UIKit
import UniformTypeIdentifiers

@MainActor
enum ImportLiveActivity {
    typealias ImportActivity = Activity<ImportActivityAttributes>

    private static var refreshTask: Task<Void, Never>?

    static func startIfNeeded(for collection: StickerCollection, iconData: Data? = nil) -> ImportActivity? {
        guard collection.parts.count > collection.confirmedPartCount,
              ActivityAuthorizationInfo().areActivitiesEnabled,
              !active.contains(where: { $0.attributes.collectionID == collection.id }) else {
            return nil
        }
        // iOS may decline to show an activity. The import works independently.
        return try? ImportActivity.request(
            attributes: ImportActivityAttributes(
                collectionID: collection.id,
                iconData: compactIconData(from: iconData),
                sourceProvider: collection.provider ?? "telegram",
                targetProvider: "whatsapp"
            ),
            content: content(for: collection),
            pushType: nil
        )
    }

    private static func compactIconData(from raw: Data?) -> Data? {
        guard let raw,
              let source = CGImageSourceCreateWithData(raw as CFData, nil) else { return nil }
        // Stay well under ActivityKit's 4 KB total payload limit (base64 adds ~33%).
        let maxBytes = 2_400
        // 1. Prefer high-res alpha-preserving HEIC (96px–64px) so the icon is razor-sharp with no white box.
        for maxPixels in [96, 76, 64] {
            let options: [CFString: Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceThumbnailMaxPixelSize: maxPixels,
                kCGImageSourceShouldCacheImmediately: true,
            ]
            guard let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
                return nil
            }
            for quality in [0.75, 0.55, 0.35] as [CGFloat] {
                if let heic = encodeHEIC(cgImage, quality: quality), heic.count <= maxBytes {
                    return heic
                }
            }
        }
        // 2. Fallback to 96px–64px JPEG composited on pure black (matches Dynamic Island seamlessly).
        for maxPixels in [96, 76, 64] {
            let options: [CFString: Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceThumbnailMaxPixelSize: maxPixels,
                kCGImageSourceShouldCacheImmediately: true,
            ]
            guard let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary),
                  let onBlack = compositeOnBlack(cgImage) else {
                return nil
            }
            for quality in [0.80, 0.65, 0.50] as [CGFloat] {
                if let jpeg = onBlack.jpegData(compressionQuality: quality), jpeg.count <= maxBytes {
                    return jpeg
                }
            }
        }
        return nil
    }

    private static func compositeOnBlack(_ image: CGImage) -> UIImage? {
        let size = CGSize(width: image.width, height: image.height)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: size, format: format).image { ctx in
            UIColor.black.setFill()
            ctx.fill(CGRect(origin: .zero, size: size))
            UIImage(cgImage: image).draw(in: CGRect(origin: .zero, size: size))
        }
    }

    private static func encodeHEIC(_ image: CGImage, quality: CGFloat) -> Data? {
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data, UTType.heic.identifier as CFString, 1, nil) else {
            return nil
        }
        let properties: [CFString: Any] = [
            kCGImageDestinationLossyCompressionQuality: quality,
        ]
        CGImageDestinationAddImage(destination, image, properties as CFDictionary)
        guard CGImageDestinationFinalize(destination) else { return nil }
        return data as Data
    }

    static func cancelStart(_ activity: ImportActivity?) async {
        await activity?.end(nil, dismissalPolicy: .immediate)
    }

    static func refresh(from library: StickerLibrary) async {
        // Read the latest saved state after the previous update finishes. Foreground
        // confirmations and background syncs can otherwise overwrite each other's count.
        let previous = refreshTask
        let task = Task {
            _ = await previous?.value
            let activities = active
            guard !activities.isEmpty, let snapshot = try? await library.snapshot() else { return }

            for activity in activities {
                let id = activity.attributes.collectionID
                guard !snapshot.unreadableIDs.contains(id) else { continue }
                guard let collection = snapshot.collections.first(where: { $0.id == id }) else {
                    await activity.end(nil, dismissalPolicy: .immediate)
                    continue
                }
                let latest = content(for: collection)
                if latest.state.importedParts == latest.state.totalParts {
                    // The app shows completion. Remove this card before a later Undo starts another activity.
                    await activity.end(latest, dismissalPolicy: .immediate)
                } else if activity.content.state != latest.state {
                    await activity.update(latest)
                }
            }
        }
        refreshTask = task
        await task.value
    }

    private static var active: [ImportActivity] {
        ImportActivity.activities.filter { $0.activityState == .active || $0.activityState == .stale }
    }

    private static func content(for collection: StickerCollection) -> ActivityContent<ImportActivityAttributes.ContentState> {
        ActivityContent(state: ImportActivityAttributes.ContentState(
            title: String(collection.title.prefix(128)),
            importedStickers: collection.confirmedStickerCount,
            totalStickers: collection.stickerCount,
            importedParts: collection.confirmedPartCount,
            totalParts: collection.parts.count
        ), staleDate: nil)
    }
}
