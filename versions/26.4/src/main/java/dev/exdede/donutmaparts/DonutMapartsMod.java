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
import dev.exdede.donutmaparts.queue.QueueSaver;
import dev.exdede.donutmaparts.queue.UploadQueue;
import dev.exdede.donutmaparts.queue.Uploader;
import dev.exdede.donutmaparts.session.ToastNotifier;
import dev.exdede.donutmaparts.session.UploadSession;
import dev.exdede.donutmaparts.tracking.MapTracker;
import fi.dy.masa.malilib.config.ConfigManager;
import fi.dy.masa.malilib.event.InitializationHandler;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.ClientTooltipComponentCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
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
import java.util.concurrent.Executors;

public class DonutMapartsMod implements ClientModInitializer {
    public static final String MOD_ID = "donutmaparts";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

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
        FailedQueueStore failedStore = new FailedQueueStore(dataDir.resolve("failed_queue.json"));
        MapCaptureTracker.INSTANCE = new MapCaptureTracker(queue, cache);
        MapTracker.INSTANCE = new MapTracker();

        // Unsent items from previous launches go straight back into the queue.
        // The file keeps them until QueueSaver sees them uploaded.
        List<MapCapture> carried = failedStore.load();
        for (MapCapture c : carried) queue.enqueue(c);
        if (!carried.isEmpty()) {
            LOGGER.info("requeued {} of {} unsent uploads from previous session",
                queue.pendingCount(), carried.size());
        }

        QueueSaver saver = new QueueSaver(queue, failedStore,
            Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "DonutMaparts queue saver");
                thread.setDaemon(true);
                return thread;
            }),
            () -> System.nanoTime() / 1_000_000,
            e -> LOGGER.warn("could not save unsent uploads", e));
        Uploader uploader = new Uploader(queue, cache, UploadSession.INSTANCE::uploadTargetOrNull,
            ToastNotifier::recordUploads,
            mapId -> Minecraft.getInstance().execute(() -> MapTracker.INSTANCE.onMapUploaded(mapId)),
            saver::saveIfDue, DebugLog::http);
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> saver.saveNow());

        ClientPlayConnectionEvents.JOIN.register(
            (handler, sender, client) -> UploadSession.INSTANCE.onJoin(client));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            UploadSession.INSTANCE.onLeave();
            if (MapCaptureTracker.INSTANCE != null) MapCaptureTracker.INSTANCE.reset();
            saver.saveSoon();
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
            saver.saveIfDue();
            uploader.flushIfDue(Configs.General.BATCH_MIN_ITEMS.getIntegerValue(),
                Configs.General.BATCH_INTERVAL_SECONDS.getIntegerValue() * 1000L);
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
}
