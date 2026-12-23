package dev.exdede.donutmaparts.preview;

import dev.exdede.donutmaparts.config.Configs;
import dev.exdede.donutmaparts.server.ServerDetector;
import dev.exdede.donutmaparts.tracking.MapTracker;
import dev.exdede.donutmaparts.tracking.TrackingScope;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.multiplayer.ServerData;
import com.mojang.blaze3d.platform.InputConstants;

/**
 * Whether a preview should show right now: master toggle, trigger key and
 * screen scope. Like map tracking, previews work on any server; only the
 * wall fallback is tied to DonutSMP (see remoteAllowed).
 */
public final class MapPreviewGate {
    private static Object lastScreen;

    private MapPreviewGate() {}

    /** True on the tick a container screen opens in which the wall could be asked for pictures. */
    public static boolean containerJustOpened(Minecraft mc) {
        Object screen = mc.gui.screen();
        if (screen == lastScreen) return false;
        lastScreen = screen;
        return screen instanceof AbstractContainerScreen<?>
            && Configs.Preview.PREVIEW_ENABLED.getBooleanValue() && remoteAllowed(mc);
    }

    public static boolean active(Minecraft mc) {
        if (mc == null || !Configs.Preview.PREVIEW_ENABLED.getBooleanValue()) return false;
        if (!(mc.gui.screen() instanceof AbstractContainerScreen<?> screen)) return false;
        return triggerHeld(mc) && scopeAllows(screen);
    }

    public static boolean remoteAllowed(Minecraft mc) {
        if (!Configs.Preview.REMOTE_FALLBACK.getBooleanValue()) return false;
        if (!Configs.Preview.REMOTE_ONLY_ON_DONUT.getBooleanValue()) return true;
        ServerData server = mc.getCurrentServer();
        return server != null && ServerDetector.isDonutAddress(server.ip);
    }

    private static boolean triggerHeld(Minecraft mc) {
        PreviewOptions.Trigger trigger = (PreviewOptions.Trigger) Configs.Preview.PREVIEW_TRIGGER.getOptionListValue();
        return switch (trigger) {
            case ALWAYS -> true;
            case SHIFT -> keyDown(mc, InputConstants.KEY_LSHIFT) || keyDown(mc, InputConstants.KEY_RSHIFT);
            case CONTROL -> keyDown(mc, InputConstants.KEY_LCONTROL) || keyDown(mc, InputConstants.KEY_RCONTROL);
            case ALT -> keyDown(mc, InputConstants.KEY_LALT) || keyDown(mc, InputConstants.KEY_RALT);
        };
    }

    // 26.3 and later read the keyboard through SDL3, and isKeyDown no longer takes a window.
    private static boolean keyDown(Minecraft mc, int key) {
        return InputConstants.isKeyDown(key);
    }

    private static boolean scopeAllows(AbstractContainerScreen<?> screen) {
        PreviewOptions.Scope scope = (PreviewOptions.Scope) Configs.Preview.PREVIEW_SCOPE.getOptionListValue();
        if (scope == PreviewOptions.Scope.ALL_SCREENS) return true;
        TrackingScope.ContainerKind kind = MapTracker.classifyContainerKind(screen);
        if (kind == TrackingScope.ContainerKind.OTHER) return false;
        if (scope == PreviewOptions.Scope.CONTAINERS) return true;
        return PreviewText.isAuctionHouseTitle(screen.getTitle().getString());
    }
}
