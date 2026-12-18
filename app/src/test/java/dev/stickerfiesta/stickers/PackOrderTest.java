package dev.stickerfiesta.stickers;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class PackOrderTest {
    private record Row(String name, String title, boolean hasPacks) {}

    @Test public void preservesSavedOrderAcrossReadyAndPendingPacks() {
        var ready = List.of(
                new Row("zeta_pack", "Zeta", true),
                new Row("alpha_pack", "Alpha", true));
        var pending = List.of(
                new ServerClient.TrackedBotPack(1, "telegram", "beta_pack", "Beta", true, 12, "/api/telegram/cover/beta_pack"));

        var merged = PackOrder.mergeAndSort(
                ready, Row::name, Row::title, Row::hasPacks,
                pending, List.of("beta_pack", "zeta_pack", "alpha_pack"));

        assertEquals(3, merged.size());
        assertEquals("beta_pack", merged.get(0).key());
        assertTrue(merged.get(0).isPending());
        assertEquals("zeta_pack", merged.get(1).key());
        assertFalse(merged.get(1).isPending());
        assertEquals("alpha_pack", merged.get(2).key());
        assertFalse(merged.get(2).isPending());
    }

    @Test public void suppressesEmptyLocalPlaceholderWhileRemotePackIsPending() {
        var ready = List.of(
                new Row("cats_pack", "cats_pack", false),
                new Row("dogs_pack", "Dogs", true));
        var pending = List.of(
                new ServerClient.TrackedBotPack(1, "telegram", "cats_pack", "Cute Cats", true, 24, "/api/telegram/cover/cats_pack"));

        var merged = PackOrder.mergeAndSort(
                ready, Row::name, Row::title, Row::hasPacks,
                pending, List.of("cats_pack", "dogs_pack"));

        assertEquals(2, merged.size());
        assertEquals("cats_pack", merged.get(0).key());
        assertTrue(merged.get(0).isPending());
        assertEquals("Cute Cats", merged.get(0).title());
        assertEquals("dogs_pack", merged.get(1).key());
        assertFalse(merged.get(1).isPending());
    }

    @Test public void replacesPendingPackOnceLocalPackIsReady() {
        var ready = List.of(new Row("cats_pack", "Cute Cats", true));
        var pending = List.of(
                new ServerClient.TrackedBotPack(1, "telegram", "cats_pack", "Cute Cats", true, 24, "/api/telegram/cover/cats_pack"));

        var merged = PackOrder.mergeAndSort(
                ready, Row::name, Row::title, Row::hasPacks,
                pending, List.of("cats_pack"));

        assertEquals(1, merged.size());
        assertEquals("cats_pack", merged.get(0).key());
        assertFalse(merged.get(0).isPending());
    }
}
