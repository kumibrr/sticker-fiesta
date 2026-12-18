package dev.stickerfiesta.stickers;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.security.NetworkSecurityPolicy;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inspector.WindowInspector;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@RunWith(AndroidJUnit4.class)
public class PackFileInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String SOURCE = "file_" + ID;
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final PackStore store = new PackStore(context);

    @Test public void catalogFallbackRefreshesExistingAndroidPackWithTheCanonicalServerExport() throws Exception {
        String packId = "FallbackFixture";
        String url = "https://wa.me/stickerpack/" + packId;
        String canonical = "file_fd80d3f505791365d58d65dc3801a686a60602367cf6a427b9a24740ef21b837";
        String legacy = "file_" + PackRules.digest("whatsapp\0" + url);
        var previousSession = SyncEngine.session(context);
        String previousUrl = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("server_url", "");
        store.remove(legacy);
        store.remove(canonical);
        try (MockWebServer server = new MockWebServer()) {
            var old = pack(3, Color.BLUE).put("id", legacy.substring(5));
            var original = PackFile.importPack(context, packInput(old), "whatsapp");
            var incoming = pack(3, Color.GREEN).put("id", canonical.substring(5));
            SyncEngine.saveServerUrl(context, server.url("/").toString());
            SyncEngine.saveSession(context, new SyncEngine.Session(server.url("/").toString().replaceFirst("/$", ""),
                    "fallback-token", "Fixture"));
            server.enqueue(new MockResponse().setBody("{\"files\":[{\"url\":\"/pack\"}]}"));
            server.enqueue(new MockResponse().setBody(incoming.toString()));

            var refreshed = WhatsAppPackClient.importCatalogLink(context, "Shared pack: WA.ME/stickerpack/" + packId, id -> {
                assertEquals(packId, id);
                throw new IOException("Direct catalog unavailable.");
            });
            assertEquals(legacy, refreshed.name());
            assertEquals(original.packs().get(0).id(), refreshed.packs().get(0).id());
            assertNotEquals(original.packs().get(0).version(), refreshed.packs().get(0).version());
            assertNull(store.find(canonical));
            var convert = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(convert);
            assertEquals("/api/convert", convert.getPath());
            assertEquals("Bearer fallback-token", convert.getHeader("Authorization"));
            var selection = new JSONObject(convert.getBody().readUtf8());
            assertEquals("whatsapp", selection.getString("source"));
            assertEquals(url, selection.getString("reference"));
            var download = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(download);
            assertEquals("/pack", download.getPath());
            byte[] mismatched = pack(3, Color.RED).toString().getBytes(StandardCharsets.UTF_8);
            assertThrows(IOException.class, () -> PackFile.importDownloadedPack(context, "whatsapp", packId,
                    output -> output.write(mismatched)));
            assertEquals(refreshed.packs(), store.find(legacy).packs());
            assertThrows(IOException.class, () -> WhatsAppPackClient.importCatalogLink(
                    context, "https://example.test/stickerpack/" + packId, id -> {
                        throw new AssertionError("Invalid links must be rejected before lookup.");
                    }));
            assertEquals(2, server.getRequestCount());

            store.remove(legacy);
            byte[] incomingBytes = incoming.toString().getBytes(StandardCharsets.UTF_8);
            assertEquals(canonical, PackFile.importDownloadedPack(context, "whatsapp", packId,
                    output -> output.write(incomingBytes)).name());
        } finally {
            store.remove(legacy);
            store.remove(canonical);
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previousSession);
            SyncJob.schedule(context);
        }
    }

    @Test public void discardsTheTemporaryFileWhenADownloadFailsBeforeImport() throws Exception {
        store.remove(SOURCE);
        var before = context.getCacheDir().list((directory, name) -> name.startsWith("pack-download-"));
        assertNotNull(before);
        byte[] valid = pack(3, Color.RED).toString().getBytes(StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> PackFile.importDownloadedPack(context, "signal", null, output -> {
            output.write(valid);
            throw new IOException("Download interrupted");
        }));
        assertNull(store.find(SOURCE));
        var after = context.getCacheDir().list((directory, name) -> name.startsWith("pack-download-"));
        assertNotNull(after);
        Arrays.sort(before);
        Arrays.sort(after);
        assertArrayEquals(before, after);
    }

    private static ByteArrayInputStream packInput(JSONObject pack) {
        return new ByteArrayInputStream(pack.toString().getBytes(StandardCharsets.UTF_8));
    }

    @Test public void importsNumberedPartsExposedToWhatsAppAndKeepsThemOutOfTelegramSync() throws Exception {
        store.remove(SOURCE);
        try {
            var original = importFile(pack(31, Color.BLUE));
            var first = original.packs().get(0);
            assertEquals(28, first.stickers().size());
            assertEquals(3, original.packs().get(1).stickers().size());
            assertEquals("Test Pack (1/2)", first.title());
            assertEquals("🥁,🎶", first.stickers().get(0).emoji());
            assertTrue(store.tracked().stream().noneMatch(source -> source.name().equals(SOURCE)));

            var provider = WhatsAppStickerProvider.baseUri(context).buildUpon();
            var metadata = provider.appendPath("metadata").appendPath(first.id()).build();
            try (Cursor cursor = context.getContentResolver().query(metadata, null, null, null, null)) {
                assertTrue(cursor.moveToFirst());
                assertEquals("Test Publisher", cursor.getString(cursor.getColumnIndexOrThrow("sticker_pack_publisher")));
            }

            var grown = importFile(pack(32, Color.BLUE));
            assertEquals(first.version(), grown.packs().get(0).version());
            assertEquals(28, grown.packs().get(0).stickers().size());
            assertEquals(4, grown.packs().get(1).stickers().size());
            assertNotEquals(original.packs().get(1).version(), grown.packs().get(1).version());

            var nearlyFull = importFile(pack(59, Color.BLUE));
            assertEquals(2, nearlyFull.packs().size());
            assertEquals(30, nearlyFull.packs().get(0).stickers().size());
            assertEquals(29, nearlyFull.packs().get(1).stickers().size());

            var replacement = importFile(pack(2, Color.GREEN));
            var padded = replacement.packs().get(0);
            assertEquals(first.id(), padded.id());
            assertNotEquals(first.version(), padded.version());
            assertEquals(3, padded.stickers().size());
            assertNotEquals(padded.stickers().get(1).file(), padded.stickers().get(2).file());
            assertEquals(1, replacement.retiredParts());
        } finally {
            store.remove(SOURCE);
        }
    }

    @Test public void rejectsInvalidStickersWithoutReplacingAnImportedPack() throws Exception {
        store.remove(SOURCE);
        try {
            var original = importFile(pack(1, Color.BLUE));
            var changed = pack(2, Color.GREEN);
            changed.getJSONArray("stickers").getJSONObject(1).put("data", "bm90IGEgc3RpY2tlcg==");
            assertThrows(IOException.class, () -> importFile(changed));
            assertEquals(original, store.find(SOURCE));
        } finally {
            store.remove(SOURCE);
        }
    }

    @Test public void rejectsWhatsAppChatExportsWhenProbingGenericZips() throws Exception {
        byte[] webp = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.BLUE), Base64.DEFAULT);
        Map<String, byte[]> entries = new HashMap<>();
        entries.put("_chat.txt", "A conversation".getBytes(StandardCharsets.UTF_8));
        entries.put("attachments/STK-20261129-WA0001.webp", webp);
        entries.put("photo.png", new byte[1_100_000]);
        var archive = new ByteArrayInputStream(zip(entries));
        var error = assertThrows(PackFile.ArchiveWithoutMetadata.class,
                () -> PackFile.importWastickers(context, archive, true));
        assertTrue(error.chatExport());

        entries.remove("attachments/STK-20261129-WA0001.webp");
        byte[] chatWithoutStickers = zip(entries);
        assertTrue(assertThrows(PackFile.ArchiveWithoutMetadata.class,
                () -> PackFile.importWastickers(context, new ByteArrayInputStream(chatWithoutStickers), true)).chatExport());
    }

    @Test public void importsCreatorManifestAssetsInDeclaredOrder() throws Exception {
        byte[] blue = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.BLUE), Base64.DEFAULT);
        byte[] red = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.RED), Base64.DEFAULT);
        byte[] cover = Base64.decode(image(96, Bitmap.CompressFormat.PNG, Color.GREEN), Base64.DEFAULT);
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("creator/art/01.webp", red);
        entries.put("creator/art/99.webp", blue);
        entries.put("creator/cover.png", cover);
        entries.put("unlisted.webp", red);
        var pack = creatorPack("art/99.webp", "art/01.webp").put("tray_image_file", "cover.png");
        pack.getJSONArray("stickers").put(new JSONObject().put("image_file", "art/99.webp")
                .put("emojis", new JSONArray().put("💙")));
        byte[] manifest = creatorManifest(pack);

        PackStore.Source saved = null;
        try {
            entries.put("creator/contents.json", manifest);
            saved = PackFile.importWastickers(context, new ByteArrayInputStream(zip(entries)), true);
            assertEquals("Creator fixture", saved.title());
            assertEquals(3, saved.stickerCount());
            var part = saved.packs().get(0);
            assertEquals("Creator publisher", part.publisher());
            assertEquals("🥁,🎶", part.stickers().get(0).emoji());
            assertArrayEquals(blue, Files.readAllBytes(store.asset(saved.name(), part.stickers().get(0).file()).toPath()));
            assertArrayEquals(red, Files.readAllBytes(store.asset(saved.name(), part.stickers().get(1).file()).toPath()));
            assertEquals("💙", part.stickers().get(2).emoji());
            assertArrayEquals(blue, Files.readAllBytes(store.asset(saved.name(), part.stickers().get(2).file()).toPath()));
            assertArrayEquals(cover, Files.readAllBytes(store.asset(saved.name(), part.tray()).toPath()));

            entries.remove("creator/contents.json");
            entries.put("creator/sticker_packs.wasticker", manifest);
            assertEquals(saved.name(), PackFile.importWastickers(context,
                    new ByteArrayInputStream(zip(entries)), false).name());

            entries.remove("creator/sticker_packs.wasticker");
            entries.put("creator/contents.json", manifest);
            for (String file : new String[]{"art/01.webp", "art/99.webp", "cover.png"}) {
                entries.put("creator/fixture/" + file, entries.remove("creator/" + file));
            }
            assertEquals(saved.name(), PackFile.importWastickers(context,
                    new ByteArrayInputStream(zip(entries)), true).name());
        } finally {
            if (saved != null) store.remove(saved.name());
        }
    }

    @Test public void rejectsUnsafeOrMissingCreatorAssetReferencesLocally() throws Exception {
        var entries = new HashMap<String, byte[]>();
        entries.put("creator/a.webp", Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.BLUE), Base64.DEFAULT));
        var before = store.list();
        for (String invalid : new String[]{"missing.webp", "./a.webp", "../a.webp", "A.webp"}) {
            entries.put("creator/contents.json", creatorManifest(creatorPack("a.webp", invalid)));
            byte[] archive = zip(entries);
            assertThrows(PackFile.InvalidWhatsAppBundle.class,
                    () -> PackFile.importWastickers(context, new ByteArrayInputStream(archive), true));
        }
        entries.put("creator/contents.json", creatorManifest(creatorPack("a.webp")));
        entries.put("creator/fixture/a.webp", entries.get("creator/a.webp"));
        byte[] ambiguous = zip(entries);
        assertThrows(PackFile.InvalidWhatsAppBundle.class,
                () -> PackFile.importWastickers(context, new ByteArrayInputStream(ambiguous), true));

        entries.remove("creator/a.webp");
        entries.put("creator/contents.json", creatorManifest(creatorPack("a.webp", "fixture/a.webp")));
        byte[] aliased = zip(entries);
        assertThrows(PackFile.InvalidWhatsAppBundle.class,
                () -> PackFile.importWastickers(context, new ByteArrayInputStream(aliased), true));

        entries.put("creator/contents.json", creatorManifest(creatorPack("a.webp")));
        entries.put("creator/a.webp", entries.remove("creator/fixture/a.webp"));
        entries.put("creator/b.webp", entries.get("creator/a.webp"));
        // ZipOutputStream rejects duplicate names, so replace the equal-length names in both ZIP headers.
        byte[] duplicate = new String(zip(entries), StandardCharsets.ISO_8859_1)
                .replace("creator/b.webp", "creator/a.webp").getBytes(StandardCharsets.ISO_8859_1);
        IOException duplicateError = assertThrows(IOException.class,
                () -> PackFile.importWastickers(context, new ByteArrayInputStream(duplicate), true));
        assertFalse(duplicateError instanceof PackFile.ArchiveWithoutMetadata);
        assertEquals(before, store.list());
    }

    @Test public void creatorArchivesWithSeveralPacksRequireLocalSelection() throws Exception {
        var first = creatorPack("a.webp");
        var second = creatorPack("b.webp").put("identifier", "second#pack").put("name", "Second pack");
        byte[] archive = zip(Collections.singletonMap("contents.json", creatorManifest(first, second)));
        var error = assertThrows(PackFile.CreatorSelectionRequired.class,
                () -> PackFile.importWastickers(context, new ByteArrayInputStream(archive), true));
        assertEquals("Choose a pack in this archive.", error.getMessage());
        assertEquals(List.of(new PackFile.CreatorPackChoice("fixture", "Creator fixture", 1),
                new PackFile.CreatorPackChoice("second#pack", "Second pack", 1)), error.choices());
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void selectsAndImportsOneWhatsAppCreatorPackOffline() throws Exception {
        String oldServer = SyncEngine.lastServerUrl(context);
        var existing = store.list();
        var resolver = context.getContentResolver();
        var values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, "creator-pack-picker.zip");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
        Uri file = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        assertNotNull(file);
        try {
            SyncEngine.saveServerUrl(context, "");
            var first = creatorPack("a.webp").put("name", "First creator pack");
            var second = creatorPack("b.webp").put("identifier", "second#pack").put("name", "Second creator pack");
            byte[] blue = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.BLUE), Base64.DEFAULT);
            byte[] red = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.RED), Base64.DEFAULT);
            try (var output = resolver.openOutputStream(file)) {
                output.write(zip(Map.of("contents.json", creatorManifest(first, second), "fixture/a.webp", red,
                        "second#pack/b.webp", blue)));
            }
            var intent = new Intent(Intent.ACTION_VIEW).setClass(context, MainActivity.class)
                    .setDataAndType(file, "application/zip");
            try (var scenario = ActivityScenario.<MainActivity>launch(intent)) {
                await(() -> findScreenNode(node -> node.getText() != null
                        && "First creator pack · 1 sticker".contentEquals(node.getText())) != null);
                clickScreenButton("Cancel");
                await(() -> findScreenNode(node -> node.getText() != null
                        && "Import canceled.".contentEquals(node.getText())) != null);
                assertEquals(existing, store.list());
            }
            try (var scenario = ActivityScenario.<MainActivity>launch(intent)) {
                await(() -> findScreenNode(node -> node.getText() != null
                        && "First creator pack · 1 sticker".contentEquals(node.getText())) != null);
                assertEquals(existing, store.list());
                try (var output = resolver.openOutputStream(file, "wt")) {
                    output.write(0);
                }
                clickScreenChoice("Second creator pack · 1 sticker");
                await(() -> store.list().size() == existing.size() + 1);
                var saved = store.list().stream().filter(pack -> !existing.contains(pack)).findFirst().orElseThrow();
                assertEquals("Second creator pack", saved.title());
                assertEquals("whatsapp", saved.effectiveProvider());
                assertEquals(1, saved.stickerCount());
                var sticker = saved.originalStickers().get(0);
                assertEquals("🥁,🎶", sticker.emoji());
                assertArrayEquals(blue, Files.readAllBytes(store.asset(saved.name(), sticker.file()).toPath()));
            }
        } finally {
            SyncEngine.saveServerUrl(context, oldServer);
            resolver.delete(file, null, null);
            for (var pack : store.list()) if (!existing.contains(pack)) store.remove(pack.name());
        }
    }

    private static JSONObject creatorPack(String... filenames) throws Exception {
        var stickers = new JSONArray();
        for (String filename : filenames) {
            stickers.put(new JSONObject().put("image_file", filename).put("emojis", new JSONArray().put("🥁").put("🎶")));
        }
        return new JSONObject().put("identifier", "fixture").put("name", "Creator fixture")
                .put("publisher", "Creator publisher").put("stickers", stickers);
    }

    private static byte[] creatorManifest(JSONObject... packs) throws Exception {
        return new JSONObject().put("sticker_packs", new JSONArray(Arrays.asList(packs)))
                .toString().getBytes(StandardCharsets.UTF_8);
    }

    @Test public void acceptsExplicitWastickersWithoutMetadataAndGenericZipsWithMetadata() throws Exception {
        byte[] webp = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.BLUE), Base64.DEFAULT);
        byte[] plainZip = zip(Collections.singletonMap("01.webp", webp));
        assertFalse(assertThrows(PackFile.ArchiveWithoutMetadata.class,
                () -> PackFile.importWastickers(context, new ByteArrayInputStream(plainZip), true)).chatExport());

        var explicit = PackFile.importWastickers(context, new ByteArrayInputStream(plainZip), false);
        try {
            var generic = PackFile.importWastickers(context, new ByteArrayInputStream(namedZip("Cats", webp)), true);
            try {
                assertEquals("WhatsApp Pack", explicit.title());
                assertEquals("Cats", generic.title());
                assertEquals(1, generic.stickerCount());
            } finally {
                store.remove(generic.name());
            }
        } finally {
            store.remove(explicit.name());
        }
    }

    @Test public void restoresWhatsAppEmojiCommentsAndFallsBackForInvalidMetadata() throws Exception {
        byte[] webp = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.BLUE), Base64.DEFAULT);
        var entries = Map.of("title.txt", "Emoji fixture".getBytes(StandardCharsets.UTF_8), "01.webp", webp);
        String prefix = "Sticker Fiesta emojis v1\n";
        String labels = "{\"01.webp\":[\"🥁\",\"👩🏽‍🚀\",\"🎶\"],\"02.webp\":[\"🥁,🎶\"]}";
        var saved = PackFile.importWastickers(context, new ByteArrayInputStream(zip(entries)), true);
        try {
            assertEquals("🙂", saved.packs().get(0).stickers().get(0).emoji());
            var tagged = PackFile.importWastickers(context, new ByteArrayInputStream(zip(entries, prefix + labels)), true);
            assertEquals(saved.name(), tagged.name());
            assertEquals("🥁,👩🏽‍🚀,🎶", store.find(saved.name()).packs().get(0).stickers().get(0).emoji());

            var tooMany = new JSONObject().put("01.webp", new JSONArray().put("🥁"));
            for (int i = 1; i <= 30; i++) tooMany.put("unused-" + i + ".webp", new JSONArray().put("🎶"));
            for (String invalid : List.of(
                    "Sticker Fiesta emojis v2\n" + labels,
                    prefix + labels + String.join("", Collections.nCopies(16_384, " ")),
                    prefix + labels + "{}",
                    prefix + "{\"01.webp\":[\"🥁\"],\"01.webp\":[\"🎶\"]}",
                    prefix + "{\"01.webp\":[\"🥁\"],\"02.webp\":[\"\\q\"]}",
                    prefix + "{\"01.webp\":[\"🥁\"],\"02\n.webp\":[\"🎶\"]}",
                    prefix + "{\"01.webp\":[\"🥁\"],\"02.webp\":[]}",
                    prefix + "{\"01.webp\":[\"🥁\"],\"02.webp\":[\" \u00a0\"]}",
                    prefix + "{\"01.webp\":[\"🥁\"],\"02.webp\":[\""
                            + String.join("", Collections.nCopies(33, "🥁")) + "\"]}",
                    prefix + tooMany)) {
                var legacy = PackFile.importWastickers(context, new ByteArrayInputStream(zip(entries, invalid)), true);
                assertEquals(saved.name(), legacy.name());
                assertEquals("🙂", legacy.packs().get(0).stickers().get(0).emoji());
            }
            byte[] malformedUtf8 = zip(entries, prefix + "{\"01.webp\":[\"🥁\",\"x\"]}");
            malformedUtf8[malformedUtf8.length - 4] = (byte) 0xff;
            var legacy = PackFile.importWastickers(context, new ByteArrayInputStream(malformedUtf8), true);
            assertEquals(saved.name(), legacy.name());
            assertEquals("🙂", legacy.packs().get(0).stickers().get(0).emoji());
        } finally {
            store.remove(saved.name());
        }
    }

    @Test public void restoresCombinedWhatsAppZipLocallyInPartOrder() throws Exception {
        byte[] blue = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.BLUE), Base64.DEFAULT);
        byte[] red = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.RED), Base64.DEFAULT);
        byte[] firstPart = numberedPart("Fiesta (1/2)", "Artist", 28, blue,
                "Sticker Fiesta emojis v1\n{\"001.webp\":[\"💙\"]}");
        byte[] lastPart = numberedPart("Fiesta (2/2)", "Artist", 3, red,
                "Sticker Fiesta emojis v1\n{\"003.webp\":[\"❤️\"]}");
        var bundle = new LinkedHashMap<String, byte[]>();
        bundle.put("folder/a.wastickers", lastPart);
        bundle.put("z.wastickers", firstPart);
        var saved = PackFile.importWastickers(context, new ByteArrayInputStream(zip(bundle)), true);
        try {
            assertEquals("Fiesta", saved.title());
            assertEquals(31, saved.stickerCount());
            assertEquals(28, saved.packs().get(0).stickers().size());
            assertEquals(3, saved.packs().get(1).stickers().size());
            var first = saved.packs().get(0).stickers().get(0);
            var last = saved.packs().get(1).stickers().get(2);
            assertEquals("💙", first.emoji());
            assertEquals("🙂", saved.packs().get(1).stickers().get(0).emoji());
            assertEquals("❤️", last.emoji());
            assertArrayEquals(blue, Files.readAllBytes(store.asset(saved.name(), first.file()).toPath()));
            assertArrayEquals(red, Files.readAllBytes(store.asset(saved.name(), last.file()).toPath()));
            var renamed = PackFile.importWastickers(context, new ByteArrayInputStream(zip(bundle)), false);
            assertEquals(saved.name(), renamed.name());
            assertEquals(saved.packs(), renamed.packs());
            assertThrows(IOException.class, () -> PackFile.importWastickers(context,
                    new ByteArrayInputStream(zip(Collections.singletonMap("z.wastickers", firstPart))), true));
            bundle.put("folder/a.wastickers", firstPart);
            assertThrows(IOException.class, () -> PackFile.importWastickers(context,
                    new ByteArrayInputStream(zip(bundle)), true));
            bundle.put("folder/a.wastickers", numberedPart("Fiesta (2/2)", "Other", 3, red));
            assertThrows(IOException.class, () -> PackFile.importWastickers(context,
                    new ByteArrayInputStream(zip(bundle)), true));
        } finally {
            store.remove(saved.name());
        }
    }

    private static byte[] numberedPart(String title, String publisher, int count, byte[] artwork) throws IOException {
        return numberedPart(title, publisher, count, artwork, null);
    }

    private static byte[] numberedPart(String title, String publisher, int count, byte[] artwork, String comment)
            throws IOException {
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("title.txt", title.getBytes(StandardCharsets.UTF_8));
        entries.put("author.txt", publisher.getBytes(StandardCharsets.UTF_8));
        for (int index = 1; index <= count; index++) {
            entries.put(String.format(java.util.Locale.ROOT, "%03d.webp", index), artwork);
        }
        return zip(entries, comment);
    }

    @Test public void importsMixedArchiveInFilenameOrderAsOneAnimatedCollection() throws Exception {
        byte[] blue = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.BLUE), Base64.DEFAULT);
        byte[] red = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.RED), Base64.DEFAULT);
        byte[] animatedRed = AnimatedWebp.holdStill(red);
        var entries = new LinkedHashMap<String, byte[]>();
        entries.put("title.txt", "Mixed WhatsApp fixture".getBytes(StandardCharsets.UTF_8));
        for (int i = 30; i >= 0; i--) {
            String name = String.format(java.util.Locale.ROOT, "%02d.webp", i);
            entries.put(name, i == 30 ? animatedRed : blue);
        }
        var saved = PackFile.importWastickers(context, new ByteArrayInputStream(zip(entries)), true);
        try {
            assertEquals(31, saved.stickerCount());
            assertEquals(2, saved.packs().size());
            assertEquals(28, saved.packs().get(0).stickers().size());
            assertEquals(3, saved.packs().get(1).stickers().size());
            assertTrue(saved.packs().stream().allMatch(PackStore.Pack::animated));
            var first = saved.packs().get(0).stickers().get(0);
            var last = saved.packs().get(1).stickers().get(2);
            assertArrayEquals(AnimatedWebp.holdStill(blue), Files.readAllBytes(store.asset(saved.name(), first.file()).toPath()));
            assertArrayEquals(animatedRed, Files.readAllBytes(store.asset(saved.name(), last.file()).toPath()));
        } finally {
            store.remove(saved.name());
        }
    }

    @Test public void rejectsArchivesOverTheExpandedByteLimitBeforeConvertingStickers() throws Exception {
        var entries = new LinkedHashMap<String, byte[]>();
        byte[] image = new byte[AnimatedWebp.LEGACY_ANIMATED_LIMIT * 2];
        int count = PackFile.MAX_FILE_BYTES / image.length + 1;
        for (int i = 0; i < count; i++) entries.put(i + ".webp", image);
        var archive = new ByteArrayInputStream(zip(entries));
        var error = assertThrows(IOException.class, () -> PackFile.importWastickers(context, archive, false));
        assertEquals("The .wastickers file exceeds 128 MiB.", error.getMessage());
    }

    @Test public void writesOneBackupThatRestoresAllPartsUnderTheImportedCollectionId() throws Exception {
        store.remove(SOURCE);
        try {
            var original = importFile(pack(31, Color.BLUE));
            byte[] bytes;
            Path backupPath;
            try (var backup = PackFile.stageExport(context, store, original, PackFile.ExportPurpose.BACKUP)) {
                backupPath = backup.path();
                bytes = Files.readAllBytes(backupPath);
            }
            assertFalse(Files.exists(backupPath));
            store.remove(SOURCE);
            var restored = PackFile.importPack(context, new ByteArrayInputStream(bytes));
            assertEquals(original.name(), restored.name());
            assertEquals(31, restored.stickerCount());
            assertEquals(original.packs(), restored.packs());
            var sticker = restored.packs().get(1).stickers().get(0);
            assertTrue(store.asset(restored.name(), sticker.file()).delete());
            var before = context.getCacheDir().list((directory, name) -> name.startsWith("pack-export-"));
            assertNotNull(before);
            var incomplete = assertThrows(IOException.class,
                    () -> PackFile.stageExport(context, store, restored, PackFile.ExportPurpose.BACKUP));
            assertEquals("A sticker is missing from this pack.", incomplete.getMessage());
            var after = context.getCacheDir().list((directory, name) -> name.startsWith("pack-export-"));
            assertNotNull(after);
            Arrays.sort(before);
            Arrays.sort(after);
            assertArrayEquals(before, after);
        } finally {
            store.remove(SOURCE);
        }
    }

    @Test public void exportsAStaticStickerFromALegacyPackWithinTheServerLimit() throws Exception {
        store.remove(SOURCE);
        try {
            var legacy = pack(1, Color.BLUE);
            JSONObject sticker = legacy.getJSONArray("stickers").getJSONObject(0);
            byte[] webp = Base64.decode(sticker.getString("data"), Base64.DEFAULT);
            byte[] oversized = Arrays.copyOf(webp, 101_000);
            ByteBuffer riff = ByteBuffer.wrap(oversized).order(ByteOrder.LITTLE_ENDIAN);
            riff.putInt(4, oversized.length - 8);
            riff.position(webp.length);
            riff.put("JUNK".getBytes(StandardCharsets.US_ASCII)).putInt(oversized.length - webp.length - 8);
            sticker.put("data", Base64.encodeToString(oversized, Base64.NO_WRAP));

            var source = importFile(legacy);
            var exported = readStagedTransfer(source);
            byte[] exportedWebp = Base64.decode(exported.getJSONArray("stickers").getJSONObject(0).getString("data"), Base64.DEFAULT);
            assertTrue(exportedWebp.length <= 100_000);
            assertEquals(1, importFile(exported).stickerCount());
            store.remove("file_" + exported.getString("id"));
        } finally {
            store.remove(SOURCE);
        }
    }

    @Test public void acceptsArchiveIntentsAlongsideExistingFileAndTextIntents() {
        var packageManager = context.getPackageManager();
        var uri = Uri.parse("content://example.test/documents/42");
        for (String type : new String[]{"application/zip", "application/x-wastickers",
                "application/octet-stream", "application/vnd.stickerfiesta.pack+json"}) {
            assertNotNull(packageManager.resolveActivity(new Intent(Intent.ACTION_VIEW)
                    .setPackage(context.getPackageName()).setDataAndType(uri, type), PackageManager.MATCH_DEFAULT_ONLY));
            assertNotNull(packageManager.resolveActivity(new Intent(Intent.ACTION_SEND)
                    .setPackage(context.getPackageName()).setType(type), PackageManager.MATCH_DEFAULT_ONLY));
        }
        assertNotNull(packageManager.resolveActivity(new Intent(Intent.ACTION_SEND)
                .setPackage(context.getPackageName()).setType("text/plain"), PackageManager.MATCH_DEFAULT_ONLY));
    }

    @Test public void networkPolicyAllowsLocalCleartextOnlyInDebugBuilds() {
        var policy = NetworkSecurityPolicy.getInstance();
        for (String host : new String[]{"localhost", "127.0.0.1", "10.0.2.2"}) {
            assertEquals(host, BuildConfig.DEBUG, policy.isCleartextTrafficPermitted(host));
        }
        assertFalse(policy.isCleartextTrafficPermitted("stickers.example.com"));
        assertFalse(policy.isCleartextTrafficPermitted("subdomain.localhost"));
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void importsTheDiscordCollectionFromASharedChannelLink() throws Exception {
        var previousSession = SyncEngine.session(context);
        String previousUrl = SyncEngine.lastServerUrl(context);
        String packId = PackRules.digest("discord-share-fixture");
        String link = "https://discord.com/channels/42/99";
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody("{\"files\":[{\"url\":\"/converted\"}]}"));
            server.enqueue(new MockResponse().setBody(pack(3, Color.BLUE)
                    .put("id", packId).put("title", "Discord Fixture").toString()));
            SyncEngine.saveServerUrl(context, server.url("/").toString());
            var intent = new Intent(Intent.ACTION_SEND).setClass(context, MainActivity.class)
                    .setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Try this Discord channel: <" + link + ">.");
            try (var scenario = ActivityScenario.<MainActivity>launch(intent)) {
                var conversion = server.takeRequest(10, TimeUnit.SECONDS);
                assertNotNull("The shared Discord link should reach the server.", conversion);
                assertEquals("/api/convert", conversion.getPath());
                var request = new JSONObject(conversion.getBody().readUtf8());
                assertEquals("discord", request.getString("source"));
                assertEquals(link, request.getString("reference"));
                assertEquals("mobile", request.getString("receiver"));
                await(() -> store.find("file_" + packId) != null);
                var saved = store.find("file_" + packId);
                assertEquals("Discord Fixture", saved.title());
                assertEquals("discord", saved.effectiveProvider());
            }
        } finally {
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previousSession);
            store.remove("file_" + packId);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void keepsSelectedArtworkThroughServerSetupAndWaitsForUploadApproval() throws Exception {
        var previousSession = SyncEngine.session(context);
        String previousUrl = SyncEngine.lastServerUrl(context);
        String packId = PackRules.digest("server-setup-fixture");
        var resolver = context.getContentResolver();
        var values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, "server-setup-artwork.png");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
        Uri file = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        assertNotNull(file);
        try (MockWebServer server = new MockWebServer()) {
            SyncEngine.saveServerUrl(context, "");
            byte[] original = Base64.decode(image(128, Bitmap.CompressFormat.PNG, Color.BLUE), Base64.DEFAULT);
            try (var output = resolver.openOutputStream(file)) {
                output.write(original);
            }
            server.enqueue(new MockResponse().setBody("{\"files\":[{\"url\":\"/converted\"}]}"));
            server.enqueue(new MockResponse().setBody(pack(3, Color.BLUE).put("id", packId).toString()));
            var intent = new Intent(Intent.ACTION_VIEW).setClass(context, MainActivity.class)
                    .setDataAndType(file, "application/octet-stream");
            try (var scenario = ActivityScenario.<MainActivity>launch(intent)) {
                var address = new Bundle();
                address.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        server.url("/").toString());
                await(() -> {
                    var input = findScreenNode(AccessibilityNodeInfo::isEditable);
                    return input != null && input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, address);
                });
                clickScreenButton("Save");
                await(() -> findScreenNode(node -> buttonMatches(node, "Upload and import")) != null);
                assertEquals(0, server.getRequestCount());
                assertNotNull(findScreenNode(node -> node.getText() != null
                        && node.getText().toString().contains(android.text.format.Formatter.formatShortFileSize(context, original.length))));
                try (var output = resolver.openOutputStream(file, "wt")) {
                    output.write(new byte[] {1, 2, 3});
                }
                clickScreenButton("Upload and import");
                var upload = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(upload);
                assertEquals("/api/upload?filename=server-setup-artwork.png&receiver=mobile&hold_for_selection=1", upload.getPath());
                assertEquals(Integer.toString(original.length), upload.getHeader("Content-Length"));
                assertArrayEquals(original, upload.getBody().readByteArray());
                await(() -> store.find("file_" + packId) != null);
            }
        } finally {
            SyncEngine.saveServerUrl(context, previousUrl);
            SyncEngine.saveSession(context, previousSession);
            resolver.delete(file, null, null);
            store.remove("file_" + packId);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void selectsAnXcodePackAfterApprovedUploadWithoutResendingTheArchive() throws Exception {
        String oldServer = SyncEngine.lastServerUrl(context);
        var oldSession = SyncEngine.session(context);
        String packId = PackRules.digest("xcode-catalog-picker-fixture");
        var resolver = context.getContentResolver();
        var values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, "server-catalog.zip");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
        Uri file = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        assertNotNull(file);
        try (MockWebServer server = new MockWebServer()) {
            SyncEngine.saveServerUrl(context, server.url("/").toString());
            byte[] archive = zip(Map.of("Catalog.xcstickers/First.stickerpack/Contents.json",
                    "{\"stickers\":[]}".getBytes(StandardCharsets.UTF_8)));
            try (var output = resolver.openOutputStream(file)) {
                output.write(archive);
            }
            String choices = """
                    {"error":"Choose a pack","upload_token":"fixture_token_123456789",
                     "pack_choices":[{"id":"First.stickerpack","label":"First pack","sticker_count":1},
                     {"id":"Second +# pack.stickerpack","label":"Second pack","sticker_count":3}]}
                    """;
            server.enqueue(new MockResponse().setResponseCode(422).setBody(choices));
            server.enqueue(new MockResponse().setResponseCode(422).setBody(choices));
            server.enqueue(new MockResponse().setBody("{\"files\":[{\"url\":\"/converted\"}]}"));
            server.enqueue(new MockResponse().setBody(pack(3, Color.BLUE).put("id", packId).put("title", "Second pack").toString()));
            var intent = new Intent(Intent.ACTION_VIEW).setClass(context, MainActivity.class)
                    .setDataAndType(file, "application/zip");

            try (var scenario = ActivityScenario.<MainActivity>launch(intent)) {
                await(() -> findScreenNode(node -> buttonMatches(node, "Upload and import")) != null);
                assertEquals(0, server.getRequestCount());
                clickScreenButton("Upload and import");
                await(() -> findScreenNode(node -> "First pack · 1 sticker".contentEquals(String.valueOf(node.getText()))) != null);
                clickScreenButton("Cancel");
                await(() -> findScreenNode(node -> "Import canceled.".contentEquals(String.valueOf(node.getText()))) != null);
                assertEquals(1, server.getRequestCount());
                assertNull(store.find("file_" + packId));
            }

            try (var scenario = ActivityScenario.<MainActivity>launch(intent)) {
                clickScreenButton("Upload and import");
                await(() -> findScreenNode(node -> "Second pack · 3 stickers".contentEquals(String.valueOf(node.getText()))) != null);
                clickScreenChoice("Second pack · 3 stickers");
                await(() -> store.find("file_" + packId) != null);
                var saved = store.find("file_" + packId);
                assertEquals("Second pack", saved.title());
                assertEquals(3, saved.stickerCount());
                assertEquals("/api/upload?filename=server-catalog.zip&receiver=mobile&hold_for_selection=1",
                        server.takeRequest(5, TimeUnit.SECONDS).getPath());
                var secondUpload = server.takeRequest(5, TimeUnit.SECONDS);
                assertArrayEquals(archive, secondUpload.getBody().readByteArray());
                var selected = server.takeRequest(5, TimeUnit.SECONDS);
                assertEquals("/api/upload/select", selected.getPath());
                var body = new JSONObject(selected.getBody().readUtf8());
                assertEquals("Second +# pack.stickerpack", body.getString("selection"));
                assertEquals("fixture_token_123456789", body.getString("upload_token"));
                assertEquals("/converted", server.takeRequest(5, TimeUnit.SECONDS).getPath());
                assertEquals(4, server.getRequestCount());
            }
        } finally {
            SyncEngine.saveServerUrl(context, oldServer);
            SyncEngine.saveSession(context, oldSession);
            resolver.delete(file, null, null);
            store.remove("file_" + packId);
        }
    }

    @Test public void showsUnreadableSavedPackWarningUntilThePackIsReimported() throws Exception {
        String recoveryId = PackRules.digest("library-recovery-fixture");
        String recoveryName = "file_" + recoveryId;
        String healthyTitle = "Healthy Preview";
        String recoveryTitle = "Recovery Preview";
        String warning = context.getString(R.string.unreadable_saved_packs);
        store.remove(SOURCE);
        store.remove(recoveryName);
        try {
            importFile(pack(3, Color.BLUE).put("title", healthyTitle));
            var backup = pack(31, Color.GREEN).put("id", recoveryId).put("title", recoveryTitle);
            var original = importFile(backup);
            Path index = context.getFilesDir().toPath().resolve("sources").resolve(recoveryName).resolve("index.json");
            byte[] damagedIndex = new byte[32];
            Files.write(index, damagedIndex);

            try (var scenario = ActivityScenario.launch(MainActivity.class)) {
                scenario.onActivity(activity -> {
                    View root = activity.getWindow().getDecorView();
                    assertNotNull(findView(root, view -> view instanceof TextView text
                            && healthyTitle.contentEquals(text.getText())));
                    assertNull(findView(root, view -> view instanceof TextView text
                            && recoveryTitle.contentEquals(text.getText())));
                    assertNotNull("The library should explain the missing saved pack",
                            findView(root, view -> view instanceof TextView text
                                    && warning.contentEquals(text.getText()) && text.isShown()));
                });
                assertArrayEquals(damagedIndex, Files.readAllBytes(index));
                var restored = importFile(backup);
                assertEquals(original.name(), restored.name());
                assertEquals(original.packs(), restored.packs());
                scenario.recreate();
                scenario.onActivity(activity -> {
                    View root = activity.getWindow().getDecorView();
                    assertNotNull(findView(root, view -> view instanceof TextView text
                            && recoveryTitle.contentEquals(text.getText())));
                    assertNull(findView(root, view -> view instanceof TextView text
                            && warning.contentEquals(text.getText()) && text.isShown()));
                });
            }
        } finally {
            store.remove(SOURCE);
            store.remove(recoveryName);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void keepsPackSourceAndSendReadableAtTheCurrentTextSize() throws Exception {
        store.remove(SOURCE);
        String title = "Fiesta Tickets for Birthdays, Weekend Trips, Family Reunions, and Celebrations";
        try {
            importFile(pack(31, Color.BLUE).put("title", title));
            try (var scenario = ActivityScenario.launch(MainActivity.class)) {
                openDetails(scenario, title);
                await(() -> {
                    boolean[] laidOut = {false};
                    scenario.onActivity(activity -> {
                        View root = windowWithText("Add to WhatsApp");
                        if (root == null) return;
                        var heading = (TextView) findText(root, title);
                        if (heading == null || heading.getLayout() == null) return;
                        assertEquals(0, heading.getLayout().getEllipsisCount(heading.getLineCount() - 1));
                        assertNotNull(findView(root, view -> view instanceof TextView text
                                && text.getText().toString().startsWith("From Pack file")));
                        assertNotNull(findText(root, "Export a file"));
                        assertNull(findText(root, "More options"));
                        assertNotNull(findText(root, "Remove pack"));
                        laidOut[0] = true;
                    });
                    return laidOut[0];
                });
            }
        } finally {
            store.remove(SOURCE);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void browsesWholePackAndRefreshesTheOpenGridAfterAnUpdate() throws Exception {
        store.remove(SOURCE);
        try {
            var pack = pack(31, Color.BLUE);
            pack.getJSONArray("stickers").getJSONObject(30)
                    .put("data", image(512, Bitmap.CompressFormat.WEBP, Color.RED));
            var source = importFile(pack);
            assertEquals(2, source.packs().size());
            assertEquals(28, source.packs().get(0).stickers().size());
            assertEquals(3, source.packs().get(1).stickers().size());
            try (var scenario = ActivityScenario.launch(MainActivity.class)) {
                var openGrid = new GridView[1];
                openDetails(scenario, "Test Pack");
                scenario.onActivity(activity -> assertTrue(findText(windowWithText("View all stickers"), "View all stickers").performClick()));
                scenario.onActivity(activity -> {
                    var grid = findStickerGrid();
                    assertNotNull(grid);
                    openGrid[0] = grid;
                    assertEquals(31, grid.getAdapter().getCount());
                    assertTrue(grid.getChildCount() < grid.getCount());
                    grid.setSelection(30);
                });
                awaitThumbnail(scenario, openGrid[0], "Sticker 31 of 31", Color.RED);
                var visiblePosition = new int[1];
                scenario.onActivity(activity -> visiblePosition[0] = openGrid[0].getFirstVisiblePosition());
                assertTrue(visiblePosition[0] > 0);

                var replacement = pack(32, Color.BLUE);
                replacement.getJSONArray("stickers").getJSONObject(31)
                        .put("data", image(512, Bitmap.CompressFormat.WEBP, Color.GREEN));
                importFile(replacement);
                await(() -> {
                    boolean[] updated = {false};
                    scenario.onActivity(activity -> {
                        var grid = findStickerGrid();
                        assertSame(openGrid[0], grid);
                        if (grid.getAdapter().getCount() == 32 && !grid.isLayoutRequested()) {
                            assertTrue(grid.getFirstVisiblePosition() >= visiblePosition[0]);
                            grid.setSelection(31);
                            updated[0] = true;
                        }
                    });
                    return updated[0];
                });
                awaitThumbnail(scenario, openGrid[0], "Sticker 32 of 32", Color.GREEN);

                store.remove(SOURCE);
                SyncEngine.notifyChange(context);
                await(() -> {
                    boolean[] closed = {false};
                    scenario.onActivity(activity -> closed[0] = findStickerGrid() == null);
                    return closed[0];
                });
            }
        } finally {
            store.remove(SOURCE);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void opensExpandedSticker() throws Exception {
        store.remove(SOURCE);
        try {
            importFile(pack(3, Color.BLUE));
            try (var scenario = ActivityScenario.launch(MainActivity.class)) {
                openDetails(scenario, "Test Pack");
                scenario.onActivity(activity -> assertTrue(findText(windowWithText("View all stickers"), "View all stickers").performClick()));
                scenario.onActivity(activity -> {
                    var grid = findStickerGrid();
                    assertTrue(grid.performItemClick(grid.getChildAt(1), 1, 1));
                });
                scenario.onActivity(activity -> {
                    var preview = windowWithText("Copy sticker");
                    assertNotNull(preview);
                    assertNotNull(findText(preview, "Share"));
                    assertNotNull(findView(preview, view -> view instanceof TextView text
                            && text.getText().toString().startsWith("2 of 3")));
                    assertTrue(findView(preview, view -> "Next sticker".contentEquals(
                            String.valueOf(view.getContentDescription()))).performClick());
                    assertNotNull(findView(preview, view -> view instanceof TextView text
                            && text.getText().toString().startsWith("3 of 3")));
                });
            }
        } finally {
            store.remove(SOURCE);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void filtersGalleryBySavedPartAndResetsScroll() throws Exception {
        store.remove(SOURCE);
        try {
            importFile(pack(31, Color.BLUE));
            try (var scenario = ActivityScenario.launch(MainActivity.class)) {
                var openGrid = new GridView[1];
                var selector = new Spinner[1];
                openDetails(scenario, "Test Pack");
                scenario.onActivity(activity -> assertTrue(findText(windowWithText("View all stickers"), "View all stickers").performClick()));
                scenario.onActivity(activity -> {
                    openGrid[0] = findStickerGrid();
                    assertNotNull(openGrid[0]);
                    selector[0] = (Spinner) findView((View) openGrid[0].getParent(),
                            view -> view instanceof Spinner);
                    assertNotNull("A multi-part gallery needs a sticker range selector", selector[0]);
                    assertEquals("All stickers", selector[0].getSelectedItem());
                    assertEquals("Part 1 · Stickers 1–28", selector[0].getItemAtPosition(1));
                    assertEquals("Part 2 · Stickers 29–31", selector[0].getItemAtPosition(2));
                    openGrid[0].setSelection(30);
                });
                awaitThumbnail(scenario, openGrid[0], "Sticker 31 of 31", Color.BLUE);
                scenario.onActivity(activity -> {
                    assertTrue(openGrid[0].getFirstVisiblePosition() > 0);
                    selector[0].setSelection(1);
                });
                awaitThumbnail(scenario, openGrid[0], "Sticker 1 of 31", Color.BLUE);
                scenario.onActivity(activity -> {
                    assertEquals(28, openGrid[0].getCount());
                    assertEquals(0, openGrid[0].getFirstVisiblePosition());
                    selector[0].setSelection(2);
                });
                awaitThumbnail(scenario, openGrid[0], "Sticker 29 of 31, 🥁 🎶", Color.BLUE);
                scenario.onActivity(activity -> assertEquals(3, openGrid[0].getCount()));

                importFile(pack(59, Color.GREEN));
                awaitThumbnail(scenario, openGrid[0], "Sticker 31 of 59", Color.GREEN);
                scenario.onActivity(activity -> {
                    assertEquals("Part 2 · Stickers 31–59", selector[0].getSelectedItem());
                    assertEquals(29, openGrid[0].getCount());
                });

                importFile(pack(2, Color.RED));
                awaitThumbnail(scenario, openGrid[0], "Sticker 1 of 2", Color.RED);
                scenario.onActivity(activity -> {
                    assertEquals(View.GONE, selector[0].getVisibility());
                    assertEquals(2, openGrid[0].getCount());
                });
            }
        } finally {
            store.remove(SOURCE);
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void importsEverySharedArchiveAndDisplaysSampledPreviews() throws Exception {
        var backups = new Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType("application/vnd.stickerfiesta.pack+json").setPackage(context.getPackageName());
        assertNotNull(backups.resolveActivity(context.getPackageManager()));
        var uris = new ArrayList<Uri>();
        String[] titles = {"Audit First", "Audit Second", "Audit Third"};
        byte[] webp = Base64.decode(image(512, Bitmap.CompressFormat.WEBP, Color.BLUE), Base64.DEFAULT);
        var resolver = context.getContentResolver();
        try {
            for (String title : titles) {
                var values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, title + ".zip");
                values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
                Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                assertNotNull(uri);
                uris.add(uri);
                try (var output = resolver.openOutputStream(uri)) {
                    output.write(namedZip(title, webp));
                }
            }
            var shared = new ArrayList<>(uris);
            shared.add(1, Uri.parse("unavailable:///missing.wastickers"));
            var intent = new Intent(Intent.ACTION_SEND_MULTIPLE).setClass(context, MainActivity.class)
                    .setType("application/zip").putParcelableArrayListExtra(Intent.EXTRA_STREAM, shared);
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(intent)) {
                await(() -> Arrays.stream(titles).allMatch(title -> store.list().stream().anyMatch(pack -> title.equals(pack.title()))));
                await(() -> findScreenNode(node -> node.getText() != null
                        && node.getText().toString().contains("Imported 3 of 4 files. 1 failed.\n"
                        + "File 2: Sticker Fiesta could not open this pack file.")) != null);
                await(() -> {
                    boolean[] found = {false};
                    scenario.onActivity(activity -> found[0] = hasSampledSticker(activity.getWindow().getDecorView()));
                    return found[0];
                });
            }
        } finally {
            for (Uri uri : uris) resolver.delete(uri, null, null);
            for (var source : store.list()) {
                if (Arrays.asList(titles).contains(source.title())) store.remove(source.name());
            }
        }
    }

    @Test public void exportsOnlyOriginalStickersAndReadsLegacyStickerCounts() throws Exception {
        store.remove(SOURCE);
        try {
            for (int count : new int[]{1, 2}) {
                importFile(pack(count, Color.BLUE));
                var saved = store.find(SOURCE);
                assertEquals(count, saved.stickerCount());
                assertEquals(3, saved.packs().get(0).stickers().size());
                var exported = readStagedTransfer(saved);
                assertEquals(count, exported.getJSONArray("stickers").length());
            }
            var index = store.mediaDirectory(SOURCE).toPath().getParent().resolve("index.json");
            var legacy = new JSONObject(new String(Files.readAllBytes(index), StandardCharsets.UTF_8));
            legacy.remove("sticker_count");
            Files.write(index, legacy.toString().getBytes(StandardCharsets.UTF_8));
            assertEquals(3, store.find(SOURCE).stickerCount());
        } finally {
            store.remove(SOURCE);
        }
    }

    private JSONObject readStagedTransfer(PackStore.Source source) throws Exception {
        try (var export = PackFile.stageExport(context, store, source, PackFile.ExportPurpose.TRANSFER)) {
            return new JSONObject(new String(Files.readAllBytes(export.path()), StandardCharsets.UTF_8));
        }
    }

    private static void await(BooleanSupplier ready) {
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        while (!ready.getAsBoolean()) {
            assertTrue("Timed out waiting for the import flow", SystemClock.elapsedRealtime() < deadline);
            SystemClock.sleep(50);
        }
    }

    private static void clickScreenButton(String label) {
        await(() -> {
            var button = findScreenNode(node -> buttonMatches(node, label));
            return button != null && button.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        });
    }

    private static void clickScreenChoice(String label) {
        await(() -> {
            var option = findScreenNode(node -> label.contentEquals(String.valueOf(node.getText())));
            for (; option != null; option = option.getParent()) {
                if (option.isClickable()) return option.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            return false;
        });
    }

    private static boolean buttonMatches(AccessibilityNodeInfo node, String label) {
        return node.isClickable() && label.equalsIgnoreCase(String.valueOf(node.getText()));
    }

    private static AccessibilityNodeInfo findScreenNode(Predicate<AccessibilityNodeInfo> match) {
        var device = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        var accessibility = device.getServiceInfo();
        int windowAccess = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        if ((accessibility.flags & windowAccess) == 0) {
            accessibility.flags |= windowAccess;
            device.setServiceInfo(accessibility);
        }
        for (var window : device.getWindows()) {
            var result = findScreenNode(window.getRoot(), match);
            if (result != null) return result;
        }
        return null;
    }

    private static AccessibilityNodeInfo findScreenNode(AccessibilityNodeInfo node, Predicate<AccessibilityNodeInfo> match) {
        if (node == null || match.test(node)) return node;
        for (int index = 0; index < node.getChildCount(); index++) {
            var result = findScreenNode(node.getChild(index), match);
            if (result != null) return result;
        }
        return null;
    }

    private static boolean hasSampledSticker(View view) {
        if (view instanceof ImageView image && image.getDrawable() instanceof BitmapDrawable drawable) {
            return image.getTag() instanceof java.io.File && drawable.getBitmap().getWidth() == 128;
        }
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                if (hasSampledSticker(group.getChildAt(index))) return true;
            }
        }
        return false;
    }

    private static View findView(View view, Predicate<View> match) {
        if (match.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                var matchInChild = findView(group.getChildAt(index), match);
                if (matchInChild != null) return matchInChild;
            }
        }
        return null;
    }

    private static View findText(View root, String value) {
        return findView(root, view -> value.contentEquals(String.valueOf(view.getContentDescription()))
                || (view instanceof TextView text && value.contentEquals(text.getText())));
    }

    private static View windowWithText(String text) {
        for (var window : WindowInspector.getGlobalWindowViews()) if (findText(window, text) != null) return window;
        return null;
    }

    private static void openDetails(ActivityScenario<MainActivity> scenario, String title) {
        await(() -> {
            boolean[] opened = {false};
            scenario.onActivity(activity -> {
                View heading = findText(activity.getWindow().getDecorView(), title);
                if (heading != null) opened[0] = ((View) heading.getParent()).performClick();
            });
            return opened[0];
        });
    }

    private static GridView findStickerGrid() {
        for (var window : WindowInspector.getGlobalWindowViews()) {
            if (findView(window, view -> view instanceof GridView) instanceof GridView grid) return grid;
        }
        return null;
    }

    private static void awaitThumbnail(ActivityScenario<MainActivity> scenario, GridView grid,
                                       String description, int color) {
        await(() -> {
            boolean[] loaded = {false};
            scenario.onActivity(activity -> {
                var cell = findView(grid, view -> view instanceof ImageView
                        && String.valueOf(view.getContentDescription()).startsWith(description));
                if (cell instanceof ImageView image && image.getDrawable() instanceof BitmapDrawable drawable) {
                    assertEquals(128, drawable.getBitmap().getWidth());
                    int pixel = drawable.getBitmap().getPixel(0, 0);
                    loaded[0] = Math.abs(Color.red(pixel) - Color.red(color)) < 30
                            && Math.abs(Color.green(pixel) - Color.green(color)) < 30
                            && Math.abs(Color.blue(pixel) - Color.blue(color)) < 30;
                }
            });
            return loaded[0];
        });
    }

    private static byte[] namedZip(String title, byte[] webp) throws IOException {
        Map<String, byte[]> entries = new HashMap<>();
        entries.put("title.txt", title.getBytes(StandardCharsets.UTF_8));
        entries.put("01.webp", webp);
        return zip(entries);
    }

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        return zip(entries, null);
    }

    private static byte[] zip(Map<String, byte[]> entries, String comment) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            if (comment != null) zip.setComment(comment);
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private PackStore.Source importFile(JSONObject pack) throws IOException {
        return PackFile.importPack(context, packInput(pack));
    }

    private static JSONObject pack(int count, int color) throws Exception {
        var stickers = new JSONArray();
        String webp = image(512, Bitmap.CompressFormat.WEBP, color);
        for (int i = 0; i < count; i++) {
            stickers.put(new JSONObject().put("data", webp).put("emojis", new JSONArray().put("🥁").put("🎶")));
        }
        return new JSONObject().put("schema", 1).put("id", ID).put("title", "Test Pack")
                .put("publisher", "Test Publisher").put("animated", false)
                .put("cover", image(96, Bitmap.CompressFormat.PNG, color)).put("stickers", stickers);
    }

    private static String image(int size, Bitmap.CompressFormat format, int color) {
        Bitmap image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        try {
            image.eraseColor(color);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            assertTrue(image.compress(format, 85, output));
            return Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP);
        } finally {
            image.recycle();
        }
    }
}
