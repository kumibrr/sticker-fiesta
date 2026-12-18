package dev.stickerfiesta.stickers;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

final class SyncEngine {
    static final String CHANGED = "dev.stickerfiesta.stickers.LIBRARY_CHANGED";
    static final ExecutorService QUEUE = Executors.newSingleThreadExecutor();
    static final int PACK_SYNC_CONCURRENCY = 4;
    static final ExecutorService PACK_SYNC_POOL = Executors.newFixedThreadPool(PACK_SYNC_CONCURRENCY);
    private static final ExecutorService REGISTRATION_POOL = Executors.newCachedThreadPool();

    private static final int DOWNLOAD_CONCURRENCY = 6;
    private static final ThreadPoolExecutor DOWNLOADS = new ThreadPoolExecutor(
            DOWNLOAD_CONCURRENCY * 2, DOWNLOAD_CONCURRENCY * 2, 30, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>());
    static {
        DOWNLOADS.allowCoreThreadTimeOut(true);
    }

    // Increment when the transcoding rules change so old assets get regenerated on the next check.
    private static final String CONVERTER_VERSION = "1";

    record Session(String serverUrl, String sessionToken, String displayName) {}
    record SyncResult(String title, boolean updated) {}

    interface Fetcher {
        TelegramClient.Download fetch(TelegramClient.RemoteSticker sticker) throws IOException;
    }

    static final String DEFAULT_PUBLIC_SERVER_URL = "https://sticker-fiesta-api.fly.dev";

    static String bundledServerUrl() {
        if (BuildConfig.SERVER_URL.trim().isEmpty()) return "";
        String configured = usableServerUrl(BuildConfig.SERVER_URL);
        return configured.isEmpty() ? DEFAULT_PUBLIC_SERVER_URL : configured;
    }

