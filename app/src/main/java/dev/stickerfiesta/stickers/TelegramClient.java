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
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class TelegramClient {
    private static final String API = "https://api.telegram.org";
    private static final int JSON_LIMIT = 1024 * 1024;
    private static final int STICKER_LIMIT = 2 * 1024 * 1024;
    private static final int MAX_STICKERS = 200;
    private static final Pattern PACK_NAME = Pattern.compile("[A-Za-z0-9_]{1,64}");
    private static final Pattern PACK_LINK = Pattern.compile(
            "(?:^|[\\s(<])(?:(?:https?://)?(?:t\\.me|telegram\\.me|telegram\\.dog)/addstickers/"
                    + "|tg://addstickers\\?set=)([A-Za-z0-9_]{1,64})/?(?=$|[\\s?#&.,!);\\]>])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BOT_TOKEN = Pattern.compile("[0-9]{1,20}:[A-Za-z0-9_-]{10,128}");
    private static final Pattern FILE_PATH = Pattern.compile("[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*");

    record RemoteSet(String name, String title, List<RemoteSticker> stickers) {}
    record RemoteSticker(String fileId, String uniqueId, String emoji, boolean animated) {}
    record Download(byte[] bytes, String path) {}

    private final String token;

    TelegramClient(String token) {
        this.token = token == null ? "" : token.trim();
    }

    static String packName(String text) {
        String input = text == null ? "" : text.trim();
        if (PACK_NAME.matcher(input).matches()) {
            return input;
        }
        Matcher link = PACK_LINK.matcher(input);
        if (link.find()) {
            return link.group(1);
        }
        throw new IllegalArgumentException("Enter a Telegram sticker pack link or its short name.");
    }

    void checkToken() throws IOException {
        if (!call("getMe", "").optBoolean("is_bot")) {
            throw new IOException("Telegram did not recognize this bot token.");
        }
    }

    RemoteSet getSet(String slug) throws IOException {
        JSONObject set = call("getStickerSet", "name=" + packName(slug));
        try {
            String name = requireString(set, "name", 64);
            if (!PACK_NAME.matcher(name).matches()) {
                throw new JSONException("Invalid set name");
            }
            String title = requireString(set, "title", 512);
            JSONArray items = set.getJSONArray("stickers");
            if (items.length() > MAX_STICKERS) {
                throw new IOException("Telegram returned more than " + MAX_STICKERS + " stickers.");
            }
            List<RemoteSticker> stickers = new ArrayList<>(items.length());
            for (int index = 0; index < items.length(); index++) {
                JSONObject item = items.getJSONObject(index);
                Object emoji = item.opt("emoji");
                stickers.add(new RemoteSticker(
                        requireString(item, "file_id", 512),
                        requireString(item, "file_unique_id", 128),
                        emoji instanceof String value && value.length() <= 64 ? value : "",
                        item.optBoolean("is_animated") || item.optBoolean("is_video")));
            }
            return new RemoteSet(name, title, Collections.unmodifiableList(stickers));
        } catch (JSONException invalidSet) {
            throw new IOException("Telegram returned an incomplete sticker set.");
        }
    }

    Download download(RemoteSticker sticker) throws IOException {
        JSONObject file = call("getFile", "file_id=" + URLEncoder.encode(sticker.fileId(), "UTF-8"));
        String path = file.optString("file_path", "");
        if (path.isEmpty() || path.length() > 1024 || !FILE_PATH.matcher(path).matches()) {
            throw new IOException("Telegram returned an invalid sticker file path.");
        }
        for (String segment : path.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                throw new IOException("Telegram returned an invalid sticker file path.");
            }
        }
        byte[] bytes = request("/file/bot" + token + "/" + path, null, STICKER_LIMIT, null);
        if (bytes.length == 0) {
            throw new IOException("Telegram returned an empty sticker file.");
        }
        return new Download(bytes, path);
    }

    private JSONObject call(String method, String body) throws IOException {
        if (!BOT_TOKEN.matcher(token).matches()) {
            throw new IOException("Enter a Telegram bot token from @BotFather.");
        }
        byte[] bytes = request("/bot" + token + "/" + method, body, JSON_LIMIT, method);
        try {
            JSONObject response = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            if (!response.optBoolean("ok")) {
                throw apiError(response.optInt("error_code"), method);
            }
            return response.getJSONObject("result");
        } catch (JSONException malformedResponse) {
            throw new IOException("Telegram returned an unexpected response.");
        }
    }

    private static String requireString(JSONObject object, String field, int limit) throws JSONException {
        Object value = object.opt(field);
        if (!(value instanceof String string) || string.isEmpty() || string.length() > limit) {
            throw new JSONException("Invalid sticker metadata");
        }
        return string;
    }

    private static byte[] request(String path, String body, int limit, String method) throws IOException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(API + path).openConnection();
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(15_000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            if (body != null) {
                byte[] encoded = body.getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                connection.setFixedLengthStreamingMode(encoded.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(encoded);
                }
            }
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw apiError(status, method);
            }
            long advertisedLength = connection.getContentLengthLong();
            if (advertisedLength > limit) {
                throw new ResponseException("Telegram returned a response that was too large.");
            }
            try (InputStream input = connection.getInputStream()) {
                return readBounded(input, limit);
            }
        } catch (ResponseException knownError) {
            throw knownError;
        } catch (SocketTimeoutException timeout) {
            throw new IOException("Timed out contacting Telegram. Try syncing again.");
        } catch (IOException networkError) {
            // A connection exception may contain the request URL, including the bot token.
            throw new IOException("Could not contact Telegram. Check your connection and try again.");
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static byte[] readBounded(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long start = System.nanoTime();
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (read > limit - output.size()) {
                throw new ResponseException("Telegram returned a response that was too large.");
            }
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(45)) {
                throw new SocketTimeoutException();
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static ResponseException apiError(int status, String method) {
        if (status == 401 || (status == 404 && method != null) || (status == 403 && "getMe".equals(method))) {
            return new ResponseException("Telegram rejected the bot token. Check it in Settings.");
        }
        if (status == 429) {
            return new ResponseException("Telegram is limiting requests. Wait a moment and try again.");
        }
        if (status == 400 && "getStickerSet".equals(method)) {
            return new ResponseException("Telegram could not find this sticker set. Check the pack link.");
        }
        if (status == 400 && "getFile".equals(method)) {
            return new ResponseException("Telegram could not prepare a sticker file. Try syncing again.");
        }
        return new ResponseException("Telegram could not complete the request (" + status + "). Try again.");
    }

    private static final class ResponseException extends IOException {
        private static final long serialVersionUID = 1L;

        ResponseException(String message) {
            super(message);
        }
    }
}
