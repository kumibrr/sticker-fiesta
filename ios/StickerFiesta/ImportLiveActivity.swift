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
        let maxBytes = 2_200
        for maxPixels in [64, 48, 36, 28] {
            let options: [CFString: Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceThumbnailMaxPixelSize: maxPixels,
                kCGImageSourceShouldCacheImmediately: true,
            ]
            guard let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
                return nil
            }
            // Prefer HEIC first: preserves alpha transparency at tiny file sizes (~0.8–1.5 KB).
            for quality in [0.65, 0.45, 0.25] as [CGFloat] {
                if let heic = encodeImage(cgImage, type: UTType.heic.identifier as CFString, quality: quality),
                   heic.count <= maxBytes {
                    return heic
                }
            }
            let uiImage = UIImage(cgImage: cgImage)
            if let png = uiImage.pngData(), png.count <= maxBytes {
                return png
            }
            for quality in [0.65, 0.45, 0.25] as [CGFloat] {
                if let jpeg = uiImage.jpegData(compressionQuality: quality), jpeg.count <= maxBytes {
                    return jpeg
                }
            }
        }
        return nil
    }

    private static func encodeImage(_ image: CGImage, type: CFString, quality: CGFloat) -> Data? {
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data, type, 1, nil) else { return nil }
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
