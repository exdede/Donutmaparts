package dev.exdede.donutmaparts.mixin;

import dev.exdede.donutmaparts.DonutMapartsMod;
import dev.exdede.donutmaparts.capture.MapCaptureTracker;
import dev.exdede.donutmaparts.config.Configs;
import dev.exdede.donutmaparts.queue.CaptureState;
import dev.exdede.donutmaparts.tracking.MapTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.maps.MapId;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Two overlays on map item slots.
 *
 * The debug overlay is development only, active only with debugMode on. Colors
 * per state: gray unprocessed, yellow queued/uploading, green uploaded new,
 * blue duplicate, red failed, purple banned/deleted.
 *
 * The tracking highlight is a user facing feature and is not tied to debugMode.
 * It pulses so a matched slot is findable in a double chest, and it draws after
 * the debug fill so the two never hide each other.
 *
 * Up to 26.3 this hooked AbstractContainerScreen.extractSlot, which 26.4
 * replaced with one SlotWidget per slot. Drawing right after the item's
 * decorations keeps the old order: above the item, below the hover highlight.
 */
@Mixin(SlotWidget.class)
public abstract class SlotWidgetMixin extends AbstractWidget {
    @Shadow @Final private Slot slot;

    private SlotWidgetMixin(int x, int y, int width, int height, Component message) {
        super(x, y, width, height, message);
    }

    @Inject(method = "extractWidgetRenderState", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
        target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;itemDecorations(Lnet/minecraft/client/gui/Font;Lnet/minecraft/world/item/ItemStack;IILjava/lang/String;)V"))
    private void donutmaparts$colorSlot(GuiGraphicsExtractor context, CallbackInfo ci) {
        try {
            if (!Configs.General.DEBUG_MODE.getBooleanValue() && !Configs.Tracking.TRACKING_ENABLED.getBooleanValue()) {
                return;
            }

            ItemStack stack = this.slot.getItem();
            MapId mapId = stack.get(DataComponents.MAP_ID);
            if (mapId == null) return;

            // Screen coordinates, one pixel in from the widget's border.
            int x = this.getX() + 1;
            int y = this.getY() + 1;

            if (Configs.General.DEBUG_MODE.getBooleanValue() && MapCaptureTracker.INSTANCE != null) {
                CaptureState state = MapCaptureTracker.INSTANCE.displayStateFor(mapId.id());
                int color = switch (state == null ? CaptureState.DISCOVERED : state) {
                    case DISCOVERED, RENDERING -> 0x60808080; // gray
                    case READY, QUEUED, UPLOADING, RETRY -> 0x60FFFF00; // yellow
                    case UPLOADED -> 0x6000FF00; // green
                    case DUPLICATE -> 0x600080FF; // blue
                    case FAILED -> 0x60FF0000; // red
                    case BANNED -> 0x60A020F0; // purple
                };
                context.fill(x, y, x + 16, y + 16, color);
            }

            if (MapTracker.INSTANCE != null && MapTracker.INSTANCE.shouldHighlight(mapId.id())) {
                donutmaparts$drawTrackedHighlight(context, x, y, MapTracker.INSTANCE.highlightColor(mapId.id()));
            }
        } catch (Throwable t) {
            DonutMapartsMod.LOGGER.error("Unhandled exception in slot overlay mixin handler", t);
        }
    }

    @Unique
    private static void donutmaparts$drawTrackedHighlight(GuiGraphicsExtractor context, int x, int y, int rgb) {
        // One second sine, alpha 0.35 to 1.0. The motion is what makes the slot
        // findable; a static border reads too much like the vanilla hover box.
        double phase = (System.currentTimeMillis() % 1000L) / 1000.0;
        double wave = 0.5 + 0.5 * Math.sin(phase * 2.0 * Math.PI);
        int alpha = (int) ((0.35 + 0.65 * wave) * 255.0);
        int border = (alpha << 24) | rgb;
        int tint = ((alpha / 5) << 24) | rgb;

        context.fill(x - 1, y - 1, x + 17, y + 1, border);   // top
        context.fill(x - 1, y + 15, x + 17, y + 17, border); // bottom
        context.fill(x - 1, y + 1, x + 1, y + 15, border);   // left
        context.fill(x + 15, y + 1, x + 17, y + 15, border); // right
        context.fill(x, y, x + 16, y + 16, tint);            // interior
    }
}
