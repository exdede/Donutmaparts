package dev.exdede.donutmaparts;

import dev.exdede.donutmaparts.cache.SentHashCache;
import dev.exdede.donutmaparts.capture.MapCaptureTracker;
import dev.exdede.donutmaparts.config.Configs;
import dev.exdede.donutmaparts.config.gui.GuiConfig;
import dev.exdede.donutmaparts.debug.DebugLog;
import dev.exdede.donutmaparts.preview.MapPreviewGate;
import dev.exdede.donutmaparts.preview.MapPreviewRenderer;
import dev.exdede.donutmaparts.preview.MapPreviewTextures;
import dev.exdede.donutmaparts.preview.MapPreviewTooltipComponent;
import dev.exdede.donutmaparts.preview.MapPreviewTooltipData;
import dev.exdede.donutmaparts.queue.FailedQueueStore;
import dev.exdede.donutmaparts.queue.MapCapture;
import dev.exdede.donutmaparts.queue.UploadQueue;
import dev.exdede.donutmaparts.session.ToastNotifier;
import dev.exdede.donutmaparts.session.UploadSession;
import dev.exdede.donutmaparts.tracking.MapTracker;
import fi.dy.masa.malilib.config.ConfigManager;
import fi.dy.masa.malilib.event.InitializationHandler;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.ClientTooltipComponentCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.Path;
import java.util.List;

public class DonutMapartsMod implements ClientModInitializer {
    public static final String MOD_ID = "donutmaparts";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private FailedQueueStore failedStore;
    private int tickCounter;
    private static KeyMapping openConfigKey;
    private static KeyMapping togglePreviewKey;

