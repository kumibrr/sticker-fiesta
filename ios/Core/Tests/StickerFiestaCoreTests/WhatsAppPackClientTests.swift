import Foundation
import XCTest
@testable import StickerFiestaCore
#if canImport(CryptoKit)
import CryptoKit
#endif
#if canImport(CommonCrypto)
import CommonCrypto
#endif

final class WhatsAppPackClientTests: XCTestCase {
    func testKeepsOnlyTheValidatedPackIDForNetworkRetries() throws {
        let link = "Try this set: <https://wa.me/stickerpack/Fiesta_01>."
        let packID = try WhatsAppPackClient.parsePackID(link)
        for code in [URLError.Code.notConnectedToInternet, .timedOut, .networkConnectionLost, .cannotFindHost] {
            let retry = try XCTUnwrap(WhatsAppCatalogRetry(
                packID: packID, causedBy: StickerFiestaError.transport("Network request failed.", code)
            ))
            XCTAssertEqual(retry.packID, "Fiesta_01")
            XCTAssertEqual(retry.localizedDescription, "Couldn’t load the WhatsApp pack. Check your connection and try again.")
        }
        XCTAssertNil(WhatsAppCatalogRetry(
            packID: link, causedBy: StickerFiestaError.transport("Network request failed.", .timedOut)
        ))
    }

    func testDoesNotOfferRetryForInvalidResponsesCertificatesOrCancellation() {
        let failures: [Error] = [
            StickerFiestaError.failure("WhatsApp could not serve that public sticker pack."),
            StickerFiestaError.transport("Invalid certificate.", .serverCertificateUntrusted),
            StickerFiestaError.transport("Cancelled.", .cancelled),
            CancellationError()
        ]
        for failure in failures {
            XCTAssertNil(WhatsAppCatalogRetry(packID: "Example", causedBy: failure))
        }
    }

    func testParsesWhatsAppCatalogLinks() throws {
        XCTAssertTrue(WhatsAppPackClient.isWhatsAppLink("https://wa.me/stickerpack/CuppyPack_01"))
        XCTAssertTrue(WhatsAppPackClient.isWhatsAppLink("https://api.whatsapp.com/stickerpack/abc-123/?foo=bar"))
        XCTAssertFalse(WhatsAppPackClient.isWhatsAppLink("https://t.me/addstickers/HotCherry"))
        XCTAssertEqual(try WhatsAppPackClient.parsePackID("https://wa.me/stickerpack/CuppyPack_01"), "CuppyPack_01")
        XCTAssertEqual(try WhatsAppPackClient.parsePackID("https://www.whatsapp.com/stickerpack/abc-123/"), "abc-123")
        XCTAssertEqual(try WhatsAppPackClient.parsePackID("WA.ME/stickerpack/CuppyPack_01"), "CuppyPack_01")
        XCTAssertFalse(WhatsAppPackClient.isWhatsAppLink("http://wa.me/stickerpack/Example"))
        XCTAssertEqual(try WhatsAppPackClient.parsePackID("DirectPackId"), "DirectPackId")
    }

    func testExtractsPublicPackLinksFromSharedMessages() throws {
        let link = "https://wa.me/stickerpack/Example"
        XCTAssertEqual(try WhatsAppPackClient.parsePackID("Try these stickers: <\(link)>"), "Example")
        XCTAssertEqual(try WhatsAppPackClient.parsePackID("A pack for you\n\(link)."), "Example")
        XCTAssertEqual(try WhatsAppPackClient.parsePackID("A pack for you\nwa.me/stickerpack/Example."), "Example")
        XCTAssertThrowsError(try WhatsAppPackClient.parsePackID("https://wa.me.example/stickerpack/Example"))
        XCTAssertThrowsError(try WhatsAppPackClient.parsePackID("https://example.test/?ref=\(link)"))
        XCTAssertThrowsError(try WhatsAppPackClient.parsePackID("https://example.test/?ref=wa.me/stickerpack/Example"))
        XCTAssertThrowsError(try WhatsAppPackClient.parsePackID("\(link) or https://wa.me/stickerpack/Second"))
        XCTAssertThrowsError(try WhatsAppPackClient.parsePackID("\(link) or https://t.me/addstickers/Second")) { error in
            XCTAssertEqual(error.localizedDescription, "Enter one sticker pack link at a time.")
        }
    }

    func testUnwrapsStoredWASAnimation() throws {
        let archive = makeWasArchive([.animation()])
        XCTAssertEqual(try WhatsAppPackClient.unwrapWasToLottieJSON(archive), WasZIPEntry.animationJSON)
    }

    func testUnwrapsDeflatedWASAnimationWithDataDescriptor() throws {
        let archive = makeWasArchive([.animation(deflated: true)])
        XCTAssertEqual(try WhatsAppPackClient.unwrapWasToLottieJSON(archive), WasZIPEntry.animationJSON)
    }

    func testPrefersCaseInsensitiveAnimationPathOverEarlierMetadata() throws {
        let archive = makeWasArchive([
            .metadata, .animation(named: "Animation/ANIMATION.JSON"),
        ])
        XCTAssertEqual(try WhatsAppPackClient.unwrapWasToLottieJSON(archive), WasZIPEntry.animationJSON)
    }

