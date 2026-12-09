package dev.stickerfiesta.stickers;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.IOException;
import java.util.UUID;

final class WhatsAppResumeStore {
    private static final Object LOCK = new Object();
    private final Context context;
    private volatile SharedPreferences preferences;

    record Attempt(String source, String value, String previous) {}

    WhatsAppResumeStore(Context context) {
        this.context = context.getApplicationContext();
    }

    private SharedPreferences preferences() {
        SharedPreferences current = preferences;
        if (current == null) {
            current = context.getSharedPreferences("whatsapp_resume", Context.MODE_PRIVATE);
            preferences = current;
        }
        return current;
    }

    String clientFor(String source) {
        String value = preferences().getString(source, "");
        int separator = value.indexOf(':');
        return separator < 0 ? null : value.substring(0, separator);
    }

    String revisionFor(String source, String client) {
        String[] parts = preferences().getString(source, "").split(":", 3);
        return parts.length == 3 && client.equals(parts[0]) ? parts[2] : null;
    }

    Attempt remember(String source, String client, String revision) throws IOException {
        synchronized (LOCK) {
            String previous = preferences().getString(source, null);
            // Keep the revision that started this import until progress completes or review is acknowledged.
            String originalRevision = revisionFor(source, client);
            String value = client + ":" + UUID.randomUUID() + ":"
                    + (originalRevision == null ? revision : originalRevision);
            Attempt attempt = new Attempt(source, value, previous);
            if (!preferences().edit().putString(source, value).commit()) {
                restore(attempt);
                throw new IOException("Could not save WhatsApp import shortcut");
            }
            return attempt;
        }
    }

    void restore(Attempt attempt) {
        if (attempt == null) return;
        synchronized (LOCK) {
            if (attempt.value().equals(preferences().getString(attempt.source(), null))) {
                preferences().edit().putString(attempt.source(), attempt.previous()).apply();
            }
        }
    }

    void clear(String source, String client) {
        synchronized (LOCK) {
            if (client.equals(clientFor(source))) clear(source);
        }
    }

    void clear(String source) {
        synchronized (LOCK) {
            preferences().edit().remove(source).apply();
        }
    }
}
