package dev.stickerfiesta.stickers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

public class SharedPackLinkTest {
    @Test public void extractsTheDiscordServerReferenceFromSharedText() {
        String link = "https://discord.com/channels/42/99";
        var route = new SharedPackLink.Route("discord", link);
        assertEquals(route, SharedPackLink.resolve("Try this channel: <" + link + ">."));
        assertEquals(route, SharedPackLink.resolve(link + "."));
        String preview = "https://ptb.discord.com/channels/42";
        assertEquals(new SharedPackLink.Route("discord", preview), SharedPackLink.resolve(preview));
        String message = "https://discord.com/channels/42/99/123";
        assertEquals(new SharedPackLink.Route("discord", message), SharedPackLink.resolve("Copied: <" + message + ">."));
    }

    @Test public void ignoresDirectMessagesInvitesAndLookalikeLinks() {
        assertNull(SharedPackLink.resolve("https://discord.com/channels/@me/99"));
        assertNull(SharedPackLink.resolve("https://discord.com/channels/@me/99/123"));
        assertNull(SharedPackLink.resolve("https://discord.com/channels/42/99/123/456"));
        assertNull(SharedPackLink.resolve("https://discord.gg/example"));
        assertNull(SharedPackLink.resolve("https://discord.com.example/channels/42/99"));
        assertNull(SharedPackLink.resolve("https://example.test/?ref=https://discord.com/channels/42/99"));
    }

    @Test public void onlyExtractsAnUnambiguousLink() {
        String first = "https://wa.me/stickerpack/First";
        String second = "https://wa.me/stickerpack/Second";
        assertEquals(first, WhatsAppPackClient.sharedCatalogLink("Try “" + first + "”."));
        assertNull(WhatsAppPackClient.sharedCatalogLink(first + " or " + second));
        assertThrows(IllegalArgumentException.class, () -> SharedPackLink.resolve(first + " or " + second));
        assertThrows(IllegalArgumentException.class,
                () -> SharedPackLink.resolve(first + " or https://t.me/addstickers/Cats"));
    }

    @Test public void routesSharedMessagesUsingTheExtractedLink() {
        var telegram = new SharedPackLink.Route("telegram", "tg://addstickers?set=FiestaTickets");
        var whatsapp = new SharedPackLink.Route("whatsapp", "https://wa.me/stickerpack/FiestaTickets");
        var signal = new SharedPackLink.Route("signal", "https://signal.art/addstickers/#pack_id=abc&pack_key=def");
        var matrix = new SharedPackLink.Route("matrix", "matrix:!room:example.org#FiestaTickets");
        for (var route : java.util.List.of(telegram, whatsapp, signal, matrix)) {
            assertEquals(route, SharedPackLink.resolve("Try this pack!\n“" + route.reference() + "”."));
        }
        assertNull(SharedPackLink.resolve("https://example.test/?ref=" + whatsapp.reference()));
        assertEquals(new SharedPackLink.Route("whatsapp", "WA.ME/stickerpack/FiestaTickets"),
                SharedPackLink.resolve("Try this pack!\nWA.ME/stickerpack/FiestaTickets."));
    }
}
