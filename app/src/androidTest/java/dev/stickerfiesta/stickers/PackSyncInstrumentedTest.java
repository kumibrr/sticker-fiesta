package dev.stickerfiesta.stickers;

import static org.junit.Assert.*;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@RunWith(AndroidJUnit4.class)
public class PackSyncInstrumentedTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final PackStore store = new PackStore(context);

    @Test public void exposesWholePacksAndPublishesUpdatesAtomically() throws Exception {
        String sourceName = "StickerFiestaFixture";
        var original = PackStore.pending(sourceName);
        var stickers = remoteStickers(31);
        var downloads = new AtomicInteger();
        byte[] png = png();
        SyncEngine.Fetcher fetch = sticker -> {
            downloads.incrementAndGet();
            return new TelegramClient.Download(png, "fixture.png");
        };
        store.remove(sourceName);
        try {
            var initial = SyncEngine.publish(context, original, remote(sourceName, stickers), fetch, () -> false);
            assertEquals(31, downloads.get());
            assertEquals(2, initial.packs().size());
            var first = initial.packs().get(0);
            var second = initial.packs().get(1);
            assertEquals(28, first.stickers().size());
            assertEquals(3, second.stickers().size());
            assertEquals("Fixture (1/2)", first.title());
            assertProviderPack(first);
            assertProviderPack(second);

            var unchanged = SyncEngine.publish(context, initial, remote(sourceName, stickers), fetch, () -> false);
            assertEquals(initial.packs(), unchanged.packs());
            assertEquals(31, downloads.get());

            var grown = new ArrayList<>(stickers);
            grown.add(new TelegramClient.RemoteSticker("appended", "appended", "🙂", false));
            var enlarged = SyncEngine.publish(context, unchanged, remote(sourceName, grown), fetch, () -> false);
            assertEquals(first.version(), enlarged.packs().get(0).version());
            assertEquals(28, enlarged.packs().get(0).stickers().size());
            assertEquals(4, enlarged.packs().get(1).stickers().size());
            assertNotEquals(second.version(), enlarged.packs().get(1).version());
            assertEquals(32, downloads.get());

            var reordered = new ArrayList<>(grown);
            Collections.swap(reordered, 0, 1);
            var next = SyncEngine.publish(context, enlarged, remote(sourceName, reordered), fetch, () -> false);
            assertEquals(first.id(), next.packs().get(0).id());
            assertNotEquals(first.version(), next.packs().get(0).version());
            assertEquals(enlarged.packs().get(1).version(), next.packs().get(1).version());
            assertEquals(32, downloads.get());
            assertProviderPack(next.packs().get(0));

            reordered.set(30, new TelegramClient.RemoteSticker("new", "new", "🙂", false));
            assertThrows(IOException.class, () -> SyncEngine.publish(context, next, remote(sourceName, reordered),
                    sticker -> { throw new IOException("fixture network unavailable"); }, () -> false));
            assertEquals(next.packs(), store.find(sourceName).packs());

            var shrunk = SyncEngine.publish(context, next, remote(sourceName, reordered.subList(0, 3)),
                    fetch, () -> false);
            assertEquals(1, shrunk.retiredParts());
            assertEquals(first.id(), shrunk.packs().get(0).id());
            try (Cursor cursor = context.getContentResolver().query(uri("metadata", second.id()),
                    null, null, null, null)) {
                assertEquals(0, cursor.getCount());
            }
        } finally {
            store.remove(sourceName);
        }
    }

    @Test public void overlappingDownloadsPreserveStickerOrder() throws Exception {
        String name = "StickerFiestaParallelFixture";
        byte[] artwork = png();
        var stickers = new ArrayList<TelegramClient.RemoteSticker>();
        for (int i = 0; i < 10; i++) {
            stickers.add(new TelegramClient.RemoteSticker("file-" + i, "sticker-" + i,
                    Integer.toString(i), false));
        }
        var laterDownloads = new CountDownLatch(5);
        store.remove(name);
        try {
            var saved = SyncEngine.publish(context, PackStore.pending(name), remote(name, stickers), sticker -> {
                if (sticker.equals(stickers.get(0))) {
                    try {
                        if (!laterDownloads.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("Downloads did not overlap.");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                } else {
                    laterDownloads.countDown();
                }
                return new TelegramClient.Download(artwork, "fixture.png");
            }, () -> false);
            var expectedOrder = stickers.stream().map(TelegramClient.RemoteSticker::emoji)
                    .collect(java.util.stream.Collectors.toList());
            var actualOrder = saved.originalStickers().stream().map(PackStore.Sticker::emoji)
                    .collect(java.util.stream.Collectors.toList());
            assertEquals(expectedOrder, actualOrder);
        } finally {
            store.remove(name);
        }
    }

    @Test public void twoStickerSetsGetDistinctAssetNamesForMinimumPackSize() throws Exception {
        String name = "StickerFiestaTinyFixture";
        byte[] png = png();
        store.remove(name);
        try {
            var state = SyncEngine.publish(context, PackStore.pending(name), remote(name, remoteStickers(2)),
                    sticker -> new TelegramClient.Download(png, "fixture.png"), () -> false);
            var pack = state.packs().get(0);
            assertEquals(2, store.find(name).stickerCount());
            assertEquals(3, pack.stickers().size());
            assertNotEquals(pack.stickers().get(1).file(), pack.stickers().get(2).file());
            assertProviderPack(pack);
        } finally {
            store.remove(name);
        }
    }

    @Test public void backgroundChecksArePersistedForTrackedSources() throws Exception {
        String name = "StickerFiestaJobFixture";
        SyncEngine.Session previousSession = SyncEngine.session(context);
        try {
            store.write(PackStore.pending(name));
            SyncEngine.saveSession(context, new SyncEngine.Session("https://stickers.example.com", "test-session", "@fixture"));
            SyncJob.schedule(context);
            JobScheduler scheduler = context.getSystemService(JobScheduler.class);
            JobInfo scheduled = scheduler.getAllPendingJobs().stream()
                    .filter(info -> info.getService().getClassName().equals(SyncJob.class.getName()))
                    .findFirst().orElseThrow();
            assertTrue(scheduled.isPeriodic());
            assertTrue(scheduled.isPersisted());
            SyncEngine.saveSession(context, null);
            SyncJob.schedule(context);
            assertNull(scheduler.getPendingJob(scheduled.getId()));
        } finally {
            store.remove(name);
            SyncEngine.saveSession(context, previousSession);
            SyncJob.schedule(context);
        }
    }

    @Test public void changingOrClearingTheServerAddressClearsItsSession() throws Exception {
        SyncEngine.Session previous = SyncEngine.session(context);
        var preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        String previousUrl = preferences.getString("server_url", "");
        var session = new SyncEngine.Session("https://first.example.com", "token", "@fixture");
        try {
            SyncEngine.saveSession(context, session);
            SyncEngine.saveServerUrl(context, " first.example.com/ ");
            assertEquals(session, SyncEngine.session(context));

            SyncEngine.saveServerUrl(context, "https://second.example.com");
            assertNull(SyncEngine.session(context));
            assertFalse(preferences.contains("session_token"));
            assertFalse(preferences.contains("session_display_name"));

            SyncEngine.saveSession(context, session);
            SyncEngine.saveServerUrl(context, "");
            SyncEngine.saveServerUrl(context, "https://second.example.com");
            assertNull(SyncEngine.session(context));
        } finally {
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previous);
        }
    }

    @Test public void failedQueuedSyncKeepsFreshMetadataAndDoesNotRecreateARemovedPack() throws Exception {
        String name = "stickerfiestastalesync";
        byte[] png = png();
        store.remove(name);
        try {
            var queued = PackStore.pending(name);
            var latest = SyncEngine.publish(context, queued, remote(name, remoteStickers(2)),
                    sticker -> new TelegramClient.Download(png, "fixture.png"), () -> false);
            assertThrows(IOException.class, () -> SyncEngine.sync(context, queued, null, () -> false));
            var failed = store.find(name);
            assertEquals(latest.title(), failed.title());
            assertEquals(latest.checkedAt(), failed.checkedAt());
            assertEquals(latest.packs(), failed.packs());
            assertEquals(2, failed.stickerCount());
            assertEquals("Sign in with Telegram in Settings first.", failed.error());

            store.remove(name);
            SyncEngine.sync(context, queued, null, () -> false);
            assertNull(store.find(name));
        } finally {
            store.remove(name);
        }
    }

    @Test public void sharingTheOriginalTelegramLinkRepairsTheIndexOnlyAfterSuccessfulSync() throws Exception {
        String name = "stickerfiestatelegramrecoveryfixture";
        String healthy = "file_" + PackRules.digest("healthy-telegram-recovery-fixture");
        String previousUrl = SyncEngine.lastServerUrl(context);
        var previousSession = SyncEngine.session(context);
        byte[] damaged = new byte[32];
        var index = new File(context.getFilesDir(), "sources/" + name + "/index.json").toPath();
        store.remove(name);
        store.remove(healthy);
        try (MockWebServer server = new MockWebServer()) {
            SyncEngine.saveSession(context, null);
            SyncJob.schedule(context);
            store.write(PackStore.pending(name));
            byte[] artwork = png();
            SyncEngine.publish(context, PackStore.pending(healthy), remote(healthy, remoteStickers(3)),
                    sticker -> new TelegramClient.Download(artwork, "fixture.png"), () -> false);
            Files.write(index, damaged);
            SyncEngine.saveSession(context, new SyncEngine.Session(server.url("/").toString(), "fixture", "Tester"));

            var rows = new JSONArray();
            for (int i = 0; i < 31; i++) {
                rows.put(new JSONObject().put("file_id", "file-" + i).put("file_unique_id", "sticker-" + i)
                        .put("emoji", i % 2 == 0 ? "🔴" : "🟢"));
            }
            String fixture = new JSONObject().put("title", "Recovered pack").put("stickers", rows).toString();
            var attempts = new AtomicInteger();
            var firstStickerDownloads = new AtomicInteger();
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path.equals("/api/telegram/sticker-set/" + name)) {
                        attempts.incrementAndGet();
                        return new MockResponse().setBody(fixture);
                    }
                    if (path.equals("/api/telegram/file?file_id=file-0")) {
                        firstStickerDownloads.incrementAndGet();
                    }
                    if (attempts.get() == 1 && path.equals("/api/telegram/file?file_id=file-1")) {
                        return new MockResponse().setResponseCode(503)
                                .setBody("{\"error\":\"Fixture download interrupted.\"}");
                    }
                    return new MockResponse().setBody(new okio.Buffer().write(artwork));
                }
            });

            var intent = new Intent(Intent.ACTION_SEND).setClass(context, MainActivity.class).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "https://t.me/addstickers/" + name);
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(intent)) {
                withText(scenario, "Fixture download interrupted.", view -> {});
                assertArrayEquals(damaged, Files.readAllBytes(index));
                assertTrue(store.snapshot().hasUnreadablePacks());
                assertNotNull(store.find(healthy));
            }
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(intent)) {
                withText(scenario, "Sticker pack is ready.", view -> {});
                assertEquals(2, attempts.get());
                assertEquals("The retry should reuse the first converted sticker.", 1, firstStickerDownloads.get());
                var restored = store.find(name);
                assertNotNull(restored);
                assertEquals("Recovered pack", restored.title());
                assertEquals(31, restored.stickerCount());
                assertEquals(2, restored.packs().size());
                assertEquals(28, restored.packs().get(0).stickers().size());
                assertEquals(3, restored.packs().get(1).stickers().size());
                var originals = restored.originalStickers();
                for (int i = 0; i < 31; i++) {
                    assertEquals(i % 2 == 0 ? "🔴" : "🟢", originals.get(i).emoji());
                }
                assertNotNull(store.find(healthy));
                assertFalse(store.snapshot().hasUnreadablePacks());
            }
        } finally {
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previousSession);
            store.remove(name);
            store.remove(healthy);
            SyncJob.schedule(context);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void reportsChangedAndUnchangedTelegramSyncs() throws Exception {
        String name = "stickerfiestasynclabelfixture";
        String previousUrl = SyncEngine.lastServerUrl(context);
        var previousSession = SyncEngine.session(context);
        byte[] artwork = png();
        store.remove(name);
        try (MockWebServer server = new MockWebServer()) {
            String fixture = """
                    {"title":"%s","stickers":[
                      {"file_id":"file-0","file_unique_id":"sticker-0","emoji":"🙂"},
                      {"file_id":"file-1","file_unique_id":"sticker-1","emoji":"🎟️"}
                    ]}
                    """;
            String revised = String.format(fixture, "Fixture Revised");
            server.enqueue(new MockResponse().setBody(revised));
            server.enqueue(new MockResponse().setBody(new okio.Buffer().write(artwork)));
            server.enqueue(new MockResponse().setBody(revised));
            server.enqueue(new MockResponse().setBody("{\"items\":[]}"));
            server.enqueue(new MockResponse().setBody(String.format(fixture, "Fixture Final")));
            SyncEngine.saveSession(context, null);
            SyncJob.schedule(context);
            var initial = SyncEngine.publish(context, PackStore.pending(name), remote(name, remoteStickers(1)),
                    sticker -> new TelegramClient.Download(artwork, "fixture.png"), () -> false);
            try (var scenario = ActivityScenario.launch(MainActivity.class)) {
                SyncEngine.saveSession(context, new SyncEngine.Session(server.url("/").toString(), "fixture", "Tester"));
                SyncEngine.notifyChange(context);
                openFixture(scenario, "Fixture");
                click(scenario, "Sync now");
                withText(scenario, "Fixture Revised", view -> {});
                var updated = store.find(name);
                assertEquals(2, updated.stickerCount());
                assertNotEquals(initial.packs().get(0).version(), updated.packs().get(0).version());
                withText(scenario, "Updated Fixture Revised.", view -> {});

                openFixture(scenario, "Fixture Revised");
                click(scenario, "Sync now");
                withText(scenario, "Fixture Revised is up to date.", view -> {});
                assertEquals(updated.packs(), store.find(name).packs());

                click(scenario, "Sync all");
                withText(scenario, "Updated 1 pack.", view -> {});
                assertEquals("Fixture Final", store.find(name).title());
                assertEquals(5, server.getRequestCount());
            }
        } finally {
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previousSession);
            store.remove(name);
            SyncJob.schedule(context);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void sourceChoiceOpensWhatsAppAndTelegramExportsRemainSeparate() throws Exception {
        String name = "stickerfiestaproviderfixture";
        String previousUrl = SyncEngine.lastServerUrl(context);
        var previousSession = SyncEngine.session(context);
        byte[] png = png();
        store.remove(name);
        try (MockWebServer server = new MockWebServer()) {
            String catalog = """
                    {"receivers":[
                      {"id":"telegram","label":"Telegram Create","category":"publish"},
                      {"id":"telegram-update","label":"Telegram Update","category":"publish"},
                      {"id":"signal","label":"Signal (Creator ZIP)","category":"download"},
                      {"id":"whatsapp","label":"WhatsApp archive","category":"whatsapp"}
                    ]}
                    """;
            server.enqueue(new MockResponse().setBody(catalog));
            server.enqueue(new MockResponse().setBody(catalog));
            String serverUrl = server.url("/").toString();
            SyncEngine.saveServerUrl(context, "");
            SyncEngine.publish(context, PackStore.pending(name), remote(name, remoteStickers(1)),
                    sticker -> new TelegramClient.Download(png, "fixture.png"), () -> false);
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
                withText(scenario, "Add pack", view -> {});
                openLinkMenu(scenario);
                withText(scenario, "Choose a source", view -> {});
                withText(scenario, "Telegram", view -> {});
                withText(scenario, "Discord", view -> {});
                click(scenario, "WhatsApp");
                withText(scenario, "Get from WhatsApp", view -> {});
                withText(scenario, "Pick file", view -> {});
            }
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
                openLibrarySendMenu(scenario);
                withText(scenario, "Add to WhatsApp", view -> {});
                click(scenario, "Publish to a provider");
                withText(scenario, "Sticker Fiesta server", view -> {});
                click(scenario, "Cancel");

                openLibrarySendMenu(scenario);
                click(scenario, "Export a file");
                withText(scenario, "Save Sticker Fiesta backup", view -> {});
                click(scenario, "Set up server for conversion");
                withText(scenario, "Save", view -> {
                    EditText field = findEditText(view.getRootView());
                    assertNotNull(field);
                    field.setText(serverUrl);
                });
                click(scenario, "Save");
                withText(scenario, "Signal Desktop (ZIP)", view -> {});
                withText(scenario, "WhatsApp (.wastickers)", view -> {});
                click(scenario, "Cancel");

                openLibrarySendMenu(scenario);
                click(scenario, "Publish to a provider");
                withText(scenario, "Telegram (Create set)", view -> {});
                withText(scenario, "Telegram (Update set)", view -> {});
                for (int step = 0; step < 2; step++) {
                    RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
                    assertNotNull(request);
                    assertEquals("/api/providers", request.getPath());
                    assertEquals("GET", request.getMethod());
                }
            }
        } finally {
            store.remove(name);
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previousSession);
            SyncJob.schedule(context);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void importPickerUsesServerCatalogAndKeepsDedicatedWhatsAppImport() throws Exception {
        String previousUrl = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("server_url", "");
        String catalog = """
                {"sources":[
                  {"id":"slack","label":"Slack Workspace Emoji","configured":false},
                  {"id":"telegram","label":"Telegram","configured":false},
                  {"id":"fixture-source","label":"Fixture source","hint":"Pack ID","configured":true},
                  {"id":"whatsapp","label":"WhatsApp Public Pack","configured":false}
                ],"receivers":[]}
                """;
        try (MockWebServer server = new MockWebServer()) {
            for (int attempt = 0; attempt < 3; attempt++) server.enqueue(new MockResponse().setBody(catalog));
            server.enqueue(new MockResponse().setResponseCode(404));
            SyncEngine.saveServerUrl(context, server.url("/").toString());
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
                openLinkMenu(scenario);
                withText(scenario, "Fixture source", view -> {});
                withText(scenario, "Telegram · Setup required", view -> {});
                click(scenario, "Slack · Setup required");
                withText(scenario, "Ask your Sticker Fiesta server operator to configure Slack before importing.", view -> {});
                click(scenario, "OK");

                openLinkMenu(scenario);
                click(scenario, "Fixture source");
                withText(scenario, "Get from Fixture source", view -> {});
                click(scenario, "Cancel");

                openLinkMenu(scenario);
                click(scenario, "WhatsApp");
                withText(scenario, "Pick file", view -> {});
                click(scenario, "Cancel");

                openLinkMenu(scenario);
                click(scenario, "Signal");
                withText(scenario, "Get from Signal", view -> {});
                assertEquals(4, server.getRequestCount());
                for (int attempt = 0; attempt < 4; attempt++) {
                    RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
                    assertNotNull(request);
                    assertEquals("GET", request.getMethod());
                    assertEquals("/api/providers", request.getPath());
                }
            }
        } finally {
            SyncEngine.saveServerUrl(context, previousUrl);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void keepsAnInFlightWhatsAppCatalogResultThroughActivityRecreation() throws Exception {
        String previousUrl = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("server_url", "");
        var previousSession = SyncEngine.session(context);
        var releaseDownload = new CountDownLatch(1);
        SyncEngine.saveServerUrl(context, "");
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            openLinkMenu(scenario);
            click(scenario, "WhatsApp");
            withText(scenario, "Get pack", view -> {
                EditText field = findEditText(view.getRootView());
                assertNotNull(field);
                field.setText("https://example.test/stickerpack/InvalidProvider");
            });
            SyncEngine.QUEUE.execute(() -> {
                try {
                    releaseDownload.await();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            });
            click(scenario, "Get pack");
            withText(scenario, "Fetching WhatsApp sticker pack…", view -> {});
            scenario.recreate();
            withText(scenario, "Fetching WhatsApp sticker pack…", view -> {});
            withText(scenario, "Add pack", view -> assertFalse(view.isEnabled()));

            releaseDownload.countDown();
            withText(scenario, "Enter a WhatsApp https://wa.me/stickerpack/ link.", view -> {});
            withText(scenario, "Add pack", view -> assertTrue(view.isEnabled()));
        } finally {
            releaseDownload.countDown();
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previousSession);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void publishingOffersOpenForLinksAndDisplaysPlainResults() throws Exception {
        String name = "stickerfiestapublishfixture";
        String previousUrl = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("server_url", "");
        String link = "https://discord.com/channels/42";
        byte[] artwork = png();
        store.remove(name);
        try (MockWebServer server = new MockWebServer()) {
            String catalog = """
                    {"receivers":[
                      {"id":"discord","label":"Discord (Publish to Server)","category":"publish","configured":true},
                      {"id":"slack-api","label":"Slack Enterprise","category":"publish","configured":false},
                      {"id":"matrix","label":"Matrix","category":"publish","configured":true},
                      {"id":"fixture-publisher","label":"Fixture Publisher","category":"publish","configured":true},
                      {"id":"fixture-export","label":"Fixture Export","category":"download"},
                      {"id":"future-format","label":"Future Format","category":"download","configured":false}
                    ]}
                    """;
            server.enqueue(new MockResponse().setBody(catalog));
            server.enqueue(new MockResponse().setBody(catalog));
            server.enqueue(new MockResponse().setBody("{\"publish_result\":\"" + link + "\"}"));
            server.enqueue(new MockResponse().setBody(catalog));
            server.enqueue(new MockResponse().setBody("""
                    {"publish_result":"$matrix-event","bundle_url":"/exports/matrix.zip"}
                    """));
            server.enqueue(new MockResponse().setBody(catalog));
            server.enqueue(new MockResponse().setBody(catalog));
            server.enqueue(new MockResponse().setBody("""
                    {"sticker_count":1,"files":[{"url":"/exports/fixture.zip","download_name":"fixture.zip"}]}
                    """));
            server.enqueue(new MockResponse().setResponseCode(404));
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(new MockResponse().setBody(catalog));
            server.enqueue(new MockResponse().setResponseCode(422)
                    .setBody("{\"error\":\"The server could not convert this fixture.\"}"));
            SyncEngine.saveServerUrl(context, server.url("/").toString());
            SyncEngine.publish(context, PackStore.pending(name), remote(name, remoteStickers(31)),
                    sticker -> new TelegramClient.Download(artwork, "fixture.png"), () -> false);
            int previousExports = stagedExportCount();
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
                openLibrarySendMenu(scenario);
                click(scenario, "Publish to a provider");
                withText(scenario, "Fixture Publisher", view -> {});
                click(scenario, "Slack Enterprise · Setup required");
                withText(scenario, "Ask your Sticker Fiesta server operator to configure Slack Enterprise before publishing.", view -> {});
                click(scenario, "OK");
                RecordedRequest setup = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(setup);
                assertEquals("/api/providers", setup.getPath());
                assertEquals("GET", setup.getMethod());
                assertEquals(1, server.getRequestCount());
                publishTo(scenario, "Discord", "42");
                withText(scenario, "Open in Discord", view -> assertTrue(view.isEnabled()));
                click(scenario, "Close");
                RecordedRequest availability = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(availability);
                assertEquals("/api/providers", availability.getPath());
                RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(request);
                assertEquals("/api/upload?filename=pack.stickerfiesta&receiver=discord&target=42&title=Fixture",
                        request.getPath());
                assertEquals(Long.toString(request.getBodySize()), request.getHeader("Content-Length"));
                assertEquals(31, new JSONObject(request.getBody().readUtf8()).getJSONArray("stickers").length());
                assertEquals(previousExports, stagedExportCount());
                publishTo(scenario, "Matrix", "!room:example.test");
                RecordedRequest matrixCatalog = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(matrixCatalog);
                assertEquals("/api/providers", matrixCatalog.getPath());
                RecordedRequest matrix = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(matrix);
                assertTrue(matrix.getPath().contains("receiver=matrix"));
                withText(scenario, "Response from Matrix", view -> {});
                withText(scenario, "$matrix-event", view -> assertTrue(((TextView) view).isTextSelectable()));
                withText(scenario, "Copy report", view -> assertTrue(view.isEnabled()));
                withText(scenario, "Download export", view -> assertTrue(view.isEnabled()));
                click(scenario, "Close");
                openLibrarySendMenu(scenario);
                click(scenario, "Export a file");
                click(scenario, "Convert for another app");
                click(scenario, "Future Format · Setup required");
                withText(scenario, "Ask your Sticker Fiesta server operator to configure Future Format before converting files.", view -> {});
                click(scenario, "OK");
                openLibrarySendMenu(scenario);
                click(scenario, "Export a file");
                click(scenario, "Convert for another app");
                click(scenario, "Fixture Export");
                withText(scenario, "Export ready", view -> {});
                withText(scenario, "fixture.zip\n1 sticker", view -> {});
                withText(scenario, "Download", view -> assertTrue(view.isEnabled()));
                click(scenario, "Close");
                publishTo(scenario, "Discord", "42");
                withText(scenario, "Check publishing status", view -> {});
                withText(scenario, "Publishing could not be confirmed. Check the destination before trying again.",
                        view -> assertEquals(previousExports, stagedExportCount()));
                assertEquals(10, server.getRequestCount());
                for (int step = 0; step < 2; step++) {
                    RecordedRequest conversionCatalog = server.takeRequest(5, TimeUnit.SECONDS);
                    assertNotNull(conversionCatalog);
                    assertEquals("/api/providers", conversionCatalog.getPath());
                    assertEquals("GET", conversionCatalog.getMethod());
                }
                RecordedRequest conversion = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(conversion);
                assertEquals("/api/upload?filename=pack.stickerfiesta&receiver=fixture-export&title=Fixture",
                        conversion.getPath());
                click(scenario, "Close");
                openLibrarySendMenu(scenario);
                click(scenario, "Export a file");
                click(scenario, "Convert for another app");
                click(scenario, "Fixture Export");
                withText(scenario, "Could not export pack", view -> {});
                withText(scenario, "The server could not convert this fixture.",
                        view -> assertEquals(previousExports, stagedExportCount()));
                click(scenario, "Close");
                openFixture(scenario, "Fixture");
                withText(scenario, "Export a file", view -> assertTrue(view.isEnabled()));
                assertEquals(12, server.getRequestCount());
            }
        } finally {
            SyncEngine.saveServerUrl(context, previousUrl);
            store.remove(name);
        }
    }

    private int stagedExportCount() {
        String[] exports = context.getCacheDir().list((directory, name) -> name.startsWith("pack-export-"));
        assertNotNull(exports);
        return exports.length;
    }

    @Test public void keepsReviewPendingWhenAChangedWhatsAppPartIsOpenedAgain() throws Exception {
        String source = "whatsappreviewfixture";
        String client = "com.whatsapp";
        String otherClient = "com.whatsapp.w4b";
        var resume = new WhatsAppResumeStore(context);
        resume.clear(source);
        try {
            var oldPart = new PackStore.Pack("part-1", "Fixture (1/2)", "old", false, "tray.png", List.of());
            var updatedPart = new PackStore.Pack(oldPart.id(), oldPart.title(), "new", false, "tray.png", List.of());
            var secondPart = new PackStore.Pack("part-2", "Fixture (2/2)", "same", false, "tray.png", List.of());
            String original = WhatsAppInstallStatus.revision(List.of(oldPart, secondPart));
            String updated = WhatsAppInstallStatus.revision(List.of(updatedPart, secondPart));
            var installedIds = List.of(
                    new WhatsAppInstallStatus.Part(updatedPart, WhatsAppInstallStatus.ADDED),
                    new WhatsAppInstallStatus.Part(secondPart, WhatsAppInstallStatus.ADDED));

            var firstAttempt = resume.remember(source, client, original);
            resume.remember(source, client, updated);
            resume.restore(firstAttempt);

            String remembered = new WhatsAppResumeStore(context).revisionFor(source, client);
            assertEquals(WhatsAppInstallStatus.ReturnState.REVIEW_UPDATE,
                    WhatsAppInstallStatus.returningState(installedIds, remembered));
            assertEquals(original, remembered);

            var switched = resume.remember(source, otherClient, updated);
            assertEquals(updated, resume.revisionFor(source, otherClient));
            resume.restore(switched);
            assertEquals(original, resume.revisionFor(source, client));

            resume.clear(source, client);
            resume.remember(source, client, updated);
            assertEquals(updated, resume.revisionFor(source, client));
        } finally {
            resume.clear(source);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void showsTheRememberedWhatsAppTransferOnARelaunchedLibrary() throws Exception {
        String source = "whatsappresumepack";
        var resume = new WhatsAppResumeStore(context);
        store.remove(source);
        resume.clear(source);
        try {
            byte[] artwork = png();
            var published = SyncEngine.publish(context, PackStore.pending(source), remote(source, remoteStickers(31)),
                    sticker -> new TelegramClient.Download(artwork, "fixture.png"), () -> false);
            resume.remember(source, "com.whatsapp.w4b", WhatsAppInstallStatus.revision(published.packs()));
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
                withText(scenario, "Resume WhatsApp import", view -> assertTrue(view.isEnabled()));
                scenario.recreate();
                withText(scenario, "Resume WhatsApp import", view -> assertTrue(view.isEnabled()));

                var shortened = SyncEngine.publish(context, published, remote(source, remoteStickers(12)),
                        sticker -> new TelegramClient.Download(artwork, "fixture.png"), () -> false);
                assertEquals(1, shortened.packs().size());
                assertEquals(1, shortened.retiredParts());
                scenario.recreate();
                withText(scenario, "Resume WhatsApp import", view -> assertTrue(view.isEnabled()));
                assertEquals("com.whatsapp.w4b", resume.clientFor(source));
            }
        } finally {
            resume.clear(source);
            store.remove(source);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void offersWhatsAppArchivePartsAndTheCombinedZipWithoutRepeatingTheConversion() throws Exception {
        String source = "stickerfiestamultipartdownloads";
        String previousUrl = SyncEngine.lastServerUrl(context);
        var previousSession = SyncEngine.session(context);
        var destination = new AtomicReference<Uri>();
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        var downloads = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                if (!Intent.ACTION_VIEW.equals(intent.getAction())) return null;
                destination.set(intent.getData());
                return new Instrumentation.ActivityResult(Activity.RESULT_OK, null);
            }
        };
        instrumentation.addMonitor(downloads);
        store.remove(source);
        try (MockWebServer server = new MockWebServer()) {
            String catalog = """
                    {"receivers":[{"id":"whatsapp","label":"WhatsApp archive","category":"whatsapp"}]}
                    """;
            server.enqueue(new MockResponse().setBody(catalog));
            server.enqueue(new MockResponse().setBody("""
                    {"bundle_url":"/api/exports/abc/bundle.zip","sticker_count":31,"receiver":"whatsapp","part_count":2,
                     "part_ranges":[{"first":1,"last":28},{"first":29,"last":31}],
                     "handoff":"Open the ZIP in Sticker Fiesta to restore the whole collection.","files":[
                      {"url":"/api/exports/abc/file/pack-01.wastickers","download_name":"Tickets Part 1.wastickers","part_number":1,"sticker_count":28},
                      {"url":"/api/exports/abc/file/pack-02.wastickers","download_name":"Tickets Part 2.wastickers","part_number":2,"sticker_count":3}
                    ]}
                    """));
            server.enqueue(new MockResponse().setBody(catalog));
            server.enqueue(new MockResponse().setBody("""
                    {"bundle_url":"/api/exports/abc/bundle.zip","sticker_count":31,"receiver":"whatsapp","part_count":2,
                     "part_ranges":[{"first":1,"last":28},{"first":29,"last":31}],
                     "missing_file_count":1,"handoff":"Open the archives in Sticker Maker.","files":[
                      {"url":"/api/exports/abc/file/pack-02.wastickers","download_name":"Tickets Part 2.wastickers","part_number":2,"sticker_count":3}
                    ]}
                    """));
            SyncEngine.saveServerUrl(context, server.url("/").toString());
            byte[] artwork = png();
            SyncEngine.publish(context, PackStore.pending(source), remote(source, remoteStickers(31)),
                    sticker -> new TelegramClient.Download(artwork, "fixture.png"), () -> false);
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
                openLibrarySendMenu(scenario);
                click(scenario, "Export a file");
                click(scenario, "Convert for another app");
                click(scenario, "WhatsApp (.wastickers)");
                withText(scenario, "2 parts\n31 stickers\n\nOpen the ZIP in Sticker Fiesta to restore the whole collection.", view -> {});
                click(scenario, "Download all (ZIP)");
                assertEquals("/api/exports/abc/bundle.zip", destination.get().getPath());
                click(scenario, "Individual parts");
                withText(scenario, "Part 1 · Stickers 1–28", view -> {});
                click(scenario, "Part 2 · Stickers 29–31");
                assertEquals("/api/exports/abc/file/pack-02.wastickers", destination.get().getPath());
                assertEquals(2, server.getRequestCount());

                openLibrarySendMenu(scenario);
                click(scenario, "Export a file");
                click(scenario, "Convert for another app");
                click(scenario, "WhatsApp (.wastickers)");
                withText(scenario, "Available downloads", view -> {});
                withText(scenario, "Part 2 · Stickers 29–31\n\n1 of 2 parts are available.\n\nOpen the archives in Sticker Maker.", view -> {});
                click(scenario, "Download Part 2");
                assertEquals("/api/exports/abc/file/pack-02.wastickers", destination.get().getPath());
                assertEquals(4, server.getRequestCount());
            }
        } finally {
            instrumentation.removeMonitor(downloads);
            store.remove(source);
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previousSession);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void savesAWholeStickerFiestaFileWithoutAServer() throws Exception {
        String source = "stickerfiestabackupfixture";
        String backup = "file_" + PackRules.digest("export", source, "Fixture");
        var previousSession = SyncEngine.session(context);
        String previousUrl = SyncEngine.lastServerUrl(context);
        var resolver = context.getContentResolver();
        var values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, "sticker-backup-fixture.stickerfiesta");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
        Uri file = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        assertNotNull(file);
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        var picker = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                if (!Intent.ACTION_CREATE_DOCUMENT.equals(intent.getAction())) return null;
                assertEquals("application/vnd.stickerfiesta.pack+json", intent.getType());
                assertEquals("Fixture.stickerfiesta", intent.getStringExtra(Intent.EXTRA_TITLE));
                return new Instrumentation.ActivityResult(Activity.RESULT_OK, new Intent().setData(file));
            }
        };
        instrumentation.addMonitor(picker);
        store.remove(source);
        store.remove(backup);
        try {
            SyncEngine.saveServerUrl(context, "");
            byte[] artwork = png();
            SyncEngine.publish(context, PackStore.pending(source), remote(source, remoteStickers(31)),
                    sticker -> new TelegramClient.Download(artwork, "fixture.png"), () -> false);
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
                openLibrarySendMenu(scenario);
                click(scenario, "Export a file");
                click(scenario, "Save Sticker Fiesta backup");
                withText(scenario, "Saved \"Fixture\".", view -> {});
            }
            try (var input = resolver.openInputStream(file)) {
                assertNotNull(input);
                var restored = PackFile.importPack(context, input);
                assertEquals(backup, restored.name());
                assertEquals(31, restored.stickerCount());
                assertEquals(28, restored.packs().get(0).stickers().size());
                assertEquals(3, restored.packs().get(1).stickers().size());
                assertNotNull(store.find(source));
            }
        } finally {
            instrumentation.removeMonitor(picker);
            resolver.delete(file, null, null);
            store.remove(source);
            store.remove(backup);
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previousSession);
        }
    }

    private static void publishTo(ActivityScenario<MainActivity> scenario, String provider, String target) {
        openLibrarySendMenu(scenario);
        click(scenario, "Publish to a provider");
        click(scenario, provider);
        withText(scenario, "Publish", view -> {
            EditText field = findEditText(view.getRootView());
            assertNotNull(field);
            field.setText(target);
        });
        click(scenario, "Publish");
    }

    private static EditText findEditText(View view) {
        if (view instanceof EditText editText) return editText;
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                EditText found = findEditText(group.getChildAt(index));
                if (found != null) return found;
            }
        }
        return null;
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void telegramSignInStopsPollingWhenTheDeadlinePassesAfterNetworkErrors() throws Exception {
        SyncEngine.Session previous = SyncEngine.session(context);
        String previousUrl = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("server_url", "");
        var polls = new AtomicInteger();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    if ("/api/auth/telegram/start".equals(request.getPath())) {
                        return new MockResponse().setBody(loginChallenge(System.currentTimeMillis() / 1000L + 4));
                    }
                    if (request.getPath().startsWith("/api/auth/telegram/poll?")) polls.incrementAndGet();
                    return new MockResponse().setResponseCode(503);
                }
            });
            SyncEngine.saveSession(context, null);
            SyncEngine.saveServerUrl(context, server.url("/").toString());
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
                openLinkMenu(scenario);
                click(scenario, "Telegram");
                click(scenario, "Connect with Telegram");
                withText(scenario, "Sign-in expired. Open Add from a link to reconnect Telegram.", view -> {});
                assertTrue(polls.get() > 0);
                assertNull(SyncEngine.session(context));
            }
        } finally {
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previous);
            SyncJob.schedule(context);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void asksBeforeUploadingEachSharedFileAndSkipsCancelledFiles() throws Exception {
        SyncEngine.Session previous = SyncEngine.session(context);
        String previousUrl = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("server_url", "");
        var files = new ArrayList<Uri>();
        var resolver = context.getContentResolver();
        byte[] artwork = png();
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(400).setBody("{\"error\":\"Fixture response\"}"));
            SyncEngine.saveServerUrl(context, server.url("/").toString());
            for (String filename : List.of("cancel-conversion.png", "approve-conversion.png")) {
                var values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
                Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                assertNotNull(uri);
                files.add(uri);
                try (var output = resolver.openOutputStream(uri)) {
                    output.write(artwork);
                }
            }
            var intent = new Intent(Intent.ACTION_SEND_MULTIPLE).setClass(context, MainActivity.class)
                    .setType("application/octet-stream").putParcelableArrayListExtra(Intent.EXTRA_STREAM, files);
            String destination = server.url("/").toString().replaceFirst("/$", "");
            String size = android.text.format.Formatter.formatShortFileSize(context, artwork.length);
            int previousSnapshots = selectedFileSnapshots();
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(intent)) {
                withText(scenario, "Upload file for conversion?", title -> assertEquals(0, server.getRequestCount()));
                withText(scenario, "cancel-conversion.png (" + size + ")\n\nThe full file will be sent to "
                        + destination + ".", message -> assertEquals(previousSnapshots + 1, selectedFileSnapshots()));
                click(scenario, "Cancel");
                withText(scenario, "Upload file for conversion?", title -> assertEquals(0, server.getRequestCount()));
                withText(scenario, "approve-conversion.png (" + size + ")\n\nThe full file will be sent to "
                        + destination + ".", message -> assertEquals(previousSnapshots + 1, selectedFileSnapshots()));
                click(scenario, "Upload and import");
                RecordedRequest sent = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(sent);
                assertEquals("/api/upload", sent.getRequestUrl().encodedPath());
                assertTrue(sent.getRequestUrl().queryParameter("filename").startsWith("approve-conversion"));
                assertArrayEquals(artwork, sent.getBody().readByteArray());
                assertEquals(1, server.getRequestCount());
                withText(scenario, "Imported 0 of 2 files. 1 canceled. 1 failed.\napprove-conversion.png: Fixture response",
                        message -> assertEquals(previousSnapshots, selectedFileSnapshots()));
            }
            var pending = new Intent(Intent.ACTION_SEND).setClass(context, MainActivity.class)
                    .setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, files.get(0));
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(pending)) {
                withText(scenario, "Upload file for conversion?", title ->
                        assertEquals(previousSnapshots + 1, selectedFileSnapshots()));
            }
            assertEquals(previousSnapshots, selectedFileSnapshots());
            assertEquals(1, server.getRequestCount());
        } finally {
            for (Uri uri : files) resolver.delete(uri, null, null);
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previous);
            SyncJob.schedule(context);
        }
    }

    private int selectedFileSnapshots() {
        String[] files = context.getCacheDir().list((directory, name) -> name.startsWith("selected-pack-"));
        assertNotNull(files);
        return files.length;
    }

    private static String loginChallenge(long expiresAt) {
        return "{\"nonce\":\"fixture\",\"bot_username\":\"fixture_bot\","
                + "\"bot_url\":\"audit-test-unhandled://bot\",\"expires_at\":" + expiresAt + "}";
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void preservesSharedLinkAndFileOrderDuringAnUploadDecision() throws Exception {
        var previousSession = SyncEngine.session(context);
        String previousUrl = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("server_url", "");
        var files = new ArrayList<Uri>();
        var resolver = context.getContentResolver();
        byte[] artwork = png();
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(400).setBody("{\"error\":\"Link fixture\"}"));
            server.enqueue(new MockResponse().setResponseCode(400).setBody("{\"error\":\"File fixture\"}"));
            SyncEngine.saveServerUrl(context, server.url("/").toString());
            for (String filename : List.of("first-share.png", "last-share.png")) {
                var values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
                Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                assertNotNull(uri);
                files.add(uri);
                try (var output = resolver.openOutputStream(uri)) {
                    output.write(artwork);
                }
            }
            String link = "https://signal.art/addstickers/#pack_id=fixture&pack_key=fixture";
            var first = new Intent(Intent.ACTION_SEND).setClass(context, MainActivity.class)
                    .setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, files.get(0));
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(first)) {
                withText(scenario, "Upload file for conversion?", title -> assertEquals(0, server.getRequestCount()));
                scenario.onActivity(activity -> activity.startActivity(
                        new Intent(Intent.ACTION_SEND).setClass(activity, MainActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, link)));
                InstrumentationRegistry.getInstrumentation().waitForIdleSync();
                scenario.onActivity(activity -> activity.startActivity(
                        new Intent(Intent.ACTION_SEND).setClass(activity, MainActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).setType("application/octet-stream")
                                .putExtra(Intent.EXTRA_STREAM, files.get(1))));
                InstrumentationRegistry.getInstrumentation().waitForIdleSync();
                assertEquals(0, server.getRequestCount());
                click(scenario, "Cancel");
                RecordedRequest conversion = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull("The shared link should reach the server.", conversion);
                assertEquals("/api/convert", conversion.getPath());
                var data = new JSONObject(conversion.getBody().readUtf8());
                assertEquals("signal", data.getString("source"));
                assertEquals(link, data.getString("reference"));

                withText(scenario, "Upload file for conversion?", title -> assertEquals(1, server.getRequestCount()));
                click(scenario, "Upload and import");
                RecordedRequest upload = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(upload);
                assertEquals("/api/upload", upload.getRequestUrl().encodedPath());
                assertTrue(upload.getRequestUrl().queryParameter("filename").startsWith("last-share"));
                assertArrayEquals(artwork, upload.getBody().readByteArray());
            }
        } finally {
            for (Uri uri : files) resolver.delete(uri, null, null);
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previousSession);
            SyncJob.schedule(context);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void resumesSharedImportAfterTelegramSignInAndItsFollowUpDialog() throws Exception {
        var previousSession = SyncEngine.session(context);
        String previousUrl = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("server_url", "");
        var approve = new CountDownLatch(1);
        var converted = new CountDownLatch(1);
        var headers = new AtomicReference<String>();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if ("/api/auth/telegram/start".equals(request.getPath())) {
                        return new MockResponse().setBody(loginChallenge(System.currentTimeMillis() / 1000L + 60));
                    }
                    if (request.getPath().startsWith("/api/auth/telegram/poll?")) {
                        if (!approve.await(25, TimeUnit.SECONDS)) return new MockResponse().setResponseCode(503);
                        return new MockResponse().setBody("{\"status\":\"approved\",\"session_token\":\"test-session\","
                                + "\"user\":{\"id\":42,\"name\":\"Test User\"}}");
                    }
                    if ("/api/convert".equals(request.getPath())) {
                        headers.set(request.getHeader("Authorization"));
                        converted.countDown();
                    }
                    return new MockResponse().setResponseCode(400).setBody("{\"error\":\"Fixture response\"}");
                }
            });
            SyncEngine.saveSession(context, null);
            SyncEngine.saveServerUrl(context, server.url("/").toString());
            var launch = new Intent(Intent.ACTION_SEND).setClass(context, MainActivity.class).setType("text/plain");
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(launch)) {
                openLinkMenu(scenario);
                click(scenario, "Telegram");
                click(scenario, "Connect with Telegram");
                withText(scenario, "Finish in Telegram", title -> {});
                click(scenario, "Open Telegram again");
                withText(scenario, "Finish in Telegram", title -> {});
                scenario.onActivity(activity -> activity.startActivity(
                        new Intent(Intent.ACTION_SEND).setClass(activity, MainActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, "https://signal.art/addstickers/#pack_id=fixture")));
                withText(scenario, "Pack import queued.", status -> {});
                assertEquals(1, converted.getCount());
                approve.countDown();
                withText(scenario, "Get from Telegram", title -> {});
                assertEquals(1, converted.getCount());
                click(scenario, "Cancel");
                assertTrue("Queued link should resume once the form closes.", converted.await(5, TimeUnit.SECONDS));
                assertEquals("Bearer test-session", headers.get());
            } finally {
                approve.countDown();
            }
        } finally {
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previousSession);
            SyncJob.schedule(context);
        }
    }

    private static void openLinkMenu(ActivityScenario<MainActivity> scenario) {
        click(scenario, "Add pack");
        click(scenario, "Add from a link");
    }

    private static void openFixture(ActivityScenario<MainActivity> scenario, String title) {
        withText(scenario, title, view -> assertTrue(((View) view.getParent()).performClick()));
    }

    private static void openLibrarySendMenu(ActivityScenario<MainActivity> scenario) {
        withText(scenario, "Fixture", view -> assertTrue(((View) view.getParent()).performLongClick()));
    }

    private static void click(ActivityScenario<MainActivity> scenario, String text) {
        withText(scenario, text, view -> {
            if (view.getParent() instanceof AdapterView<?> list) {
                int position = list.getPositionForView(view);
                assertTrue(list.performItemClick(view, position, list.getItemIdAtPosition(position)));
            } else {
                assertTrue(view.performClick());
            }
        });
    }

    private static void withText(ActivityScenario<MainActivity> scenario, String text, Consumer<View> action) {
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        boolean[] found = {false};
        while (!found[0]) {
            scenario.onActivity(activity -> {
                var windows = WindowInspector.getGlobalWindowViews();
                for (int index = windows.size() - 1; index >= 0; index--) {
                    View view = findText(windows.get(index), text);
                    if (view != null) {
                        action.accept(view);
                        found[0] = true;
                        return;
                    }
                }
            });
            if (found[0]) return;
            assertTrue("Timed out waiting for " + text, SystemClock.elapsedRealtime() < deadline);
            SystemClock.sleep(50);
        }
    }

    private static View findText(View view, String text) {
        if (!view.isShown()) return null;
        if (text.contentEquals(String.valueOf(view.getContentDescription()))) return view;
        if (view instanceof TextView label && text.contentEquals(label.getText())) return view;
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                View found = findText(group.getChildAt(index), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    @Test public void interruptedRemovalCannotResurrectAnUntrackedSource() throws Exception {
        String name = "stickerfiestacleanupfixture";
        File root = new File(context.getFilesDir(), "sources");
        File sourceDirectory = new File(root, name);
        File tombstone = new File(root, ".removed-instrumentation");
        store.write(PackStore.pending(name));
        try {
            assertTrue(sourceDirectory.renameTo(tombstone));
            assertFalse(store.list().stream().anyMatch(source -> source.name().equals(name)));
        } finally {
            new File(tombstone, "index.json").delete();
            tombstone.delete();
            store.remove(name);
        }
    }

    private void assertProviderPack(PackStore.Pack pack) throws IOException {
        var resolver = context.getContentResolver();
        try (Cursor cursor = resolver.query(uri("metadata", pack.id()), null, null, null, null)) {
            assertEquals(1, cursor.getCount());
            assertTrue(cursor.moveToFirst());
            assertEquals(pack.id(), cursor.getString(cursor.getColumnIndexOrThrow("sticker_pack_identifier")));
            assertEquals(pack.version(), cursor.getString(cursor.getColumnIndexOrThrow("image_data_version")));
            assertEquals(0, cursor.getInt(cursor.getColumnIndexOrThrow("animated_sticker_pack")));
        }
        try (Cursor cursor = resolver.query(uri("stickers", pack.id()), null, null, null, null)) {
            assertEquals(pack.stickers().size(), cursor.getCount());
            for (var sticker : pack.stickers()) {
                assertTrue(cursor.moveToNext());
                assertEquals(sticker.file(), cursor.getString(cursor.getColumnIndexOrThrow("sticker_file_name")));
                assertEquals(sticker.emoji(), cursor.getString(cursor.getColumnIndexOrThrow("sticker_emoji")));
                assertEquals("", cursor.getString(cursor.getColumnIndexOrThrow("sticker_accessibility_text")));
            }
        }
        Uri asset = uri("stickers_asset", pack.id(), pack.stickers().get(0).file());
        assertEquals("image/webp", resolver.getType(asset));
        try (var descriptor = resolver.openAssetFileDescriptor(asset, "r");
             var stream = descriptor.createInputStream()) {
            assertTrue(descriptor.getLength() <= 100 * 1024);
            Bitmap decoded = BitmapFactory.decodeStream(stream);
            assertEquals(512, decoded.getWidth());
            assertEquals(512, decoded.getHeight());
            decoded.recycle();
        }
        try (var stream = resolver.openInputStream(uri("stickers_asset", pack.id(), pack.tray()))) {
            Bitmap decoded = BitmapFactory.decodeStream(stream);
            assertEquals(96, decoded.getWidth());
            assertEquals(96, decoded.getHeight());
            decoded.recycle();
        }
        assertThrows(FileNotFoundException.class,
                () -> resolver.openInputStream(uri("stickers_asset", pack.id(), "../index.json")));
    }

    private Uri uri(String... components) {
        var uri = WhatsAppStickerProvider.baseUri(context).buildUpon();
        for (String component : components) uri.appendPath(component);
        return uri.build();
    }

    private static TelegramClient.RemoteSet remote(String name, List<TelegramClient.RemoteSticker> stickers) {
        return new TelegramClient.RemoteSet(name, "Fixture", stickers);
    }

    private static List<TelegramClient.RemoteSticker> remoteStickers(int count) {
        List<TelegramClient.RemoteSticker> stickers = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            stickers.add(new TelegramClient.RemoteSticker("file-" + i, "sticker-" + i, "🙂", false));
        }
        return stickers;
    }

    private static byte[] png() {
        Bitmap bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.GREEN);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output);
        bitmap.recycle();
        return output.toByteArray();
    }
}