    private static String usableServerUrl(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        try {
            return ServerClient.normalizeServerUrl(raw);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    static synchronized String lastServerUrl(Context context) {
        String saved = usableServerUrl(preferences(context).getString("server_url", ""));
        if (!saved.isEmpty()) return saved;
        return bundledServerUrl();
    }

    static synchronized void saveServerUrl(Context context, String serverUrl) throws IOException {
        String normalized = serverUrl == null || serverUrl.trim().isEmpty()
                ? ""
                : ServerClient.normalizeServerUrl(serverUrl);
        SharedPreferences prefs = preferences(context);
        SharedPreferences.Editor editor = prefs.edit();
        if (!normalized.equals(prefs.getString("server_url", ""))) {
            editor.remove("session_token").remove("session_display_name");
        }
        if (normalized.isEmpty()) {
            editor.remove("server_url");
        } else {
            editor.putString("server_url", normalized);
        }
        if (!editor.commit()) {
            throw new IOException("Could not save the server address.");
        }
    }

    static synchronized Session session(Context context) {
        SharedPreferences prefs = preferences(context);
        String url = usableServerUrl(prefs.getString("server_url", ""));
        String token = prefs.getString("session_token", "");
        String display = prefs.getString("session_display_name", "");
        if (url.isEmpty() || token.isEmpty()) {
            return null;
        }
        return new Session(url, token, display.isEmpty() ? "Telegram User" : display);
    }

    static synchronized void saveSession(Context context, Session session) throws IOException {
        SharedPreferences.Editor editor = preferences(context).edit();
        if (session == null) {
            editor.remove("session_token").remove("session_display_name");
        } else {
            editor.putString("server_url", session.serverUrl())
                    .putString("session_token", session.sessionToken())
                    .putString("session_display_name", session.displayName());
        }
        if (!editor.commit()) {
            throw new IOException("Could not save your Telegram session.");
        }
    }

    static ServerClient clientForServer(Context context, String serverUrl) {
        String normalized = ServerClient.normalizeServerUrl(serverUrl);
        Session session = session(context);
        String token = session != null && normalized.equals(session.serverUrl()) ? session.sessionToken() : "";
        return new ServerClient(normalized, token);
    }

    static void notifyChange(Context context) {
        context.sendBroadcast(new Intent(CHANGED).setPackage(context.getPackageName()));
    }

    static SyncResult sync(Context context, PackStore.Source previous, Session session, BooleanSupplier cancelled)
            throws IOException {
        return sync(context, previous, session, cancelled, false);
    }

    static SyncResult sync(Context context, PackStore.Source previous, Session session, BooleanSupplier cancelled,
                           boolean recreate) throws IOException {
        PackStore store = new PackStore(context);
        PackStore.Source latest = store.find(previous.name());
        if (latest == null) return null;
        return syncSource(context, store, latest, session, cancelled, recreate);
    }

    static synchronized List<String> savedPackOrder(Context context) {
        String raw = preferences(context).getString("pack_order", "");
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        try {
            JSONArray array = new JSONArray(raw);
            List<String> order = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                String key = array.optString(i, "").trim().toLowerCase(Locale.ROOT);
                if (!key.isEmpty()) order.add(key);
            }
            return Collections.unmodifiableList(order);
        } catch (JSONException ignored) {
            return Collections.emptyList();
        }
    }

    static synchronized List<String> recordPackOrder(Context context, List<String> keys) {
        List<String> order = new ArrayList<>(savedPackOrder(context));
        Set<String> seen = new HashSet<>(order);
        boolean changed = false;
        for (String raw : keys) {
            if (raw == null) continue;
            String key = raw.trim().toLowerCase(Locale.ROOT);
            if (!key.isEmpty() && seen.add(key)) {
                order.add(key);
                changed = true;
            }
        }
        if (changed) {
            JSONArray array = new JSONArray();
            for (String key : order) array.put(key);
            preferences(context).edit().putString("pack_order", array.toString()).apply();
        }
        return Collections.unmodifiableList(order);
    }

    static void addTelegramPack(Context context, String name, Session session, BooleanSupplier cancelled)
            throws IOException {
        PackStore store = new PackStore(context);
        SyncResult result = syncSource(context, store, store.prepareTelegramImport(name), session, cancelled);
        if (session != null && result != null) {
            PackStore.Source saved = store.find(name);
            String title = saved != null ? saved.title() : result.title();
            int count = saved != null ? saved.stickerCount() : 0;
            REGISTRATION_POOL.execute(() -> {
                try {
                    new ServerClient(session.serverUrl(), session.sessionToken())
                            .registerTrackedTelegramPack(name, title, count);
                } catch (IllegalArgumentException ignored) {
                }
            });
        }
    }

    static SyncResult syncRemoteTelegramPack(Context context, String name, Session session, BooleanSupplier cancelled)
            throws IOException {
        PackStore store = new PackStore(context);
        return syncSource(context, store, store.prepareTelegramImport(name), session, cancelled);
    }

    private static SyncResult syncSource(Context context, PackStore store, PackStore.Source latest,
                                         Session session, BooleanSupplier cancelled) throws IOException {
        return syncSource(context, store, latest, session, cancelled, false);
    }

    private static SyncResult syncSource(Context context, PackStore store, PackStore.Source latest,
                                         Session session, BooleanSupplier cancelled, boolean recreate) throws IOException {
        try {
            checkCancelled(cancelled);
            if (session == null) {
                throw new IOException("Sign in with Telegram in Settings first.");
            }
            ServerClient client;
            try {
                client = new ServerClient(session.serverUrl(), session.sessionToken());
            } catch (IllegalArgumentException invalidUrl) {
                throw new IOException(invalidUrl.getMessage(), invalidUrl);
            }
            PackStore.Source saved = publish(context, latest, client.getSet(latest.name()), client::download, cancelled, recreate);
            boolean updated = !latest.packs().equals(saved.packs())
                    || !latest.title().equals(saved.title()) || latest.stickerCount() != saved.stickerCount();
            return new SyncResult(saved.title(), updated);
        } catch (InterruptedIOException error) {
            if (cancelled.getAsBoolean()) {
                throw error;
            }
            saveFailure(store, latest, error);
            throw error;
        } catch (IOException error) {
            saveFailure(store, latest, error);
            throw error;
        } finally {
            notifyChange(context);
        }
    }

    private static void saveFailure(PackStore store, PackStore.Source previous, IOException error) {
        try {
            PackStore.Source latest = store.find(previous.name());
            if (latest == null) return;
            String message = error.getMessage();
            store.write(new PackStore.Source(latest.name(), latest.title(), latest.checkedAt(),
                    message == null ? "Could not sync this pack." : message,
                    latest.retiredParts(), latest.packs(), latest.provider(), latest.stickerCount()));
        } catch (IOException writeError) {
            error.addSuppressed(writeError);
        }
    }

    static PackStore.Source publish(Context context, PackStore.Source previous,
                                    TelegramClient.RemoteSet remote, Fetcher fetcher,
                                    BooleanSupplier cancelled) throws IOException {
        return publish(context, previous, remote, fetcher, cancelled, false);
    }

    private static PackStore.Source publish(Context context, PackStore.Source previous,
                                    TelegramClient.RemoteSet remote, Fetcher fetcher,
                                    BooleanSupplier cancelled, boolean recreate) throws IOException {
        if (remote.stickers().isEmpty()) {
            throw new IOException("This Telegram pack contains no stickers.");
        }
        boolean animated = false;
        for (var sticker : remote.stickers()) {
            animated |= sticker.animated();
        }
        List<List<TelegramClient.RemoteSticker>> groups = PackRules.split(remote.stickers(), previous.packs());

        PackStore store = new PackStore(context);
        String name = previous.name();
        File directory = store.mediaDirectory(name);
        List<PackStore.Pack> packs = new ArrayList<>();
        for (var group : groups) {
            packs.add(buildPack(name, remote.title(), store, directory, group,
                    animated, packs.size() + 1, groups.size(), fetcher, cancelled, recreate));
        }

        checkCancelled(cancelled);
        Set<String> currentIds = new HashSet<>();
        for (PackStore.Pack pack : packs) {
            currentIds.add(pack.id());
        }
        int retired = 0;
        for (PackStore.Pack oldPack : previous.packs()) {
            if (!currentIds.contains(oldPack.id())) {
                retired++;
            }
        }
        PackStore.Source result = new PackStore.Source(name, remote.title(), System.currentTimeMillis(),
                "", Math.max(previous.retiredParts(), retired), packs, previous.provider(), remote.stickers().size());
        store.write(result);
        if (recreate || !packs.equals(previous.packs())) {
            notifyProvider(context, packs, previous.packs());
        }
        return result;
    }

    private static PackStore.Pack buildPack(String name, String remoteTitle, PackStore store, File directory,
                                            List<TelegramClient.RemoteSticker> group, boolean animated,
                                            int number, int total, Fetcher fetcher,
                                            BooleanSupplier cancelled, boolean recreate) throws IOException {
        String id = name.toLowerCase(Locale.ROOT) + (animated ? "-animated-" : "-static-") + number;
        String title = PackRules.displayName(remoteTitle, total == 1 ? "" : " (" + number + "/" + total + ")");
        List<PackStore.Sticker> stickers = new ArrayList<>(group.size());
        List<String> revision = new ArrayList<>(group.size() * 2 + 3);
        revision.add(CONVERTER_VERSION);
        revision.add(title);
        Map<String, Integer> occurrences = new HashMap<>();
        var assets = new ArrayList<StickerAsset>(group.size());
        var missing = new ArrayDeque<StickerAsset>();
        for (var remote : group) {
            checkCancelled(cancelled);
            String key = PackRules.digest(CONVERTER_VERSION, Boolean.toString(animated), remote.uniqueId());
            int occurrence = occurrences.merge(key, 1, Integer::sum);
            String originalFilename = "sticker-" + key + ".webp";
            String filename = occurrence == 1 ? originalFilename
                    : "sticker-" + PackRules.digest(key, Integer.toString(occurrence)) + ".webp";
            File file = store.asset(name, filename);
            boolean needsWrite = recreate || !file.isFile();
            var asset = new StickerAsset(remote, file, originalFilename, needsWrite);
            assets.add(asset);
            if (needsWrite && occurrence == 1) missing.addLast(asset);
        }

        // Refill the download window as payloads are consumed. Conversion stays serial
        // to bound memory and preserve the dependency on the first copy of each sticker.
        Map<StickerAsset, Future<TelegramClient.Download>> downloads = new HashMap<>();
        try {
            while (downloads.size() < DOWNLOAD_CONCURRENCY && !missing.isEmpty()) {
                checkCancelled(cancelled);
                StickerAsset next = missing.removeFirst();
                downloads.put(next, DOWNLOADS.submit(() -> fetcher.fetch(next.remote())));
            }
            for (var asset : assets) {
                checkCancelled(cancelled);
                if (asset.needsWrite()) {
                    var download = downloads.get(asset);
                    if (download != null) {
                        var downloaded = awaitDownload(download, cancelled);
                        downloads.remove(asset);
                        checkCancelled(cancelled);
                        if (!missing.isEmpty()) {
                            StickerAsset next = missing.removeFirst();
                            downloads.put(next, DOWNLOADS.submit(() -> fetcher.fetch(next.remote())));
                        }
                        writeMedia(directory, asset.file(), temp -> StickerMedia.convert(
                                downloaded.bytes(), downloaded.path(), temp, animated));
                    } else {
                        File original = store.asset(name, asset.originalFilename());
                        writeMedia(directory, asset.file(), temp ->
                                Files.copy(original.toPath(), temp.toPath(), StandardCopyOption.REPLACE_EXISTING));
                    }
                }
                String emoji = asset.remote().emoji();
                if (emoji == null || emoji.isEmpty()) emoji = "🙂";
                String filename = asset.file().getName();
                stickers.add(new PackStore.Sticker(filename, emoji));
                revision.add(filename);
                revision.add(emoji);
            }
        } catch (RejectedExecutionException busy) {
            throw new IOException("Sticker downloads are busy. Try syncing again.", busy);
        } finally {
            for (var download : downloads.values()) {
                download.cancel(true);
                if (download instanceof Runnable queued) DOWNLOADS.remove(queued);
            }
        }
        String coverSticker = stickers.get(0).file();
        String tray = "tray-" + PackRules.digest(coverSticker) + ".png";
        File trayFile = store.asset(name, tray);
        if (recreate || !trayFile.isFile()) {
            File sticker = store.asset(name, coverSticker);
            writeMedia(directory, trayFile, temp -> StickerMedia.tray(sticker, temp));
        }
        revision.add(tray);
        String version = PackRules.digest(revision.toArray(new String[0]));
        return new PackStore.Pack(id, title, version, animated, tray, stickers);
    }

    private record StickerAsset(TelegramClient.RemoteSticker remote, File file,
                                String originalFilename, boolean needsWrite) {}

    private static TelegramClient.Download awaitDownload(Future<TelegramClient.Download> download,
                                                         BooleanSupplier cancelled) throws IOException {
        while (true) {
            checkCancelled(cancelled);
            try {
                return download.get(100, TimeUnit.MILLISECONDS);
            } catch (TimeoutException pending) {
                // Check for pause requests while the network worker is blocked.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Sticker sync was interrupted.");
            } catch (ExecutionException failed) {
                Throwable cause = failed.getCause();
                if (cause instanceof IOException error) throw error;
                if (cause instanceof RuntimeException error) throw error;
                if (cause instanceof Error error) throw error;
                throw new IOException("Could not download a sticker.", cause);
            }
        }
    }

    interface MediaWriter { void write(File file) throws IOException; }

    private static void writeMedia(File directory, File target, MediaWriter writer) throws IOException {
        String suffix = target.getName().endsWith(".webp") ? ".webp" : ".png";
        File temp = File.createTempFile(".convert-", suffix, directory);
        try {
            writer.write(temp);
            if (temp.length() == 0 || !temp.renameTo(target)) {
                throw new IOException("Could not save a converted sticker.");
            }
        } finally {
            temp.delete();
        }
    }

    static void notifyProvider(Context context, List<PackStore.Pack> current, List<PackStore.Pack> old) {
        var base = WhatsAppStickerProvider.baseUri(context);
        var metadata = base.buildUpon().appendPath("metadata").build();
        var stickers = base.buildUpon().appendPath("stickers").build();
        var resolver = context.getContentResolver();
        resolver.notifyChange(metadata, null, 0);
        Set<String> ids = new HashSet<>();
        for (var pack : current) ids.add(pack.id());
        for (var pack : old) ids.add(pack.id());
        for (String id : ids) {
            resolver.notifyChange(metadata.buildUpon().appendPath(id).build(), null, 0);
            resolver.notifyChange(stickers.buildUpon().appendPath(id).build(), null, 0);
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws InterruptedIOException {
        if (cancelled.getAsBoolean()) {
            throw new InterruptedIOException("Sticker sync was paused.");
        }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    private SyncEngine() {}
}
