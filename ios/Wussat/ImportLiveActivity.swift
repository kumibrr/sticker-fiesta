import ActivityKit
import Foundation
import WussatCore

@MainActor
enum ImportLiveActivity {
    typealias ImportActivity = Activity<ImportActivityAttributes>

    private static var refreshTask: Task<Void, Never>?

    static func startIfNeeded(for collection: StickerCollection) -> ImportActivity? {
        guard collection.stickerCount > 30, collection.parts.count > collection.confirmedPartCount,
              ActivityAuthorizationInfo().areActivitiesEnabled,
              !active.contains(where: { $0.attributes.collectionID == collection.id }) else {
            return nil
        }
        // iOS may decline to show an activity. The import works independently.
        return try? ImportActivity.request(
            attributes: ImportActivityAttributes(collectionID: collection.id),
            content: content(for: collection),
            pushType: nil
        )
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
            guard !activities.isEmpty, let collections = try? await library.collections() else { return }

            for activity in activities {
                guard let collection = collections.first(where: { $0.id == activity.attributes.collectionID }),
                      collection.stickerCount > 30 else {
                    await activity.end(nil, dismissalPolicy: .immediate)
                    continue
                }
                let latest = content(for: collection)
                if latest.state.importedParts == latest.state.totalParts {
                    await activity.end(latest, dismissalPolicy: .after(Date().addingTimeInterval(120)))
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