    @Override
    public void onInitializeClient() {
        LOGGER.info("DonutMaparts initializing");
        InitializationHandler.getInstance().registerInitializationHandler(
            () -> ConfigManager.getInstance().registerConfigHandler(MOD_ID, new Configs()));

        // Unbound keybind (InputConstants.UNKNOWN) shown under a "DonutMaparts"
        // category in Options > Controls > Key Binds. The category self-registers
        // via KeyMapping.Category.create, so create it exactly once here.
        openConfigKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.donutmaparts.open_config",
            InputConstants.Type.KEYBOARD,
            InputConstants.UNKNOWN.getValue(),
            new KeyMapping.Category(Identifier.fromNamespaceAndPath(MOD_ID, "main"))));
        // Shares the category above rather than building a second one for the same id.
        togglePreviewKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.donutmaparts.toggle_preview",
            InputConstants.Type.KEYBOARD,
            InputConstants.UNKNOWN.getValue(),
            openConfigKey.getCategory()));

        ClientTooltipComponentCallback.EVENT.register(data ->
            data instanceof MapPreviewTooltipData preview ? new MapPreviewTooltipComponent(preview) : null);

        Path dataDir = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID);
        UploadQueue queue = new UploadQueue(System::currentTimeMillis);
        SentHashCache cache = new SentHashCache(dataDir.resolve("sent_hashes.txt"));
        failedStore = new FailedQueueStore(dataDir.resolve("failed_queue.json"));
        MapCaptureTracker.INSTANCE = new MapCaptureTracker(queue, cache);
        MapTracker.INSTANCE = new MapTracker();

        // Unsent items from previous launches go straight back into the queue.
        // The file keeps them until persistFailed sees them uploaded.
        List<MapCapture> carried = failedStore.load();
        for (MapCapture c : carried) queue.enqueue(c);
        if (!carried.isEmpty()) {
            LOGGER.info("requeued {} failed uploads from previous session", carried.size());
        }

        ClientPlayConnectionEvents.JOIN.register(
            (handler, sender, client) -> UploadSession.INSTANCE.onJoin(client));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            persistFailed(queue);
            UploadSession.INSTANCE.onLeave();
            if (MapCaptureTracker.INSTANCE != null) MapCaptureTracker.INSTANCE.reset();
            client.execute(() -> {
                MapPreviewTextures.INSTANCE.clear();
                MapPreviewRenderer.clearFallbackDelay();
            });
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openConfigKey.consumeClick()) {
                client.gui.setScreen(new GuiConfig());
            }
            while (togglePreviewKey.consumeClick()) {
                boolean on = !Configs.Preview.PREVIEW_ENABLED.getBooleanValue();
                Configs.Preview.PREVIEW_ENABLED.setBooleanValue(on);
                Configs.saveToFile();
                if (client.player != null) {
                    client.player.sendOverlayMessage(Component.literal("Map preview " + (on ? "on" : "off")));
                }
            }
            if (MapPreviewGate.containerJustOpened(client)) MapPreviewTextures.INSTANCE.warm();
            if (MapTracker.INSTANCE != null) {
                MapTracker.INSTANCE.tickScreen(client);
            }
            if (MapCaptureTracker.INSTANCE != null) {
                MapCaptureTracker.INSTANCE.tick(System.currentTimeMillis(),
                    Configs.General.SETTLE_DELAY_MILLIS.getIntegerValue());
            }
            if (++tickCounter % 20 != 0) return;
            flushIfDue(queue);
        });

        ItemTooltipCallback.EVENT.register((stack, tooltipContext, tooltipType, lines) -> {
            if (!Configs.General.DEBUG_MODE.getBooleanValue()) return;
            if (MapCaptureTracker.INSTANCE == null) return;
            MapId mapId = stack.get(DataComponents.MAP_ID);
            if (mapId == null) return;
            var state = MapCaptureTracker.INSTANCE.displayStateFor(mapId.id());
            lines.add(Component.literal("Map #" + mapId.id() + " " + (state == null ? "untracked" : state)));
            Integer pos = MapCaptureTracker.INSTANCE.queue().queuePositionOf(mapId.id());
            if (pos != null) lines.add(Component.literal("Queue position: " + pos));
        });
    }

    private void flushIfDue(UploadQueue queue) {
        UploadSession session = UploadSession.INSTANCE;
        if (!session.isActive() || session.clientOrNull() == null) return;
        long intervalMillis = Configs.General.BATCH_INTERVAL_SECONDS.getIntegerValue() * 1000L;
        int minItems = Configs.General.BATCH_MIN_ITEMS.getIntegerValue();
        if (!queue.shouldFlush(minItems, intervalMillis)) return;
        List<MapCapture> batch = queue.takeBatch(100);
        if (batch.isEmpty()) return;
        upload(session, queue, batch);
    }

    private void upload(UploadSession session, UploadQueue queue, List<MapCapture> batch) {
        if (session.clientOrNull() == null) {
            queue.onBatchResult(batch, false);
            return;
        }
        DebugLog.http("uploading batch of " + batch.size());
        session.clientOrNull().uploadBatch(session.tokenOrNull(), batch, session.brandHintOrNull())
            .thenAccept(results -> {
                queue.onBatchResult(batch, true);
                int uploaded = 0;
                for (var r : results) {
                    switch (r.status()) {
                        case "uploaded", "duplicate", "banned_content" -> {
                            MapCaptureTracker.INSTANCE.sentCache()
                                .add(hashFor(batch, r.mapId()));
                            if (r.status().equals("uploaded")) {
                                uploaded++;
                            } else if (r.status().equals("duplicate")) {
                                queue.setDisplayState(r.mapId(), dev.exdede.donutmaparts.queue.CaptureState.DUPLICATE);
                            } else if (r.status().equals("banned_content")) {
                                queue.setDisplayState(r.mapId(), dev.exdede.donutmaparts.queue.CaptureState.BANNED);
                            }
                        }
                        case "rejected" -> DebugLog.http("map " + r.mapId() + " rejected");
                        default -> DebugLog.http("map " + r.mapId() + " unknown status " + r.status());
                    }
                }
                ToastNotifier.recordUploads(uploaded);
                persistFailed(queue);
            })
            .exceptionally(e -> {
                DebugLog.http("batch failed: " + e.getMessage());
                // The backend refuses a whole request over one bad map, so
                // halve it until only that map is left out.
                if (batch.size() > 1 && String.valueOf(e.getMessage()).contains("HTTP 400")) {
                    int half = batch.size() / 2;
                    upload(session, queue, List.copyOf(batch.subList(0, half)));
                    upload(session, queue, List.copyOf(batch.subList(half, batch.size())));
                    return null;
                }
                queue.onBatchResult(batch, false);
                persistFailed(queue);
                return null;
            });
    }

    private static String hashFor(List<MapCapture> batch, int mapId) {
        for (MapCapture c : batch) {
            if (c.mapId() == mapId) return c.hashHex();
        }
        return "";
    }

    // Snapshot and write share one lock, so an older snapshot cannot land last.
    private synchronized void persistFailed(UploadQueue queue) {
        List<MapCapture> unsent = queue.unconfirmed();
        try {
            failedStore.save(unsent);
            DebugLog.queue("persisted " + unsent.size() + " unsent uploads for next launch");
        } catch (java.io.UncheckedIOException e) {
            // Must not stop the disconnect cleanup; the old file is still there.
            LOGGER.warn("could not save unsent uploads", e);
        }
    }
}
