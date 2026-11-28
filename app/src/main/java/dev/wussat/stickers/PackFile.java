package dev.wussat.stickers;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.util.JsonReader;
import android.util.JsonToken;

import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class PackFile {
    private static final int MAX_FILE_BYTES = 128 * 1024 * 1024;
    private static final int MAX_STICKERS = 500;
    private static final int COVER_LIMIT = 50_000;
    private static final int MAX_STRING_BYTES = base64Length(AnimatedWebp.ANIMATED_LIMIT);

    private record Sticker(String hash, String emoji, boolean animated) {}
    private record Content(String name, String title, String publisher, boolean animated,
                           String tray, List<Sticker> stickers) {}

    private PackFile() {}

    static PackStore.Source importPack(Context context, InputStream input) throws IOException {
        File staging = null;
        try {
            Content content;
            try (var json = new JsonReader(new InputStreamReader(new BoundedInput(input),
                    StandardCharsets.UTF_8.newDecoder()))) {
                staging = Files.createTempDirectory(context.getCacheDir().toPath(), "pack-import-").toFile();
                content = readPack(json, staging);
            }
            return publish(context, staging, content);
        } catch (IllegalStateException error) {
            throw new IOException("This file does not contain a valid Sticker Fiesta pack.", error);
        } finally {
            if (staging != null) {
                File[] files = staging.listFiles();
                if (files != null) {
                    for (File file : files) file.delete();
                }
                staging.delete();
            }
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
                    case "data" -> image = readMedia(json, AnimatedWebp.ANIMATED_LIMIT);
                    case "emojis" -> emoji = readEmojis(json);
                    default -> throw new IOException("Unexpected field in a sticker in this pack file.");
                }
            }
            json.endObject();
            if (image == null || !AnimatedWebp.isWebp(image)) {
                throw new IOException("Every sticker in a pack file must be a WebP image.");
            }
            boolean animated = AnimatedWebp.isAnimated(image);
            if ((animated ? !AnimatedWebp.isValid(image) : image.length > StickerMedia.STATIC_LIMIT)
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

    private static synchronized PackStore.Source publish(Context context, File staging, Content content) throws IOException {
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
        var result = new PackStore.Source(name, content.title(), System.currentTimeMillis(), "", retired, packs);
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