    func testFallsBackToFirstJSONEntry() throws {
        let archive = makeWasArchive([.metadata, .animation(named: "alternate.json")])
        XCTAssertEqual(try WhatsAppPackClient.unwrapWasToLottieJSON(archive), WasZIPEntry.metadata.payload)
    }

    func testRejectsWASWithoutJSON() {
        let archive = makeWasArchive([.animation(named: "image.webp")])
        XCTAssertThrowsError(try WhatsAppPackClient.unwrapWasToLottieJSON(archive))
    }

    func testUnwrapsWASJSONAtTheSizeLimit() throws {
        let limit = 4 * 1024 * 1024
        var entry = WasZIPEntry.animation()
        entry.payload.append(Data(repeating: 0x20, count: limit - entry.payload.count))
        entry.uncompressedSize = limit
        entry.checksum = 0x875b367f
        XCTAssertEqual(try WhatsAppPackClient.unwrapWasToLottieJSON(makeWasArchive([entry])), entry.payload)
    }

    func testRejectsWASWithOversizedJSON() {
        let oversized = 4 * 1024 * 1024 + 1
        var oversizedDeflate = WasZIPEntry.animation(deflated: true)
        oversizedDeflate.uncompressedSize = oversized
        var oversizedStored = WasZIPEntry.animation()
        oversizedStored.payload.append(Data(repeating: 0x20, count: oversized - oversizedStored.payload.count))
        oversizedStored.uncompressedSize = oversized
        oversizedStored.checksum = 0x2951f8de
        for entry in [oversizedDeflate, oversizedStored] {
            XCTAssertThrowsError(try WhatsAppPackClient.unwrapWasToLottieJSON(makeWasArchive([entry])))
        }
    }

