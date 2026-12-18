package dev.stickerfiesta.stickers;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public final class StickerKeyboardServiceTest {
    @Test
    public void prefersWebpWhenSupportedOrWildcard() {
        assertEquals("image/webp", StickerKeyboardService.chooseTargetMime(new String[]{"image/png", "image/webp"}, false));
        assertEquals("image/webp", StickerKeyboardService.chooseTargetMime(new String[]{"image/*"}, true));
        assertEquals("image/webp", StickerKeyboardService.chooseTargetMime(new String[]{"*/*"}, false));
    }

    @Test
    public void fallsBackToGifForAnimatedAndPngForStatic() {
        assertEquals("image/gif", StickerKeyboardService.chooseTargetMime(new String[]{"image/png", "image/gif"}, true));
        assertEquals("image/png", StickerKeyboardService.chooseTargetMime(new String[]{"image/png", "image/gif"}, false));
        assertEquals("image/gif", StickerKeyboardService.chooseTargetMime(new String[]{"image/gif"}, false));
    }

    @Test
    public void returnsNullWhenNoImageTypesAccepted() {
        assertNull(StickerKeyboardService.chooseTargetMime(null, false));
        assertNull(StickerKeyboardService.chooseTargetMime(new String[0], true));
        assertNull(StickerKeyboardService.chooseTargetMime(new String[]{"text/plain"}, false));
    }
}
