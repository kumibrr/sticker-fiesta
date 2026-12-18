package dev.stickerfiesta.stickers;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;

final class ServerClient {
    private static final int JSON_LIMIT = 1024 * 1024;
    private static final int COVER_LIMIT = 512 * 1024;
    private static final int STICKER_LIMIT = 2 * 1024 * 1024;
    private static final int PACK_LIMIT = PackFile.MAX_FILE_BYTES;
    private static final int MAX_STICKERS = 200;
    private static final int PACK_TRANSFER_READ_TIMEOUT_MS = 180_000;
    private static final int RESPONSE_BODY_TIMEOUT_SECONDS = 45;
    private static final int PACK_DOWNLOAD_BODY_TIMEOUT_SECONDS = 240;
    private static final String PUBLISH_UNCONFIRMED =
            "Publishing could not be confirmed. Check the destination before trying again.";

    private interface BodyWriter {
        void writeTo(OutputStream output) throws IOException;
    }

    private record RequestBody(long length, String contentType, BodyWriter writer) {}

    record ProviderEntry(String id, String label, String hint, String category,
                         String description, String targetHint, boolean configured) {
        boolean isDisplayable() {
            return id.matches("[a-z0-9][a-z0-9_-]{0,63}") && !label.isEmpty();
        }
    }

    record ProvidersCatalog(List<ProviderEntry> sources, List<ProviderEntry> receivers) {
        List<ProviderEntry> publishingReceivers() {
            return receiversMatching(entry -> "publish".equals(entry.category()));
        }

        List<ProviderEntry> fileExportReceivers() {
            return receiversMatching(entry -> !"mobile".equals(entry.id())
                    && ("download".equals(entry.category()) || "whatsapp".equals(entry.category())));
        }

        private List<ProviderEntry> receiversMatching(Predicate<ProviderEntry> includes) {
            var seen = new HashSet<String>();
            return receivers.stream()
                    .filter(includes)
                    .filter(entry -> entry.isDisplayable() && seen.add(entry.id()))
                    .sorted(Comparator.comparing(ProviderEntry::configured).reversed())
                    .collect(Collectors.toList());
        }
    }

    record StickerRange(int first, int last) {}

    static final class ArchiveSelectionRequired extends ResponseException {
        private final List<PackFile.CreatorPackChoice> choices;
        private final String uploadToken;

        private ArchiveSelectionRequired(List<PackFile.CreatorPackChoice> choices, String uploadToken) {
            super("Choose a pack in this archive.");
            this.choices = Collections.unmodifiableList(choices);
            this.uploadToken = uploadToken;
        }

        List<PackFile.CreatorPackChoice> choices() { return choices; }
    }

    private static final class ArchiveSelectionExpired extends ResponseException {
        private ArchiveSelectionExpired() { super("The temporary upload is no longer available."); }
    }

    record ExportFile(String url, String name, int partNumber, int stickerCount, StickerRange range) {
        String label() {
            if (partNumber <= 0) return name;
            String label = "Part " + partNumber;
            if (range != null) return label + " · Stickers " + range.first() + "–" + range.last();
            if (stickerCount > 0) return label + " · " + stickerCount + (stickerCount == 1 ? " sticker" : " stickers");
            return label;
        }
    }

    record SendResult(String publishResult, String downloadUrl, String downloadName,
                      String title, int stickerCount, List<ExportFile> downloads,
                      String downloadNotice, String handoffInstructions) {
        boolean hasBundleDownload() {
            return !downloads.isEmpty() && !downloadUrl.equals(downloads.get(0).url());
        }

        boolean hasDownloadChoices() {
            return downloads.size() > 1 || hasBundleDownload();
        }

        String publicationUrl() {
            try {
                URI url = new URI(publishResult);
                if ("https".equals(url.getScheme()) && url.getHost() != null && url.getRawUserInfo() == null) {
                    return url.toASCIIString();
                }
            } catch (URISyntaxException ignored) {
                // Provider messages and event IDs are displayed as text.
            }
            return "";
        }
    }

    record TrackedBotPack(long id, String source, String reference, String title,
                          boolean fromTelegramBot, int stickerCount, String coverUrl) {}