    func testRejectsWASWithEmptyOrMalformedJSON() {
        let invalid: [(String, UInt32)] = [
            ("", 0), ("{}", 0xa3a6bf43), (#"{"broken":"#, 0x90525fa2),
            (#"{"a":1,}"#, 0x19292bcc), (#"{"a":[1,]}"#, 0xb704e065),
        ]
        for (contents, checksum) in invalid {
            var entry = WasZIPEntry.animation()
            entry.payload = Data(contents.utf8)
            entry.uncompressedSize = entry.payload.count
            entry.checksum = checksum
            XCTAssertThrowsError(try WhatsAppPackClient.unwrapWasToLottieJSON(makeWasArchive([entry])))
        }
    }

    func testAcceptsJSONPunctuationInsideStrings() throws {
        var entry = WasZIPEntry.animation()
        entry.payload = Data(#"{"label":",} ,] \"hello\" \\"}"#.utf8)
        entry.uncompressedSize = entry.payload.count
        entry.checksum = 0x052b7028
        let archive = makeWasArchive([entry])
        XCTAssertEqual(try WhatsAppPackClient.unwrapWasToLottieJSON(archive), entry.payload)
    }

    func testRejectsTraversalEvenWhenPreferredAnimationExists() {
        for path in ["../metadata.json", "sub/../metadata.json", "sub\\..\\metadata.json", "/metadata.json", "C:/metadata.json"] {
            let archive = makeWasArchive([.animation(), .animation(named: path)])
            XCTAssertThrowsError(try WhatsAppPackClient.unwrapWasToLottieJSON(archive), path)
        }
    }

    func testRejectsTruncatedArchiveAndDeflateWithFalseSize() {
        var entry = WasZIPEntry.animation(deflated: true)
        let archive = makeWasArchive([entry])
        XCTAssertThrowsError(try WhatsAppPackClient.unwrapWasToLottieJSON(archive.dropLast()))
        entry.uncompressedSize -= 2
        XCTAssertThrowsError(try WhatsAppPackClient.unwrapWasToLottieJSON(makeWasArchive([entry])))
    }

    func testRejectsWASWithIncorrectChecksum() {
        var entry = WasZIPEntry.animation()
        entry.checksum ^= 1
        XCTAssertThrowsError(try WhatsAppPackClient.unwrapWasToLottieJSON(makeWasArchive([entry])))
    }

    #if canImport(CryptoKit) && canImport(CommonCrypto)
    func testDecryptsWhatsAppMediaWithHKDFAndHMAC() throws {
        let mediaKey = Data((1...32).map { UInt8($0) })
        let derived = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: mediaKey),
            salt: Data(repeating: 0, count: 32),
            info: Data("WhatsApp Image Keys".utf8),
            outputByteCount: 80
        )
        let keys = derived.withUnsafeBytes { Data($0) }
        let iv = keys.subdata(in: 0..<16)
        let cipherKey = keys.subdata(in: 16..<48)
        let macKey = keys.subdata(in: 48..<80)

        let plaintext = Data("RIFF....WEBPtest-sticker-payload".utf8)
        let outputCapacity = plaintext.count + kCCBlockSizeAES128
        var ciphertext = Data(count: outputCapacity)
        var cipherLength: size_t = 0
        let status = ciphertext.withUnsafeMutableBytes { outPtr in
            plaintext.withUnsafeBytes { inPtr in
                cipherKey.withUnsafeBytes { keyPtr in
                    iv.withUnsafeBytes { ivPtr in
                        CCCrypt(
                            CCOperation(kCCEncrypt),
                            CCAlgorithm(kCCAlgorithmAES),
                            CCOptions(kCCOptionPKCS7Padding),
                            keyPtr.baseAddress, cipherKey.count,
                            ivPtr.baseAddress,
                            inPtr.baseAddress, plaintext.count,
                            outPtr.baseAddress, outputCapacity,
                            &cipherLength
                        )
                    }
                }
            }
        }
        XCTAssertEqual(status, CCCryptorStatus(kCCSuccess))
        ciphertext.count = cipherLength

        var hmac = HMAC<SHA256>(key: SymmetricKey(data: macKey))
        hmac.update(data: iv)
        hmac.update(data: ciphertext)
        let tag = Data(hmac.finalize()).prefix(10)

        let encrypted = ciphertext + tag
        let decrypted = try WhatsAppPackClient.decryptMedia(encrypted: encrypted, mediaKey: mediaKey)
        XCTAssertEqual(decrypted, plaintext)
    }
    #endif
}

struct WasZIPEntry {
    static let animationJSON = Data(#"{"v":"5.7.0","fr":30,"ip":0,"op":20,"w":512,"h":512,"layers":[]}"#.utf8)
    static let metadata = Self(name: "metadata.json", payload: Data(#"{"name":"metadata"}"#.utf8),
                               uncompressedSize: 19, checksum: 0x94860ef2, method: 0)

    let name: String
    var payload: Data
    var uncompressedSize: Int
    var checksum: UInt32
    let method: UInt16

    static func animation(named name: String = "animation/animation.json", deflated: Bool = false) -> Self {
        // Precomputed raw DEFLATE bytes for animationJSON.
        let compressed: [UInt8] = [
            0xab, 0x56, 0x2a, 0x53, 0xb2, 0x52, 0x32, 0xd5, 0x33, 0xd7, 0x33, 0x50, 0xd2, 0x51,
            0x4a, 0x2b, 0x52, 0xb2, 0x32, 0x36, 0xd0, 0x51, 0xca, 0x2c, 0x50, 0xb2, 0x32, 0xd0,
            0x51, 0xca, 0x2f, 0x50, 0xb2, 0x32, 0x32, 0xd0, 0x51, 0x2a, 0x57, 0xb2, 0x32, 0x35,
            0x34, 0xd2, 0x51, 0xca, 0x80, 0xd2, 0x39, 0x89, 0x95, 0xa9, 0x45, 0xc5, 0x4a, 0x56,
            0xd1, 0xb1, 0xb5, 0x00,
        ]
        return Self(name: name, payload: deflated ? Data(compressed) : animationJSON,
                    uncompressedSize: animationJSON.count, checksum: 0x2d9dc74c, method: deflated ? 8 : 0)
    }
}

func makeWasArchive(_ entries: [WasZIPEntry]) -> Data {
    var archive = Data()
    var directory = Data()
    for entry in entries {
        let offset = UInt32(archive.count)
        let name = Data(entry.name.utf8)
        let flags: UInt16 = entry.method == 8 ? 8 : 0
        let compressed = UInt32(entry.payload.count)
        let uncompressed = UInt32(entry.uncompressedSize)
        archive.appendLE(0x04034b50 as UInt32)
        archive.appendLE([20, flags, entry.method, 0, 0])
        archive.appendLE(flags == 0 ? entry.checksum : 0)
        archive.appendLE(flags == 0 ? compressed : 0)
        archive.appendLE(flags == 0 ? uncompressed : 0)
        archive.appendLE([UInt16(name.count), 0])
        archive.append(name)
        archive.append(entry.payload)
        if flags != 0 {
            archive.appendLE(0x08074b50 as UInt32)
            archive.appendLE(entry.checksum)
            archive.appendLE(compressed)
            archive.appendLE(uncompressed)
        }

        directory.appendLE(0x02014b50 as UInt32)
        directory.appendLE([20, 20, flags, entry.method, 0, 0])
        directory.appendLE(entry.checksum)
        directory.appendLE(compressed)
        directory.appendLE(uncompressed)
        directory.appendLE([UInt16(name.count), 0, 0, 0, 0])
        directory.appendLE(0 as UInt32)
        directory.appendLE(offset)
        directory.append(name)
    }
    let directoryOffset = UInt32(archive.count)
    archive.append(directory)
    archive.appendLE(0x06054b50 as UInt32)
    archive.appendLE([0, 0, UInt16(entries.count), UInt16(entries.count)])
    archive.appendLE(UInt32(directory.count))
    archive.appendLE(directoryOffset)
    archive.appendLE(0 as UInt16)
    return archive
}

private extension Data {
    mutating func appendLE<T: FixedWidthInteger>(_ value: T) {
        Swift.withUnsafeBytes(of: value.littleEndian) { append(contentsOf: $0) }
    }

    mutating func appendLE(_ values: [UInt16]) {
        for value in values { appendLE(value) }
    }
}
