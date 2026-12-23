package dev.exdede.donutmaparts.session;

import dev.exdede.donutmaparts.DonutMapartsMod;
import dev.exdede.donutmaparts.config.Configs;
import dev.exdede.donutmaparts.debug.DebugLog;
import dev.exdede.donutmaparts.net.BackendClient;
import dev.exdede.donutmaparts.net.HwidProvider;
import dev.exdede.donutmaparts.queue.Uploader;
import dev.exdede.donutmaparts.server.ServerDetector;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.chat.Component;
import java.nio.file.Path;
import java.util.UUID;

/**
 * Tracks whether we are on DonutSMP with a valid backend session.
 * Handshake and status run once per server join, off-thread.
 */
public final class UploadSession {
    public static final UploadSession INSTANCE = new UploadSession();

    private final SessionState state = new SessionState();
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
        Minecraft mc = Minecraft.getInstance();
        return mc.getConnection() != null ? mc.getConnection().serverBrand() : null;
    }

    public String modVersion() {
        return FabricLoader.getInstance().getModContainer(DonutMapartsMod.MOD_ID)
            .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("unknown");
    }

    public void onJoin(Minecraft mc) {
        int visit = state.startVisit();
        if (!Configs.General.ENABLED.getBooleanValue()) return;
        ServerData info = mc.getCurrentServer();
        if (info == null || !ServerDetector.isDonutAddress(info.ip)) {
            DebugLog.security("not DonutSMP, capture disabled for this session");
            return;
        }
        state.enterDonutSmp();
        UUID uuid = mc.getUser().getProfileId();
        String ign = mc.getUser().getName();
        if (uuid == null) return;
        Path configDir = FabricLoader.getInstance().getConfigDir().resolve(DonutMapartsMod.MOD_ID);
        String hwid = HwidProvider.hwidHash(configDir);
        BackendClient bc = new BackendClient(Configs.General.BACKEND_URL);
        state.startLogin(bc);
        String version = modVersion();
        bc.challenge()
            // Async: joinServer is a blocking call to Mojang and must stay off the game thread.
            // Skipped once the player has left: the game may be logging in to the next server through Mojang right now.
            .thenApplyAsync(challenge -> state.isCurrent(visit) && proveSession(mc, challenge) ? challenge : null)
            .exceptionally(e -> {
                DebugLog.http("no session challenge, handshaking without proof: " + e.getMessage());
                return null;
            })
            .thenCompose(challenge -> {
                state.requireCurrent(visit);
                return bc.handshake(uuid.toString(), ign, hwid, version, challenge);
            })
            .thenCompose(token -> {
                state.acceptToken(visit, token);
                DebugLog.http("handshake ok");
                return bc.status(token, version);
            })
            .thenAccept(isRestricted -> {
                state.acceptStatus(visit, isRestricted);
                if (isRestricted) {
                    DebugLog.security("status restricted, uploads paused");
                    mc.execute(() -> {
                        if (mc.player != null) {
                            mc.player.sendSystemMessage(
                                Component.literal("Map uploading is currently disabled"));
                        }
                    });
                } else {
                    DebugLog.http("status ok, session active");
                }
            })
            .exceptionally(e -> {
                if (!state.isCurrent(visit)) {
                    DebugLog.http("dropped a late handshake answer: the player left that server");
                    return null;
                }
                state.loginFailed(visit);
                if (e instanceof BackendClient.DeviceMismatch || e.getCause() instanceof BackendClient.DeviceMismatch) {
                    DebugLog.security("handshake refused: account registered to a different device");
                    mc.execute(() -> {
                        // Flag set only once the line is really shown, on the client thread.
                        if (mc.player != null && !deviceNoticeShown) {
                            deviceNoticeShown = true;
                            mc.player.sendSystemMessage(Component.literal(DEVICE_NOTICE));
                        }
                    });
                    return null;
                }
                DebugLog.http("handshake/status failed: " + e.getMessage());
                // Leave session inactive, uploads simply do not happen.
                return null;
            });
    }

    private static final String DEVICE_NOTICE = "DonutMaparts: this account is registered to another PC, "
        + "so map uploads are paused here. It moves to this PC once the old one has been idle for 3 days.";

    /**
     * The same Mojang call the game makes when it logs in to any server, with
     * a hash of the backend's challenge as the server id. The login token goes only to
     * Mojang, never to the wall. Fails on offline accounts or when Mojang is
     * down, and the handshake then falls back to the device rule.
     */
    private static boolean proveSession(Minecraft mc, String challenge) {
        try {
            mc.services().sessionService().joinServer(
                mc.getUser().getProfileId(), mc.getUser().getAccessToken(), BackendClient.proofServerId(challenge));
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
