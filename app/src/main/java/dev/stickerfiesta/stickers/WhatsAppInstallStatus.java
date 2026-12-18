package dev.stickerfiesta.stickers;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

enum WhatsAppInstallStatus {
    ADDED, NOT_ADDED, UNKNOWN;

    enum ReturnState { SHOW_PROGRESS, COMPLETE, REVIEW_UPDATE }

    record Part(PackStore.Pack pack, WhatsAppInstallStatus status) {
        int stickerCount() {
            return pack.stickers().size();
        }

        String label(int number, int firstSticker, String clientName, boolean reviewUpdate) {
            String action = switch (status) {
                case ADDED -> reviewUpdate ? "Review in " + clientName : "Added";
                case NOT_ADDED -> "Add to " + clientName;
                case UNKNOWN -> "Add (status unavailable)";
            };
            int lastSticker = firstSticker + stickerCount() - 1;
            return "Part " + number + " · Stickers " + firstSticker + "–" + lastSticker + " · " + action;
        }
    }

    static String[] partLabels(List<Part> parts, String clientName, boolean reviewUpdate) {
        String[] labels = new String[parts.size()];
        int firstSticker = 1;
        for (int index = 0; index < parts.size(); index++) {
            Part part = parts.get(index);
            labels[index] = part.label(index + 1, firstSticker, clientName, reviewUpdate);
            firstSticker += part.stickerCount();
        }
        return labels;
    }

    static boolean isCurrentPart(PackStore.Source source, PackStore.Pack selected) {
        return source != null && source.packs().contains(selected);
    }

    static String revision(List<PackStore.Pack> packs) {
        List<String> fields = new ArrayList<>();
        for (PackStore.Pack part : packs) {
            fields.add(part.id());
            fields.add(part.version());
        }
        return PackRules.digest(fields.toArray(new String[0]));
    }

    static ReturnState returningState(List<Part> parts, String openedRevision) {
        if (openedRevision != null) {
            var packs = parts.stream().map(Part::pack).collect(Collectors.toList());
            if (!openedRevision.equals(revision(packs))) return ReturnState.REVIEW_UPDATE;
        }
        if (!parts.isEmpty() && parts.stream().allMatch(part -> part.status() == ADDED)) {
            return ReturnState.COMPLETE;
        }
        return ReturnState.SHOW_PROGRESS;
    }

    static int firstNotAddedPartIndex(List<Part> parts) {
        for (int index = 0; index < parts.size(); index++) {
            if (parts.get(index).status() == NOT_ADDED) return index;
        }
        return -1;
    }

    static String progressLabel(List<Part> parts, String clientName) {
        int total = 0;
        int added = 0;
        boolean unverified = false;
        for (Part part : parts) {
            int count = part.stickerCount();
            total += count;
            if (part.status() == ADDED) added += count;
            if (part.status() == UNKNOWN) unverified = true;
        }
        return added + " of " + total + " stickers " + (unverified ? "confirmed in " : "added to ") + clientName;
    }

    static String rowStatusLabel(List<Part> parts) {
        int total = 0;
        int added = 0;
        for (Part part : parts) {
            int count = part.stickerCount();
            total += count;
            if (part.status() == ADDED) added += count;
        }
        if (added == 0) return "Ready to add";
        if (total > 0 && added >= total) return "Added to WhatsApp";
        return added + " of " + total + " stickers added";
    }

    static WhatsAppInstallStatus query(ContentResolver resolver, String client, String authority, String packId) {
        try (Cursor cursor = resolver.query(queryUri(client, authority, packId), null, null, null, null)) {
            return fromCursor(cursor);
        } catch (RuntimeException unavailable) {
            // Older clients and clients that can't respond leave the part available to add.
            return UNKNOWN;
        }
    }

    static Uri queryUri(String client, String authority, String packId) {
        return new Uri.Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(client + ".provider.sticker_whitelist_check")
                .appendPath("is_whitelisted")
                .appendQueryParameter("authority", authority)
                .appendQueryParameter("identifier", packId)
                .build();
    }

    static WhatsAppInstallStatus fromCursor(Cursor cursor) {
        if (cursor == null || !cursor.moveToFirst()) return UNKNOWN;
        int index = cursor.getColumnIndex("result");
        if (index < 0 || cursor.isNull(index)) return UNKNOWN;
        return switch (cursor.getString(index)) {
            case "1" -> ADDED;
            case "0" -> NOT_ADDED;
            default -> UNKNOWN;
        };
    }
}
