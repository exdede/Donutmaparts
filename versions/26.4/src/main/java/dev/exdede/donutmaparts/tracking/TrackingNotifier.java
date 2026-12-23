package dev.exdede.donutmaparts.tracking;

import dev.exdede.donutmaparts.config.AlertSound;
import dev.exdede.donutmaparts.config.Configs;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;

/**
 * Sound and toast for a tracked map sighting. Mirrors ToastNotifier's shape but
 * without its throttle: these alerts are the whole point of the feature, and the
 * per screen dedupe in ScreenAlertLog already bounds how many can fire.
 */
public final class TrackingNotifier {
    private TrackingNotifier() {}

    public static void alert(Minecraft mc, int mapId, String groupName, String screenTitle, int slotIndex) {
        if (mc == null) return;

        if (Configs.Tracking.ALERT_SOUND_ENABLED.getBooleanValue()) {
            AlertSound sound = (AlertSound) Configs.Tracking.ALERT_SOUND.getOptionListValue();
            mc.getSoundManager().play(SimpleSoundInstance.forUI(Holder.direct(sound.soundEvent()), 1.0F, 0.25F));
        }

        if (Configs.Tracking.TRACKING_TOASTS.getBooleanValue()) {
            // A fresh Type per alert on purpose: SystemToast replaces any queued
            // toast sharing a Type, so a shared constant would mean only the last
            // hit is visible when a chest holds several tracked maps.
            SystemToast.addOrUpdate(
                mc.gui.toastManager(),
                new SystemToast.SystemToastId(5000L),
                Component.literal("Found: " + groupName),
                Component.literal("Map #" + mapId + " in " + screenTitle + ", slot " + slotIndex));
        }
    }

    /**
     * Toast for a successful auto-collection submission. Deliberately not a
     * call to alert(): auto-collection has nothing to do with the tracked-id
     * wishlist, so it gets no sound and no slot highlight, just a brief
     * confirmation that something was added.
     */
    public static void autoCollected(Minecraft mc, int mapId) {
        if (mc == null) return;
        SystemToast.addOrUpdate(
            mc.gui.toastManager(),
            new SystemToast.SystemToastId(5000L),
            Component.literal("Added to your collection"),
            Component.literal("Map #" + mapId));
    }
}
