package dev.stickerfiesta.stickers;

import android.content.Context;
import android.util.AtomicFile;
import android.util.Log;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

final class PackStore {
    static final String DEFAULT_PUBLISHER = "Sticker Fiesta";

    record Sticker(String file, String emoji) {}
    record Snapshot(List<Source> sources, boolean hasUnreadablePacks) {}
    record Pack(String id, String title, String version, boolean animated, String tray,
                List<Sticker> stickers, String publisher) {
        Pack {
            stickers = Collections.unmodifiableList(new ArrayList<>(stickers));
        }

        Pack(String id, String title, String version, boolean animated, String tray,
             List<Sticker> stickers) {
            this(id, title, version, animated, tray, stickers, DEFAULT_PUBLISHER);
        }
    }
    record Source(String name, String title, long checkedAt, String error,
                  int retiredParts, List<Pack> packs, String provider, int stickerCount) {
        Source {
            packs = Collections.unmodifiableList(new ArrayList<>(packs));
            int storedCount = packs.stream().mapToInt(pack -> pack.stickers().size()).sum();
            if (stickerCount < 0 || stickerCount > storedCount || (stickerCount == 0 && storedCount > 0)) {
                stickerCount = storedCount;
            }
        }

        Source(String name, String title, long checkedAt, String error,
               int retiredParts, List<Pack> packs) {
            this(name, title, checkedAt, error, retiredParts, packs, "", -1);
        }

        boolean isFile() {
            return FILE_SOURCE.matcher(name).matches();
        }

        List<Sticker> originalStickers() {
            List<Sticker> originals = new ArrayList<>(stickerCount);
            for (Pack pack : packs) {
                for (Sticker sticker : pack.stickers()) {
                    if (originals.size() == stickerCount) return originals;
                    originals.add(sticker);
                }
            }
            return originals;
        }

        String effectiveProvider() {
            if (provider != null && !provider.isEmpty()) {
                return provider;
            }
            return isFile() ? "files" : "telegram";
        }

        String providerLabel() {
            return switch (effectiveProvider()) {
                case "whatsapp" -> "WhatsApp";
                case "telegram" -> "Telegram";
                case "signal" -> "Signal";
                case "discord" -> "Discord";
                case "matrix" -> "Matrix";
                case "slack" -> "Slack";
                case "teams", "teams-api" -> "Microsoft Teams";
                case "line", "line-animated" -> "LINE";
                default -> "Pack file";
            };
        }
    }

    static final String FILE_SOURCE_NAME = "file_[0-9a-f]{64}";
    static final String SOURCE_NAME = "[a-z0-9_]{1,64}|" + FILE_SOURCE_NAME;
    private static final Pattern FILE_SOURCE = Pattern.compile(FILE_SOURCE_NAME);
    private static final Pattern SOURCE_DIRECTORY = Pattern.compile(SOURCE_NAME);
    private static final Pattern ASSET_NAME = Pattern.compile("sticker-[0-9a-f]{64}\\.webp|tray-[0-9a-f]{64}\\.png");
    private record CachedSource(Object fileKey, FileTime modified, long size, Source source) {
        boolean matches(BasicFileAttributes attributes) {
            return Objects.equals(fileKey, attributes.fileKey())
                    && modified.equals(attributes.lastModifiedTime()) && size == attributes.size();
        }
    }

    private static final LruCache<File, CachedSource> INDEX_CACHE = new LruCache<>(64);
    private static final Object LOCK = new Object();
    private static final ThreadPoolExecutor SNAPSHOT_READERS = createSnapshotPool();