    record AuthenticatedUser(long id, String username, String name) {
        String displayName() {
            if (username != null && !username.isEmpty()) return "@" + username;
            if (name != null && !name.isEmpty()) return name;
            return "Telegram User";
        }
    }

    record LoginChallenge(String nonce, String botUsername, String botUrl, long expiresAt) {
        boolean isExpired(long nowEpochSeconds) {
            return expiresAt > 0 && nowEpochSeconds > expiresAt;
        }
    }

    record PollResult(String status, String sessionToken, AuthenticatedUser user) {
        boolean isApproved() {
            return "approved".equals(status) && sessionToken != null && !sessionToken.isEmpty() && user != null;
        }

        boolean isPending() {
            return "pending".equals(status);
        }
    }

    private final String baseUrl;
    private final String sessionToken;

    ServerClient(String baseUrl, String sessionToken) {
        this.baseUrl = normalizeServerUrl(baseUrl);
        this.sessionToken = sessionToken == null ? "" : sessionToken.trim();
    }

    static String normalizeServerUrl(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Enter your Sticker Fiesta server address.");
        }
        String candidate = trimmed.contains("://") ? trimmed : "https://" + trimmed;
        URI parsed;
        try {
            parsed = new URI(candidate);
        } catch (URISyntaxException error) {
            throw new IllegalArgumentException("Enter a valid https:// server address.");
        }
        String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new IllegalArgumentException("Enter a valid http:// or https:// server address.");
        }
        String host = parsed.getHost();
        if (host == null || host.isEmpty()) {
            throw new IllegalArgumentException("Enter a valid http:// or https:// server address.");
        }
        host = host.toLowerCase(Locale.ROOT);
        if ("http".equals(scheme)) {
            if (!BuildConfig.DEBUG) {
                throw new IllegalArgumentException("Use https:// for your Sticker Fiesta server.");
            }
            if (!"localhost".equals(host) && !"127.0.0.1".equals(host) && !"10.0.2.2".equals(host)) {
                throw new IllegalArgumentException("Use https:// for remote servers (http:// is allowed for localhost only).");
            }
        }
        String path = parsed.getRawPath() == null ? "" : parsed.getRawPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        StringBuilder out = new StringBuilder();
        out.append(scheme).append("://").append(host);
        if (parsed.getPort() != -1) {
            out.append(':').append(parsed.getPort());
        }
        out.append(path);
        return out.toString();
    }

    LoginChallenge startTelegramLogin() throws IOException {
        byte[] bytes = request("/api/auth/telegram/start", "POST", false, JSON_LIMIT);
        try {
            JSONObject json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            String nonce = requireString(json, "nonce", 128);
            String botUsername = requireString(json, "bot_username", 128);
            String botUrl = requireString(json, "bot_url", 512);
            long expiresAt = json.optLong("expires_at", 0L);
            return new LoginChallenge(nonce, botUsername, botUrl, expiresAt);
        } catch (JSONException error) {
            throw new IOException("The Sticker Fiesta server returned an invalid login challenge.");
        }
    }

    PollResult pollTelegramLogin(String nonce) throws IOException {
        String query = URLEncoder.encode(nonce, "UTF-8");
        byte[] bytes = request("/api/auth/telegram/poll?nonce=" + query, "GET", false, JSON_LIMIT);
        try {
            JSONObject json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            String status = optString(json, "status");
            if ("approved".equals(status)) {
                String token = requireString(json, "session_token", 128);
                JSONObject userObj = json.getJSONObject("user");
                AuthenticatedUser user = new AuthenticatedUser(
                        userObj.optLong("id", 0L),
                        optString(userObj, "username"),
                        optString(userObj, "name"));
                return new PollResult("approved", token, user);
            }
            if ("pending".equals(status)) {
                return new PollResult("pending", "", null);
            }
            return new PollResult("expired", "", null);
        } catch (JSONException error) {
            throw new IOException("The Sticker Fiesta server returned an unexpected sign-in response.");
        }
    }

    void logout() throws IOException {
        if (sessionToken.isEmpty()) return;
        request("/api/auth/logout", "POST", true, JSON_LIMIT);
    }

    void deleteAccount() throws IOException {
        request("/api/auth/account", "DELETE", true, JSON_LIMIT);
    }

    List<TrackedBotPack> trackedTelegramPacks() throws IOException {
        byte[] bytes = request("/api/tracked", "GET", true, 512 * 1024);
        try {
            return parseTrackedTelegramPacks(new JSONObject(new String(bytes, StandardCharsets.UTF_8)));
        } catch (JSONException error) {
            throw new IOException("The Sticker Fiesta server returned an unexpected tracked pack list.");
        }
    }

    static List<TrackedBotPack> parseTrackedTelegramPacks(JSONObject root) throws JSONException {
        JSONArray items = root.getJSONArray("items");
        List<TrackedBotPack> result = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            String source = optString(item, "source");
            String reference = optString(item, "reference");
            if (!"telegram".equals(source) || !isValidTelegramReference(reference)) continue;
            String title = optString(item, "title");
            if (title.isEmpty()) title = reference;
            long id = item.optLong("id", 0L);
            boolean fromTelegramBot = item.optBoolean("from_telegram_bot", false);
            int stickerCount = Math.max(0, item.optInt("sticker_count", 0));
            String coverUrl = optString(item, "cover_url");
            result.add(new TrackedBotPack(id, source, reference, title, fromTelegramBot,
                    stickerCount, coverUrl.isEmpty() ? null : coverUrl));
        }
        return Collections.unmodifiableList(result);
    }

    private static boolean isValidTelegramReference(String reference) {
        if (reference == null || reference.isEmpty()) return false;
        try {
            TelegramClient.packName(reference);
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    byte[] fetchCover(String path) throws IOException {
        if (path == null || !path.startsWith("/") || path.startsWith("//")) {
            throw new IOException("Invalid cover thumbnail path.");
        }
        return request(path, "GET", true, COVER_LIMIT);
    }

    void registerTrackedTelegramPack(String reference, String title, int stickerCount) {
        if (sessionToken.isEmpty() || reference == null || reference.trim().isEmpty()) return;
        try {
            JSONObject body = new JSONObject().put("reference", reference.trim());
            if (title != null && !title.trim().isEmpty()) {
                body.put("title", title.trim());
            }
            if (stickerCount > 0) {
                body.put("sticker_count", stickerCount);
            }
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            request("/api/tracked/register", "POST", true, 64 * 1024,
                    payload, "application/json; charset=utf-8", 15_000);
        } catch (JSONException | IOException ignored) {
            // Best-effort registration; never fail the local pack import.
        }
    }

    TelegramClient.RemoteSet getSet(String slug) throws IOException {
        String name = TelegramClient.packName(slug);
        byte[] bytes = request("/api/telegram/sticker-set/" + name, "GET", true, JSON_LIMIT);
        try {
            JSONObject set = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            String title = optString(set, "title");
            if (title.isEmpty()) title = name;
            JSONArray items = set.getJSONArray("stickers");
            if (items.length() == 0 || items.length() > MAX_STICKERS) {
                throw new IOException("Telegram returned an invalid sticker count.");
            }
            List<TelegramClient.RemoteSticker> stickers = new ArrayList<>(items.length());
            for (int index = 0; index < items.length(); index++) {
                JSONObject item = items.getJSONObject(index);
                Object emoji = item.opt("emoji");
                stickers.add(new TelegramClient.RemoteSticker(
                        requireString(item, "file_id", 512),
                        requireString(item, "file_unique_id", 128),
                        emoji instanceof String value && value.length() <= 64 ? value : "",
                        item.optBoolean("is_animated") || item.optBoolean("is_video")));
            }
            return new TelegramClient.RemoteSet(name, title, Collections.unmodifiableList(stickers));
        } catch (JSONException error) {
            throw new IOException("The Sticker Fiesta server returned an unexpected pack.");
        }
    }

    TelegramClient.Download download(TelegramClient.RemoteSticker sticker) throws IOException {
        String query = URLEncoder.encode(sticker.fileId(), "UTF-8");
        byte[] bytes = request("/api/telegram/file?file_id=" + query, "GET", true, STICKER_LIMIT);
        if (bytes.length == 0) {
            throw new IOException("Telegram returned an empty sticker file.");
        }
        return new TelegramClient.Download(bytes, "");
    }

    ProvidersCatalog getProviders() throws IOException {
        byte[] bytes = request("/api/providers", "GET", false, JSON_LIMIT);
        try {
            JSONObject root = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            List<ProviderEntry> sources = new ArrayList<>();
            JSONArray srcArr = root.optJSONArray("sources");
            if (srcArr != null) {
                for (int i = 0; i < srcArr.length(); i++) {
                    JSONObject o = srcArr.getJSONObject(i);
                    sources.add(new ProviderEntry(
                            optString(o, "id"),
                            optString(o, "label"),
                            optString(o, "hint"),
                            "source",
                            optString(o, "description"),
                            "",
                            o.optBoolean("configured", true)));
                }
            }
            List<ProviderEntry> receivers = new ArrayList<>();
            JSONArray rcvArr = root.getJSONArray("receivers");
            for (int i = 0; i < rcvArr.length(); i++) {
                JSONObject o = rcvArr.getJSONObject(i);
                String category = optString(o, "category");
                receivers.add(new ProviderEntry(
                        optString(o, "id"),
                        optString(o, "label"),
                        "",
                        category.isEmpty() ? "download" : category,
                        optString(o, "description"),
                        optString(o, "target_hint"),
                        o.optBoolean("configured", true)));
            }
            return new ProvidersCatalog(Collections.unmodifiableList(sources), Collections.unmodifiableList(receivers));
        } catch (JSONException error) {
            throw new IOException("The Sticker Fiesta server returned an invalid provider catalog.");
        }
    }

    void fetchMobilePack(String source, String reference, String title, OutputStream output) throws IOException {
        byte[] payload;
        try {
            JSONObject body = new JSONObject()
                    .put("source", source)
                    .put("reference", reference)
                    .put("receiver", "mobile");
            if (title != null && !title.trim().isEmpty()) {
                body.put("title", title.trim());
            }
            payload = body.toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException error) {
            throw new IOException("Could not prepare conversion request.", error);
        }
        byte[] response = request("/api/convert", "POST", true, JSON_LIMIT, payload,
                "application/json; charset=utf-8", PACK_TRANSFER_READ_TIMEOUT_MS);
        downloadFirstExportFile(response, output);
    }

    void uploadArchiveForMobile(String filename, Path archive, String title, String source, OutputStream output)
            throws IOException {
        uploadArchive(filename, archive, title, source, null, output);
    }

    void finishArchiveForMobile(String filename, Path archive, String title, String source,
                                ArchiveSelectionRequired selection, String id, OutputStream output) throws IOException {
        if (selection.choices.stream().noneMatch(choice -> choice.id().equals(id))) {
            throw new IOException("The selected pack is not in this archive.");
        }
        if (!selection.uploadToken.isEmpty()) {
            byte[] body;
            try {
                body = new JSONObject().put("upload_token", selection.uploadToken).put("selection", id)
                        .put("receiver", "mobile").put("title", title == null ? "" : title.trim())
                        .toString().getBytes(StandardCharsets.UTF_8);
            } catch (JSONException error) {
                throw new IOException("Could not prepare pack selection.", error);
            }
            try {
                byte[] response = request("/api/upload/select", "POST", true, JSON_LIMIT, body,
                        "application/json; charset=utf-8", PACK_TRANSFER_READ_TIMEOUT_MS);
                downloadFirstExportFile(response, output);
                return;
            } catch (ArchiveSelectionExpired expired) {
                // Retry from the file already approved for this server.
            }
        }
        uploadArchive(filename, archive, title, source, id, output);
    }

    private void uploadArchive(String filename, Path archive, String title, String source, String selectedPack,
                               OutputStream output) throws IOException {
        String safeName = (filename == null || filename.trim().isEmpty()) ? "upload.zip" : filename.trim();
        StringBuilder path = new StringBuilder("/api/upload?filename=")
                .append(URLEncoder.encode(safeName, "UTF-8"))
                .append("&receiver=mobile");
        if ("whatsapp".equals(source)) {
            path.append("&source=whatsapp");
        }
        if (title != null && !title.trim().isEmpty()) {
            path.append("&title=").append(URLEncoder.encode(title.trim(), "UTF-8"));
        }
        if (selectedPack == null) path.append("&hold_for_selection=1");
        else path.append("&selection=").append(URLEncoder.encode(selectedPack, "UTF-8"));
        byte[] response = request(path.toString(), "POST", true, JSON_LIMIT, fileBody(archive),
                PACK_TRANSFER_READ_TIMEOUT_MS, false);
        downloadFirstExportFile(response, output);
    }

    SendResult sendPackToReceiver(Path pack, String receiver, String target, String title) throws IOException {
        StringBuilder path = new StringBuilder("/api/upload?filename=pack.stickerfiesta&receiver=")
                .append(URLEncoder.encode(receiver, "UTF-8"));
        boolean publishing = target != null && !target.trim().isEmpty();
        if (publishing) {
            path.append("&target=").append(URLEncoder.encode(target.trim(), "UTF-8"));
        }
        if (title != null && !title.trim().isEmpty()) {
            path.append("&title=").append(URLEncoder.encode(title.trim(), "UTF-8"));
        }
        byte[] response = request(path.toString(), "POST", true, JSON_LIMIT, fileBody(pack),
                PACK_TRANSFER_READ_TIMEOUT_MS, publishing);
        SendResult result;
        try {
            result = parseSendResult(new JSONObject(new String(response, StandardCharsets.UTF_8)), title);
        } catch (JSONException error) {
            throw new IOException(publishing ? PUBLISH_UNCONFIRMED : "The Sticker Fiesta server returned an unexpected send response.");
        }
        if (publishing && result.publishResult().isEmpty()) throw new IOException(PUBLISH_UNCONFIRMED);
        if (result.publishResult().isEmpty() && result.downloadUrl().isEmpty()) {
            throw new IOException(result.downloadNotice().isEmpty() ? "The server did not return a file to download."
                    : "The export files are unavailable. Export the pack again.");
        }
        return result;
    }

    private static RequestBody fileBody(Path file) throws IOException {
        return new RequestBody(Files.size(file), "application/octet-stream", output -> Files.copy(file, output));
    }

    SendResult parseSendResult(JSONObject json, String title) throws JSONException {
        String publishResult = optString(json, "publish_result");
        String packTitle = optString(json, "title");
        if (packTitle.isEmpty()) packTitle = title == null || title.trim().isEmpty() ? "Sticker pack" : title.trim();
        int count = json.optInt("sticker_count", 0);
        int parts = "whatsapp".equals(optString(json, "receiver")) ? json.optInt("part_count") : 0;
        JSONArray ranges = json.optJSONArray("part_ranges");
        boolean hasPartRanges = parts > 1 && ranges != null && ranges.length() == parts;
        String defaultName = packTitle + ".zip";
        List<ExportFile> downloads = new ArrayList<>();
        var seen = new HashSet<String>();
        JSONArray files = json.optJSONArray("files");
        if (files != null) {
            for (int index = 0; index < files.length(); index++) {
                JSONObject file = files.optJSONObject(index);
                if (file == null) continue;
                String url = exportUrl(optString(file, "url"));
                if (url.isEmpty() || !seen.add(url)) continue;
                String name = optString(file, "download_name");
                if (name.isEmpty()) name = optString(file, "name");
                int partNumber = file.optInt("part_number");
                int stickerCount = file.optInt("sticker_count");
                JSONObject range = hasPartRanges && partNumber > 0 ? ranges.optJSONObject(partNumber - 1) : null;
                downloads.add(new ExportFile(url, name.isEmpty() ? defaultName : name,
                        partNumber, stickerCount, stickerRange(range, count, stickerCount)));
            }
        }
        String notice = "";
        if (files != null && parts > 1 && downloads.size() < parts) {
            notice = downloads.size() + " of " + parts + " parts are available.";
        } else if (json.optInt("missing_file_count") > 0) {
            notice = "Some export files are unavailable.";
        }
        String bundle = notice.isEmpty() ? exportUrl(optString(json, "bundle_url")) : "";
        String downloadUrl = bundle;
        String downloadName = defaultName;
        if (downloadUrl.isEmpty() && !downloads.isEmpty()) {
            downloadUrl = downloads.get(0).url();
            downloadName = downloads.get(0).name();
        }
        String handoff = downloadUrl.isEmpty() ? "" : optString(json, "handoff");
        if (!bundle.isEmpty() && !handoff.isEmpty() && !hasPartRanges) {
            handoff = "If you download the combined ZIP, unzip it first. " + handoff;
        }
        return new SendResult(publishResult, downloadUrl, downloadName, packTitle, count,
                Collections.unmodifiableList(downloads), notice, handoff);
    }

    private static StickerRange stickerRange(JSONObject range, int total, int count) {
        if (range == null) return null;
        int first = range.optInt("first");
        int last = range.optInt("last");
        return first > 0 && last >= first && last <= total && last - first + 1 == count
                ? new StickerRange(first, last) : null;
    }

    private String exportUrl(String value) {
        try {
            URI url = new URI(value);
            if (url.isAbsolute()) {
                if (("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))
                        && url.getHost() != null && url.getRawUserInfo() == null) return url.toASCIIString();
            } else if (value.startsWith("/") && !value.startsWith("//") && url.getRawAuthority() == null) {
                return baseUrl + url.toASCIIString();
            }
        } catch (URISyntaxException ignored) {
            // Skip a malformed link while retaining any other valid files.
        }
        return "";
    }

    private void downloadFirstExportFile(byte[] convertResponse, OutputStream output) throws IOException {
        try {
            JSONObject json = new JSONObject(new String(convertResponse, StandardCharsets.UTF_8));
            JSONArray files = json.optJSONArray("files");
            if (files == null || files.length() == 0) {
                throw new IOException("The server did not produce a mobile pack file.");
            }
            String fileUrl = optString(files.getJSONObject(0), "url");
            if (fileUrl.isEmpty() || !fileUrl.startsWith("/")) {
                throw new IOException("The server returned an invalid pack download path.");
            }
            request(fileUrl, "GET", false, PACK_LIMIT, null, 60_000, false, output);
        } catch (JSONException error) {
            throw new IOException("The Sticker Fiesta server returned an unexpected conversion response.");
        }
    }

    private byte[] request(String path, String method, boolean authenticated, int limit) throws IOException {
        return request(path, method, authenticated, limit, null, null, 15_000);
    }

    private byte[] request(String path, String method, boolean authenticated, int limit,
                           byte[] body, String contentType, int readTimeoutMs) throws IOException {
        var requestBody = body == null ? null : new RequestBody(body.length, contentType, output -> output.write(body));
        return request(path, method, authenticated, limit, requestBody, readTimeoutMs, false);
    }

    private byte[] request(String path, String method, boolean authenticated, int limit,
                           RequestBody body, int readTimeoutMs, boolean publishing) throws IOException {
        var output = new ByteArrayOutputStream();
        request(path, method, authenticated, limit, body, readTimeoutMs, publishing, output);
        return output.toByteArray();
    }

    private void request(String path, String method, boolean authenticated, int limit,
                         RequestBody body, int readTimeoutMs, boolean publishing,
                         OutputStream output) throws IOException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(baseUrl + path).openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(readTimeoutMs);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            if (authenticated && !sessionToken.isEmpty()) {
                connection.setRequestProperty("Authorization", "Bearer " + sessionToken);
            }
            if ("POST".equals(method)) {
                connection.setDoOutput(true);
                if (body != null) {
                    if (body.contentType() != null) {
                        connection.setRequestProperty("Content-Type", body.contentType());
                    }
                    connection.setFixedLengthStreamingMode(body.length());
                    try (var out = connection.getOutputStream()) {
                        body.writer().writeTo(out);
                    }
                } else {
                    connection.setFixedLengthStreamingMode(0);
                    connection.getOutputStream().close();
                }
            }
            int status = connection.getResponseCode();
            if (status == HttpURLConnection.HTTP_UNAUTHORIZED) {
                throw new ResponseException("Your Telegram session expired. Sign in with Telegram in Settings.");
            }
            if (publishing && status >= 500) throw new ResponseException(PUBLISH_UNCONFIRMED);
            if (status != HttpURLConnection.HTTP_OK) {
                boolean archiveChoices = status == 422 && path.startsWith("/api/upload?");
                JSONObject error = readErrorBody(connection, archiveChoices ? JSON_LIMIT : 16 * 1024);
                if (error != null) {
                    if (archiveChoices) {
                        var selection = parseArchiveSelection(error);
                        if (selection != null) throw selection;
                    }
                    if (status == 404 && path.equals("/api/upload/select") && Boolean.TRUE.equals(error.opt("upload_expired"))) {
                        throw new ArchiveSelectionExpired();
                    }
                    String serverMessage = optString(error, "error");
                    if (!serverMessage.isEmpty()) throw new ResponseException(serverMessage);
                }
                throw new ResponseException(publishing ? PUBLISH_UNCONFIRMED
                        : "The Sticker Fiesta server could not complete the request (" + status + ").");
            }
            long advertisedLength = connection.getContentLengthLong();
            if (advertisedLength > limit) {
                throw new ResponseException(publishing ? PUBLISH_UNCONFIRMED : "The server returned a response that was too large.");
            }
            try (InputStream input = connection.getInputStream()) {
                int bodyTimeout = limit == PACK_LIMIT ? PACK_DOWNLOAD_BODY_TIMEOUT_SECONDS : RESPONSE_BODY_TIMEOUT_SECONDS;
                int received = copyBounded(input, output, limit, bodyTimeout);
                if (limit == PACK_LIMIT && advertisedLength >= 0 && received != advertisedLength) {
                    throw new ResponseException("The pack download was incomplete. Try again.");
                }
            }
        } catch (ResponseException knownError) {
            throw knownError;
        } catch (SocketTimeoutException timeout) {
            throw new IOException(publishing ? PUBLISH_UNCONFIRMED
                    : "Timed out contacting the Sticker Fiesta server. Try again.", timeout);
        } catch (IOException networkError) {
            throw new IOException(publishing ? PUBLISH_UNCONFIRMED
                    : "Could not reach the Sticker Fiesta server. Check your connection and try again.", networkError);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static ArchiveSelectionRequired parseArchiveSelection(JSONObject error) {
        JSONArray entries = error.optJSONArray("pack_choices");
        if (entries == null || entries.length() == 0) return null;
        var choices = new ArrayList<PackFile.CreatorPackChoice>();
        var seen = new HashSet<String>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null || !(item.opt("id") instanceof String id) || id.isEmpty() || !seen.add(id)) return null;
            String label = optString(item, "label");
            if (label.isEmpty()) return null;
            choices.add(new PackFile.CreatorPackChoice(id, label, item.optInt("sticker_count", 0)));
        }
        return new ArchiveSelectionRequired(choices, optString(error, "upload_token"));
    }

    private static JSONObject readErrorBody(HttpURLConnection connection, int limit) {
        try (InputStream errorStream = connection.getErrorStream()) {
            if (errorStream == null) return null;
            var output = new ByteArrayOutputStream();
            copyBounded(errorStream, output, limit, RESPONSE_BODY_TIMEOUT_SECONDS);
            return new JSONObject(output.toString("UTF-8"));
        } catch (IOException | JSONException ignored) {
            return null;
        }
    }

    private static String optString(JSONObject obj, String key) {
        return obj.isNull(key) ? "" : obj.optString(key, "").trim();
    }

    private static String requireString(JSONObject object, String field, int limit) throws JSONException {
        Object value = object.opt(field);
        if (!(value instanceof String string) || string.isEmpty() || string.length() > limit) {
            throw new JSONException("Invalid field: " + field);
        }
        return string;
    }

    private static int copyBounded(InputStream input, OutputStream output, int limit, int timeoutSeconds)
            throws IOException {
        byte[] buffer = new byte[8192];
        long timeoutNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds);
        long start = System.nanoTime();
        int total = 0;
        while (true) {
            int read = input.read(buffer);
            if (System.nanoTime() - start > timeoutNanos) throw new SocketTimeoutException();
            if (read == -1) return total;
            if (read > limit - total) {
                throw new ResponseException("The server returned a response that was too large.");
            }
            try {
                output.write(buffer, 0, read);
            } catch (IOException storageError) {
                throw new ResponseException("Could not save the downloaded pack on this device.", storageError);
            }
            total += read;
        }
    }

    private static class ResponseException extends IOException {
        private static final long serialVersionUID = 1L;

        ResponseException(String message) {
            super(message);
        }

        ResponseException(String message, IOException cause) {
            super(message, cause);
        }
    }
}
