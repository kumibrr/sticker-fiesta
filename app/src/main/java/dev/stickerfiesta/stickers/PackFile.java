package dev.stickerfiesta.stickers;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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
import java.util.stream.Collectors;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class PackFile {
    static final int MAX_FILE_BYTES = 128 * 1024 * 1024;
    private static final int MAX_STICKERS = 500;
    private static final int COVER_LIMIT = 50_000;
    private static final int WASTICKERS_ENTRY_LIMIT = AnimatedWebp.LEGACY_ANIMATED_LIMIT * 2;
    private static final int MAX_STRING_BYTES = base64Length(AnimatedWebp.LEGACY_ANIMATED_LIMIT);
    private static final Pattern CHAT_STICKER = Pattern.compile("(?:^STK-|(?:^|[-_])STICKER[-_]).*\\.(?:webp|was)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern WHATSAPP_ATTACHMENT = Pattern.compile("^STK-\\d{8}-WA\\d+\\.(?:webp|was)$", Pattern.CASE_INSENSITIVE);

    private static final Pattern WHATSAPP_PART = Pattern.compile("^(.+) \\(([1-9][0-9]*)/([1-9][0-9]*)\\)$");
    private static final int WASTICKERS_PART_LIMIT = 16 * 1024 * 1024;
    private static final String WASTICKERS_EMOJI_PREFIX = "Sticker Fiesta emojis v1\n";
    private static final int WASTICKERS_EMOJI_COMMENT_LIMIT = 16_384;
    private static final int WASTICKERS_EMOJI_ENTRY_LIMIT = 30;
    private static final Pattern WASTICKERS_EMOJI_JSON_TOKEN = Pattern.compile(
            "\"(?:[^\"\\\\\\x00-\\x1f]++|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*+\"|[{}\\[\\]:, \\t\\r\\n]++");

    private record WastickersPart(Path archive, String title, String author, byte[] cover,
                                  List<ZipEntry> stickers, boolean animated) {}
    private record CreatorSticker(String path, String emoji) {}
    private record CreatorAsset(ZipEntry entry, String emoji) {}
    private record CreatorPack(String identifier, String title, String publisher, String cover,
                               List<CreatorSticker> stickers) {}
    record CreatorPackChoice(String id, String label, int stickerCount) {
        String displayLabel() {
            if (stickerCount <= 0) return label;
            return label + " · " + stickerCount + (stickerCount == 1 ? " sticker" : " stickers");
        }
    }

    static final class CreatorSelectionRequired extends IOException {
        private final List<CreatorPackChoice> choices;

        private CreatorSelectionRequired(List<CreatorPackChoice> choices) {
            super("Choose a pack in this archive.");
            this.choices = Collections.unmodifiableList(new ArrayList<>(choices));
        }

        List<CreatorPackChoice> choices() {
            return choices;
        }
    }

    private static final class ArchiveBudget {
        private long remaining = MAX_FILE_BYTES;

        void consume(long size) throws IOException {
            remaining -= size;
            if (remaining < 0) throw new IOException("The .wastickers file exceeds 128 MiB.");
        }
    }

    private record Sticker(String hash, String emoji, boolean animated) {}
    private record Content(String name, String title, String publisher, boolean animated,
                           String tray, List<Sticker> stickers) {}

    private PackFile() {}

    static final class InvalidWhatsAppBundle extends IOException {
        InvalidWhatsAppBundle(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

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
        return importPack(context, input, provider, null);
    }

    @FunctionalInterface
    interface PackDownload {
        void writeTo(OutputStream output) throws IOException;
    }

    static PackStore.Source importDownloadedPack(Context context, String provider, String packId, PackDownload download)
            throws IOException {
        var file = Files.createTempFile(context.getCacheDir().toPath(), "pack-download-", ".json");
        try {
            try (var output = Files.newOutputStream(file)) {
                download.writeTo(output);
            }
            try (var input = Files.newInputStream(file)) {
                return importPack(context, input, provider, packId);
            }
        } finally {
            file.toFile().delete();
        }
    }

    private static PackStore.Source importPack(Context context, InputStream input, String provider, String packId)
            throws IOException {
        File staging = null;
        try {
            Content content;
            try (var json = new JsonReader(new InputStreamReader(new BoundedInput(input),
                    StandardCharsets.UTF_8.newDecoder()))) {
                staging = Files.createTempDirectory(context.getCacheDir().toPath(), "pack-import-").toFile();
                content = readPack(json, staging);
            }
            if (packId != null) {
                if (!content.name().equals(WhatsAppPackClient.catalogSourceName(packId))) {
                    throw new IOException("The server returned a different WhatsApp sticker pack.");
                }
                String name = WhatsAppPackClient.catalogSourceName(new PackStore(context), packId);
                content = new Content(name, content.title(), content.publisher(), content.animated(),
                        content.tray(), content.stickers());
            }
            return publish(context, staging, content, provider);
        } catch (IllegalStateException error) {
            throw new IOException("This file does not contain a valid Sticker Fiesta pack.", error);
        } finally {
            cleanupStaging(staging);
        }
    }

    static PackStore.Source importWastickers(Context context, InputStream input, boolean requireMetadata) throws IOException {
        var archive = Files.createTempFile(context.getCacheDir().toPath(), "wastickers-", ".zip");
        try {
            try (OutputStream output = Files.newOutputStream(archive)) {
                copyZipBytes(input, output, MAX_FILE_BYTES);
            }
            return importWastickers(context, archive, requireMetadata);
        } finally {
            archive.toFile().delete();
        }
    }

    static PackStore.Source importWastickers(Context context, Path archive, boolean requireMetadata) throws IOException {
        return importWastickers(context, archive, requireMetadata, null);
    }

    static PackStore.Source importWastickers(Context context, Path archive, boolean requireMetadata, String selection) throws IOException {
        File staging = Files.createTempDirectory(context.getCacheDir().toPath(), "wastickers-import-").toFile();
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            var files = zip.stream().filter(entry -> !entry.isDirectory()).collect(Collectors.toList());
            if (selection == null && !files.isEmpty() && files.stream().allMatch(entry ->
                    entry.getName().toLowerCase(Locale.ROOT).endsWith(".wastickers"))) {
                try {
                    return importWastickersBundle(context, zip, files, staging);
                } catch (IOException invalid) {
                    throw new InvalidWhatsAppBundle(invalid);
                }
            }
            var manifests = files.stream().filter(entry -> isCreatorManifest(entry.getName())).collect(Collectors.toList());
            if (!manifests.isEmpty()) {
                try {
                    if (manifests.size() != 1) throw new IOException("The ZIP contains more than one WhatsApp creator manifest.");
                    PackStore.Source creator = importCreatorArchive(context, zip, files, manifests.get(0), staging, selection);
                    if (creator != null) return creator;
                } catch (CreatorSelectionRequired choice) {
                    throw choice;
                } catch (IllegalStateException invalid) {
                    throw new InvalidWhatsAppBundle(new IOException("The WhatsApp creator manifest is invalid.", invalid));
                } catch (IOException invalid) {
                    throw new InvalidWhatsAppBundle(invalid);
                }
            }
            if (selection != null) throw new IOException("The selected pack is not in this archive.");
            if (requireMetadata) requireWastickersMetadata(zip);
            var part = readWastickersPart(archive, zip, new ArchiveBudget());
            return publishWastickers(context, staging, part.title(), List.of(part));
        } finally {
            cleanupStaging(staging);
        }
    }

    private static boolean isCreatorManifest(String path) {
        int separator = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        String basename = path.substring(separator + 1);
        return basename.equals("contents.json") || basename.equals("sticker_packs.wasticker");
    }

    private static PackStore.Source importCreatorArchive(Context context, ZipFile zip, List<? extends ZipEntry> files,
                                                         ZipEntry manifest, File staging, String selection) throws IOException {
        var budget = new ArchiveBudget();
        accountWastickersEntry(manifest, budget);
        CreatorPack pack = selectCreatorPack(readCreatorManifest(readWastickersEntry(zip, manifest)), selection);
        if (pack == null) return null;
        var members = new HashMap<String, ZipEntry>();
        for (ZipEntry file : files) {
            String path = safeCreatorPath(file.getName());
            if (members.putIfAbsent(path, file) != null) {
                throw new IOException("The WhatsApp creator archive repeats an entry name.");
            }
        }

        String manifestPath = manifest.getName();
        String directory = manifestPath.substring(0, manifestPath.lastIndexOf('/') + 1);
        String assetDirectory = pack.identifier().isEmpty() ? directory : directory + pack.identifier() + "/";
        var assets = new ArrayList<CreatorAsset>();
        var references = new HashMap<ZipEntry, String>();
        boolean animated = false;
        byte[] header = new byte[AnimatedWebp.EXTENDED_HEADER_SIZE];
        for (CreatorSticker sticker : pack.stickers()) {
            ZipEntry entry = creatorAsset(members, directory, assetDirectory, sticker.path());
            String previous = references.putIfAbsent(entry, sticker.path());
            if (previous != null && !previous.equals(sticker.path())) {
                throw new IOException("The WhatsApp creator manifest uses different paths for the same sticker file.");
            }
            assets.add(new CreatorAsset(entry, sticker.emoji()));
            accountWastickersEntry(entry, budget);
            if (!animated) animated = isAnimatedSticker(zip, entry, header);
        }

        byte[] cover = null;
        if (!pack.cover().isEmpty()) {
            ZipEntry entry = creatorAsset(members, directory, assetDirectory, pack.cover());
            accountWastickersEntry(entry, budget);
            cover = readWastickersEntry(zip, entry);
        }

        var stickers = new ArrayList<Sticker>();
        var identity = new ArrayList<>(List.of("whatsapp-creator", pack.identifier(), pack.title(), pack.publisher()));
        for (CreatorAsset asset : assets) {
            Sticker sticker = stageWhatsAppSticker(zip, asset.entry(), staging, animated, asset.emoji());
            stickers.add(sticker);
            identity.add(sticker.hash());
        }
        File first = new File(staging, stickerFilename(stickers.get(0).hash()));
        String tray = stageWhatsAppCover(staging, cover, first);
        String name = "file_" + PackRules.digest(identity.toArray(new String[0]));
        return publish(context, staging, new Content(name, pack.title(), pack.publisher(), animated, tray, stickers), "whatsapp");
    }

    private static ZipEntry creatorAsset(Map<String, ZipEntry> members, String directory, String assetDirectory,
                                         String path) throws IOException {
        ZipEntry besideManifest = members.get(directory + path);
        // The official Android sample places assets in a folder named after the pack identifier.
        ZipEntry inPackFolder = directory.equals(assetDirectory) ? null : members.get(assetDirectory + path);
        if (besideManifest != null && inPackFolder != null) {
            throw new IOException("More than one ZIP entry matches the creator asset " + path + ".");
        }
        ZipEntry entry = besideManifest != null ? besideManifest : inPackFolder;
        if (entry == null) throw new IOException("The WhatsApp creator archive is missing " + path + ".");
        return entry;
    }

    private static String safeCreatorPath(String path) throws IOException {
        if (path.contains("\\") || path.contains(":") || !validText(path, 65_535, false)) {
            throw new IOException("The WhatsApp creator archive contains an unsafe filename.");
        }
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw new IOException("The WhatsApp creator archive contains an unsafe filename.");
            }
        }
        return path;
    }

    private static CreatorPack selectCreatorPack(List<CreatorPack> packs, String selection) throws IOException {
        if (packs.isEmpty()) return null;
        if (packs.size() > 1) {
            var identifiers = new HashSet<String>();
            var titles = new HashMap<String, Integer>();
            for (var pack : packs) {
                if (pack.identifier().trim().isEmpty() || !identifiers.add(pack.identifier())) {
                    throw new IOException("Each creator pack must have a unique identifier.");
                }
                titles.merge(pack.title(), 1, Integer::sum);
            }
            if (selection == null) {
                var choices = packs.stream().map(pack -> new CreatorPackChoice(pack.identifier(),
                        titles.get(pack.title()) == 1 ? pack.title() : pack.title() + " (" + pack.identifier() + ")",
                        pack.stickers().size()))
                        .collect(Collectors.toList());
                throw new CreatorSelectionRequired(choices);
            }
        }
        if (selection == null) return packs.get(0);
        for (var pack : packs) if (pack.identifier().equals(selection)) return pack;
        throw new IOException("The selected pack is not in this archive.");
    }

    private static List<CreatorPack> readCreatorManifest(byte[] bytes) throws IOException {
        try (var json = new JsonReader(new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8.newDecoder()))) {
            var packs = new ArrayList<CreatorPack>();
            var fields = new HashSet<String>();
            json.beginObject();
            while (json.hasNext()) {
                if (!uniqueField(json, fields).equals("sticker_packs")) {
                    json.skipValue();
                    continue;
                }
                json.beginArray();
                if (!json.hasNext()) throw new IOException("The WhatsApp creator manifest does not contain any packs.");
                while (json.hasNext()) packs.add(readCreatorPack(json));
                json.endArray();
            }
            json.endObject();
            if (json.peek() != JsonToken.END_DOCUMENT) throw new IOException("The WhatsApp creator manifest is invalid.");
            return packs;
        }
    }

    private static CreatorPack readCreatorPack(JsonReader json) throws IOException {
        String identifier = "";
        String title = "";
        String publisher = "";
        String cover = "";
        List<CreatorSticker> stickers = Collections.emptyList();
        var fields = new HashSet<String>();
        json.beginObject();
        while (json.hasNext()) {
            switch (uniqueField(json, fields)) {
                case "identifier" -> identifier = readText(json, 128, "pack identifier", true);
                case "name" -> title = readText(json, 128, "pack name", false).trim();
                case "publisher" -> publisher = readText(json, 128, "pack publisher", true).trim();
                case "tray_image_file" -> cover = readString(json);
                case "stickers" -> stickers = readCreatorStickers(json);
                default -> json.skipValue();
            }
        }
        json.endObject();
        if (title.isEmpty() || stickers.isEmpty()) throw new IOException("The WhatsApp creator pack needs a name and stickers.");
        if (!identifier.isEmpty() && safeCreatorPath(identifier).contains("/")) {
            throw new IOException("The WhatsApp creator pack has an invalid identifier.");
        }
        if (!cover.isEmpty()) safeCreatorPath(cover);
        if (publisher.isEmpty()) publisher = PackStore.DEFAULT_PUBLISHER;
        return new CreatorPack(identifier, PackRules.displayName(title, ""), PackRules.displayName(publisher, ""),
                cover, stickers);
    }

    private static List<CreatorSticker> readCreatorStickers(JsonReader json) throws IOException {
        var stickers = new ArrayList<CreatorSticker>();
        json.beginArray();
        while (json.hasNext()) {
            if (stickers.size() == MAX_STICKERS) throw new IOException("A pack can contain up to 500 stickers.");
            String path = "";
            String emoji = "🙂";
            var fields = new HashSet<String>();
            json.beginObject();
            while (json.hasNext()) {
                switch (uniqueField(json, fields)) {
                    case "image_file" -> path = readString(json);
                    case "emojis" -> emoji = readEmojis(json);
                    default -> json.skipValue();
                }
            }
            json.endObject();
            stickers.add(new CreatorSticker(safeCreatorPath(path), emoji));
        }
        json.endArray();
        return stickers;
    }

    private static PackStore.Source importWastickersBundle(Context context, ZipFile zip, List<? extends ZipEntry> files,
                                                          File staging) throws IOException {
        String incomplete = "Keep every numbered WhatsApp part in the ZIP, once each.";
        if (files.size() > MAX_STICKERS / 3) throw new IOException(incomplete);
        var names = new HashSet<String>();
        var archiveBudget = new ArchiveBudget();
        var expandedBudget = new ArchiveBudget();
        var parts = new WastickersPart[files.size()];
        int stickerCount = 0;
        for (ZipEntry file : files) {
            if (!names.add(file.getName())) throw new IOException(incomplete);
            long size = file.getSize();
            if (size < 0 || size > WASTICKERS_PART_LIMIT) throw new IOException("A WhatsApp part exceeds 16 MiB.");
            archiveBudget.consume(size);
            Path nested = Files.createTempFile(staging.toPath(), "whatsapp-part-", ".zip");
            try (var input = new CheckedInputStream(zip.getInputStream(file), new CRC32());
                 var output = Files.newOutputStream(nested)) {
                if (copyZipBytes(input, output, (int) size) != size || input.getChecksum().getValue() != file.getCrc()) {
                    throw new IOException("A WhatsApp part is damaged.");
                }
            }

            WastickersPart part;
            try (var inner = new ZipFile(nested.toFile())) {
                if (inner.getEntry("title.txt") == null || inner.getEntry("author.txt") == null) {
                    throw new IOException("A WhatsApp part is missing its title or publisher.");
                }
                part = readWastickersPart(nested, inner, expandedBudget);
            }
            var match = WHATSAPP_PART.matcher(part.title());
            boolean numbered = match.matches();
            if (!numbered && files.size() == 1) {
                return publishWastickers(context, staging, part.title(), List.of(part));
            }
            if (!numbered || !match.group(3).equals(Integer.toString(parts.length))
                    || match.group(2).length() > Integer.toString(parts.length).length()) {
                throw new IOException(incomplete);
            }
            int position = Integer.parseInt(match.group(2)) - 1;
            if (position >= parts.length || parts[position] != null) throw new IOException(incomplete);
            if (part.stickers().size() < 3 || part.stickers().size() > 30) {
                throw new IOException("Each numbered WhatsApp part must contain between 3 and 30 stickers.");
            }
            stickerCount += part.stickers().size();
            if (stickerCount > MAX_STICKERS) throw new IOException("A pack can contain up to 500 stickers.");
            parts[position] = part;
        }

        WastickersPart first = parts[0];
        String title = first.title().substring(0, first.title().length() - (" (1/" + parts.length + ")").length());
        int titleCodePoints = title.codePointCount(0, title.length());
        boolean titleAtLimit = first.title().codePointCount(0, first.title().length()) == 128;
        for (int index = 0; index < parts.length; index++) {
            WastickersPart part = parts[index];
            String suffix = " (" + (index + 1) + "/" + parts.length + ")";
            String name = part.title().substring(0, part.title().length() - suffix.length());
            // Older exports shortened long titles again when the part number gained digits.
            int prefix = title.offsetByCodePoints(0, Math.min(titleCodePoints, 128 - suffix.length()));
            boolean sameTitle = name.equals(title) || (titleAtLimit && name.equals(title.substring(0, prefix)));
            if (!sameTitle || !part.author().equals(first.author()) || !Arrays.equals(part.cover(), first.cover())) {
                throw new IOException("The numbered parts must belong to the same WhatsApp collection.");
            }
        }
        return publishWastickers(context, staging, title.trim(), Arrays.asList(parts));
    }

    private static WastickersPart readWastickersPart(Path archive, ZipFile zip, ArchiveBudget budget) throws IOException {
        String title = "";
        String author = "";
        byte[] cover = null;
        List<ZipEntry> rawStickers = new ArrayList<>();
        var names = new HashSet<String>();
        byte[] header = new byte[AnimatedWebp.EXTENDED_HEADER_SIZE];
        boolean animated = false;
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory()) continue;
            String entryName = entry.getName();
            if (entryName.contains("/") || entryName.contains("\\") || entryName.contains("..")) continue;
            String lower = entryName.toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".webp") && !lower.endsWith(".png")
                    && !"title.txt".equals(lower) && !"author.txt".equals(lower)) continue;
            if (!names.add(lower)) throw new IOException("The .wastickers file repeats an entry name.");
            accountWastickersEntry(entry, budget);
            if ("title.txt".equals(lower)) {
                title = new String(readWastickersEntry(zip, entry), StandardCharsets.UTF_8).trim();
            } else if ("author.txt".equals(lower)) {
                author = new String(readWastickersEntry(zip, entry), StandardCharsets.UTF_8).trim();
            } else if ("cover.png".equals(lower) || "tray.png".equals(lower)) {
                cover = readWastickersEntry(zip, entry);
            } else {
                if (rawStickers.size() >= MAX_STICKERS) throw new IOException("The .wastickers pack has too many stickers.");
                rawStickers.add(entry);
                if (!animated) animated = isAnimatedSticker(zip, entry, header);
            }
        }
        if (rawStickers.isEmpty()) throw new IOException("This .wastickers file does not contain any stickers.");
        rawStickers.sort(Comparator.comparing(e -> e.getName().toLowerCase(Locale.ROOT)));
        if (title.isEmpty()) title = "WhatsApp Pack";
        if (author.isEmpty()) author = PackStore.DEFAULT_PUBLISHER;
        return new WastickersPart(archive, title, author, cover, rawStickers, animated);
    }

    private static PackStore.Source publishWastickers(Context context, File staging, String title,
                                                     List<WastickersPart> parts) throws IOException {
        WastickersPart first = parts.get(0);
        boolean animated = parts.stream().anyMatch(WastickersPart::animated);
        List<Sticker> stickers = new ArrayList<>();
        List<String> identityParts = new ArrayList<>();
        identityParts.add("wastickers");
        identityParts.add(title);
        File firstSticker = null;
        for (WastickersPart part : parts) {
            try (var zip = new ZipFile(part.archive().toFile())) {
                var emojis = readWastickersEmojis(zip);
                for (ZipEntry entry : part.stickers()) {
                    Sticker sticker = stageWhatsAppSticker(zip, entry, staging, animated,
                            emojis.getOrDefault(entry.getName(), "🙂"));
                    if (firstSticker == null) firstSticker = new File(staging, stickerFilename(sticker.hash()));
                    stickers.add(sticker);
                    identityParts.add(sticker.hash());
                }
            }
        }

        String tray = stageWhatsAppCover(staging, first.cover(), firstSticker);
        String name = "file_" + PackRules.digest(identityParts.toArray(new String[0]));
        Content content = new Content(name, PackRules.displayName(title, ""), PackRules.displayName(first.author(), ""),
                animated, tray, stickers);
        return publish(context, staging, content, "whatsapp");
    }

    private static Map<String, String> readWastickersEmojis(ZipFile zip) {
        try {
            String comment = zip.getComment();
            if (comment == null || !comment.startsWith(WASTICKERS_EMOJI_PREFIX)) return Map.of();
            if (comment.indexOf('\ufffd') >= 0) {
                // Some Android releases silently substitute U+FFFD for malformed UTF-8.
                try (var raw = new ZipFile(new File(zip.getName()), StandardCharsets.ISO_8859_1)) {
                    byte[] bytes = raw.getComment().getBytes(StandardCharsets.ISO_8859_1);
                    comment = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                }
            }
            if (comment.getBytes(StandardCharsets.UTF_8).length > WASTICKERS_EMOJI_COMMENT_LIMIT) return Map.of();

            String metadata = comment.substring(WASTICKERS_EMOJI_PREFIX.length());
            // JsonReader permits unescaped controls and non-JSON escape sequences inside strings.
            var tokens = WASTICKERS_EMOJI_JSON_TOKEN.matcher(metadata);
            int position = 0;
            while (tokens.find()) {
                if (tokens.start() != position) return Map.of();
                position = tokens.end();
            }
            if (position != metadata.length()) return Map.of();

            var emojis = new HashMap<String, String>();
            try (var json = new JsonReader(new StringReader(metadata))) {
                json.beginObject();
                while (json.hasNext()) {
                    String name = json.nextName();
                    if (emojis.size() == WASTICKERS_EMOJI_ENTRY_LIMIT || emojis.containsKey(name)) return Map.of();
                    emojis.put(name, readEmojis(json, true));
                }
                json.endObject();
                return json.peek() == JsonToken.END_DOCUMENT ? emojis : Map.of();
            }
        } catch (IOException | IllegalArgumentException | IllegalStateException ignored) {
            return Map.of();
        }
    }

    private static void accountWastickersEntry(ZipEntry entry, ArchiveBudget budget) throws IOException {
        long size = entry.getSize();
        if (size < 0 || size > WASTICKERS_ENTRY_LIMIT) {
            throw new IOException("The .wastickers archive or one of its entries is too large.");
        }
        budget.consume(size);
    }

    private static boolean isAnimatedSticker(ZipFile zip, ZipEntry entry, byte[] header) throws IOException {
        if (entry.getSize() < header.length) return false;
        try (var input = new DataInputStream(zip.getInputStream(entry))) {
            input.readFully(header);
        }
        return AnimatedWebp.isAnimated(header);
    }

    private static Sticker stageWhatsAppSticker(ZipFile zip, ZipEntry entry, File staging, boolean animated,
                                                String emoji) throws IOException {
        File temporary = File.createTempFile("wa-stk-", ".webp", staging);
        StickerMedia.convert(readWastickersEntry(zip, entry), entry.getName(), temporary, animated);
        String hash = PackRules.digest(Files.readAllBytes(temporary.toPath()));
        File destination = new File(staging, stickerFilename(hash));
        if (destination.exists()) {
            temporary.delete();
        } else {
            Files.move(temporary.toPath(), destination.toPath());
        }
        return new Sticker(hash, emoji, animated);
    }

    private static String stageWhatsAppCover(File staging, byte[] cover, File firstSticker) throws IOException {
        if (cover != null && cover.length <= COVER_LIMIT && decodesImage(cover, "image/png", StickerMedia.TRAY_SIZE)) {
            String tray = "tray-" + PackRules.digest(cover) + ".png";
            Files.write(new File(staging, tray).toPath(), cover);
            return tray;
        }
        File temporary = File.createTempFile("wa-tray-", ".png", staging);
        StickerMedia.tray(firstSticker, temporary);
        String tray = "tray-" + PackRules.digest(Files.readAllBytes(temporary.toPath())) + ".png";
        Files.move(temporary.toPath(), new File(staging, tray).toPath());
        return tray;
    }

    private static byte[] readWastickersEntry(ZipFile zip, ZipEntry entry) throws IOException {
        // The size was checked against both the per-entry and archive limits before reading.
        byte[] data = new byte[(int) entry.getSize()];
        try (var checked = new CheckedInputStream(zip.getInputStream(entry), new CRC32());
             var input = new DataInputStream(checked)) {
            input.readFully(data);
            if (input.read() != -1 || checked.getChecksum().getValue() != entry.getCrc()) {
                throw new IOException("The .wastickers entry is damaged.");
            }
        }
        return data;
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

    enum ExportPurpose { BACKUP, TRANSFER }

    record StagedExport(Path path) implements AutoCloseable {
        @Override public void close() {
            path.toFile().delete();
        }
    }

    static StagedExport stageExport(Context context, PackStore store, PackStore.Source source, ExportPurpose purpose)
            throws IOException {
        String id = purpose == ExportPurpose.BACKUP && source.isFile() ? source.name().substring("file_".length())
                : PackRules.digest("export", source.name(), source.title());
        Path path = Files.createTempFile(context.getCacheDir().toPath(), "pack-export-", ".tmp");
        boolean complete = false;
        try {
            try (var output = Files.newOutputStream(path)) {
                writePack(store, source, id, output);
            }
            complete = true;
            return new StagedExport(path);
        } finally {
            if (!complete) path.toFile().delete();
        }
    }

    private static void writePack(PackStore store, PackStore.Source source, String id, OutputStream output)
            throws IOException {
        if (source.packs().isEmpty()) {
            throw new IOException("This pack has no stickers to send yet.");
        }
        int remaining = source.stickerCount();
        if (remaining < 1 || remaining > MAX_STICKERS) {
            throw new IOException("A sticker file can contain between 1 and 500 stickers.");
        }
        PackStore.Pack first = source.packs().get(0);
        File trayFile = store.asset(source.name(), first.tray());
        if (!trayFile.isFile()) {
            throw new IOException("Pack cover icon is missing.");
        }
        byte[] coverBytes = Files.readAllBytes(trayFile.toPath());
        Base64.Encoder b64 = Base64.getEncoder();
        boolean animated = first.animated();
        var json = new JsonWriter(new OutputStreamWriter(new BoundedPackOutput(output), StandardCharsets.UTF_8));
        json.beginObject();
        json.name("schema").value(1);
        json.name("id").value(id);
        json.name("title").value(source.title());
        json.name("publisher").value(first.publisher() == null ? PackStore.DEFAULT_PUBLISHER : first.publisher());
        json.name("animated").value(animated);
        json.name("cover").value(b64.encodeToString(coverBytes));
        json.name("stickers").beginArray();
        originalStickers:
        for (PackStore.Pack pack : source.packs()) {
            for (PackStore.Sticker sticker : pack.stickers()) {
                if (remaining == 0) break originalStickers;
                File file = store.asset(source.name(), sticker.file());
                if (!file.isFile()) throw new IOException("A sticker is missing from this pack.");
                byte[] bytes = Files.readAllBytes(file.toPath());
                if (animated && bytes.length > AnimatedWebp.ANIMATED_LIMIT) {
                    throw new IOException("An animated sticker exceeds the 500 KB export limit.");
                }
                if (!animated && bytes.length > StickerMedia.STATIC_LIMIT) {
                    bytes = StickerMedia.encodeStill(bytes);
                }
                json.beginObject();
                json.name("data").value(b64.encodeToString(bytes));
                json.name("emojis").beginArray();
                if (sticker.emoji() != null) {
                    int labels = 0;
                    for (String emoji : sticker.emoji().split(",")) {
                        if (!validText(emoji, 32, false)) continue;
                        json.value(emoji);
                        if (++labels == 3) break;
                    }
                }
                json.endArray();
                json.endObject();
                remaining--;
            }
        }
        if (remaining != 0) throw new IOException("Some stickers are missing from this pack.");
        json.endArray();
        json.endObject();
        json.flush();
    }

    private static final class BoundedPackOutput extends OutputStream {
        private final OutputStream destination;
        private int total;

        BoundedPackOutput(OutputStream destination) {
            this.destination = destination;
        }

        @Override public void write(int value) throws IOException {
            count(1);
            destination.write(value);
        }

        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            count(length);
            destination.write(bytes, offset, length);
        }

        @Override public void flush() throws IOException {
            destination.flush();
        }

        private void count(int length) throws IOException {
            if (length > MAX_FILE_BYTES - total) throw new IOException("The pack file exceeds 128 MiB.");
            total += length;
        }
    }

    private static int copyZipBytes(InputStream input, OutputStream output, int maxBytes) throws IOException {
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
        return total;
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
        return readEmojis(json, false);
    }

    private static String readEmojis(JsonReader json, boolean requireLabels) throws IOException {
        var values = new ArrayList<String>();
        json.beginArray();
        int count = 0;
        while (json.hasNext()) {
            if (++count > 3) throw new IOException("A sticker can contain up to three emoji labels.");
            String value = readText(json, 32, "emoji label", false);
            // The Android sticker provider returns emoji as a comma-separated field.
            if (requireLabels && value.codePoints().allMatch(cp -> Character.isWhitespace(cp)
                    || Character.isSpaceChar(cp))) {
                throw new IOException("The WhatsApp archive has an invalid emoji label.");
            }
            if (!value.contains(",")) values.add(value);
        }
        json.endArray();
        if (requireLabels && count == 0) throw new IOException("The WhatsApp archive has an empty emoji list.");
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
        if (!validText(value, limit, allowEmpty)) {
            throw new IOException("The pack file has an invalid " + name + ".");
        }
        return value;
    }

    private static boolean validText(String value, int limit, boolean allowEmpty) {
        return value.codePointCount(0, value.length()) <= limit
                && (allowEmpty || !value.trim().isEmpty())
                && value.codePoints().noneMatch(cp -> cp < 32 || cp == 127 || (cp >= 0xd800 && cp <= 0xdfff));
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
        List<List<Sticker>> groups = PackRules.split(content.stickers(), oldPacks);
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
