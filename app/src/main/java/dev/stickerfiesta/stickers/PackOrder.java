package dev.stickerfiesta.stickers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure ordering and pending-to-ready unification helper for the pack library.
 * Keeps pack positions stable across incremental syncs and suppresses intermediate
 * empty local placeholder entries while a remote pack is still downloading.
 */
final class PackOrder {
    record UnifiedItem<R>(String key, String title, R ready, ServerClient.TrackedBotPack pending) {
        boolean isPending() {
            return pending != null;
        }
    }

    static <R> List<UnifiedItem<R>> mergeAndSort(
            List<R> readyRows,
            java.util.function.Function<R, String> keyOf,
            java.util.function.Function<R, String> titleOf,
            java.util.function.Predicate<R> hasPacks,
            List<ServerClient.TrackedBotPack> pendingPacks,
            List<String> savedOrder) {

        Set<String> pendingKeys = new HashSet<>();
        for (ServerClient.TrackedBotPack pack : pendingPacks) {
            pendingKeys.add(normalizeKey(pack.reference()));
        }

        List<UnifiedItem<R>> items = new ArrayList<>(readyRows.size() + pendingPacks.size());
        Set<String> readyKeys = new HashSet<>();
        for (R row : readyRows) {
            String key = normalizeKey(keyOf.apply(row));
            // Suppress intermediate empty local placeholder while the remote pack is still downloading.
            if (!hasPacks.test(row) && pendingKeys.contains(key)) {
                continue;
            }
            readyKeys.add(key);
            items.add(new UnifiedItem<>(key, titleOf.apply(row), row, null));
        }

        for (ServerClient.TrackedBotPack pack : pendingPacks) {
            String key = normalizeKey(pack.reference());
            if (readyKeys.contains(key)) continue;
            items.add(new UnifiedItem<>(key, pack.title(), null, pack));
        }

        Map<String, Integer> rank = new HashMap<>(savedOrder.size());
        for (int i = 0; i < savedOrder.size(); i++) {
            rank.putIfAbsent(normalizeKey(savedOrder.get(i)), i);
        }

        items.sort(Comparator
                .<UnifiedItem<R>>comparingInt(item -> rank.getOrDefault(item.key(), Integer.MAX_VALUE))
                .thenComparing(UnifiedItem::title, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(UnifiedItem::key));

        return Collections.unmodifiableList(items);
    }

    static String normalizeKey(String key) {
        return key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    }

    private PackOrder() {}
}
