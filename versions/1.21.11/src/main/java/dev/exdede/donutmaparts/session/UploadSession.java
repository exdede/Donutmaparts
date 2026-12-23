package dev.exdede.donutmaparts.session;

import dev.exdede.donutmaparts.DonutMapartsMod;
import dev.exdede.donutmaparts.config.Configs;
import dev.exdede.donutmaparts.debug.DebugLog;
import dev.exdede.donutmaparts.net.BackendClient;
import dev.exdede.donutmaparts.net.HwidProvider;
import dev.exdede.donutmaparts.queue.Uploader;
import dev.exdede.donutmaparts.server.ServerDetector;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.text.Text;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Tracks whether we are on DonutSMP with a valid backend session.
 * The login to the wall runs off-thread, see WallLogin.
 */
public final class UploadSession {
    public static final UploadSession INSTANCE = new UploadSession();

    private final SessionState state = new SessionState();
    private final WallLogin login = new WallLogin(state, () -> Configs.General.ENABLED.getBooleanValue(),
        (task, millis) -> CompletableFuture.delayedExecutor(millis, TimeUnit.MILLISECONDS).execute(task),
        DebugLog::http);
    // Once per game launch: every server switch handshakes again.
    private volatile boolean deviceNoticeShown;

    private UploadSession() {}

    public boolean isActive() { return state.isActive(); }
    public boolean isRestricted() { return state.isRestricted(); }
    public String tokenOrNull() { return state.token(); }
    public BackendClient clientOrNull() { return state.client(); }
    public Visit visit() { return state.current(); }

    /** Null while nothing may be uploaded: no session, or capturing switched off. */
    public Uploader.Target uploadTargetOrNull() {
        return state.uploadTarget(Configs.General.ENABLED.getBooleanValue(), brandHintOrNull());
    }

    /**
     * Cached at join time from the same ServerDetector.isDonutAddress() check
     * onJoin() already runs, so other features that need "am I on DonutSMP
     * right now" (auto-collection) can read this instead of re-implementing
     * address detection. Deliberately independent of active/restricted:
     * those also require a completed handshake, this reflects only the
     * address check.
     */
    public boolean isOnDonutSmp() { return state.isOnDonutSmp(); }

    public String brandHintOrNull() {
        MinecraftClient mc = MinecraftClient.getInstance();
        return mc.getNetworkHandler() != null ? mc.getNetworkHandler().getBrand() : null;
    }

    public String modVersion() {
        return FabricLoader.getInstance().getModContainer(DonutMapartsMod.MOD_ID)
            .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("unknown");
    }

    public void onJoin(MinecraftClient mc) {
        int visit = state.startVisit();
        if (!Configs.General.ENABLED.getBooleanValue()) return;
        ServerInfo info = mc.getCurrentServerEntry();
        if (info == null || !ServerDetector.isDonutAddress(info.address)) {
            DebugLog.security("not DonutSMP, capture disabled for this session");
            return;
        }
        state.enterDonutSmp();
        UUID uuid = mc.getSession().getUuidOrNull();
        String ign = mc.getSession().getUsername();
        if (uuid == null) return;
        Path configDir = FabricLoader.getInstance().getConfigDir().resolve(DonutMapartsMod.MOD_ID);
        String hwid = HwidProvider.hwidHash(configDir);
        login.start(visit, new BackendClient(Configs.General.BACKEND_URL),
            new WallLogin.Player(uuid.toString(), ign, hwid, modVersion()),
            new WallLogin.Callbacks(
                challenge -> proveSession(mc, challenge),
                () -> mc.execute(() -> {
                    if (mc.player != null) {
                        mc.player.sendMessage(Text.literal("Map uploading is currently disabled"), false);
                    }
                }),
                () -> mc.execute(() -> {
                    // Flag set only once the line is really shown, on the client thread.
                    if (mc.player != null && !deviceNoticeShown) {
                        deviceNoticeShown = true;
                        mc.player.sendMessage(Text.literal(DEVICE_NOTICE), false);
                    }
                })));
    }

    private static final String DEVICE_NOTICE = "DonutMaparts: this account is registered to another PC, "
        + "so map uploads are paused here. It moves to this PC once the old one has been idle for 3 days.";

    /**
     * The same Mojang call the game makes when it logs in to any server, with
     * a hash of the backend's challenge as the server id. The login token goes only to
     * Mojang, never to the wall. Fails on offline accounts or when Mojang is
     * down, and the handshake then falls back to the device rule.
     */
    private static boolean proveSession(MinecraftClient mc, String challenge) {
        try {
            mc.getApiServices().sessionService().joinServer(
                mc.getSession().getUuidOrNull(), mc.getSession().getAccessToken(), BackendClient.proofServerId(challenge));
            return true;
        } catch (Exception e) {
            DebugLog.security("Mojang session proof failed: " + e.getMessage());
            return false;
        }
    }

    public void onLeave() {
        state.startVisit();
    }
}
