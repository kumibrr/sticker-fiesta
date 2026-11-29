package dev.wussat.stickers;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

final class ServerClient {
    private static final int JSON_LIMIT = 1024 * 1024;
    private static final int STICKER_LIMIT = 2 * 1024 * 1024;
    private static final int PACK_LIMIT = PackFile.MAX_FILE_BYTES;
    private static final int MAX_STICKERS = 200;

    record ProviderEntry(String id, String label, String hint, String category,
                         String description, String targetHint, boolean configured) {}

    record ProvidersCatalog(List<ProviderEntry> sources, List<ProviderEntry> receivers) {}

    record SendResult(String publishResult, String downloadUrl, String downloadName,
                      String title, int stickerCount) {}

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
        if ("http".equals(scheme) && !"localhost".equals(host) && !"127.0.0.1".equals(host)
                && !"10.0.2.2".equals(host) && !"[::1]".equals(host)) {
            throw new IllegalArgumentException("Use https:// for remote servers (http:// is allowed for localhost only).");
        }
        String path = parsed.getPath() == null ? "" : parsed.getPath();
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
            throw new IOException("The Sticker Fiesta server returned an unexpected sticker set.");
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
                            "",
                            "",
                            o.optBoolean("configured", true)));
                }
            }
            List<ProviderEntry> receivers = new ArrayList<>();
            JSONArray rcvArr = root.optJSONArray("receivers");
            if (rcvArr != null) {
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
            }
            return new ProvidersCatalog(Collections.unmodifiableList(sources), Collections.unmodifiableList(receivers));
        } catch (JSONException error) {
            throw new IOException("The Sticker Fiesta server returned an invalid provider catalog.");
        }
    }

    byte[] fetchMobilePack(String source, String reference, String title) throws IOException {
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
        byte[] response = request("/api/convert", "POST", true, JSON_LIMIT, payload, "application/json; charset=utf-8", 90_000);
        return downloadFirstExportFile(response);
    }

    byte[] uploadArchiveForMobile(String filename, byte[] fileBytes, String title, String source) throws IOException {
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
        byte[] response = request(path.toString(), "POST", true, JSON_LIMIT, fileBytes, "application/octet-stream", 90_000);
        return downloadFirstExportFile(response);
    }

    SendResult sendPackToReceiver(byte[] packBytes, String receiver, String target, String title) throws IOException {
        StringBuilder path = new StringBuilder("/api/upload?filename=pack.stickerfiesta&receiver=")
                .append(URLEncoder.encode(receiver, "UTF-8"));
        if (target != null && !target.trim().isEmpty()) {
            path.append("&target=").append(URLEncoder.encode(target.trim(), "UTF-8"));
        }
        if (title != null && !title.trim().isEmpty()) {
            path.append("&title=").append(URLEncoder.encode(title.trim(), "UTF-8"));
        }
        byte[] response = request(path.toString(), "POST", true, JSON_LIMIT, packBytes, "application/octet-stream", 90_000);
        try {
            return parseSendResult(new JSONObject(new String(response, StandardCharsets.UTF_8)), title);
        } catch (JSONException error) {
            throw new IOException("The Sticker Fiesta server returned an unexpected send response.");
        }
    }

    SendResult parseSendResult(JSONObject json, String title) throws JSONException {
        String publishResult = optString(json, "publish_result");
        String packTitle = optString(json, "title");
        if (packTitle.isEmpty()) packTitle = title == null || title.trim().isEmpty() ? "Sticker pack" : title.trim();
        int count = json.optInt("sticker_count", 0);
        String downloadPath = optString(json, "bundle_url");
        String downloadName = "";
        if (downloadPath.isEmpty()) {
            JSONArray files = json.optJSONArray("files");
            if (files != null && files.length() > 0) {
                JSONObject first = files.getJSONObject(0);
                downloadPath = optString(first, "url");
                downloadName = optString(first, "download_name");
                if (downloadName.isEmpty()) downloadName = optString(first, "name");
            }
        }
        if (downloadName.isEmpty()) downloadName = packTitle + ".zip";
        String fullUrl = downloadPath.isEmpty() ? "" : (downloadPath.startsWith("http") ? downloadPath : baseUrl + downloadPath);
        return new SendResult(publishResult, fullUrl, downloadName, packTitle, count);
    }

    private byte[] downloadFirstExportFile(byte[] convertResponse) throws IOException {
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
            return request(fileUrl, "GET", false, PACK_LIMIT, null, null, 60_000);
        } catch (JSONException error) {
            throw new IOException("The Sticker Fiesta server returned an unexpected conversion response.");
        }
    }

    private byte[] request(String path, String method, boolean authenticated, int limit) throws IOException {
        return request(path, method, authenticated, limit, null, null, 15_000);
    }

    private byte[] request(String path, String method, boolean authenticated, int limit,
                           byte[] body, String contentType, int readTimeoutMs) throws IOException {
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
                    if (contentType != null) {
                        connection.setRequestProperty("Content-Type", contentType);
                    }
                    connection.setFixedLengthStreamingMode(body.length);
                    try (var out = connection.getOutputStream()) {
                        out.write(body);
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
            if (status != HttpURLConnection.HTTP_OK) {
                String serverMessage = readErrorMessage(connection);
                throw new ResponseException(serverMessage != null
                        ? serverMessage
                        : "The Sticker Fiesta server could not complete the request (" + status + ").");
            }
            long advertisedLength = connection.getContentLengthLong();
            if (advertisedLength > limit) {
                throw new ResponseException("The server returned a response that was too large.");
            }
            try (InputStream input = connection.getInputStream()) {
                return readBounded(input, limit);
            }
        } catch (ResponseException knownError) {
            throw knownError;
        } catch (SocketTimeoutException timeout) {
            throw new IOException("Timed out contacting the Sticker Fiesta server. Try again.");
        } catch (IOException networkError) {
            throw new IOException("Could not reach the Sticker Fiesta server. Check your connection and try again.");
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String readErrorMessage(HttpURLConnection connection) {
        try (InputStream errorStream = connection.getErrorStream()) {
            if (errorStream == null) return null;
            byte[] body = readBounded(errorStream, 16 * 1024);
            JSONObject json = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String message = optString(json, "error");
            return message.isEmpty() ? null : message;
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

    private static byte[] readBounded(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long start = System.nanoTime();
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (read > limit - output.size()) {
                throw new ResponseException("The server returned a response that was too large.");
            }
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(45)) {
                throw new SocketTimeoutException();
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static final class ResponseException extends IOException {
        private static final long serialVersionUID = 1L;

        ResponseException(String message) {
            super(message);
        }
    }
}
