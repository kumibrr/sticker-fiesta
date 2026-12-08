package dev.stickerfiesta.stickers;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class SharedPackLink {
    private static final String TELEGRAM_HOST = "(?:t\\.me|telegram\\.me|telegram\\.dog)";
    private static final Pattern SHARED_URL = Pattern.compile(
            "(?:^|[\\s<\\[({\"'“‘])((?:https?://|tg://|matrix:!|[a-z0-9-]+(?:\\.[a-z0-9-]+)+/)"
                    + "[^\\s<>\\[\\]{}()\"'“”‘’,…]+)", Pattern.CASE_INSENSITIVE);
    private static final String DISCORD_ID = "[1-9][0-9]{0,19}";
    private static final Pattern DISCORD_SERVER = Pattern.compile(
            "^(?:https://)?(?:(?:ptb|canary)\\.)?discord\\.com/channels/" + DISCORD_ID
                    + "(?:/" + DISCORD_ID + "){0,2}/?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TELEGRAM = Pattern.compile(
            "^(?:(?:https?://)?" + TELEGRAM_HOST + "/addstickers/[a-z0-9_]{1,64}/?(?:[?#]\\S*)?"
                    + "|tg://addstickers\\?set=[a-z0-9_]{1,64}(?:&\\S*)?)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SIGNAL = Pattern.compile("^https?://signal\\.art/addstickers/?(?:#\\S*)?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MATRIX = Pattern.compile("^matrix:![^\\s]+$", Pattern.CASE_INSENSITIVE);

    record Route(String provider, String reference) {}

    static String find(String text, Predicate<String> matches) {
        if (text == null) return null;
        String trimmed = text.trim();
        if (matches.test(trimmed)) return trimmed;
        String selected = null;
        for (String candidate : candidates(trimmed)) {
            if (!matches.test(candidate)) continue;
            if (selected != null) return null;
            selected = candidate;
        }
        return selected;
    }

    static Route resolve(String text) {
        String trimmed = text.trim();
        Route exact = route(trimmed);
        if (exact != null) return exact;
        Route selected = null;
        for (String candidate : candidates(trimmed)) {
            Route current = route(candidate);
            if (current == null) continue;
            if (selected != null) throw new IllegalArgumentException("Share one sticker pack link at a time.");
            selected = current;
        }
        return selected;
    }

    private static Route route(String link) {
        if (WhatsAppPackClient.isWhatsAppLink(link)) return new Route("whatsapp", link);
        if (DISCORD_SERVER.matcher(link).matches()) return new Route("discord", link);
        if (SIGNAL.matcher(link).matches()) return new Route("signal", link);
        if (MATRIX.matcher(link).matches()) return new Route("matrix", link);
        if (TELEGRAM.matcher(link).matches()) return new Route("telegram", link);
        return null;
    }

    private static List<String> candidates(String text) {
        List<String> candidates = new ArrayList<>();
        Matcher links = SHARED_URL.matcher(text);
        while (links.find()) candidates.add(links.group(1).replaceFirst("[.!;:]+$", ""));
        return candidates;
    }

    private SharedPackLink() {}
}
