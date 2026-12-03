package dev.wussat.stickers;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLException;

final class WhatsAppPackClient {
    static final String CATALOG_RETRY_MESSAGE = "Couldn’t load the WhatsApp pack. Check your connection and try again.";
    private static final Set<String> CATALOG_HOSTS = Set.of("wa.me", "api.whatsapp.com", "www.whatsapp.com");
    private static final Pattern LINK_PATTERN = Pattern.compile(
            "^https://([^/?#]+)/stickerpack/([a-zA-Z0-9_-]{1,128})/?(?:\\?[^#\\s]*)?$");
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,128}$");
    private static final int JSON_LIMIT = 2 * 1024 * 1024;
    private static final int MEDIA_LIMIT = 4 * 1024 * 1024;
    private static final int MAX_STICKERS = 200;

    private WhatsAppPackClient() {}

    static boolean isWhatsAppLink(String raw) {
        if (raw == null) return false;
        String trimmed = raw.trim();
        Matcher matcher = LINK_PATTERN.matcher(trimmed);
        return matcher.matches() && CATALOG_HOSTS.contains(matcher.group(1));
    }

    static String sharedCatalogLink(String text) {
        return SharedPackLink.find(text, WhatsAppPackClient::isWhatsAppLink);
    }

    static String parsePackId(String raw) throws IOException {
        if (raw == null) throw new IOException("Enter a WhatsApp https://wa.me/stickerpack/ link.");
        String trimmed = raw.trim();
        Matcher matcher = LINK_PATTERN.matcher(trimmed);
        if (matcher.matches() && CATALOG_HOSTS.contains(matcher.group(1))) {
            return matcher.group(2);
        }
        if (ID_PATTERN.matcher(trimmed).matches()) {
            return trimmed;
        }
        throw new IOException("Enter a WhatsApp https://wa.me/stickerpack/ link.");
    }

    static PackStore.Source importCatalogLink(Context context, String rawLink) throws IOException {
        return importCatalogLink(context, rawLink, WhatsAppPackClient::fetchCatalogPack);
    }

    @FunctionalInterface
    interface CatalogFetcher {
        CatalogPack fetch(String packId) throws IOException;
    }

    static PackStore.Source importCatalogLink(Context context, String rawLink, CatalogFetcher fetcher) throws IOException {
        String sharedLink = sharedCatalogLink(rawLink);
        String packId = parsePackId(sharedLink == null ? rawLink : sharedLink);
        CatalogPack catalog;
        try {
            catalog = fetcher.fetch(packId);
        } catch (IOException catalogError) {
            String serverUrl = SyncEngine.lastServerUrl(context);
            if (serverUrl.isEmpty() || Thread.currentThread().isInterrupted()) {
                throw catalogFetchFailure(packId, catalogError);
            }
            ServerClient client = SyncEngine.clientForServer(context, serverUrl);
            return PackFile.importDownloadedPack(context, "whatsapp", packId, output -> {
                try {
                    client.fetchMobilePack("whatsapp", catalogURL(packId), "", output);
                } catch (IOException serverError) {
                    throw catalogFetchFailure(packId, serverError);
                }
            });
        }
        return saveCatalogPack(context, packId, catalog);
    }

    static IOException catalogFetchFailure(String packId, IOException failure) {
        if (Thread.currentThread().isInterrupted()) return failure;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException) return failure;
            if (cause instanceof SocketTimeoutException || cause instanceof SocketException
                    || cause instanceof UnknownHostException) {
                return new CatalogConnectionException(packId, failure);
            }
            if (cause instanceof InterruptedIOException) return failure;
        }
        return failure;
    }

    static final class CatalogConnectionException extends IOException {
        final String packId;

        private CatalogConnectionException(String packId, IOException cause) {
            super(CATALOG_RETRY_MESSAGE, cause);
            this.packId = packId;
        }
    }

    private static String catalogURL(String packId) {
        return "https://wa.me/stickerpack/" + packId;
    }

    private static String catalogIdentity(String packId) {
        return "whatsapp\0" + catalogURL(packId);
    }

    static String catalogSourceName(String packId) {
        return "file_" + PackRules.digest(catalogIdentity(packId).getBytes(StandardCharsets.UTF_8));
    }

    static String catalogSourceName(PackStore store, String packId) {
        String legacy = "file_" + PackRules.digest(catalogIdentity(packId));
        return store.find(legacy) != null ? legacy : catalogSourceName(packId);
    }

    private static CatalogPack fetchCatalogPack(String packId) throws IOException {
        JSONObject metadata = fetchCatalogMetadata(packId);
        String title = metadata.optString("name", "").trim();
        if (title.isEmpty()) title = "WhatsApp Pack";
        String publisher = metadata.optString("publisher", "").trim();
        if (publisher.isEmpty()) publisher = PackStore.DEFAULT_PUBLISHER;

        JSONArray items = metadata.optJSONArray("stickers");
        if (items == null || items.length() == 0 || items.length() > MAX_STICKERS) {
            throw new IOException("WhatsApp did not return a valid sticker list.");
        }

        List<DecryptedSticker> decrypted = new ArrayList<>(items.length());
        boolean animated = false;
        long totalBytes = 0;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) throw new IOException("WhatsApp returned an invalid sticker entry.");
            DecryptedSticker sticker = downloadAndDecrypt(item);
            totalBytes += sticker.bytes().length;
            if (totalBytes > PackFile.MAX_FILE_BYTES) {
                throw new IOException("The WhatsApp pack exceeds 128 MiB.");
            }
            if ("was".equals(sticker.format()) || AnimatedWebp.isAnimated(sticker.bytes())) {
                animated = true;
            }
            decrypted.add(sticker);
        }
        return new CatalogPack(title, publisher, animated, decrypted);
    }

    private static PackStore.Source saveCatalogPack(Context context, String packId, CatalogPack catalog) throws IOException {
        String title = catalog.title();
        String publisher = catalog.publisher();
        boolean animated = catalog.animated();
        List<DecryptedSticker> decrypted = catalog.stickers();
        File staging = Files.createTempDirectory(context.getCacheDir().toPath(), "wa-catalog-").toFile();
        try {
            List<PreparedSticker> prepared = new ArrayList<>(decrypted.size());
            File firstFile = null;
            for (DecryptedSticker item : decrypted) {
                byte[] sourceBytes = item.bytes();
                String ext = ".webp";
                if ("was".equals(item.format())) {
                    sourceBytes = unwrapWasToTgs(sourceBytes);
                    ext = ".tgs";
                }
                File tmp = File.createTempFile("wa-cat-", ".webp", staging);
                StickerMedia.convert(sourceBytes, "sticker" + ext, tmp, animated);
                byte[] converted = Files.readAllBytes(tmp.toPath());
                String hash = PackRules.digest(converted);
                File dest = new File(staging, "sticker-" + hash + ".webp");
                if (!dest.exists()) {
                    Files.move(tmp.toPath(), dest.toPath());
                } else {
                    tmp.delete();
                }
                if (firstFile == null) firstFile = dest;
                prepared.add(new PreparedSticker(hash, item.emoji()));
            }

            File tmpTray = File.createTempFile("wa-cat-tray-", ".png", staging);
            StickerMedia.tray(firstFile, tmpTray);
            byte[] trayBytes = Files.readAllBytes(tmpTray.toPath());
            String tray = "tray-" + PackRules.digest(trayBytes) + ".png";
            Files.move(tmpTray.toPath(), new File(staging, tray).toPath());

            PackStore store = new PackStore(context);
            String sourceName = catalogSourceName(store, packId);
            PackStore.Source previous = store.find(sourceName);
            List<PackStore.Pack> oldPacks = previous == null ? Collections.emptyList() : previous.packs();

            List<PackStore.Pack> packs = new ArrayList<>();
            Map<String, File> assets = new LinkedHashMap<>();
            assets.put(tray, new File(staging, tray));
            List<List<PreparedSticker>> groups = PackRules.split(prepared, oldPacks);
            for (List<PreparedSticker> group : groups) {
                int number = packs.size() + 1;
                String id = sourceName + (animated ? "-animated-" : "-static-") + number;
                String suffix = groups.size() > 1 ? " (" + number + "/" + groups.size() + ")" : "";
                String partTitle = PackRules.displayName(title, suffix);
                List<String> revision = new ArrayList<>();
                Collections.addAll(revision, partTitle, publisher, tray);
                Map<String, Integer> occurrences = new HashMap<>();
                List<PackStore.Sticker> stickers = new ArrayList<>();
                for (PreparedSticker sticker : group) {
                    int count = occurrences.merge(sticker.hash(), 1, Integer::sum);
                    String file = "sticker-" + (count == 1 ? sticker.hash() : PackRules.digest(sticker.hash(), Integer.toString(count))) + ".webp";
                    assets.putIfAbsent(file, new File(staging, "sticker-" + sticker.hash() + ".webp"));
                    stickers.add(new PackStore.Sticker(file, sticker.emoji()));
                    revision.add(file);
                    revision.add(sticker.emoji());
                }
                String version = PackRules.digest(revision.toArray(new String[0]));
                packs.add(new PackStore.Pack(id, partTitle, version, animated, tray, stickers, publisher));
            }
            int retired = (int) oldPacks.stream().filter(old -> packs.stream().noneMatch(p -> p.id().equals(old.id()))).count();
            if (previous != null) retired = Math.max(retired, previous.retiredParts());
            PackStore.Source result = new PackStore.Source(sourceName, PackRules.displayName(title, ""),
                    System.currentTimeMillis(), "", retired, packs, "whatsapp", prepared.size());
            store.installFile(result, assets);
            if (!packs.equals(oldPacks)) SyncEngine.notifyProvider(context, packs, oldPacks);
            SyncEngine.notifyChange(context);
            return result;
        } finally {
            File[] files = staging.listFiles();
            if (files != null) {
                for (File f : files) f.delete();
            }
            staging.delete();
        }
    }

    record CatalogPack(String title, String publisher, boolean animated, List<DecryptedSticker> stickers) {}
    private record DecryptedSticker(byte[] bytes, String format, String emoji) {}
    private record PreparedSticker(String hash, String emoji) {}

    private static JSONObject fetchCatalogMetadata(String packId) throws IOException {
        String url = "https://static.whatsapp.net/sticker?lottie=1&cat=sticker_pack_data&id="
                + URLEncoder.encode(packId, "UTF-8") + "&lg=en";
        byte[] raw = httpGet(url, JSON_LIMIT);
        try {
            JSONArray array = new JSONArray(new String(raw, StandardCharsets.UTF_8));
            if (array.length() != 1) {
                throw new IOException("WhatsApp did not return a single public catalog pack.");
            }
            JSONObject metadata = array.getJSONObject(0);
            if (!packId.equals(metadata.optString("sticker-pack-id", ""))) {
                throw new IOException("WhatsApp returned a different catalog pack.");
            }
            return metadata;
        } catch (JSONException error) {
            throw new IOException("WhatsApp returned unexpected pack metadata.", error);
        }
    }

    private static DecryptedSticker downloadAndDecrypt(JSONObject item) throws IOException {
        String path = item.optString("direct-path", "");
        if (!path.startsWith("/v/") || path.indexOf('#') >= 0 || path.indexOf('\\') >= 0) {
            throw new IOException("WhatsApp did not provide a usable sticker path.");
        }
        String mime = item.optString("mimetype", "");
        String format;
        if ("image/webp".equals(mime)) {
            format = "webp";
        } else if ("application/was".equals(mime)) {
            format = "was";
        } else {
            throw new IOException("WhatsApp returned an unsupported sticker format.");
        }

        byte[] mediaKey = decodeHash(item.optString("media-key", ""));
        byte[] fileHash = decodeHash(item.optString("file-hash", ""));
        byte[] encFileHash = decodeHash(item.optString("enc-file-hash", ""));

        byte[] encrypted = httpGet("https://mmg.whatsapp.net" + path, MEDIA_LIMIT);
        if (encrypted.length <= 10 || !MessageDigest.isEqual(sha256(encrypted), encFileHash)) {
            throw new IOException("WhatsApp sticker ciphertext failed integrity verification.");
        }

        byte[] plaintext = decryptMedia(encrypted, mediaKey);
        if (!MessageDigest.isEqual(sha256(plaintext), fileHash)) {
            throw new IOException("WhatsApp sticker failed plaintext integrity verification.");
        }

        String emoji = "🙂";
        JSONArray emojis = item.optJSONArray("emojis");
        if (emojis != null && emojis.length() > 0) {
            String first = emojis.optString(0, "").trim();
            if (!first.isEmpty()) emoji = first;
        }
        return new DecryptedSticker(plaintext, format, emoji);
    }

    static byte[] decryptMedia(byte[] encrypted, byte[] mediaKey) throws IOException {
        try {
            byte[] keys = hkdfSha256(mediaKey, "WhatsApp Image Keys".getBytes(StandardCharsets.UTF_8), 80);
            byte[] iv = Arrays.copyOfRange(keys, 0, 16);
            byte[] cipherKey = Arrays.copyOfRange(keys, 16, 48);
            byte[] macKey = Arrays.copyOfRange(keys, 48, 80);
            byte[] ciphertext = Arrays.copyOfRange(encrypted, 0, encrypted.length - 10);
            byte[] macTag = Arrays.copyOfRange(encrypted, encrypted.length - 10, encrypted.length);

            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(macKey, "HmacSHA256"));
            hmac.update(iv);
            hmac.update(ciphertext);
            byte[] computed = Arrays.copyOfRange(hmac.doFinal(), 0, 10);
            if (!MessageDigest.isEqual(computed, macTag)) {
                throw new IOException("WhatsApp sticker authentication failed.");
            }

            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cipherKey, "AES"), new IvParameterSpec(iv));
            return cipher.doFinal(ciphertext);
        } catch (GeneralSecurityException error) {
            throw new IOException("WhatsApp sticker decryption failed.", error);
        }
    }

    static byte[] hkdfSha256(byte[] ikm, byte[] info, int length) throws GeneralSecurityException {
        Mac hmac = Mac.getInstance("HmacSHA256");
        hmac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
        byte[] prk = hmac.doFinal(ikm);

        ByteArrayOutputStream out = new ByteArrayOutputStream(length);
        byte[] previous = new byte[0];
        int counter = 1;
        while (out.size() < length) {
            hmac.init(new SecretKeySpec(prk, "HmacSHA256"));
            hmac.update(previous);
            hmac.update(info);
            hmac.update((byte) counter++);
            previous = hmac.doFinal();
            int take = Math.min(previous.length, length - out.size());
            out.write(previous, 0, take);
        }
        return out.toByteArray();
    }

    static byte[] unwrapWasToTgs(byte[] wasBytes) throws IOException {
        if (wasBytes.length > MEDIA_LIMIT) {
            throw new IOException("WhatsApp animation archive is too large.");
        }
        // Inspect the central directory via JDK ZipFile without inflating unrelated entries.
        Path tempZip = Files.createTempFile("wussat-was-", ".zip");
        try {
            Files.write(tempZip, wasBytes);
            try (ZipFile zip = new ZipFile(tempZip.toFile())) {
                ZipEntry animation = null;
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName().toLowerCase(Locale.ROOT);
                    if (entry.isDirectory() || name.contains("..") || name.startsWith("/") || name.contains("\\")) continue;
                    if ("animation/animation.json".equals(name)) {
                        animation = entry;
                        break;
                    }
                    if (animation == null && name.endsWith(".json")) animation = entry;
                }
                if (animation == null || animation.getSize() == 0) {
                    throw new IOException("WhatsApp animated sticker is missing Lottie JSON.");
                }
                if (animation.getSize() > MEDIA_LIMIT) {
                    throw new IOException("WhatsApp animation JSON is too large.");
                }
                if (animation.getMethod() != ZipEntry.STORED && animation.getMethod() != ZipEntry.DEFLATED) {
                    throw new IOException("WhatsApp animation JSON uses unsupported ZIP compression.");
                }

                ByteArrayOutputStream tgs = new ByteArrayOutputStream();
                CRC32 crc = new CRC32();
                int size = 0;
                try (InputStream input = zip.getInputStream(animation);
                     GZIPOutputStream gzip = new GZIPOutputStream(tgs)) {
                    byte[] buffer = new byte[4096];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        size += count;
                        if (size > MEDIA_LIMIT) throw new IOException("WhatsApp animation JSON is too large.");
                        crc.update(buffer, 0, count);
                        gzip.write(buffer, 0, count);
                    }
                }
                if (animation.getSize() >= 0 && size != animation.getSize()) {
                    throw new IOException("WhatsApp animation JSON failed ZIP size check.");
                }
                if (animation.getCrc() >= 0 && crc.getValue() != animation.getCrc()) {
                    throw new IOException("WhatsApp animation JSON failed ZIP integrity checks.");
                }
                return tgs.toByteArray();
            }
        } finally {
            Files.deleteIfExists(tempZip);
        }
    }

    private static byte[] decodeHash(String b64) throws IOException {
        if (b64 == null || b64.length() != 44) {
            throw new IOException("WhatsApp did not supply valid media integrity metadata.");
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(b64);
            if (decoded.length != 32) {
                throw new IOException("WhatsApp did not supply valid media integrity metadata.");
            }
            return decoded;
        } catch (IllegalArgumentException error) {
            throw new IOException("WhatsApp did not supply valid media integrity metadata.", error);
        }
    }

    private static byte[] sha256(byte[] data) throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException error) {
            throw new IOException("SHA-256 is unavailable.", error);
        }
    }

    private static byte[] httpGet(String url, int limit) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout((int) TimeUnit.SECONDS.toMillis(15));
        conn.setReadTimeout((int) TimeUnit.SECONDS.toMillis(30));
        conn.setRequestProperty("Accept", "application/json, */*");
        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("WhatsApp returned HTTP " + code + " while fetching the sticker pack.");
            }
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (out.size() + n > limit) {
                        throw new IOException("WhatsApp response exceeded the allowed size limit.");
                    }
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }
}