    private static ThreadPoolExecutor createSnapshotPool() {
        int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                threads, threads, 15, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private final Context context;
    private volatile File root;

    PackStore(Context context) {
        this.context = context.getApplicationContext();
    }

    private File root() {
        File directory = root;
        if (directory == null) {
            directory = new File(context.getFilesDir(), "sources");
            root = directory;
        }
        return directory;
    }

    Source find(String name) {
        synchronized (LOCK) {
            try {
                return read(directory(name));
            } catch (IOException | JSONException error) {
                Log.w("StickerFiesta", "Could not read saved sticker pack metadata", error);
                return null;
            }
        }
    }

    List<Source> list() {
        return snapshot().sources();
    }

    Snapshot snapshot() {
        synchronized (LOCK) {
            List<Source> sources = new ArrayList<>();
            boolean hasUnreadablePacks = false;
            File[] directories = root().listFiles(file -> file.isDirectory()
                    && SOURCE_DIRECTORY.matcher(file.getName()).matches());
            if (directories != null) {
                if (directories.length >= 4) {
                    List<Future<Source>> tasks = new ArrayList<>(directories.length);
                    for (File directory : directories) {
                        tasks.add(SNAPSHOT_READERS.submit(() -> read(directory)));
                    }
                    for (Future<Source> task : tasks) {
                        try {
                            Source source = task.get();
                            if (source != null) sources.add(source);
                        } catch (ExecutionException error) {
                            Throwable cause = error.getCause();
                            if (cause instanceof IOException || cause instanceof JSONException) {
                                hasUnreadablePacks = true;
                                Log.w("StickerFiesta", "Could not read saved sticker pack metadata", cause);
                            } else if (cause instanceof RuntimeException runtime) {
                                throw runtime;
                            } else {
                                hasUnreadablePacks = true;
                                Log.w("StickerFiesta", "Could not read saved sticker pack metadata", error);
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                } else {
                    for (File directory : directories) {
                        try {
                            Source source = read(directory);
                            if (source != null) sources.add(source);
                        } catch (IOException | JSONException error) {
                            hasUnreadablePacks = true;
                            Log.w("StickerFiesta", "Could not read saved sticker pack metadata", error);
                        }
                    }
                }
            }
            sources.sort(Comparator.comparing(Source::title, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Source::name));
            return new Snapshot(sources, hasUnreadablePacks);
        }
    }

    static Source pending(String name) {
        return new Source(name, name, 0, "", 0, Collections.emptyList());
    }

    Source prepareTelegramImport(String name) throws IOException {
        synchronized (LOCK) {
            Source pending = pending(name);
            try {
                Source existing = read(directory(name));
                if (existing != null) return existing;
            } catch (JSONException unreadable) {
                // Keep the damaged index until a successful sync can replace it.
                return pending;
            }
            write(pending);
            return pending;
        }
    }

    List<Source> tracked() {
        List<Source> sources = list();
        sources.removeIf(Source::isFile);
        return sources;
    }

    void write(Source source) throws IOException {
        synchronized (LOCK) {
            File directory = directory(source.name());
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("Could not create storage for the sticker pack.");
            }

            byte[] bytes;
            try {
                bytes = serialize(source).toString().getBytes(StandardCharsets.UTF_8);
            } catch (JSONException error) {
                throw new IOException("Could not save the sticker pack metadata.", error);
            }

            File index = new File(directory, "index.json");
            AtomicFile file = new AtomicFile(index);
            FileOutputStream output = file.startWrite();
            try {
                output.write(bytes);
                file.finishWrite(output);
                INDEX_CACHE.remove(index);
            } catch (IOException error) {
                file.failWrite(output);
                throw error;
            }
        }
    }

    void installFile(Source source, Map<String, File> assets) throws IOException {
        synchronized (LOCK) {
            File directory = mediaDirectory(source.name());
            List<File> installed = new ArrayList<>();
            try {
                for (var entry : assets.entrySet()) {
                    File target = asset(source.name(), entry.getKey());
                    if (target.isFile()) continue;
                    File temporary = File.createTempFile(".import-", ".tmp", directory);
                    try {
                        Files.copy(entry.getValue().toPath(), temporary.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        if (!temporary.renameTo(target)) {
                            throw new IOException("Could not save a sticker from the pack file.");
                        }
                        installed.add(target);
                    } finally {
                        temporary.delete();
                    }
                }
                write(source);
            } catch (IOException error) {
                for (File file : installed) file.delete();
                throw error;
            }
        }
    }

    File mediaDirectory(String name) throws IOException {
        File directory = new File(directory(name), "media");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Could not create storage for sticker images.");
        }
        return directory;
    }

    File asset(String name, String filename) {
        if (!ASSET_NAME.matcher(filename).matches()) {
            throw new IllegalArgumentException("Invalid sticker asset name");
        }
        return new File(new File(directory(name), "media"), filename);
    }

    void remove(String name) throws IOException {
        File removed;
        synchronized (LOCK) {
            File directory = directory(name);
            if (!directory.exists()) {
                return;
            }
            // Hide the source from the library and provider before deleting its assets.
            removed = new File(root(), ".removed-" + java.util.UUID.randomUUID());
            if (!directory.renameTo(removed)) {
                throw new IOException("Could not remove this pack.");
            }
            INDEX_CACHE.remove(new File(directory, "index.json"));
        }
        delete(removed);
    }

    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                delete(child);
            }
        }
        if (!file.delete()) {
            Log.w("StickerFiesta", "Could not remove an unused sticker file");
        }
    }

