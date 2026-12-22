package dev.exdede.donutmaparts.preview;

import dev.exdede.donutmaparts.DonutMapartsMod;
import dev.exdede.donutmaparts.config.Configs;
import dev.exdede.donutmaparts.debug.DebugLog;
import java.io.IOException;
import net.minecraft.client.Minecraft;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;

/**
 * Owns the textures for pictures loaded from the DonutMaparts wall. Fetch and
 * PNG decode run off thread; registering the texture, and every cache call,
 * happen on the client thread.
 */
public final class MapPreviewTextures {
    public static final MapPreviewTextures INSTANCE = new MapPreviewTextures();

    public record PreviewTexture(Identifier id, TextureResources resources, boolean hidden) {}

    private static final long MISSING_RETRY_MILLIS = 30L * 60L * 1000L;
    private static final long FAILED_RETRY_MILLIS = 15L * 1000L;
    // Java's HttpClient closes a connection idle for 30 s, so warming more often buys nothing.
    private static final long WARM_EVERY_MILLIS = 25L * 1000L;

    private final RemotePreviewCache<PreviewTexture> cache =
        new RemotePreviewCache<>(128, 6, MISSING_RETRY_MILLIS, FAILED_RETRY_MILLIS, MapPreviewTextures::destroy);
    private RemotePreviewClient client;
    private int nextTextureIndex;
    private long warmedAtMillis;

    private MapPreviewTextures() {}

    /** The loaded texture, or null. Never starts a fetch. */
    public PreviewTexture texture(int mapId) {
        return this.cache.value(mapId);
    }

    /** Status after starting a fetch if none is running or remembered for this map. */
    public RemotePreviewCache.Status request(int mapId) {
        long now = System.currentTimeMillis();
        if (this.cache.tryBegin(mapId, now)) startFetch(mapId, this.cache.generation());
        return this.cache.status(mapId, now);
    }

    /** Opens the connection to the wall early; called when a container screen opens. */
    public void warm() {
        long now = System.currentTimeMillis();
        if (now - this.warmedAtMillis < WARM_EVERY_MILLIS) return;
        this.warmedAtMillis = now;
        DebugLog.http("preview: warming the wall connection");
        client().warm();
    }

    public void clear() {
        this.cache.clear();
    }

    private void startFetch(int mapId, long generation) {
        Minecraft mc = Minecraft.getInstance();
        DebugLog.http("preview: fetching map " + mapId + " from the wall");
        client().fetchPng(mapId).whenComplete((png, error) -> {
            if (error instanceof RemotePreviewClient.RemovedFromWall
                    || (error != null && error.getCause() instanceof RemotePreviewClient.RemovedFromWall)) {
                DebugLog.http("preview: map " + mapId + " was removed from the wall");
                mc.execute(() -> this.cache.removed(mapId, generation, System.currentTimeMillis()));
                return;
            }
            if (error != null) {
                DebugLog.http("preview: map " + mapId + " fetch failed: " + error.getMessage());
                mc.execute(() -> this.cache.failed(mapId, generation, System.currentTimeMillis()));
                return;
            }
            if (png.isEmpty()) {
                DebugLog.http("preview: map " + mapId + " is not on the wall");
                mc.execute(() -> this.cache.missing(mapId, generation, System.currentTimeMillis()));
                return;
            }
            NativeImage image;
            try {
                image = NativeImage.read(png.get().png());
            } catch (IOException | RuntimeException e) {
                DebugLog.http("preview: map " + mapId + " returned an unreadable image");
                mc.execute(() -> this.cache.missing(mapId, generation, System.currentTimeMillis()));
                return;
            }
            boolean hidden = png.get().hidden();
            mc.execute(() -> register(mc, mapId, generation, image, hidden));
        });
    }

    private RemotePreviewClient client() {
        if (this.client == null) this.client = new RemotePreviewClient(Configs.General.BACKEND_URL);
        return this.client;
    }

    private void register(Minecraft mc, int mapId, long generation, NativeImage image, boolean hidden) {
        // from2dImage copies the pixels to the GPU, so the image is ours to free.
        try (image) {
            Identifier id = Identifier.fromNamespaceAndPath(DonutMapartsMod.MOD_ID, "map_preview/" + mapId + "_" + (this.nextTextureIndex++));
            TextureResources resources = TextureResources.from2dImage(() -> "donutmaparts map preview " + mapId, image);
            mc.getTextureManager().registerProvider(id, new ExternalTextureProvider(resources));
            this.cache.complete(mapId, generation, new PreviewTexture(id, resources, hidden));
        } catch (RuntimeException e) {
            DonutMapartsMod.LOGGER.warn("Failed to register map preview texture for map {}", mapId, e);
            this.cache.failed(mapId, generation, System.currentTimeMillis());
        }
    }

    private static void destroy(PreviewTexture texture) {
        // An external provider never frees its texture, so release alone would leak it.
        Minecraft.getInstance().getTextureManager().release(texture.id());
        texture.resources().close();
    }
}
