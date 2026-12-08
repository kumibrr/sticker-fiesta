package dev.stickerfiesta.stickers;

import org.junit.Test;
import java.util.List;
import java.util.stream.IntStream;
import static org.junit.Assert.*;

public class PackRulesTest {
    @Test public void splitsEveryValidCountWithoutLosingOrderOrLeavingAnInvalidTail() {
        for (int count = 3; count <= 200; count++) {
            List<Integer> source = IntStream.range(0, count).boxed().toList();
            var parts = PackRules.split(source);
            assertEquals((count + 29) / 30, parts.size());
            assertEquals(source, parts.stream().flatMap(List::stream).toList());
            assertTrue(parts.stream().allMatch(part -> part.size() >= 3 && part.size() <= 30));
        }
    }

    @Test public void meetsWhatsAppsMinimumWithoutDroppingTheOriginals() {
        assertEquals(List.of(List.of(1, 1, 1)), PackRules.split(List.of(1)));
        assertEquals(List.of(List.of(1, 2, 2)), PackRules.split(List.of(1, 2)));
        assertThrows(IllegalArgumentException.class, () -> PackRules.split(List.of()));
    }

    @Test public void hashesAreFramedAndDeterministic() {
        assertEquals(PackRules.digest("one", "two"), PackRules.digest("one", "two"));
        assertNotEquals(PackRules.digest("a", "bc"), PackRules.digest("ab", "c"));
        assertNotEquals(PackRules.digest("one", "two"), PackRules.digest("two", "one"));
        assertEquals(64, PackRules.digest("😀").length());
    }
}