    private File directory(String name) {
        String normalized = name.toLowerCase(Locale.ROOT);
        if (!SOURCE_DIRECTORY.matcher(normalized).matches()) {
            throw new IllegalArgumentException("Invalid sticker source name");
        }
        return new File(root(), normalized);
    }

    private Source read(File directory) throws IOException, JSONException {
        File index = new File(directory, "index.json");
        BasicFileAttributes attributes;
        boolean recovering = new File(directory, "index.json.bak").exists();
        try {
            attributes = recovering ? null : Files.readAttributes(index.toPath(), BasicFileAttributes.class);
        } catch (NoSuchFileException missing) {
            INDEX_CACHE.remove(index);
            return null;
        }
        if (attributes != null) {
            if (!attributes.isRegularFile()) return null;
            CachedSource cached = INDEX_CACHE.get(index);
            if (cached != null && cached.matches(attributes)) return cached.source();
        }
        AtomicFile file = new AtomicFile(index);
        JSONObject json = new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
        JSONArray packRows = json.getJSONArray("packs");
        List<Pack> packs = new ArrayList<>(packRows.length());
        for (int i = 0; i < packRows.length(); i++) {
            JSONObject pack = packRows.getJSONObject(i);
            JSONArray stickerRows = pack.getJSONArray("stickers");
            List<Sticker> stickers = new ArrayList<>(stickerRows.length());
            for (int j = 0; j < stickerRows.length(); j++) {
                JSONObject sticker = stickerRows.getJSONObject(j);
                stickers.add(new Sticker(sticker.getString("file"), sticker.getString("emoji")));
            }
            packs.add(new Pack(pack.getString("id"), pack.getString("title"), pack.getString("version"),
                    pack.getBoolean("animated"), pack.getString("tray"), stickers,
                    pack.optString("publisher", DEFAULT_PUBLISHER)));
        }
        Source source = new Source(json.getString("name"), json.getString("title"),
                json.getLong("checked_at"), json.getString("error"), json.optInt("retired_parts"), packs,
                json.optString("provider", ""), json.optInt("sticker_count", -1));
        if (attributes != null) {
            INDEX_CACHE.put(index, new CachedSource(attributes.fileKey(), attributes.lastModifiedTime(),
                    attributes.size(), source));
        }
        return source;
    }

    private static JSONObject serialize(Source source) throws JSONException {
        JSONArray packs = new JSONArray();
        for (Pack pack : source.packs()) {
            JSONArray stickers = new JSONArray();
            for (Sticker sticker : pack.stickers()) {
                stickers.put(new JSONObject().put("file", sticker.file()).put("emoji", sticker.emoji()));
            }
            packs.put(new JSONObject().put("id", pack.id()).put("title", pack.title())
                    .put("version", pack.version()).put("animated", pack.animated())
                    .put("tray", pack.tray()).put("stickers", stickers).put("publisher", pack.publisher()));
        }
        return new JSONObject().put("name", source.name()).put("title", source.title())
                .put("checked_at", source.checkedAt()).put("error", source.error())
                .put("retired_parts", source.retiredParts()).put("packs", packs)
                .put("provider", source.effectiveProvider()).put("sticker_count", source.stickerCount());
    }
}
