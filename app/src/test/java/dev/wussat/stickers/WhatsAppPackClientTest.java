package dev.wussat.stickers;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class WhatsAppPackClientTest {
    @Test
    public void parsesPublicWhatsAppLinks() throws Exception {
        assertTrue(WhatsAppPackClient.isWhatsAppLink("https://wa.me/stickerpack/CuppyPack_01"));
        assertTrue(WhatsAppPackClient.isWhatsAppLink("https://api.whatsapp.com/stickerpack/abc-123/?foo=bar"));
        assertFalse(WhatsAppPackClient.isWhatsAppLink("https://t.me/addstickers/HotCherry"));
        assertEquals("CuppyPack_01", WhatsAppPackClient.parsePackId("https://wa.me/stickerpack/CuppyPack_01"));
        assertEquals("abc-123", WhatsAppPackClient.parsePackId("https://www.whatsapp.com/stickerpack/abc-123/"));
        assertEquals("DirectPackId", WhatsAppPackClient.parsePackId("DirectPackId"));
    }

    @Test
    public void decryptsWhatsAppMediaWithHkdfAndHmac() throws Exception {
        byte[] mediaKey = new byte[32];
        for (int i = 0; i < mediaKey.length; i++) mediaKey[i] = (byte) (i + 1);
        byte[] keys = WhatsAppPackClient.hkdfSha256(mediaKey, "WhatsApp Image Keys".getBytes(StandardCharsets.UTF_8), 80);
        byte[] iv = Arrays.copyOfRange(keys, 0, 16);
        byte[] cipherKey = Arrays.copyOfRange(keys, 16, 48);
        byte[] macKey = Arrays.copyOfRange(keys, 48, 80);

        byte[] plaintext = "RIFF....WEBPtest-sticker-payload".getBytes(StandardCharsets.UTF_8);
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cipherKey, "AES"), new IvParameterSpec(iv));
        byte[] ciphertext = cipher.doFinal(plaintext);

        Mac hmac = Mac.getInstance("HmacSHA256");
        hmac.init(new SecretKeySpec(macKey, "HmacSHA256"));
        hmac.update(iv);
        hmac.update(ciphertext);
        byte[] tag = Arrays.copyOfRange(hmac.doFinal(), 0, 10);

        byte[] encrypted = new byte[ciphertext.length + tag.length];
        System.arraycopy(ciphertext, 0, encrypted, 0, ciphertext.length);
        System.arraycopy(tag, 0, encrypted, ciphertext.length, tag.length);

        byte[] decrypted = WhatsAppPackClient.decryptMedia(encrypted, mediaKey);
        assertArrayEquals(plaintext, decrypted);
    }
}
