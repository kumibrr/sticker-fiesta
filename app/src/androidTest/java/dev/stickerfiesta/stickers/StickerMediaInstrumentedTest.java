package dev.stickerfiesta.stickers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.drawable.AnimatedImageDrawable;
import android.os.Build;

import androidx.annotation.RequiresApi;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;

@RunWith(AndroidJUnit4.class)
public final class StickerMediaInstrumentedTest {
    private File directory;

    @Before
    public void makeDirectory() throws Exception {
        File cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        directory = Files.createTempDirectory(cache.toPath(), "sticker-media-test-").toFile();
    }

    @After
    public void removeDirectory() throws Exception {
        if (directory == null) {
            return;
        }
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                Files.delete(file.toPath());
            }
        }
        Files.delete(directory.toPath());
    }

    @Test
    public void fitsRectangularPngIntoTransparentStaticWebpAndTray() throws Exception {
        File sticker = new File(directory, "static.webp");
        StickerMedia.convert(redRectangle(), "source.png", sticker, false);

        assertTrue(sticker.length() > 0 && sticker.length() <= 100_000);
        Bitmap result = BitmapFactory.decodeFile(sticker.getPath());
        assertNotNull(result);
        try {
            assertEquals(512, result.getWidth());
            assertEquals(512, result.getHeight());
            assertEquals(0, Color.alpha(result.getPixel(0, 0)));
            assertTrue(Color.red(result.getPixel(256, 256)) > 150);
        } finally {
            result.recycle();
        }
        checkTray(sticker);
    }

    @Test
    public void exportsClipboardGifAndOriginalWebp() throws Exception {
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File animation = new File(directory, "held.webp");
        StickerMedia.convert(redRectangle(), "source.png", animation, true);
        File gif = StickerShare.prepare(context, animation, true);
        File original = StickerShare.prepare(context, animation, false);
        try {
            assertNotNull(BitmapFactory.decodeFile(gif.getPath()));
            assertEquals("GIF", new String(Files.readAllBytes(gif.toPath()), 0, 3, java.nio.charset.StandardCharsets.US_ASCII));
            org.junit.Assert.assertArrayEquals(Files.readAllBytes(animation.toPath()), Files.readAllBytes(original.toPath()));
            var uri = androidx.core.content.FileProvider.getUriForFile(context, context.getPackageName() + ".share", original);
            assertEquals("image/webp", context.getContentResolver().getType(uri));
        } finally {
            gif.delete();
            original.delete();
        }
    }

    @Test
    public void keepsStillArtworkWhenAddingItToAnAnimatedPack() throws Exception {
        byte[] source = redRectangle();
        File still = new File(directory, "static.webp");
        File animation = new File(directory, "held.webp");
        StickerMedia.convert(source, "source.png", still, false);
        StickerMedia.convert(source, "source.png", animation, true);

        assertTrue(AnimatedWebp.isValid(Files.readAllBytes(animation.toPath())));
        Bitmap original = BitmapFactory.decodeFile(still.getPath());
        Bitmap frame = decodeAnimated(animation);
        try {
            assertTrue(original.sameAs(frame));
        } finally {
            original.recycle();
            frame.recycle();
        }
        checkTray(animation);
    }

    @Test
    public void preservesMotionAndAlphaFromTelegramVectorSticker() throws Exception {
        checkAnimation("moving-circle.tgs", 120, 256);
    }

    @Test
    public void keepsStationaryTelegramVectorInTheAnimatedPack() throws Exception {
        checkAnimation("still-circle.tgs", 120, 256);
    }

    @Test
    public void preservesMotionAndAlphaFromTelegramVp9Sticker() throws Exception {
        checkAnimation("moving-circle.webm", 50, 180);
    }

    private void checkAnimation(String asset, int x, int y) throws Exception {
        ByteArrayOutputStream source = new ByteArrayOutputStream();
        try (InputStream input = InstrumentationRegistry.getInstrumentation().getContext().getAssets()
                .open(asset)) {
            byte[] buffer = new byte[4096];
            for (int length = input.read(buffer); length != -1; length = input.read(buffer)) {
                source.write(buffer, 0, length);
            }
        }

        File sticker = new File(directory, "animated.webp");
        StickerMedia.convert(source.toByteArray(), asset, sticker, true);

        assertTrue(sticker.length() > 0 && sticker.length() <= 500_000);
        assertTrue(AnimatedWebp.isValid(Files.readAllBytes(sticker.toPath())));
        Bitmap frame = decodeAnimated(sticker);
        try {
            assertEquals(512, frame.getWidth());
            assertEquals(512, frame.getHeight());
            assertEquals(0, Color.alpha(frame.getPixel(0, 0)));
            int foregroundAlpha = Color.alpha(frame.getPixel(x, y));
            assertTrue("Foreground alpha for " + asset + " was " + foregroundAlpha,
                    foregroundAlpha >= 140 && foregroundAlpha <= 220);
        } finally {
            frame.recycle();
        }
        checkTray(sticker);
    }

    private Bitmap decodeAnimated(File sticker) throws Exception {
        Bitmap frame = Build.VERSION.SDK_INT >= 28
                ? Api28.decodeAnimated(sticker)
                : BitmapFactory.decodeFile(sticker.getPath());
        assertNotNull(frame);
        return frame;
    }

    @RequiresApi(28)
    private static final class Api28 {
        static Bitmap decodeAnimated(File sticker) throws IOException {
            ImageDecoder.Source encoded = ImageDecoder.createSource(sticker);
            assertTrue(ImageDecoder.decodeDrawable(encoded) instanceof AnimatedImageDrawable);
            return ImageDecoder.decodeBitmap(encoded,
                    (decoder, info, input) -> decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE));
        }
    }

    private byte[] redRectangle() {
        Bitmap source = Bitmap.createBitmap(512, 320, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        try {
            source.eraseColor(Color.RED);
            assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, png));
            return png.toByteArray();
        } finally {
            source.recycle();
        }
    }

    private void checkTray(File sticker) throws Exception {
        File tray = new File(directory, "tray.png");
        StickerMedia.tray(sticker, tray);
        assertTrue(tray.length() > 0 && tray.length() <= 50 * 1024);
        Bitmap trayImage = BitmapFactory.decodeFile(tray.getPath());
        assertNotNull(trayImage);
        try {
            assertEquals(96, trayImage.getWidth());
            assertEquals(96, trayImage.getHeight());
        } finally {
            trayImage.recycle();
        }
    }
}
