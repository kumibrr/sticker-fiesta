package dev.stickerfiesta.stickers;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLHandshakeException;

public final class WhatsAppPackClientTest {
    @Test
    public void preservesPackIdForRetryableNetworkFailures() {
        IOException dns = new UnknownHostException("static.whatsapp.net");
        IOException timeout = new IOException("Server timeout", new SocketTimeoutException());
        for (IOException failure : new IOException[]{dns, timeout}) {
            IOException result = WhatsAppPackClient.catalogFetchFailure("Example", failure);
            assertTrue(result instanceof WhatsAppPackClient.CatalogConnectionException);
            assertEquals("Example", ((WhatsAppPackClient.CatalogConnectionException) result).packId);
            assertEquals(WhatsAppPackClient.CATALOG_RETRY_MESSAGE, result.getMessage());
            assertSame(failure, result.getCause());
        }
    }

    @Test
    public void keepsCatalogValidationAndCancellationErrorsIntact() {
        SSLHandshakeException tls = new SSLHandshakeException("Untrusted certificate");
        tls.initCause(new SocketTimeoutException());
        for (IOException failure : new IOException[]{new IOException("Invalid catalog response"), tls,
                new InterruptedIOException("Canceled")}) {
            assertSame(failure, WhatsAppPackClient.catalogFetchFailure("Example", failure));
        }
    }

    @Test
    public void parsesPublicWhatsAppLinks() throws Exception {
        assertTrue(WhatsAppPackClient.isWhatsAppLink("https://wa.me/stickerpack/CuppyPack_01"));
        assertTrue(WhatsAppPackClient.isWhatsAppLink("https://api.whatsapp.com/stickerpack/abc-123/?foo=bar"));
        assertFalse(WhatsAppPackClient.isWhatsAppLink("https://t.me/addstickers/HotCherry"));
        assertEquals("CuppyPack_01", WhatsAppPackClient.parsePackId("https://wa.me/stickerpack/CuppyPack_01"));
        assertEquals("abc-123", WhatsAppPackClient.parsePackId("https://www.whatsapp.com/stickerpack/abc-123/"));
        assertEquals("CuppyPack_01", WhatsAppPackClient.parsePackId("WA.ME/stickerpack/CuppyPack_01"));
        assertFalse(WhatsAppPackClient.isWhatsAppLink("http://wa.me/stickerpack/Example"));
        assertEquals("DirectPackId", WhatsAppPackClient.parsePackId("DirectPackId"));
    }

    @Test
    public void findsPublicPackLinksInSharedMessages() {
        String link = "https://wa.me/stickerpack/Example";
        assertEquals(link, WhatsAppPackClient.sharedCatalogLink("Try these stickers: <" + link + ">"));
        assertEquals(link, WhatsAppPackClient.sharedCatalogLink("A pack for you\n" + link + "."));
        assertEquals("wa.me/stickerpack/Example",
                WhatsAppPackClient.sharedCatalogLink("A pack for you\nwa.me/stickerpack/Example."));
        assertNull(WhatsAppPackClient.sharedCatalogLink("https://example.test/?ref=wa.me/stickerpack/Example"));
        assertNull(WhatsAppPackClient.sharedCatalogLink("https://wa.me.example/stickerpack/Example"));
        assertNull(WhatsAppPackClient.sharedCatalogLink("https://example.test/?ref=" + link));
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

    @Test
    public void unwrapsWasAnimationAfterManifest() throws IOException {
        byte[] manifest = "{\"manifest\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] animation = "{\"animation\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] archive = wasArchive(new WasEntry("manifest.json", manifest),
                new WasEntry("animation/animation.json", animation));

        assertArrayEquals(animation, unwrapWasJson(archive));
    }

    @Test
    public void matchesWasAnimationPathIgnoringCase() throws IOException {
        byte[] manifest = "{\"manifest\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] animation = "{\"animation\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] archive = wasArchive(new WasEntry("manifest.json", manifest),
                new WasEntry("ANIMATION/Animation.JSON", animation));

        assertArrayEquals(animation, unwrapWasJson(archive));
    }

    @Test
    public void unwrapsFirstSafeJsonWhenWasAnimationIsAbsent() throws IOException {
        byte[] first = "{\"first\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] second = "{\"second\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] archive = wasArchive(new WasEntry("directory.json/", new byte[0]),
                new WasEntry("../unsafe.json", second), new WasEntry("first.JSON", first),
                new WasEntry("second.json", second));

        assertArrayEquals(first, unwrapWasJson(archive));
    }

    @Test
    public void ignoresOversizedFallbackWhenWasAnimationIsPresent() throws IOException {
        byte[] animation = "{\"animation\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] archive = wasArchive(new WasEntry("manifest.json", new byte[4 * 1024 * 1024 + 1]),
                new WasEntry("animation/animation.json", animation));

        assertArrayEquals(animation, unwrapWasJson(archive));
    }

    @Test
    public void rejectsOversizedWasAnimationEvenWithAFallback() throws IOException {
        byte[] manifest = "{\"manifest\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] archive = wasArchive(new WasEntry("manifest.json", manifest),
                new WasEntry("animation/animation.json", new byte[4 * 1024 * 1024 + 1]));

        assertThrows(IOException.class, () -> WhatsAppPackClient.unwrapWasToTgs(archive));
    }

    private record WasEntry(String name, byte[] contents) {}

    private static byte[] wasArchive(WasEntry... entries) throws IOException {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(archive)) {
            for (WasEntry entry : entries) {
                zip.putNextEntry(new ZipEntry(entry.name()));
                zip.write(entry.contents());
                zip.closeEntry();
            }
        }
        return archive.toByteArray();
    }

    private static byte[] unwrapWasJson(byte[] archive) throws IOException {
        byte[] tgs = WhatsAppPackClient.unwrapWasToTgs(archive);
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(tgs))) {
            return gzip.readAllBytes();
        }
    }
}
