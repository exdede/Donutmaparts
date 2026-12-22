package dev.exdede.donutmaparts.mixin;

import dev.exdede.donutmaparts.DonutMapartsMod;
import dev.exdede.donutmaparts.config.Configs;
import dev.exdede.donutmaparts.preview.MapPreviewGate;
import dev.exdede.donutmaparts.preview.MapPreviewRenderer;
import dev.exdede.donutmaparts.preview.PanelLayout;
import dev.exdede.donutmaparts.preview.PreviewOptions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.level.saveddata.maps.MapId;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The map preview side panel. The overlays on the slots themselves live in
 * SlotWidgetMixin, since 26.4 gave every slot its own widget.
 *
 * The panel draws at the end of extractRenderState, on its own stratum
 * so slot items never show through it; the vanilla tooltip is drawn later
 * still and stays on top.
 */
@Mixin(AbstractContainerScreen.class)
public abstract class HandledScreenMixin {
    @Shadow protected int leftPos;
    @Shadow protected int topPos;
    @Shadow @Final protected int imageWidth;
    @Shadow @Final protected int imageHeight;

    @Shadow protected abstract SlotWidget getHoveredSlot();

    // Not extractRenderState: screens with a recipe book, the survival inventory among them,
    // skip that one and call extractContents directly.
    @Inject(method = "extractContents", at = @At("TAIL"))
    private void donutmaparts$previewPanel(GuiGraphicsExtractor context, CallbackInfo ci) {
        try {
            PreviewOptions.Mode mode = (PreviewOptions.Mode) Configs.Preview.PREVIEW_MODE.getOptionListValue();
            if (!mode.panel()) return;
            SlotWidget hovered = this.getHoveredSlot();
            if (hovered == null) return;
            MapId mapId = hovered.slot().getItem().get(DataComponents.MAP_ID);
            if (mapId == null) return;
            Minecraft mc = Minecraft.getInstance();
            if (!MapPreviewGate.active(mc)) return;

            PreviewOptions.PanelPosition position =
                (PreviewOptions.PanelPosition) Configs.Preview.PANEL_POSITION.getOptionListValue();
            int screenW = context.guiWidth();
            int screenH = context.guiHeight();
            int margin = Configs.Preview.PANEL_MARGIN.getIntegerValue();
            int padding = Configs.Preview.PANEL_PADDING.getIntegerValue();
            int size = Configs.Preview.PANEL_SIZE.getIntegerValue();
            MapPreviewRenderer.Box box = MapPreviewRenderer.resolve(mc, mapId, size, padding);
            if (box == null) return;
            // Shrink to the room actually available, so a big panel at a high
            // GUI scale never runs off screen or over the GUI.
            int fit = PanelLayout.fitSize(position, size, 32, screenW, screenH, this.leftPos, this.imageWidth,
                box.width() - size, box.height() - size, margin);
            if (fit != size) box = MapPreviewRenderer.resolve(mc, mapId, fit, padding);
            if (box == null) return;
            PanelLayout.Point at = PanelLayout.place(position, screenW, screenH,
                this.leftPos, this.topPos, this.imageWidth, this.imageHeight,
                box.width(), box.height(), context.mouseX(), context.mouseY(), margin);
            context.nextStratum();
            MapPreviewRenderer.draw(context, mc, box, at.x(), at.y());
        } catch (Throwable t) {
            DonutMapartsMod.LOGGER.error("Unhandled exception in map preview panel", t);
        }
    }
}
