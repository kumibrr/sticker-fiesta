package dev.wussat.stickers;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.util.JsonReader;
import android.util.JsonToken;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class PackFile {
    static final int MAX_FILE_BYTES = 128 * 1024 * 1024;
    private static final int MAX_STICKERS = 500;
    private static final int COVER_LIMIT = 50_000;
    private static final int MAX_STRING_BYTES = base64Length(AnimatedWebp.LEGACY_ANIMATED_LIMIT);
    private static final Pattern CHAT_STICKER = Pattern.compile("(?:^STK-|(?:^|[-_])STICKER[-_]).*\\.(?:webp|was)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern WHATSAPP_ATTACHMENT = Pattern.compile("^STK-\\d{8}-WA\\d+\\.(?:webp|was)$", Pattern.CASE_INSENSITIVE);

    private record Sticker(String hash, String emoji, boolean animated) {}
    private record RawSticker(String name, byte[] data) {}
    private record Content(String name, String title, String publisher, boolean animated,
                           String tray, List<Sticker> stickers) {}

    private PackFile() {}

    static final class ArchiveWithoutMetadata extends IOException {
        private final boolean chatExport;

        ArchiveWithoutMetadata(boolean chatExport) {
            super("The ZIP file does not have .wastickers metadata.");
            this.chatExport = chatExport;
        }

        boolean chatExport() {
            return chatExport;
        }
    }

    static PackStore.Source importPack(Context context, InputStream input) throws IOException {
        return importPack(context, input, "files");
    }

    static PackStore.Source importPack(Context context, InputStream input, String provider) throws IOException {
        File staging = null;
        try {
            Content content;
            try (var json = new JsonReader(new InputStreamReader(new BoundedInput(input),
                    StandardCharsets.UTF_8.newDecoder()))) {
                staging = Files.createTempDirectory(context.getCacheDir().toPath(), "pack-import-").toFile();
                content = readPack(json, staging);
            }
            return publish(context, staging, content, provider);
        } catch (IllegalStateException error) {
            throw new IOException("This file does not contain a valid Sticker Fiesta pack.", error);
        } finally {
            cleanupStaging(staging);
        }
    }

    static PackStore.Source importWastickers(Context context, InputStream input, boolean requireMetadata) throws IOException {
        File staging = Files.createTempDirectory(context.getCacheDir().toPath(), "wastickers-import-").toFile();
        try {
            String title = "";
            String author = "";
            byte[] cover = null;
            List<RawSticker> rawStickers = new ArrayList<>();
            long totalBytes = 0;

            File archive = new File(staging, "archive.zip");
            try (OutputStream output = Files.newOutputStream(archive.toPath())) {
                copyZipBytes(input, output, MAX_FILE_BYTES);
            }
            try (ZipFile zip = new ZipFile(archive)) {
                if (requireMetadata) requireWastickersMetadata(zip);
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;
                    String entryName = entry.getName();
                    if (entryName.contains("/") || entryName.contains("\\") || entryName.contains("..")) continue;
                    String lower = entryName.toLowerCase(Locale.ROOT);
                    if (!lower.endsWith(".webp") && !lower.endsWith(".png")
                            && !"title.txt".equals(lower) && !"author.txt".equals(lower)) continue;
                    byte[] data;
                    try (InputStream stream = zip.getInputStream(entry)) {
                        ByteArrayOutputStream output = new ByteArrayOutputStream();
                        copyZipBytes(stream, output, AnimatedWebp.LEGACY_ANIMATED_LIMIT * 2);
                        data = output.toByteArray();
                    }
                    totalBytes += data.length;
                    if (totalBytes > MAX_FILE_BYTES) {
                        throw new IOException("The .wastickers file exceeds 128 MiB.");
                    }
                    if ("title.txt".equals(lower)) {
                        title = new String(data, StandardCharsets.UTF_8).trim();
                    } else if ("author.txt".equals(lower)) {
                        author = new String(data, StandardCharsets.UTF_8).trim();
                    } else if ("cover.png".equals(lower) || "tray.png".equals(lower)) {
                        cover = data;
                    } else if (lower.endsWith(".webp") || lower.endsWith(".png")) {
                        if (rawStickers.size() >= MAX_STICKERS) {
                            throw new IOException("The .wastickers pack has too many stickers.");
                        }
                        rawStickers.add(new RawSticker(entryName, data));
                    }
                }
            }

            if (rawStickers.isEmpty()) {
                throw new IOException("This .wastickers file does not contain any stickers.");
            }
            rawStickers.sort(Comparator.comparing(e -> e.name().toLowerCase(Locale.ROOT)));
            if (title.isEmpty()) title = "WhatsApp Pack";
            if (author.isEmpty()) author = PackStore.DEFAULT_PUBLISHER;

            boolean animated = false;
            for (var item : rawStickers) {
                if (AnimatedWebp.isAnimated(item.data())) {
                    animated = true;
                    break;
                }
            }

            List<Sticker> stickers = new ArrayList<>();
            List<String> identityParts = new ArrayList<>();
            identityParts.add("wastickers");
            identityParts.add(title);
            File firstStickerFile = null;
            for (var item : rawStickers) {
                File tmp = File.createTempFile("wa-stk-", ".webp", staging);
                StickerMedia.convert(item.data(), item.name(), tmp, animated);
                byte[] converted = Files.readAllBytes(tmp.toPath());
                String hash = PackRules.digest(converted);
                File dest = new File(staging, stickerFilename(hash));
                if (!dest.exists()) {
                    Files.move(tmp.toPath(), dest.toPath());
                } else {
                    tmp.delete();
                }
                if (firstStickerFile == null) firstStickerFile = dest;
                stickers.add(new Sticker(hash, "🙂", animated));
                identityParts.add(hash);
            }

            String tray;
            if (cover != null && cover.length <= COVER_LIMIT && decodesImage(cover, "image/png", StickerMedia.TRAY_SIZE)) {
                tray = "tray-" + PackRules.digest(cover) + ".png";
                Files.write(new File(staging, tray).toPath(), cover);
            } else {
                File tmpTray = File.createTempFile("wa-tray-", ".png", staging);
                StickerMedia.tray(firstStickerFile, tmpTray);
                byte[] trayBytes = Files.readAllBytes(tmpTray.toPath());
                tray = "tray-" + PackRules.digest(trayBytes) + ".png";
                Files.move(tmpTray.toPath(), new File(staging, tray).toPath());
            }

            String name = "file_" + PackRules.digest(identityParts.toArray(new String[0]));
            Content content = new Content(name, PackRules.displayName(title, ""), PackRules.displayName(author, ""),
                    animated, tray, stickers);
            return publish(context, staging, content, "whatsapp");
        } finally {
            cleanupStaging(staging);
        }
    }

    private static void requireWastickersMetadata(ZipFile zip) throws ArchiveWithoutMetadata {
        boolean hasTranscript = false;
        boolean hasWhatsAppTranscript = false;
        boolean hasChatSticker = false;
        boolean hasWhatsAppAttachment = false;
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory()) continue;
            String name = entry.getName().toLowerCase(Locale.ROOT);
            if ("title.txt".equals(name) || "author.txt".equals(name)) return;
            String basename = name.substring(name.lastIndexOf('/') + 1);
            hasTranscript |= basename.endsWith(".txt");
            hasWhatsAppTranscript |= "_chat.txt".equals(basename)
                    || (basename.startsWith("whatsapp chat") && basename.endsWith(".txt"));
            hasChatSticker |= CHAT_STICKER.matcher(basename).find();
            hasWhatsAppAttachment |= WHATSAPP_ATTACHMENT.matcher(basename).matches();
        }
        throw new ArchiveWithoutMetadata(hasWhatsAppTranscript || hasWhatsAppAttachment || (hasTranscript && hasChatSticker));
    }

    static byte[] exportPack(PackStore store, PackStore.Source source) throws IOException {
        if (source.packs().isEmpty()) {
            throw new IOException("This pack has no stickers to send yet.");
        }
        PackStore.Pack first = source.packs().get(0);
        File trayFile = store.asset(source.name(), first.tray());
        if (!trayFile.isFile()) {
            throw new IOException("Pack cover icon is missing.");
        }
        byte[] coverBytes = Files.readAllBytes(trayFile.toPath());
        Base64.Encoder b64 = Base64.getEncoder();
        boolean animated = first.animated();
        JSONArray stickersJson = new JSONArray();
        int remaining = source.stickerCount();
        try {
            originalStickers:
            for (PackStore.Pack pack : source.packs()) {
                for (PackStore.Sticker sticker : pack.stickers()) {
                    if (remaining-- == 0) break originalStickers;
                    File file = store.asset(source.name(), sticker.file());
                    if (!file.isFile()) continue;
                    byte[] bytes = Files.readAllBytes(file.toPath());
                    if (animated && bytes.length > AnimatedWebp.ANIMATED_LIMIT) {
                        throw new IOException("An animated sticker exceeds the server's 500 KB export limit.");
                    }
                    if (!animated && bytes.length > StickerMedia.STATIC_LIMIT) {
                        bytes = StickerMedia.encodeStill(bytes);
                    }
                    JSONArray emojis = new JSONArray();
                    if (sticker.emoji() != null && !sticker.emoji().isEmpty()) {
                        emojis.put(sticker.emoji());
                    }
                    stickersJson.put(new JSONObject()
                            .put("data", b64.encodeToString(bytes))
                            .put("emojis", emojis));
                }
            }
            if (stickersJson.length() == 0) {
                throw new IOException("No sticker images were found for this pack.");
            }
            String id = PackRules.digest("export", source.name(), source.title());
            JSONObject root = new JSONObject()
                    .put("schema", 1)
                    .put("id", id)
                    .put("title", source.title())
                    .put("publisher", first.publisher() == null ? PackStore.DEFAULT_PUBLISHER : first.publisher())
                    .put("animated", animated)
                    .put("cover", b64.encodeToString(coverBytes))
                    .put("stickers", stickersJson);
            return root.toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException error) {
            throw new IOException("Could not prepare pack data for export.", error);
        }
    }

    private static void copyZipBytes(InputStream input, OutputStream output, int maxBytes) throws IOException {
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = input.read(buf)) != -1) {
            if (n > maxBytes - total) {
                throw new IOException("The .wastickers archive or one of its entries is too large.");
            }
            output.write(buf, 0, n);
            total += n;
        }
    }

    private static void cleanupStaging(File staging) {
        if (staging != null) {
            File[] files = staging.listFiles();
            if (files != null) {
                for (File file : files) file.delete();
            }
            staging.delete();
        }
    }

    private static Content readPack(JsonReader json, File staging) throws IOException {
        String name = null;
        String title = null;
        String publisher = "";
        String tray = null;
        Boolean animated = null;
        List<Sticker> stickers = null;
        var fields = new HashSet<String>();
        json.beginObject();
        while (json.hasNext()) {
            switch (uniqueField(json, fields)) {
                case "schema" -> {
                    if (json.peek() != JsonToken.NUMBER || !json.nextString().equals("1")) {
                        throw new IOException("This Sticker Fiesta file uses an unsupported format version.");
                    }
                }
                case "id" -> {
                    name = "file_" + readString(json);
                    if (!name.matches(PackStore.FILE_SOURCE_NAME)) {
                        throw new IOException("The pack file has an invalid identifier.");
                    }
                }
                case "title" -> title = readText(json, 128, "title", false);
                case "publisher" -> publisher = readText(json, 128, "publisher", true);
                case "animated" -> animated = json.nextBoolean();
                case "cover" -> {
                    byte[] cover = readMedia(json, COVER_LIMIT);
                    if (!decodesImage(cover, "image/png", StickerMedia.TRAY_SIZE)) {
                        throw new IOException("The pack cover must be a 96×96 PNG.");
                    }
                    tray = "tray-" + PackRules.digest(cover) + ".png";
                    Files.write(new File(staging, tray).toPath(), cover);
                }
                case "stickers" -> stickers = readStickers(json, staging);
                default -> throw new IOException("Unexpected field in the Sticker Fiesta pack file.");
            }
        }
        json.endObject();
        if (json.peek() != JsonToken.END_DOCUMENT || !fields.contains("schema") || name == null
                || title == null || tray == null || animated == null || stickers == null || stickers.isEmpty()) {
            throw new IOException("The Sticker Fiesta pack file is missing required information.");
        }
        for (Sticker sticker : stickers) {
            if (sticker.animated() != animated) {
                throw new IOException("Every sticker must match the pack’s animation setting.");
            }
        }
        if (publisher.trim().isEmpty()) publisher = PackStore.DEFAULT_PUBLISHER;
        return new Content(name, title, PackRules.displayName(publisher, ""), animated, tray, stickers);
    }

    private static List<Sticker> readStickers(JsonReader json, File staging) throws IOException {
        var stickers = new ArrayList<Sticker>();
        json.beginArray();
        while (json.hasNext()) {
            if (stickers.size() == MAX_STICKERS) {
                throw new IOException("A pack file can contain up to 500 stickers.");
            }
            byte[] image = null;
            String emoji = "🙂";
            var fields = new HashSet<String>();
            json.beginObject();
            while (json.hasNext()) {
                switch (uniqueField(json, fields)) {
                    case "data" -> image = readMedia(json, AnimatedWebp.LEGACY_ANIMATED_LIMIT);
                    case "emojis" -> emoji = readEmojis(json);
                    default -> throw new IOException("Unexpected field in a sticker in this pack file.");
                }
            }
            json.endObject();
            if (image == null || !AnimatedWebp.isWebp(image)) {
                throw new IOException("Every sticker in a pack file must be a WebP image.");
            }
            boolean animated = AnimatedWebp.isAnimated(image);
            if ((animated ? !AnimatedWebp.isValid(image, AnimatedWebp.LEGACY_ANIMATED_LIMIT)
                    : image.length > StickerMedia.LEGACY_STATIC_LIMIT)
                    || !decodesImage(image, "image/webp", AnimatedWebp.STICKER_SIZE)) {
                throw new IOException("Sticker " + (stickers.size() + 1) + " exceeds WhatsApp’s WebP limits or is damaged.");
            }
            String hash = PackRules.digest(image);
            File file = new File(staging, stickerFilename(hash));
            if (!file.isFile()) Files.write(file.toPath(), image);
            stickers.add(new Sticker(hash, emoji, animated));
        }
        json.endArray();
        return stickers;
    }

    private static String readEmojis(JsonReader json) throws IOException {
        var values = new ArrayList<String>();
        json.beginArray();
        int count = 0;
        while (json.hasNext()) {
            if (++count > 3) throw new IOException("A sticker can contain up to three emoji labels.");
            String value = readText(json, 32, "emoji label", false);
            // The Android sticker provider returns emoji as a comma-separated field.
            if (!value.contains(",")) values.add(value);
        }
        json.endArray();
        return values.isEmpty() ? "🙂" : String.join(",", values);
    }

    private static String uniqueField(JsonReader json, Set<String> fields) throws IOException {
        String name = json.nextName();
        if (!fields.add(name)) throw new IOException("The pack file repeats a field.");
        return name;
    }

    private static String readString(JsonReader json) throws IOException {
        if (json.peek() != JsonToken.STRING) throw new IOException("Expected text in the pack file.");
        return json.nextString();
    }

    private static String readText(JsonReader json, int limit, String name, boolean allowEmpty) throws IOException {
        String value = readString(json);
        int length = value.codePointCount(0, value.length());
        if (length > limit || (!allowEmpty && value.trim().isEmpty()) || value.codePoints()
                .anyMatch(cp -> cp < 32 || cp == 127 || (cp >= 0xd800 && cp <= 0xdfff))) {
            throw new IOException("The pack file has an invalid " + name + ".");
        }
        return value;
    }

    private static byte[] readMedia(JsonReader json, int limit) throws IOException {
        String encoded = readString(json);
        if (encoded.isEmpty() || encoded.length() > base64Length(limit) || encoded.length() % 4 != 0) {
            throw new IOException("An image in the pack file is empty, invalid, or too large.");
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length > limit) throw new IOException("An image in the pack file is too large.");
            return bytes;
        } catch (IllegalArgumentException error) {
            throw new IOException("An image in the pack file has invalid encoding.", error);
        }
    }

    private static int base64Length(int bytes) {
        return ((bytes + 2) / 3) * 4;
    }

    private static boolean decodesImage(byte[] bytes, String mime, int size) {
        var options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (options.outWidth != size || options.outHeight != size || !mime.equals(options.outMimeType)) return false;
        var image = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (image == null) return false;
        image.recycle();
        return true;
    }

    private static synchronized PackStore.Source publish(Context context, File staging, Content content, String provider) throws IOException {
        var store = new PackStore(context);
        String name = content.name();
        PackStore.Source previous = store.find(name);
        List<PackStore.Pack> oldPacks = previous == null ? Collections.emptyList() : previous.packs();
        List<PackStore.Pack> packs = new ArrayList<>();
        Map<String, File> assets = new LinkedHashMap<>();
        assets.put(content.tray(), new File(staging, content.tray()));
        List<List<Sticker>> groups = PackRules.split(content.stickers());
        for (List<Sticker> group : groups) {
            int number = packs.size() + 1;
            String id = name + (content.animated() ? "-animated-" : "-static-") + number;
            String suffix = groups.size() > 1 ? " (" + number + "/" + groups.size() + ")" : "";
            String title = PackRules.displayName(content.title(), suffix);
            List<String> revision = new ArrayList<>();
            Collections.addAll(revision, title, content.publisher(), content.tray());
            Map<String, Integer> occurrences = new HashMap<>();
            List<PackStore.Sticker> stickers = new ArrayList<>();
            for (Sticker sticker : group) {
                String hash = sticker.hash();
                int count = occurrences.merge(hash, 1, Integer::sum);
                String file = stickerFilename(count == 1 ? hash : PackRules.digest(hash, Integer.toString(count)));
                assets.putIfAbsent(file, new File(staging, stickerFilename(hash)));
                stickers.add(new PackStore.Sticker(file, sticker.emoji()));
                revision.add(file);
                revision.add(sticker.emoji());
            }
            String version = PackRules.digest(revision.toArray(new String[0]));
            packs.add(new PackStore.Pack(id, title, version, content.animated(), content.tray(), stickers, content.publisher()));
        }
        int retired = (int) oldPacks.stream().filter(old -> packs.stream().noneMatch(pack -> pack.id().equals(old.id()))).count();
        if (previous != null) retired = Math.max(retired, previous.retiredParts());
        String effectiveProvider = (provider == null || provider.isEmpty()) ? "files" : provider;
        var result = new PackStore.Source(name, content.title(), System.currentTimeMillis(), "", retired, packs,
                effectiveProvider, content.stickers().size());
        store.installFile(result, assets);
        if (!packs.equals(oldPacks)) SyncEngine.notifyProvider(context, packs, oldPacks);
        SyncEngine.notifyChange(context);
        return result;
    }

    private static String stickerFilename(String hash) {
        return "sticker-" + hash + ".webp";
    }

    // JsonReader streams the document but buffers an individual string. Bound both before decoding.
    private static final class BoundedInput extends FilterInputStream {
        private int total;
        private int stringBytes;
        private int literalBytes;
        private boolean inString;
        private boolean escaped;

        BoundedInput(InputStream input) {
            super(input);
        }

        @Override public int read() throws IOException {
            int value = in.read();
            if (value >= 0) {
                checkSize(1);
                checkString(value);
            }
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = in.read(buffer, offset, length);
            if (count > 0) {
                checkSize(count);
                for (int i = offset; i < offset + count; i++) checkString(buffer[i]);
            }
            return count;
        }

        private void checkSize(int count) throws IOException {
            total += count;
            if (total > MAX_FILE_BYTES) throw new IOException("The pack file exceeds 128 MiB.");
        }

        private void checkString(int value) throws IOException {
            if (!inString) {
                inString = value == '"';
                stringBytes = 0;
                switch (value) {
                    case '"', ' ', '\t', '\r', '\n', '{', '}', '[', ']', ':', ',' -> literalBytes = 0;
                    default -> {
                        if (++literalBytes > 64) throw new IOException("A value in the pack file is too large.");
                    }
                }
            } else if (!escaped && value == '"') {
                inString = false;
            } else {
                escaped = !escaped && value == '\\';
                if (++stringBytes > MAX_STRING_BYTES) throw new IOException("A field in the pack file is too large.");
            }
        }
    }
}
