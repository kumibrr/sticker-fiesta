package dev.stickerfiesta.stickers;

import java.util.ArrayList;
import java.util.List;

final class ImportBatch {
    enum Outcome { IMPORTED, FAILED, CANCELED }

    record Status(String text, boolean error) {}

    private final int total;
    private final List<String> failureDetails = new ArrayList<>();
    private int imported;
    private int failed;
    private int canceled;

    ImportBatch(int total) {
        this.total = total;
    }

    Item item(int index) {
        return new Item("File " + (index + 1));
    }

    static String displayFilename(String name) {
        return compact(name, 120);
    }

    private static String compact(String raw, int limit) {
        String text = raw.replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]", "").trim();
        return text.codePointCount(0, text.length()) <= limit
                ? text : text.substring(0, text.offsetByCodePoints(0, limit)) + "…";
    }

    final class Item {
        private String filename;
        private Status result;

        private Item(String filename) {
            this.filename = filename;
        }

        void setFilename(String raw) {
            String name = displayFilename(raw);
            if (!name.isEmpty()) filename = name;
        }

        Status finish(Outcome outcome, String message) {
            if (result != null) return result;
            switch (outcome) {
                case IMPORTED -> imported++;
                case CANCELED -> canceled++;
                case FAILED -> {
                    failed++;
                    if (failureDetails.size() < 3) failureDetails.add(filename + ": " + compact(message, 180));
                }
            }
            if (imported + canceled + failed < total) {
                result = new Status(message, outcome == Outcome.FAILED);
                return result;
            }
            StringBuilder summary = new StringBuilder("Imported " + imported + " of " + total + " files.");
            if (canceled > 0) summary.append(" ").append(canceled).append(" canceled.");
            if (failed > 0) summary.append(" ").append(failed).append(" failed.");
            for (String detail : failureDetails) summary.append("\n").append(detail);
            result = new Status(summary.toString(), failed > 0);
            return result;
        }
    }
}
