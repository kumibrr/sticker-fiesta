package dev.wussat.stickers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.Base64;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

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
