package dev.wussat.stickers;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class ServerClientTest {
    @Test public void normalizesAndValidatesServerUrls() {
        assertEquals("https://stickers.example.com", ServerClient.normalizeServerUrl("https://stickers.example.com/"));
        assertEquals("https://stickers.example.com:8765", ServerClient.normalizeServerUrl("stickers.example.com:8765/"));
        assertEquals("http://127.0.0.1:8765/api", ServerClient.normalizeServerUrl("http://127.0.0.1:8765/api/"));
        assertThrows(IllegalArgumentException.class, () -> ServerClient.normalizeServerUrl("   "));
        assertThrows(IllegalArgumentException.class, () -> ServerClient.normalizeServerUrl("ftp://stickers.example.com"));
    }

    @Test public void authenticatedUserDisplayNamePrefersUsername() {
        assertEquals("@israel", new ServerClient.AuthenticatedUser(1, "israel", "Israel").displayName());
        assertEquals("Israel", new ServerClient.AuthenticatedUser(1, "", "Israel").displayName());
        assertEquals("Telegram User", new ServerClient.AuthenticatedUser(1, "", "").displayName());
    }

    @Test public void loginChallengeExpiresAfterTheServerDeadline() {
        var challenge = new ServerClient.LoginChallenge("nonce", "bot", "https://t.me/bot", 100);
        assertFalse(challenge.isExpired(100));
        assertTrue(challenge.isExpired(101));
        assertFalse(new ServerClient.LoginChallenge("nonce", "bot", "https://t.me/bot", 0).isExpired(101));
    }

    @Test public void allowsCleartextOnlyForLocalHosts() {
        for (String host : List.of("localhost", "127.0.0.1", "10.0.2.2", "[::1]")) {
            String url = "http://" + host + ":8765";
            assertEquals(url, ServerClient.normalizeServerUrl(url));
        }
        for (String host : List.of("stickers.example.com", "192.168.1.1", "localhost.example.com")) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> ServerClient.normalizeServerUrl("http://" + host));
            assertEquals("Use https:// for remote servers (http:// is allowed for localhost only).",
                    error.getMessage());
        }
    }

    @Test public void parsesNullableSendFieldsAndUsesTheSingleExportFile() throws Exception {
        var result = client().parseSendResult(new JSONObject("""
                {"publish_result": null, "bundle_url": null,
                 "files": [{"url": "/api/exports/abc/file/signal.zip", "download_name": "signal.zip"}],
                 "title": "Cats", "sticker_count": 4}
                """), "Fallback");
        assertEquals(new ServerClient.SendResult("", "https://example.com/api/exports/abc/file/signal.zip",
                "signal.zip", "Cats", 4), result);
    }

    @Test public void prefersTheBundleWhenMultipleFilesAreAvailable() throws Exception {
        var result = client().parseSendResult(new JSONObject("""
                {"bundle_url": "/api/exports/abc/bundle.zip", "files": [
                    {"url": "/api/exports/abc/file/part-01.zip"},
                    {"url": "/api/exports/abc/file/part-02.zip"}], "title": "Cats"}
                """), null);
        assertEquals("https://example.com/api/exports/abc/bundle.zip", result.downloadUrl());
        assertEquals("Cats.zip", result.downloadName());
    }

    @Test public void preservesAPublishResultAndFallsBackForMissingMetadata() throws Exception {
        var result = client().parseSendResult(new JSONObject("""
                {"publish_result": " https://t.me/addstickers/cats_by_bot ", "title": null,
                 "files": [{"url": null, "download_name": null, "name": null}]}
                """), "Cats");
        assertEquals(new ServerClient.SendResult("https://t.me/addstickers/cats_by_bot", "",
                "Cats.zip", "Cats", 0), result);
    }

    @Test public void authenticatesConversionsAndUploadsAndForwardsWhatsAppSource() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            String conversion = "{\"files\":[{\"url\":\"/api/file\"}]}";
            for (String response : List.of(conversion, "pack", conversion, "pack", conversion, conversion, "pack")) {
                server.enqueue(new MockResponse().setBody(response));
            }
            String url = server.url("/").toString();
            var client = new ServerClient(url, "token");
            byte[] pack = "pack".getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(pack, client.fetchMobilePack("signal", "example", ""));
            assertArrayEquals(pack, client.uploadArchiveForMobile("chat.zip", pack, "", "whatsapp"));
            client.sendPackToReceiver(pack, "telegram-update", "123/cats_by_bot", "Cats");
            new ServerClient(url, "").fetchMobilePack("signal", "example", "");
            assertRequest(server, "/api/convert", "Bearer token");
            assertRequest(server, "/api/file", null);
            assertRequest(server, "/api/upload?filename=chat.zip&receiver=mobile&source=whatsapp", "Bearer token");
            assertRequest(server, "/api/file", null);
            assertRequest(server, "/api/upload?filename=pack.stickerfiesta&receiver=telegram-update&target=123%2Fcats_by_bot&title=Cats", "Bearer token");
            assertRequest(server, "/api/convert", null);
            assertRequest(server, "/api/file", null);
        }
    }

    @Test public void treatsNullableUserFieldsAndServerErrorsAsMissing() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody("""
                    {"status":"approved","session_token":"token","user":{"id":7,"username":null,"name":null}}
                    """));
            server.enqueue(new MockResponse().setResponseCode(400).setBody("{\"error\":null}"));
            var client = new ServerClient(server.url("/").toString(), "");
            var result = client.pollTelegramLogin("nonce");
            assertTrue(result.isApproved());
            assertEquals("Telegram User", result.user().displayName());
            var error = assertThrows(IOException.class, () -> client.fetchMobilePack("signal", "example", ""));
            assertEquals("The Sticker Fiesta server could not complete the request (400).", error.getMessage());
        }
    }

    private static void assertRequest(MockWebServer server, String path, String authorization) throws Exception {
        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals(path, request.getPath());
        assertEquals(authorization, request.getHeader("Authorization"));
    }

    private static ServerClient client() {
        return new ServerClient("https://example.com", "");
    }
}
