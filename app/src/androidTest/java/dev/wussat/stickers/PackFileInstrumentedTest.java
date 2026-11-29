package dev.wussat.stickers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.security.NetworkSecurityPolicy;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@RunWith(AndroidJUnit4.class)
public class PackFileInstrumentedTest {
    private static final String ID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String SOURCE = "file_" + ID;
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final PackStore store = new PackStore(context);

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
            var exported = new JSONObject(new String(PackFile.exportPack(store, source), StandardCharsets.UTF_8));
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

    @Test public void networkPolicyAllowsLocalCleartextOnly() {
        var policy = NetworkSecurityPolicy.getInstance();
        for (String host : new String[]{"localhost", "127.0.0.1", "10.0.2.2", "[::1]"}) {
            assertTrue(host, policy.isCleartextTrafficPermitted(host));
        }
        assertFalse(policy.isCleartextTrafficPermitted("stickers.example.com"));
        assertFalse(policy.isCleartextTrafficPermitted("subdomain.localhost"));
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    public void importsEverySharedArchiveAndDisplaysSampledPreviews() throws Exception {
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
            var intent = new Intent(Intent.ACTION_SEND_MULTIPLE).setClass(context, MainActivity.class)
                    .setType("application/zip").putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(intent)) {
                await(() -> Arrays.stream(titles).allMatch(title -> store.list().stream().anyMatch(pack -> title.equals(pack.title()))));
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
                var exported = new JSONObject(new String(PackFile.exportPack(store, saved), StandardCharsets.UTF_8));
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

    private static void await(BooleanSupplier ready) {
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        while (!ready.getAsBoolean()) {
            assertTrue("Timed out waiting for archive import or preview", SystemClock.elapsedRealtime() < deadline);
            SystemClock.sleep(50);
        }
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

    private static byte[] namedZip(String title, byte[] webp) throws IOException {
        Map<String, byte[]> entries = new HashMap<>();
        entries.put("title.txt", title.getBytes(StandardCharsets.UTF_8));
        entries.put("01.webp", webp);
        return zip(entries);
    }

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private PackStore.Source importFile(JSONObject pack) throws IOException {
        byte[] bytes = pack.toString().getBytes(StandardCharsets.UTF_8);
        return PackFile.importPack(context, new ByteArrayInputStream(bytes));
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
