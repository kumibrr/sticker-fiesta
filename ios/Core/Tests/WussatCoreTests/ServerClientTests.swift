import XCTest
@testable import WussatCore

final class ServerClientTests: XCTestCase {
    func testServerURLNormalizationAndValidation() throws {
        XCTAssertEqual(try ServerURL.parse("https://stickers.example.com/").absoluteString,
                       "https://stickers.example.com")
        XCTAssertEqual(try ServerURL.parse("stickers.example.com:8765/").absoluteString,
                       "https://stickers.example.com:8765")
        XCTAssertEqual(try ServerURL.parse("http://127.0.0.1:8765/api/").absoluteString,
                       "http://127.0.0.1:8765/api")
        XCTAssertEqual(try ServerURL.parse("http://localhost:8765").absoluteString,
                       "http://localhost:8765")
        XCTAssertEqual(try ServerURL.parse("http://[::1]:8765").absoluteString,
                       "http://[::1]:8765")
        XCTAssertThrowsError(try ServerURL.parse("http://stickers.example.com"))
        XCTAssertThrowsError(try ServerURL.parse("http://192.168.1.10:8765"))
        XCTAssertThrowsError(try ServerURL.parse("   "))
        XCTAssertThrowsError(try ServerURL.parse("ftp://stickers.example.com"))
    }

    func testAuthenticatedUserDisplayNamePrefersUsername() {
        XCTAssertEqual(AuthenticatedUser(id: 1, username: "israel", name: "Israel").displayName, "@israel")
        XCTAssertEqual(AuthenticatedUser(id: 1, username: "", name: "Israel").displayName, "Israel")
        XCTAssertEqual(AuthenticatedUser(id: 1, username: "", name: "").displayName, "Telegram User")
    }
}
