package dev.wussat.stickers;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

public class ServerClientTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void normalizesAndValidatesServerUrls() {
        assertEquals("https://stickers.example.com", ServerClient.normalizeServerUrl("https://stickers.example.com/"));
        assertEquals("https://stickers.example.com:8765", ServerClient.normalizeServerUrl("stickers.example.com:8765/"));
        assertEquals("https://127.0.0.1:8765/api", ServerClient.normalizeServerUrl("https://127.0.0.1:8765/api/"));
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

    @Test public void distinguishesAnEmptyProviderCatalogFromAnInvalidResponse() throws Exception {
        try (MockWebServer server = localHttpFixture()) {
            server.enqueue(new MockResponse().setBody("{}"));
            server.enqueue(new MockResponse().setBody("{\"receivers\":[]}"));
            var client = new ServerClient(server.url("/").toString(), "");
            assertThrows(IOException.class, client::getProviders);
            assertTrue(client.getProviders().receivers().isEmpty());
        }
    }

    @Test public void providerCatalogPreservesSourceInstructionsAndAvailability() throws Exception {
        try (MockWebServer server = localHttpFixture()) {
            server.enqueue(new MockResponse().setBody("""
                    {"sources":[{"id":"fixture-source","label":"Fixture source","hint":"Pack ID",
                                 "description":"Use the pack ID shown in your project.","configured":false}],"receivers":[]}
                    """));
            var client = new ServerClient(server.url("/").toString(), "test-session");
            var source = client.getProviders().sources().get(0);
            assertEquals("Pack ID", source.hint());
            assertEquals("Use the pack ID shown in your project.", source.description());
            assertFalse(source.configured());
            RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(request);
            assertNull(request.getHeader("Authorization"));
        }
    }

    @Test public void fileExportsComeFromDownloadReceiversWithoutDuplicatingTheOfflineBackup() throws Exception {
        try (MockWebServer server = localHttpFixture()) {
            server.enqueue(new MockResponse().setBody("""
                    {"receivers":[
                      {"id":"needs-key","label":"Needs key","category":"download","configured":false},
                      {"id":"mobile","label":"Mobile backup","category":"whatsapp"},
                      {"id":"discord","label":"Discord","category":"publish"},
                      {"id":"future-format","label":" Future Format ","category":"download","description":"An offline archive."},
                      {"id":"whatsapp","label":"WhatsApp archive","category":"whatsapp"},
                      {"id":"future-format","label":"Duplicate","category":"download"},
                      {"id":"legacy","label":"Legacy download"},
                      {"id":"invalid/id","label":"Invalid ID","category":"download"},
                      {"id":"blank","label":"  ","category":"download"},
                      {"id":"unknown","label":"Unknown category","category":"unknown"}
                    ]}
                    """));
            var client = new ServerClient(server.url("/fiesta").toString(), "test-session");
            var options = client.getProviders().fileExportReceivers();
            assertEquals(List.of("future-format", "whatsapp", "legacy", "needs-key"),
                    options.stream().map(ServerClient.ProviderEntry::id).collect(java.util.stream.Collectors.toList()));
            assertEquals("Future Format", options.get(0).label());
            assertEquals("An offline archive.", options.get(0).description());
            assertFalse(options.get(3).configured());
            var request = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals("GET", request.getMethod());
            assertEquals("/fiesta/api/providers", request.getPath());
            assertNull(request.getHeader("Authorization"));
        }
    }

