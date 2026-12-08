import XCTest
@testable import StickerFiestaCore

final class ServerClientTests: XCTestCase {
    func testReadsServerArchiveChoicesAndExplicitExpiry() throws {
        let response = Data("""
        {"error":"Choose a pack.","upload_token":"fixture_token","pack_choices":[
          {"id":"First.stickerpack","label":"First","sticker_count":1},
          {"id":"Second#pack.stickerpack","label":"Second"}
        ]}
        """.utf8)
        guard case .choose(let selection) = ArchiveUploadResponseError.decode(status: 422, data: response) else {
            return XCTFail("Expected a recognized archive selection.")
        }
        XCTAssertEqual(selection.token, "fixture_token")
        XCTAssertEqual(selection.choices, [
            ArchivePackChoice(id: "First.stickerpack", label: "First", stickerCount: 1),
            ArchivePackChoice(id: "Second#pack.stickerpack", label: "Second", stickerCount: nil),
        ])
        XCTAssertNil(ArchiveUploadResponseError.decode(status: 200, data: response))
        let duplicates = Data("""
        {"pack_choices":[{"id":"same","label":"First"},{"id":"same","label":"Second"}]}
        """.utf8)
        XCTAssertNil(ArchiveUploadResponseError.decode(status: 422, data: duplicates))
        XCTAssertNil(ArchiveUploadResponseError.decode(status: 404, data: Data(#"{"error":"Not found"}"#.utf8)))
        guard case .expired = ArchiveUploadResponseError.decode(status: 404, data: Data(#"{"upload_expired":true}"#.utf8))
        else { return XCTFail("Expected the server's explicit upload expiry.") }
    }

    func testDescribesCompleteAndPartialDownloadsUsingServerHandoff() throws {
        let client = StickerFiestaServerClient(baseURL: try ServerURL.parse("https://example.com"))
        func result(files: [[String: String]], metadata: [String: Any] = [:]) throws -> SendPackResult {
            let response = metadata.merging([
                "receiver": "whatsapp", "part_count": 2, "bundle_url": "/exports/all.zip",
                "handoff": " Open the archives in Sticker Maker. ", "files": files,
            ]) { first, _ in first }
            return try client.decodeSendResult(JSONSerialization.data(withJSONObject: response), title: "Tickets", publishing: false)
        }
        let first = ["url": "/exports/first.wastickers", "name": "first.wastickers"]
        let second = ["url": "/exports/second.wastickers", "name": "second.wastickers"]

        let complete = try result(files: [first, second])
        XCTAssertNil(complete.downloadNotice)
        XCTAssertEqual(complete.handoffInstructions, "If you download the combined ZIP, unzip it first. Open the archives in Sticker Maker.")

        let partial = try result(files: [second], metadata: ["missing_file_count": 1])
        XCTAssertEqual(partial.downloadNotice, "1 of 2 parts are available.")
        XCTAssertEqual(partial.handoffInstructions, "Open the archives in Sticker Maker.")
        XCTAssertNil(partial.bundleDownloadURL)
        XCTAssertEqual(partial.downloadURL, partial.downloads.first?.url)

        let otherFormat = try result(files: [first], metadata: ["receiver": "line", "missing_file_count": 1])
        XCTAssertEqual(otherFormat.downloadNotice, "Some export files are unavailable.")
        XCTAssertThrowsError(try result(files: [], metadata: ["missing_file_count": 2])) { error in
            XCTAssertEqual(error.localizedDescription, "The export files are unavailable. Export the pack again.")
        }
    }

    func testCurrentWhatsAppBundlePreservesWholeCollectionHandoff() throws {
        let client = StickerFiestaServerClient(baseURL: try ServerURL.parse("https://example.com"))
        let response = Data("""
        {"receiver":"whatsapp","sticker_count":31,"part_count":2,"bundle_url":"/exports/all.zip",
         "part_ranges":[{"first":1,"last":28},{"first":29,"last":31}],
         "handoff":"Open the ZIP in Sticker Fiesta to restore the whole collection.",
         "files":[{"url":"/exports/one","part_number":1,"sticker_count":28},
                  {"url":"/exports/two","part_number":2,"sticker_count":3}]}
        """.utf8)

        let result = try client.decodeSendResult(response, title: "Tickets", publishing: false)
        XCTAssertNotNil(result.bundleDownloadURL)
        XCTAssertEqual(result.handoffInstructions, "Open the ZIP in Sticker Fiesta to restore the whole collection.")
        XCTAssertEqual(result.downloads.map(\.downloadLabel), [
            "Download Part 1 · Stickers 1–28", "Download Part 2 · Stickers 29–31"
        ])

        var partial = try XCTUnwrap(JSONSerialization.jsonObject(with: response) as? [String: Any])
        let files = try XCTUnwrap(partial["files"] as? [[String: Any]])
        partial["files"] = Array(files.suffix(1))
        let remaining = try client.decodeSendResult(JSONSerialization.data(withJSONObject: partial),
                                                   title: "Tickets", publishing: false)
        XCTAssertNil(remaining.bundleDownloadURL)
        XCTAssertEqual(remaining.downloads.map(\.downloadLabel), ["Download Part 2 · Stickers 29–31"])
    }

    func testSendResultPreservesBundleAndEveryFileWithEncodedURLs() throws {
        let client = StickerFiestaServerClient(baseURL: try ServerURL.parse("https://example.com/fiesta%20app"))
        let response = Data("""
        {"bundle_url":"/api/exports/abc/bundle.zip","title":"Tickets","sticker_count":31,"files":[
          {"url":"/api/exports/abc/file/Ticket%20one.wastickers","download_name":"Ticket one.wastickers","part_number":1,"sticker_count":28},
          {"url":"/api/exports/abc/file/Ticket%20two.wastickers?mode=download","name":"Ticket two.wastickers","part_number":2,"sticker_count":3}
        ]}
        """.utf8)

        let result = try client.decodeSendResult(response, title: "", publishing: false)
        XCTAssertEqual(result.downloadURL?.absoluteString, "https://example.com/fiesta%20app/api/exports/abc/bundle.zip")
        XCTAssertEqual(result.downloads.map(\.name), ["Ticket one.wastickers", "Ticket two.wastickers"])
        XCTAssertEqual(result.downloads.map(\.partNumber), [1, 2])
        XCTAssertEqual(result.downloads.map(\.stickerCount), [28, 3])
        XCTAssertEqual(result.downloads.map(\.downloadLabel), [
            "Download Part 1 · 28 stickers", "Download Part 2 · 3 stickers"
        ])
        XCTAssertEqual(result.downloads.last?.url.absoluteString,
                       "https://example.com/fiesta%20app/api/exports/abc/file/Ticket%20two.wastickers?mode=download")
    }

    func testSendResultKeepsValidFilesWhenBundleOrOtherEntriesAreUnavailable() throws {
        let client = StickerFiestaServerClient(baseURL: try ServerURL.parse("https://example.com/fiesta"))
        let response = Data("""
        {"bundle_url":"//another.example/bundle.zip","files":[
          {"name":"missing"},
          {"url":"/api/exports/abc/file/part-02.zip","name":"part-02.zip"},
          {"url":"/api/exports/abc/file/part-03.zip","name":"part-03.zip"}
        ]}
        """.utf8)
        let result = try client.decodeSendResult(response, title: "Tickets", publishing: false)
        XCTAssertEqual(result.downloads.map(\.name), ["part-02.zip", "part-03.zip"])
        XCTAssertEqual(result.downloadURL, result.downloads.first?.url)
    }

    func testFileExportCatalogSelectsDownloadReceiversAndPreservesAvailability() throws {
        let response = Data("""
        {"receivers":[
          {"id":"needs-key","label":"Needs key","category":"download","configured":false},
          {"id":"mobile","label":"Mobile backup","category":"whatsapp"},
          {"id":"discord","label":"Discord","category":"publish"},
          {"id":"future-format","label":" Future Format ","category":"download","description":"An offline archive."},
          {"id":"whatsapp","label":"WhatsApp archive","category":"whatsapp"},
          {"id":"future-format","label":"Duplicate","category":"download"},
          {"id":"legacy","label":"Legacy download"},
          {"id":"invalid/id","label":"Invalid ID","category":"download"},
          {"id":"blank","label":"  ","category":"download"},
          {"id":"unknown","label":"Unknown category","category":"unknown"}
        ]}
        """.utf8)

        let options = try StickerFiestaServerClient.decodeFileExportDestinations(response)
        XCTAssertEqual(options.map(\.id), ["future-format", "whatsapp", "legacy", "needs-key"])
        XCTAssertEqual(options.map(\.configured), [true, true, true, false])
        XCTAssertEqual(options.first?.label, "Future Format")
        XCTAssertEqual(options.first?.description, "An offline archive.")
        XCTAssertTrue(try StickerFiestaServerClient.decodeFileExportDestinations(Data(#"{"receivers":[]}"#.utf8)).isEmpty)
        XCTAssertThrowsError(try StickerFiestaServerClient.decodeFileExportDestinations(Data("{}".utf8)))
    }

    func testImportCatalogPreservesReferenceMetadataAndAvailability() throws {
        let response = Data("""
        {"sources":[
          {"id":"slack","label":"Slack","configured":false},
          {"id":"new-source","label":" New source ","hint":"example-pack","reference_label":"Pack ID","description":"Enter the pack ID."},
          {"id":"whatsapp","label":"WhatsApp Public Pack","configured":false},
          {"id":"new-source","label":"Duplicate","configured":false},
          {"id":"invalid/id","label":"Invalid ID"},
          {"id":"blank-label","label":"  "}
        ]}
        """.utf8)

        let sources = try StickerFiestaServerClient.decodeImportSources(response)
        XCTAssertEqual(sources.map(\.id), ["new-source", "slack", "whatsapp"])
        XCTAssertEqual(sources.map(\.configured), [true, false, false])
        XCTAssertEqual(sources.first?.label, "New source")
        XCTAssertEqual(sources.first?.hint, "example-pack")
        XCTAssertEqual(sources.first?.referenceLabel, "Pack ID")
        XCTAssertEqual(sources.first?.description, "Enter the pack ID.")
    }

    func testImportCatalogDistinguishesEmptyAndMissingLists() throws {
        XCTAssertTrue(try StickerFiestaServerClient.decodeImportSources(Data(#"{"sources":[]}"#.utf8)).isEmpty)
        XCTAssertThrowsError(try StickerFiestaServerClient.decodeImportSources(Data(#"{"receivers":[]}"#.utf8)))
    }

    func testPublishingCatalogFiltersAndOrdersServerDestinations() throws {
        let response = Data("""
        {"receivers":[
          {"id":"slack-api","label":"Slack Enterprise","category":"publish","configured":false},
          {"id":"files","label":"Backup","category":"download","configured":true},
          {"id":"new-provider","label":"New provider","category":"publish","description":"Enter a room.","target_hint":"Room ID"},
          {"id":"discord","label":"Discord","category":"publish","configured":true},
          {"id":"discord","label":"Duplicate","category":"publish","configured":false},
          {"id":"","label":"Missing ID","category":"publish"},
          {"id":"with spaces","label":"Invalid ID","category":"publish"},
          {"id":"blank-label","label":"  ","category":"publish"}
        ]}
        """.utf8)

        let options = try StickerFiestaServerClient.decodePublishingDestinations(response)
        XCTAssertEqual(options.map(\.id), ["new-provider", "discord", "slack-api"])
        XCTAssertEqual(options.map(\.configured), [true, true, false])
        XCTAssertEqual(options.first?.label, "New provider")
        XCTAssertEqual(options.first?.description, "Enter a room.")
        XCTAssertEqual(options.first?.targetHint, "Room ID")
    }

    func testPublishingCatalogDistinguishesEmptyAndMalformedResponses() throws {
        XCTAssertTrue(try StickerFiestaServerClient.decodePublishingDestinations(Data(#"{"receivers":[]}"#.utf8)).isEmpty)
        XCTAssertThrowsError(try StickerFiestaServerClient.decodePublishingDestinations(Data("{}".utf8)))
    }

    func testOnlyStandaloneSecurePublicationURLsCanBeOpened() throws {
        let link = "https://discord.com/channels/42"
        let telegram = "https://t.me/addstickers/Fixture_by_bot"
        for value in [link, telegram] {
            let result = SendPackResult(publishResult: value, downloadURL: nil,
                                        downloadName: "", title: "Test", stickerCount: 1)
            XCTAssertEqual(result.publicationURL?.absoluteString, value)
        }
        for value in ["", "$matrix-event", "http://discord.com/channels/42",
                      "https://member@discord.com/channels/42", "https:///channels/42",
                      "https://discord.com/channels/42\nCheck your server", "javascript:alert(1)"] {
            let result = SendPackResult(publishResult: value, downloadURL: nil,
                                        downloadName: "", title: "Test", stickerCount: 1)
            XCTAssertNil(result.publicationURL, value)
            XCTAssertEqual(result.publishResult, value)
        }
    }

    func testSendResultKeepsProviderReportsSeparateFromDownloads() throws {
        let publication = try XCTUnwrap(URL(string: "https://t.me/addstickers/Fixture_by_bot"))
        let download = try XCTUnwrap(URL(string: "https://stickers.example.com/exports/pack.zip"))
        func result(_ publish: String, _ url: URL? = nil) -> SendPackResult {
            SendPackResult(publishResult: publish, downloadURL: url, downloadName: "pack.zip",
                           title: "Test", stickerCount: 31)
        }

        XCTAssertEqual(result(publication.absoluteString, download).delivery, .publication(publication))
        let discordReport = "Uploaded 28 of 31 stickers. The server reached its sticker limit."
        XCTAssertEqual(result(discordReport, download).delivery, .report(discordReport))
        XCTAssertEqual(result("$matrix-event").delivery, .report("$matrix-event"))
        XCTAssertEqual(result("", download).delivery, .download(download))
        XCTAssertEqual(result(" \t", download).delivery, .download(download))
        XCTAssertNil(result("").delivery)
        XCTAssertNil(result(" \n").delivery)
    }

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
