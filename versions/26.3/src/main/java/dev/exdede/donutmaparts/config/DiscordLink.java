package dev.exdede.donutmaparts.config;

/**
 * The one place the mod knows its Discord invite. Swap {@link #INVITE_URL} to
 * move the settings button to a different invite; nothing else needs to change.
 * No Minecraft imports, so it stays unit-testable.
 */
public final class DiscordLink {
    public static final String INVITE_URL = "https://discord.gg/V8Z4JtyJgx";

    private DiscordLink() {}

    /** The invite as shown to players, without the scheme. */
    public static String shortName() {
        return INVITE_URL.substring(INVITE_URL.indexOf("://") + 3);
    }
}