    @Test public void allowsLocalCleartextOnlyInDebugBuilds() {
        for (String host : List.of("localhost", "127.0.0.1", "10.0.2.2")) {
            String url = "http://" + host + ":8765";
            if (BuildConfig.DEBUG) {
                assertEquals(url, ServerClient.normalizeServerUrl(url));
            } else {
                var error = assertThrows(IllegalArgumentException.class, () -> ServerClient.normalizeServerUrl(url));
                assertEquals("Use https:// for your Sticker Fiesta server.", error.getMessage());
            }
        }
        for (String host : List.of("stickers.example.com", "192.168.1.1", "localhost.example.com", "[::1]")) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> ServerClient.normalizeServerUrl("http://" + host));
            assertEquals(BuildConfig.DEBUG ? "Use https:// for remote servers (http:// is allowed for localhost only)."
                            : "Use https:// for your Sticker Fiesta server.",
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
                "signal.zip", "Cats", 4, List.of(new ServerClient.ExportFile(
                        "https://example.com/api/exports/abc/file/signal.zip", "signal.zip", 0, 0)), "", ""), result);
    }

    @Test public void prefersTheBundleWhenMultipleFilesAreAvailable() throws Exception {
        var client = new ServerClient("https://example.com/fiesta%20app", "");
        var result = client.parseSendResult(new JSONObject("""
                {"bundle_url": "/api/exports/abc/bundle.zip", "files": [
                    {"url": "/api/exports/abc/file/part%2001.wastickers", "download_name": "Part one.wastickers", "part_number": 1, "sticker_count": 28},
                    {"url": "/api/exports/abc/file/part%2002.wastickers?mode=download", "name": "Part two.wastickers", "part_number": 2, "sticker_count": 3}], "title": "Cats"}
                """), null);
        assertEquals("https://example.com/fiesta%20app/api/exports/abc/bundle.zip", result.downloadUrl());
        assertEquals("Cats.zip", result.downloadName());
        assertEquals(List.of(
                new ServerClient.ExportFile("https://example.com/fiesta%20app/api/exports/abc/file/part%2001.wastickers", "Part one.wastickers", 1, 28),
                new ServerClient.ExportFile("https://example.com/fiesta%20app/api/exports/abc/file/part%2002.wastickers?mode=download", "Part two.wastickers", 2, 3)
        ), result.downloads());
    }

    @Test public void retainsValidFilesWhenTheBundleOrAnotherEntryIsMissing() throws Exception {
        var result = client().parseSendResult(new JSONObject("""
                {"bundle_url": "//another.example/bundle.zip", "files": [
                    {"name": "missing"},
                    {"url": "/api/exports/abc/file/part-02.zip", "name": "part-02.zip"},
                    {"url": "/api/exports/abc/file/part-03.zip", "name": "part-03.zip"}]}
                """), "Cats");
        assertEquals(2, result.downloads().size());
        assertEquals("part-02.zip", result.downloadName());
        assertEquals(result.downloads().get(0).url(), result.downloadUrl());
    }

    @Test public void accompaniesCompleteAndPartialDownloadsWithServerHandoffInstructions() throws Exception {
        var client = client();
        var json = new JSONObject("""
                {"receiver":"whatsapp","part_count":2,"bundle_url":"/exports/all.zip",
                 "handoff":" Open the archives in Sticker Maker. ","files":[
                  {"url":"/exports/part-01.wastickers"},{"url":"/exports/part-02.wastickers"}
                 ]}
                """);
        var complete = client.parseSendResult(json, "Tickets");
        assertEquals("", complete.downloadNotice());
        assertEquals("If you download the combined ZIP, unzip it first. Open the archives in Sticker Maker.",
                complete.handoffInstructions());

        json.put("missing_file_count", 1).put("files", new org.json.JSONArray("""
                [{"url":"/exports/part-02.wastickers"}]
                """));
        var partial = client.parseSendResult(json, "Tickets");
        assertEquals("1 of 2 parts are available.", partial.downloadNotice());
        assertEquals("Open the archives in Sticker Maker.", partial.handoffInstructions());
        assertFalse(partial.hasBundleDownload());
        assertEquals("https://example.com/exports/part-02.wastickers", partial.downloadUrl());

        var otherFormat = client.parseSendResult(json.put("receiver", "line"), "Tickets");
        assertEquals("Some export files are unavailable.", otherFormat.downloadNotice());
    }

    @Test public void preservesAPublishResultAndFallsBackForMissingMetadata() throws Exception {
        var result = client().parseSendResult(new JSONObject("""
                {"publish_result": " https://t.me/addstickers/cats_by_bot ", "title": null,
                 "files": [{"url": null, "download_name": null, "name": null}]}
                """), "Cats");
        assertEquals(new ServerClient.SendResult("https://t.me/addstickers/cats_by_bot", "",
                "Cats.zip", "Cats", 0, List.of(), "", ""), result);
    }

    @Test public void offersOnlyStandaloneHttpsPublicationLinks() throws Exception {
        String link = "https://discord.com/channels/42";
        assertEquals(link, client().parseSendResult(new JSONObject().put("publish_result", link), null).publicationUrl());
        for (String plain : List.of("$matrix-event", "https://discord.com/channels/42\nCheck your server",
                "https://member@discord.com/channels/42", "https:///channels/42",
                "http://discord.com/channels/42", "javascript:alert(1)")) {
            var result = client().parseSendResult(new JSONObject().put("publish_result", plain), null);
            assertEquals(plain, result.publishResult());
            assertEquals("", result.publicationUrl());
        }
    }

    @Test public void authenticatesConversionsAndUploadsAndForwardsWhatsAppSource() throws Exception {
        try (MockWebServer server = localHttpFixture()) {
            String conversion = "{\"files\":[{\"url\":\"/api/file\"}]}";
            String publication = "{\"publish_result\":\"https://t.me/addstickers/cats_by_bot\"}";
            for (String response : List.of(conversion, "pack", conversion, "pack", publication, conversion, "pack")) {
                server.enqueue(new MockResponse().setBody(response));
            }
            String url = server.url("/").toString();
            var client = new ServerClient(url, "token");
            byte[] pack = "pack".getBytes(StandardCharsets.UTF_8);
            var downloaded = new ByteArrayOutputStream();
            client.fetchMobilePack("signal", "example", "", downloaded);
            assertArrayEquals(pack, downloaded.toByteArray());
            downloaded.reset();
            var archive = temporary.newFile("selected.zip").toPath();
            Files.write(archive, pack);
            client.uploadArchiveForMobile("chat.zip", archive, "", "whatsapp", downloaded);
            assertArrayEquals(pack, downloaded.toByteArray());
            client.sendPackToReceiver(stickerFile(pack), "telegram-update", "123/cats_by_bot", "Cats");
            new ServerClient(url, "").fetchMobilePack("signal", "example", "", OutputStream.nullOutputStream());
            assertRequest(server, "/api/convert", "Bearer token");
            assertRequest(server, "/api/file", null);
            var upload = assertRequest(server, "/api/upload?filename=chat.zip&receiver=mobile&source=whatsapp", "Bearer token");
            assertEquals(Integer.toString(pack.length), upload.getHeader("Content-Length"));
            assertArrayEquals(pack, upload.getBody().readByteArray());
            assertRequest(server, "/api/file", null);
            var send = assertRequest(server, "/api/upload?filename=pack.stickerfiesta&receiver=telegram-update&target=123%2Fcats_by_bot&title=Cats", "Bearer token");
            assertEquals(Integer.toString(pack.length), send.getHeader("Content-Length"));
            assertArrayEquals(pack, send.getBody().readByteArray());
            assertRequest(server, "/api/convert", null);
            assertRequest(server, "/api/file", null);
        }
    }

    @Test public void forwardsPackBytesBeforeTheServerFinishesTheResponse() throws Exception {
        try (MockWebServer server = localHttpFixture()) {
            server.enqueue(new MockResponse().setBody("{\"files\":[{\"url\":\"/pack\"}]}"));
            server.enqueue(new MockResponse().setBody("ab").throttleBody(1, 1, TimeUnit.SECONDS));
            var writes = new ArrayList<Integer>();
            var received = new ByteArrayOutputStream() {
                @Override public synchronized void write(byte[] buffer, int offset, int length) {
                    super.write(buffer, offset, length);
                    writes.add(length);
                }
            };
            new ServerClient(server.url("/").toString(), "")
                    .fetchMobilePack("signal", "example", "", received);
            assertArrayEquals(new byte[] {'a', 'b'}, received.toByteArray());
            assertEquals(List.of(1, 1), writes);
        }
    }

    @Test public void rejectsOversizedAndIncompleteDownloads() throws Exception {
        try (MockWebServer server = localHttpFixture()) {
            String conversion = "{\"files\":[{\"url\":\"/pack\"}]}";
            server.enqueue(new MockResponse().setBody(conversion));
            server.enqueue(new MockResponse().setBody("x").setHeader("Content-Length", PackFile.MAX_FILE_BYTES + 1));
            server.enqueue(new MockResponse().setBody(conversion));
            server.enqueue(new MockResponse().setBody("complete")
                    .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));
            var client = new ServerClient(server.url("/").toString(), "");
            var received = new ByteArrayOutputStream();
            var oversized = assertThrows(IOException.class, () -> client.fetchMobilePack("signal", "example", "", received));
            assertEquals("The server returned a response that was too large.", oversized.getMessage());
            assertEquals(0, received.size());
            assertThrows(IOException.class, () -> client.fetchMobilePack("signal", "example", "", received));
        }
    }

    @Test public void asksToCheckTheDestinationWhenPublicationCannotBeConfirmed() throws Exception {
        try (MockWebServer server = localHttpFixture()) {
            server.enqueue(new MockResponse().setResponseCode(504).setBody("<h1>Gateway timeout</h1>"));
            server.enqueue(new MockResponse().setResponseCode(502).setBody("{\"error\":\"Bad gateway.\"}"));
            server.enqueue(new MockResponse().setBody("{}"));
            server.enqueue(new MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST));
            server.enqueue(new MockResponse().setResponseCode(403).setBody("{\"error\":\"Missing permission.\"}"));
            server.enqueue(new MockResponse().setResponseCode(504).setBody("<h1>Gateway timeout</h1>"));
            var client = new ServerClient(server.url("/").toString(), "");
            Path pack = stickerFile(new byte[] {1, 2, 3});
            for (int attempt = 0; attempt < 4; attempt++) {
                var error = assertThrows(IOException.class, () -> client.sendPackToReceiver(pack, "discord", "42", ""));
                assertEquals("Publishing could not be confirmed. Check the destination before trying again.", error.getMessage());
            }
            var rejected = assertThrows(IOException.class, () -> client.sendPackToReceiver(pack, "discord", "42", ""));
            assertEquals("Missing permission.", rejected.getMessage());
            var export = assertThrows(IOException.class, () -> client.sendPackToReceiver(pack, "files", "", ""));
            assertEquals("The Sticker Fiesta server could not complete the request (504).", export.getMessage());
        }
    }

    @Test public void surfacesMissingExportsAndKeepsDownloadLinksWithProviderReports() throws Exception {
        try (MockWebServer server = localHttpFixture()) {
            server.enqueue(new MockResponse().setBody("{}"));
            server.enqueue(new MockResponse().setBody("""
                    {"publish_result":"Uploaded 28 of 31 stickers.","bundle_url":"/exports/copy.zip"}
                    """));
            var client = new ServerClient(server.url("/").toString(), "");
            Path pack = stickerFile(new byte[] {1, 2, 3});
            var missing = assertThrows(IOException.class, () -> client.sendPackToReceiver(pack, "files", "", ""));
            assertEquals("The server did not return a file to download.", missing.getMessage());
            var partial = client.sendPackToReceiver(pack, "discord", "42", "");
            assertEquals("Uploaded 28 of 31 stickers.", partial.publishResult());
            assertEquals(server.url("/exports/copy.zip").toString(), partial.downloadUrl());
            assertEquals("", partial.publicationUrl());
        }
    }

    @Test public void treatsNullableUserFieldsAndServerErrorsAsMissing() throws Exception {
        try (MockWebServer server = localHttpFixture()) {
            server.enqueue(new MockResponse().setBody("""
                    {"status":"approved","session_token":"token","user":{"id":7,"username":null,"name":null}}
                    """));
            server.enqueue(new MockResponse().setResponseCode(400).setBody("{\"error\":null}"));
            var client = new ServerClient(server.url("/").toString(), "");
            var result = client.pollTelegramLogin("nonce");
            assertTrue(result.isApproved());
            assertEquals("Telegram User", result.user().displayName());
            var error = assertThrows(IOException.class,
                    () -> client.fetchMobilePack("signal", "example", "", OutputStream.nullOutputStream()));
            assertEquals("The Sticker Fiesta server could not complete the request (400).", error.getMessage());
        }
    }

    @Test public void deletesAnAccountWithItsBearerTokenAndSurfacesRetryableErrors() throws Exception {
        try (MockWebServer server = localHttpFixture()) {
            server.enqueue(new MockResponse().setResponseCode(409).setBody("{\"error\":\"Transfer in progress.\"}"));
            server.enqueue(new MockResponse().setBody("{\"deleted\":true}"));
            var client = new ServerClient(server.url("/").toString(), "token");
            var busy = assertThrows(IOException.class, client::deleteAccount);
            assertEquals("Transfer in progress.", busy.getMessage());
            client.deleteAccount();
            for (int attempt = 0; attempt < 2; attempt++) {
                RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(request);
                assertEquals("DELETE", request.getMethod());
                assertEquals("/api/auth/account", request.getPath());
                assertEquals("Bearer token", request.getHeader("Authorization"));
            }
        }
    }

    private static MockWebServer localHttpFixture() {
        assumeTrue("The HTTP fixture uses the debug-only loopback exception.", BuildConfig.DEBUG);
        return new MockWebServer();
    }

    private static RecordedRequest assertRequest(MockWebServer server, String path, String authorization) throws Exception {
        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals(path, request.getPath());
        assertEquals(authorization, request.getHeader("Authorization"));
        return request;
    }

    private static ServerClient client() {
        return new ServerClient("https://example.com", "");
    }

    private Path stickerFile(byte[] bytes) throws IOException {
        return Files.write(temporary.newFile("pack.stickerfiesta").toPath(), bytes);
    }
}
