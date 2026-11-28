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
    private static final int MAX_STICKERS = 200;

    record AuthenticatedUser(long id, String username, String name) {
        String displayName() {
            if (username != null && !username.isEmpty()) return "@" + username;
            if (name != null && !name.isEmpty()) return name;
            return "Telegram User";
        }
    }

    record LoginChallenge(String nonce, String botUsername, String botUrl, long expiresAt) {}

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
            String status = json.optString("status", "expired");
            if ("approved".equals(status)) {
                String token = requireString(json, "session_token", 128);
                JSONObject userObj = json.getJSONObject("user");
                AuthenticatedUser user = new AuthenticatedUser(
                        userObj.optLong("id", 0L),
                        userObj.optString("username", ""),
                        userObj.optString("name", ""));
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
            String title = set.optString("title", "").trim();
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

    private byte[] request(String path, String method, boolean authenticated, int limit) throws IOException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(baseUrl + path).openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(15_000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            if (authenticated && !sessionToken.isEmpty()) {
                connection.setRequestProperty("Authorization", "Bearer " + sessionToken);
            }
            if ("POST".equals(method)) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(0);
                connection.getOutputStream().close();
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
            String message = json.optString("error", "").trim();
            return message.isEmpty() ? null : message;
        } catch (IOException | JSONException ignored) {
            return null;
        }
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
