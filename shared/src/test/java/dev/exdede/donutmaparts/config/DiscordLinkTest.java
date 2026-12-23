package dev.exdede.donutmaparts.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import org.junit.jupiter.api.Test;

class DiscordLinkTest {
    @Test
    void inviteIsAnHttpsDiscordInviteWithACode() {
        URI uri = URI.create(DiscordLink.INVITE_URL);
        assertEquals("https", uri.getScheme());
        assertEquals("discord.gg", uri.getHost());
        assertTrue(uri.getPath().matches("/[A-Za-z0-9-]{2,}"), "path should be /<code>, got " + uri.getPath());
        assertEquals(null, uri.getQuery());
    }

    @Test
    void shortNameIsTheInviteWithoutTheScheme() {
        assertEquals(DiscordLink.INVITE_URL.substring("https://".length()), DiscordLink.shortName());
        assertFalse(DiscordLink.shortName().startsWith("http"));
    }
}
