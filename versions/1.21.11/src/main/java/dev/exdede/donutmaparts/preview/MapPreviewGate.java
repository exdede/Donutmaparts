package dev.exdede.donutmaparts.preview;

import dev.exdede.donutmaparts.config.Configs;
import dev.exdede.donutmaparts.server.ServerDetector;
import dev.exdede.donutmaparts.tracking.MapTracker;
import dev.exdede.donutmaparts.tracking.TrackingScope;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.client.util.InputUtil;
import org.lwjgl.glfw.GLFW;

/**
 * Whether a preview should show right now: master toggle, trigger key and
 * screen scope. Like map tracking, previews work on any server; only the
 * wall fallback is tied to DonutSMP (see remoteAllowed).
 */
public final class MapPreviewGate {
    private static Object lastScreen;

    private MapPreviewGate() {}

    /** True on the tick a container screen opens in which the wall could be asked for pictures. */
    public static boolean containerJustOpened(MinecraftClient mc) {
        Object screen = mc.currentScreen;
        if (screen == lastScreen) return false;
        lastScreen = screen;
        return screen instanceof HandledScreen<?>
            && Configs.Preview.PREVIEW_ENABLED.getBooleanValue() && remoteAllowed(mc);
    }

    public static boolean active(MinecraftClient mc) {
        if (mc == null || !Configs.Preview.PREVIEW_ENABLED.getBooleanValue()) return false;
        if (!(mc.currentScreen instanceof HandledScreen<?> screen)) return false;
        return triggerHeld(mc) && scopeAllows(screen);
    }

    public static boolean remoteAllowed(MinecraftClient mc) {
        if (!Configs.Preview.REMOTE_FALLBACK.getBooleanValue()) return false;
        if (!Configs.Preview.REMOTE_ONLY_ON_DONUT.getBooleanValue()) return true;
        ServerInfo server = mc.getCurrentServerEntry();
        return server != null && ServerDetector.isDonutAddress(server.address);
    }

    private static boolean triggerHeld(MinecraftClient mc) {
        PreviewOptions.Trigger trigger = (PreviewOptions.Trigger) Configs.Preview.PREVIEW_TRIGGER.getOptionListValue();
        return switch (trigger) {
            case ALWAYS -> true;
            case SHIFT -> keyDown(mc, GLFW.GLFW_KEY_LEFT_SHIFT) || keyDown(mc, GLFW.GLFW_KEY_RIGHT_SHIFT);
            case CONTROL -> keyDown(mc, GLFW.GLFW_KEY_LEFT_CONTROL) || keyDown(mc, GLFW.GLFW_KEY_RIGHT_CONTROL);
            case ALT -> keyDown(mc, GLFW.GLFW_KEY_LEFT_ALT) || keyDown(mc, GLFW.GLFW_KEY_RIGHT_ALT);
        };
    }

    private static boolean keyDown(MinecraftClient mc, int key) {
        return InputUtil.isKeyPressed(mc.getWindow(), key);
    }

    private static boolean scopeAllows(HandledScreen<?> screen) {
        PreviewOptions.Scope scope = (PreviewOptions.Scope) Configs.Preview.PREVIEW_SCOPE.getOptionListValue();
        if (scope == PreviewOptions.Scope.ALL_SCREENS) return true;
        TrackingScope.ContainerKind kind = MapTracker.classifyContainerKind(screen);
        if (kind == TrackingScope.ContainerKind.OTHER) return false;
        if (scope == PreviewOptions.Scope.CONTAINERS) return true;
        return PreviewText.isAuctionHouseTitle(screen.getTitle().getString());
    }
}
