import ActivityKit
import Foundation

struct ImportActivityAttributes: ActivityAttributes, Sendable {
    struct ContentState: Codable, Hashable, Sendable {
        let title: String
        let importedStickers: Int
        let totalStickers: Int
        let importedParts: Int
        let totalParts: Int
    }

    let collectionID: String

    var destination: URL? {
        URL(string: "stickerfiesta://import/" + collectionID)
    }

    static func collectionID(from url: URL) -> String? {
        let path = url.pathComponents
        guard url.scheme == "stickerfiesta", url.host == "import", path.count == 2,
              url.query == nil, url.fragment == nil else { return nil }
        let id = path[1]
        let entire = id.startIndex..<id.endIndex
        guard id.range(of: #"^(?:[a-z0-9_]{1,64}|file_[a-f0-9]{64})$"#,
                       options: .regularExpression) == entire else { return nil }
        return id
    }
}
