import ActivityKit
import Foundation

struct ImportActivityAttributes: ActivityAttributes, Sendable {
    enum Action: String, Sendable {
        case open
        case next
        case retry
    }

    struct Route: Sendable, Equatable {
        let collectionID: String
        let action: Action
    }

    struct ContentState: Codable, Hashable, Sendable {
        let title: String
        let importedStickers: Int
        let totalStickers: Int
        let importedParts: Int
        let totalParts: Int
    }

    let collectionID: String
    let iconData: Data?
    let sourceProvider: String
    let targetProvider: String

    init(
        collectionID: String,
        iconData: Data? = nil,
        sourceProvider: String = "Telegram",
        targetProvider: String = "WhatsApp"
    ) {
        self.collectionID = collectionID
        self.iconData = iconData
        self.sourceProvider = sourceProvider
        self.targetProvider = targetProvider
    }

    var destination: URL? {
        URL(string: "stickerfiesta://import/" + collectionID)
    }

    var nextDestination: URL? {
        URL(string: "stickerfiesta://import/" + collectionID + "/next")
    }

    var retryDestination: URL? {
        URL(string: "stickerfiesta://import/" + collectionID + "/retry")
    }

    static func collectionID(from url: URL) -> String? {
        route(from: url)?.collectionID
    }

    static func route(from url: URL) -> Route? {
        let path = url.pathComponents
        guard url.scheme == "stickerfiesta", url.host == "import",
              (path.count == 2 || path.count == 3),
              url.query == nil, url.fragment == nil else { return nil }
        let id = path[1]
        let entire = id.startIndex..<id.endIndex
        guard id.range(of: #"^(?:[a-z0-9_]{1,64}|file_[a-f0-9]{64})$"#,
                       options: .regularExpression) == entire else { return nil }
        if path.count == 2 {
            return Route(collectionID: id, action: .open)
        }
        guard let action = Action(rawValue: path[2]), action != .open else { return nil }
        return Route(collectionID: id, action: action)
    }
}
