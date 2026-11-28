package dev.wussat.stickers;

import org.junit.Test;
import static org.junit.Assert.*;

public class ServerClientTest {
    @Test public void normalizesAndValidatesServerUrls() {
        assertEquals("https://stickers.example.com", ServerClient.normalizeServerUrl("https://stickers.example.com/"));
        assertEquals("https://stickers.example.com:8765", ServerClient.normalizeServerUrl("stickers.example.com:8765/"));
        assertEquals("http://127.0.0.1:8765/api", ServerClient.normalizeServerUrl("http://127.0.0.1:8765/api/"));
        assertThrows(IllegalArgumentException.class, () -> ServerClient.normalizeServerUrl("   "));
        assertThrows(IllegalArgumentException.class, () -> ServerClient.normalizeServerUrl("ftp://stickers.example.com"));
    }

    @Test public void authenticatedUserDisplayNamePrefersUsername() {
        assertEquals("@israel", new ServerClient.AuthenticatedUser(1, "israel", "Israel").displayName());
        assertEquals("Israel", new ServerClient.AuthenticatedUser(1, "", "Israel").displayName());
        assertEquals("Telegram User", new ServerClient.AuthenticatedUser(1, "", "").displayName());
    }
}
