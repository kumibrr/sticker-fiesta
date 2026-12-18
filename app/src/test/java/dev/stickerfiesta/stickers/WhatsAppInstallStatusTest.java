package dev.stickerfiesta.stickers;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.List;

import org.junit.Test;

public class WhatsAppInstallStatusTest {
    @Test public void showsConfirmedStickersWhenTheShorterPartIsAddedFirst() {
        var first = part(28, WhatsAppInstallStatus.NOT_ADDED);
        var second = part(3, WhatsAppInstallStatus.ADDED);

        assertEquals("3 of 31 stickers added to WhatsApp",
                WhatsAppInstallStatus.progressLabel(List.of(first, second), "WhatsApp"));
        assertEquals(0, WhatsAppInstallStatus.firstNotAddedPartIndex(List.of(first, second)));
        assertArrayEquals(new String[]{"Part 1 · Stickers 1–28 · Add to WhatsApp", "Part 2 · Stickers 29–31 · Added"},
                WhatsAppInstallStatus.partLabels(List.of(first, second), "WhatsApp", false));
        assertEquals("Part 2 · Stickers 29–31 · Review in WhatsApp",
                WhatsAppInstallStatus.partLabels(List.of(first, second), "WhatsApp", true)[1]);
        assertEquals("31 of 31 stickers added to WhatsApp",
                WhatsAppInstallStatus.progressLabel(List.of(part(28, WhatsAppInstallStatus.ADDED), second), "WhatsApp"));
        assertEquals(-1, WhatsAppInstallStatus.firstNotAddedPartIndex(
                List.of(part(28, WhatsAppInstallStatus.ADDED), second)));
    }

    @Test public void distinguishesUnavailableResultsFromConfirmedStickers() {
        var first = part(28, WhatsAppInstallStatus.UNKNOWN);
        var second = part(3, WhatsAppInstallStatus.ADDED);

        assertEquals("3 of 31 stickers confirmed in WhatsApp Business",
                WhatsAppInstallStatus.progressLabel(List.of(first, second), "WhatsApp Business"));
        assertEquals("Part 1 · Stickers 1–28 · Add (status unavailable)",
                WhatsAppInstallStatus.partLabels(List.of(first, second), "WhatsApp Business", false)[0]);
        assertEquals(-1, WhatsAppInstallStatus.firstNotAddedPartIndex(List.of(first, second)));
        assertEquals(2, WhatsAppInstallStatus.firstNotAddedPartIndex(
                List.of(first, second, part(30, WhatsAppInstallStatus.NOT_ADDED),
                        part(3, WhatsAppInstallStatus.NOT_ADDED))));
    }

    @Test public void showsOriginalRangesAfterUnevenPartSplits() {
        var parts = List.of(part(30, WhatsAppInstallStatus.NOT_ADDED), part(30, WhatsAppInstallStatus.ADDED),
                part(29, WhatsAppInstallStatus.NOT_ADDED), part(3, WhatsAppInstallStatus.ADDED));

        assertArrayEquals(new String[]{"Part 1 · Stickers 1–30 · Add to WhatsApp",
                        "Part 2 · Stickers 31–60 · Added", "Part 3 · Stickers 61–89 · Add to WhatsApp",
                        "Part 4 · Stickers 90–92 · Added"},
                WhatsAppInstallStatus.partLabels(parts, "WhatsApp", false));
    }

    @Test public void onlyOpensSelectionsThatStillMatchTheLibrary() {
        var oldFirst = new PackStore.Pack("pack-static-1", "Fiesta Tickets (1/2)", "first",
                false, "tray.png", part(28, WhatsAppInstallStatus.ADDED).pack().stickers());
        var removed = new PackStore.Pack("pack-static-2", "Fiesta Tickets (2/2)", "second",
                false, "tray.png", part(3, WhatsAppInstallStatus.NOT_ADDED).pack().stickers());
        var revised = new PackStore.Pack(oldFirst.id(), "Fiesta Tickets", "revised",
                false, "tray.png", part(5, WhatsAppInstallStatus.NOT_ADDED).pack().stickers());
        var current = new PackStore.Source("pack", "Fiesta Tickets", 1, "", 1, List.of(revised));

        assertTrue(WhatsAppInstallStatus.isCurrentPart(current, revised));
        assertFalse(WhatsAppInstallStatus.isCurrentPart(current, oldFirst));
        assertFalse(WhatsAppInstallStatus.isCurrentPart(current, removed));
        assertFalse(WhatsAppInstallStatus.isCurrentPart(null, oldFirst));
    }

    @Test public void reviewsAChangedCollectionEvenWhenWhatsAppReportsAllPartIdsAdded() {
        var first = part(28, WhatsAppInstallStatus.ADDED);
        var oldLast = new PackStore.Pack("last", "Fiesta Tickets (2/2)", "old", false,
                "tray.png", part(3, WhatsAppInstallStatus.ADDED).pack().stickers());
        var newLast = new PackStore.Pack(oldLast.id(), oldLast.title(), "new", false,
                oldLast.tray(), part(4, WhatsAppInstallStatus.ADDED).pack().stickers());
        var addedLast = new WhatsAppInstallStatus.Part(oldLast, WhatsAppInstallStatus.ADDED);
        String beganWith = WhatsAppInstallStatus.revision(List.of(first.pack(), oldLast));

        assertEquals(WhatsAppInstallStatus.ReturnState.COMPLETE,
                WhatsAppInstallStatus.returningState(List.of(first, addedLast), beganWith));
        assertEquals(WhatsAppInstallStatus.ReturnState.REVIEW_UPDATE, WhatsAppInstallStatus.returningState(
                List.of(first, new WhatsAppInstallStatus.Part(newLast, WhatsAppInstallStatus.ADDED)), beganWith));
        assertEquals(WhatsAppInstallStatus.ReturnState.SHOW_PROGRESS, WhatsAppInstallStatus.returningState(
                List.of(first, new WhatsAppInstallStatus.Part(oldLast, WhatsAppInstallStatus.NOT_ADDED)), beganWith));
        assertEquals(WhatsAppInstallStatus.ReturnState.COMPLETE,
                WhatsAppInstallStatus.returningState(List.of(first, addedLast), null));
    }

    @Test public void formatsRowStatusLabelsMatchingIos() {
        assertEquals("Ready to add", WhatsAppInstallStatus.rowStatusLabel(List.of(
                part(20, WhatsAppInstallStatus.NOT_ADDED))));
        assertEquals("Added to WhatsApp", WhatsAppInstallStatus.rowStatusLabel(List.of(
                part(20, WhatsAppInstallStatus.ADDED))));
        assertEquals("20 of 31 stickers added", WhatsAppInstallStatus.rowStatusLabel(List.of(
                part(20, WhatsAppInstallStatus.ADDED),
                part(11, WhatsAppInstallStatus.NOT_ADDED))));
    }

    private static WhatsAppInstallStatus.Part part(int count, WhatsAppInstallStatus status) {
        var stickers = Collections.nCopies(count, new PackStore.Sticker("sticker.webp", "🎫"));
        var pack = new PackStore.Pack("part", "Fiesta Tickets", "1", false, "tray.png", stickers);
        return new WhatsAppInstallStatus.Part(pack, status);
    }
}
