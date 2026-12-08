package dev.stickerfiesta.stickers;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

final class PackRules {
    static <T> List<List<T>> split(List<T> items) {
        return split(items, List.of());
    }

    static <T> List<List<T>> split(List<T> items, List<PackStore.Pack> previousParts) {
        if (items.isEmpty()) {
            throw new IllegalArgumentException("A sticker pack cannot be empty.");
        }
        if (items.size() < 3) {
            List<T> padded = new ArrayList<>(items);
            T last = items.get(items.size() - 1);
            while (padded.size() < 3) {
                padded.add(last);
            }
            items = padded;
        }
        int partCount = (items.size() + 29) / 30;
        boolean canKeepBoundaries = previousParts.size() == partCount;
        List<List<T>> parts = new ArrayList<>(partCount);
        for (int offset = 0; offset < items.size();) {
            int remaining = items.size() - offset;
            int size = Math.min(remaining, 30);
            if (remaining == 31 || remaining == 32) {
                size = remaining - 3;
            }
            int remainingParts = partCount - parts.size() - 1;
            if (canKeepBoundaries && remainingParts > 0) {
                int oldSize = previousParts.get(parts.size()).stickers().size();
                int tail = remaining - oldSize;
                if (oldSize >= 3 && oldSize <= 30 && tail >= 3 * remainingParts && tail <= 30 * remainingParts) {
                    size = oldSize;
                }
            }
            parts.add(items.subList(offset, offset + size));
            offset += size;
        }
        return parts;
    }

    static String displayName(String title, String suffix) {
        int available = 128 - suffix.length();
        if (title.length() > available) {
            int end = available;
            if (Character.isHighSurrogate(title.charAt(end - 1))) {
                end--;
            }
            title = title.substring(0, end).trim();
        }
        return title + suffix;
    }

    static String digest(String... fields) {
        MessageDigest hash = sha256();
        for (String field : fields) {
            byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
            hash.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            hash.update(bytes);
        }
        return hex(hash.digest());
    }

    static String digest(byte[] bytes) {
        return hex(sha256().digest(bytes));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String hex(byte[] digest) {
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest) {
            hex.append(Character.forDigit((value & 0xff) >>> 4, 16));
            hex.append(Character.forDigit(value & 15, 16));
        }
        return hex.toString();
    }

    private PackRules() {}
}
