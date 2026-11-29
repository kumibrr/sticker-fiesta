import Foundation
import XCTest
@testable import WussatCore
#if canImport(CryptoKit)
import CryptoKit
#endif
#if canImport(CommonCrypto)
import CommonCrypto
#endif

final class WhatsAppPackClientTests: XCTestCase {
    func testParsesWhatsAppCatalogLinks() throws {
        XCTAssertTrue(WhatsAppPackClient.isWhatsAppLink("https://wa.me/stickerpack/CuppyPack_01"))
        XCTAssertTrue(WhatsAppPackClient.isWhatsAppLink("https://api.whatsapp.com/stickerpack/abc-123/?foo=bar"))
        XCTAssertFalse(WhatsAppPackClient.isWhatsAppLink("https://t.me/addstickers/HotCherry"))
        XCTAssertEqual(try WhatsAppPackClient.parsePackID("https://wa.me/stickerpack/CuppyPack_01"), "CuppyPack_01")
        XCTAssertEqual(try WhatsAppPackClient.parsePackID("https://www.whatsapp.com/stickerpack/abc-123/"), "abc-123")
        XCTAssertEqual(try WhatsAppPackClient.parsePackID("DirectPackId"), "DirectPackId")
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
