package dev.wussat.stickers;

import static org.junit.Assert.*;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

@RunWith(AndroidJUnit4.class)
public class PackSyncInstrumentedTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final PackStore store = new PackStore(context);

    @Test public void exposesWholePacksAndPublishesUpdatesAtomically() throws Exception {
        String sourceName = "WussatFixture";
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

            var reordered = new ArrayList<>(stickers);
            Collections.swap(reordered, 0, 1);
            var next = SyncEngine.publish(context, unchanged, remote(sourceName, reordered), fetch, () -> false);
            assertEquals(first.id(), next.packs().get(0).id());
            assertNotEquals(first.version(), next.packs().get(0).version());
            assertEquals(second.version(), next.packs().get(1).version());
            assertEquals(31, downloads.get());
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

    @Test public void twoStickerSetsGetDistinctAssetNamesForMinimumPackSize() throws Exception {
        String name = "WussatTinyFixture";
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
        String name = "WussatJobFixture";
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
        String name = "wussatstalesync";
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

    @Test @SdkSuppress(minSdkVersion = 29)
    public void providerButtonsStackAndTelegramHasSeparateCreateAndUpdateActions() throws Exception {
        String name = "wussatproviderfixture";
        byte[] png = png();
        store.remove(name);
        try {
            SyncEngine.publish(context, PackStore.pending(name), remote(name, remoteStickers(1)),
                    sticker -> new TelegramClient.Download(png, "fixture.png"), () -> false);
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
                click(scenario, "Connect to providers");
                withText(scenario, "Get from WhatsApp", button -> {
                    assertEquals(LinearLayout.VERTICAL, ((LinearLayout) button.getParent()).getOrientation());
                    assertNotNull(findText((View) button.getParent(), ".wastickers / ZIP"));
                });
            }
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
                click(scenario, "Send to…");
                withText(scenario, "Telegram (Create set)", view -> {});
                withText(scenario, "Telegram (Update set)", view -> {});
            }
        } finally {
            store.remove(name);
        }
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
                click(scenario, "Connect to providers");
                click(scenario, "Connect with Telegram");
                click(scenario, "Connect with Telegram");
                withText(scenario, "Sign-in expired. Tap Connect to providers to try again.", view -> {});
                assertTrue(polls.get() > 0);
                assertNull(SyncEngine.session(context));
            }
        } finally {
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previous);
            SyncJob.schedule(context);
        }
    }

    private static String loginChallenge(long expiresAt) {
        return "{\"nonce\":\"fixture\",\"bot_username\":\"fixture_bot\","
                + "\"bot_url\":\"audit-test-unhandled://bot\",\"expires_at\":" + expiresAt + "}";
    }

    private static void click(ActivityScenario<MainActivity> scenario, String text) {
        withText(scenario, text, view -> assertTrue(view.performClick()));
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
        String name = "wussatcleanupfixture";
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
