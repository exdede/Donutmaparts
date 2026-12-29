package dev.exdede.donutmaparts.tracking;

import dev.exdede.donutmaparts.DonutMapartsMod;
import dev.exdede.donutmaparts.config.Configs;
import dev.exdede.donutmaparts.debug.DebugLog;
import dev.exdede.donutmaparts.net.BackendClient;
import dev.exdede.donutmaparts.session.UploadSession;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.MapIdComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.screen.slot.Slot;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Watches the open inventory screen for maps on the tracked ID list.
 *
 * Deliberately independent of the upload pipeline for the tracked-id wishlist
 * scan: no UploadSession check, no ServerDetector check, no
 * Configs.General.ENABLED check there. Tracking sends nothing anywhere, so the
 * mod's DonutSMP-only rule has nothing to protect for that half of this class,
 * and it works in singleplayer and with uploads switched off.
 *
 * Auto-collection (Configs.Tracking.AUTO_COLLECT) is the one exception, per a
 * locked project decision: it submits to the backend, so it depends on
 * UploadSession (for the API token and BackendClient reused from the upload
 * pipeline's session) and is gated on ServerDetector's DonutSMP check via
 * UploadSession.isOnDonutSmp(). That gate applies only to auto-collection --
 * the tracked-id scan above it must stay ungated.
 *
 * Configs.Tracking.TRACKING_ENABLED is, separately, that whole config
 * section's master switch: it gates tickScreen() unconditionally, so
 * turning it off stops both the tracked-id scan AND auto-collection --
 * AUTO_COLLECT being on is never enough by itself to keep running with
 * tracking otherwise fully disabled. See shouldScanThisTick().
 */
public final class MapTracker {
    public static MapTracker INSTANCE;

    private final ScreenAlertLog alertLog = new ScreenAlertLog();
    private List<String> snapshotSource = List.of();
    private Set<Integer> trackedIds = Set.of();
    private Map<Integer, TrackedGroups.Group> groupById = Map.of();
    /** Highlight color of each map matched while open, so the glow keeps its color after auto remove. */
    private final Map<Integer, Integer> matchedColors = new HashMap<>();

    private final AutoCollectLog autoCollectLog = new AutoCollectLog();

    /**
     * Cached once per tick, right where the open screen's TrackingScope is
     * classified below, so shouldHighlight() (called per-slot, per-frame, from
     * a mixin that has and needs no screen context of its own) can gate the
     * persistent highlight the same way the sound/toast alert already gates
     * itself on scope. Deliberately not reset in the trackedIds-empty early
     * return: that branch is also hit the tick after an auto-removal empties
     * trackedIds on the *same* still-open screen, and the sticky
     * "still highlighted after auto remove" behaviour below depends on this
     * flag still reflecting that screen's real, already-confirmed-allowed
     * scope rather than being clobbered back to false.
     */
    private boolean scopeAllowedThisTick = false;

    /**
     * Called every client tick. Rescans rather than hooking screen open, so maps
     * that arrive after the screen opened (a shulker preview filling in, a hopper
     * feeding the chest, the player moving a stack) are caught by the same path.
     */
    public void tickScreen(MinecraftClient mc) {
        try {
            if (mc == null) return;
            boolean trackingEnabled = Configs.Tracking.TRACKING_ENABLED.getBooleanValue();
            boolean autoCollectEnabled = Configs.Tracking.AUTO_COLLECT.getBooleanValue();
            boolean mayAutoCollect = mayAutoCollect(trackingEnabled, autoCollectEnabled,
                Configs.General.ENABLED.getBooleanValue(), UploadSession.INSTANCE.isOnDonutSmp());
            this.autoCollectLog.sync(UploadSession.INSTANCE.visit().number(), mayAutoCollect);
            // Before the screen check: the chest a map was seen in may be closed by now.
            if (mayAutoCollect) retryAutoCollect(mc);

            if (!(mc.currentScreen instanceof HandledScreen<?> screen)) {
                this.alertLog.syncToken(null);
                this.scopeAllowedThisTick = false;
                return;
            }

            this.alertLog.syncToken(screen);
            refreshSnapshot();

            // Auto-collection has no tracked-list prerequisite: it inspects
            // every map slot regardless of wishlist membership. But
            // TRACKING_ENABLED is Configs.Tracking's section master switch,
            // so it must gate the whole method -- both this wishlist scan
            // and auto-collection -- unconditionally; AUTO_COLLECT alone
            // must never bypass a fully disabled tracking section. Routed
            // through a pure function (not an inline `if`) so this decision,
            // the exact thing the TRACKING_ENABLED=false/AUTO_COLLECT=true
            // bug lived in, is directly unit testable. See
            // shouldScanThisTick() below.
            boolean hasTrackedIds = !this.trackedIds.isEmpty();
            if (!shouldScanThisTick(trackingEnabled, hasTrackedIds, autoCollectEnabled)) return;

            // Scope allowlist: classify the open screen once per tick (not per
            // slot) and bail before scanning at all if this category of GUI is
            // switched off, same effect as if the screen weren't open. Cached
            // on scopeAllowedThisTick so shouldHighlight() below (and
            // isAutoCollectEligible()) can apply the same gate to the
            // persistent slot highlight and to auto-collection, not just
            // this scan.
            String title = screen.getTitle().getString();
            TrackingScope scope = TrackingScope.classify(classifyContainerKind(screen), title);
            this.scopeAllowedThisTick = isScopeAllowed(scope);
            if (!this.scopeAllowedThisTick) {
                DebugLog.tracking("scope " + scope + " disabled, skipping alert scan");
                return;
            }

            boolean dirty = false;
            List<Slot> slots = screen.getScreenHandler().slots;
            for (int i = 0; i < slots.size(); i++) {
                ItemStack stack = slots.get(i).getStack();
                MapIdComponent component = stack.get(DataComponentTypes.MAP_ID);
                if (component == null) continue;

                int mapId = component.id();

                if (autoCollectEnabled) {
                    maybeAutoCollect(mc, mapId, mayAutoCollect);
                }

                if (!hasTrackedIds) continue;
                if (!this.trackedIds.contains(mapId)) continue;
                if (!this.alertLog.shouldAlert(screen, mapId)) continue;

                TrackedGroups.Group group = this.groupById.get(mapId);
                this.alertLog.noteHighlight(mapId);
                this.matchedColors.put(mapId, group.color());
                DebugLog.tracking("tracked map " + mapId + " found in " + title + " slot " + i);
                TrackingNotifier.alert(mc, mapId, group.name(), title, i);

                if (Configs.Tracking.AUTO_REMOVE_ON_MATCH.getBooleanValue()) {
                    removeTracked(mapId);
                    dirty = true;
                }
            }

            if (dirty) {
                // Written straight away so an auto removal survives a crash rather
                // than waiting for a clean shutdown to flush, but only once per
                // tick no matter how many slots matched.
                Configs.saveToFile();
            }
        } catch (Throwable t) {
            DonutMapartsMod.LOGGER.error("Unhandled exception in tracking screen scan", t);
        }
    }

    /**
     * The whole tracked-id-scan/auto-collect gating decision for one tick,
     * as a pure function. TRACKING_ENABLED is Configs.Tracking's section
     * master switch: it must gate BOTH the tracked-id wishlist scan and
     * auto-collection unconditionally, so AUTO_COLLECT alone can never
     * bypass a fully disabled tracking section. hasTrackedIds and
     * autoCollectEnabled only decide whether to proceed once trackingEnabled
     * is confirmed on. Split out of tickScreen()'s inline conditional
     * (mirroring isHighlightEligible/isAutoCollectEligible below) because
     * tickScreen() itself needs a live MinecraftClient and reading Configs
     * needs a running Fabric Loader (malilib's ConfigBase reaches into
     * FabricLoaderImpl during class init), neither of which a plain JUnit
     * run provides -- exactly why the original bug (TRACKING_ENABLED=false
     * not gating AUTO_COLLECT=true) went untested. Package-private for
     * tests.
     */
    boolean shouldScanThisTick(boolean trackingEnabled, boolean hasTrackedIds, boolean autoCollectEnabled) {
        if (!trackingEnabled) return false;
        return hasTrackedIds || autoCollectEnabled;
    }

    /**
     * Whether auto-collection may send anything right now. The master switch for
     * capturing counts too: joining with it off never opens a session, so
     * switching it off later must stop this as well. Package-private for tests.
     */
    static boolean mayAutoCollect(boolean trackingEnabled, boolean autoCollectEnabled,
                                  boolean captureEnabled, boolean onDonutSmp) {
        return trackingEnabled && autoCollectEnabled && captureEnabled && onDonutSmp;
    }

    /**
     * Fires an auto-collection submission for one slot's map id, unless
     * already ineligible (wrong scope, not allowed right now, or already
     * submitted this session) or the upload session has no token yet. Marks the
     * id submitted before the response comes back: a slow request must not be
     * repeated every tick while the container stays open. Only AutoCollectLog
     * decides on another try.
     */
    private void maybeAutoCollect(MinecraftClient mc, int mapId, boolean mayAutoCollect) {
        if (!isAutoCollectEligible(mapId, mayAutoCollect)) return;
        String apiToken = UploadSession.INSTANCE.tokenOrNull();
        BackendClient client = UploadSession.INSTANCE.clientOrNull();
        if (apiToken == null || client == null) {
            DebugLog.tracking("auto-collect skipped for map " + mapId + ", no active session yet");
            return;
        }
        if (this.autoCollectLog.claim(mapId, System.currentTimeMillis())) {
            submitAutoCollect(mc, client, apiToken, mapId);
        }
    }

    private void retryAutoCollect(MinecraftClient mc) {
        String apiToken = UploadSession.INSTANCE.tokenOrNull();
        BackendClient client = UploadSession.INSTANCE.clientOrNull();
        if (apiToken == null || client == null) return;
        Integer mapId = this.autoCollectLog.nextRetry(System.currentTimeMillis());
        if (mapId != null) submitAutoCollect(mc, client, apiToken, mapId);
    }

    /** The upload of this map is confirmed. Client thread only, like everything here. */
    public void onMapUploaded(int mapId) {
        this.autoCollectLog.onUploaded(mapId, System.currentTimeMillis());
    }

    /** The player linked an account, so the wall takes their maps now. Client thread only. */
    public void onLinked() {
        this.autoCollectLog.onLinked();
    }

    private void submitAutoCollect(MinecraftClient mc, BackendClient client, String apiToken, int mapId) {
        int visit = UploadSession.INSTANCE.visit().number();
        DebugLog.tracking("auto-collect submitting map " + mapId);
        client.submitCollectionEvent(apiToken, mapId).thenAccept(answer -> mc.execute(() -> {
            this.autoCollectLog.onAnswer(visit, mapId, answer, System.currentTimeMillis());
            if (answer.kind() == BackendClient.CollectAnswer.Kind.ADDED) {
                TrackingNotifier.autoCollected(mc, mapId);
            } else {
                DebugLog.tracking("auto-collect not accepted for map " + mapId + ": " + answer.kind());
            }
        }));
    }

    /**
     * The Configs-free half of the auto-collect decision (scope + session
     * dedup + the passed-in mayAutoCollect signal), split out the same way
     * isHighlightEligible is split from shouldHighlight so it is unit
     * testable without a live Fabric Loader or UploadSession/Minecraft
     * instance. Package-private for tests.
     */
    boolean isAutoCollectEligible(int mapId, boolean mayAutoCollect) {
        if (!this.scopeAllowedThisTick) return false;
        if (!mayAutoCollect) return false;
        return !this.autoCollectLog.knows(mapId);
    }

    /**
     * True while the slot should pulse. The union of "still tracked" and "matched
     * during this screen opening" is what keeps a slot glowing after auto remove
     * has already pulled the ID out of the list. Also gated on the scope cached
     * by the last tickScreen() call, so a disallowed GUI category (e.g.
     * TRACK_STORAGE off) suppresses the highlight the same way it already
     * suppresses the sound/toast alert -- without threading screen context
     * through this per-slot, per-frame call.
     */
    public boolean shouldHighlight(int mapId) {
        if (!Configs.Tracking.TRACKING_ENABLED.getBooleanValue()) return false;
        return isHighlightEligible(mapId);
    }

    /** RGB of the group a highlighted map belongs to (or belonged to, before auto remove). */
    public int highlightColor(int mapId) {
        TrackedGroups.Group group = this.groupById.get(mapId);
        if (group != null) return group.color();
        return this.matchedColors.getOrDefault(mapId, TrackedGroups.PALETTE[0]);
    }

    /**
     * The trackedIds/scope half of shouldHighlight(), split out from the
     * Configs.Tracking.TRACKING_ENABLED check above so it can be unit tested
     * directly: touching Configs at all requires a live Fabric Loader
     * (malilib's ConfigBase reaches into FabricLoaderImpl during class init),
     * which a plain JUnit run does not provide -- the same reason this class
     * had no tests before this method existed. Package-private for tests.
     */
    boolean isHighlightEligible(int mapId) {
        if (!this.scopeAllowedThisTick) return false;
        return this.alertLog.isHighlighted(mapId) || this.trackedIds.contains(mapId);
    }

    /** Found one copy, so the whole group it belongs to is done. */
    private void removeTracked(int mapId) {
        List<String> updated = TrackedGroups.removeContaining(
            Configs.Tracking.TRACKED_GROUPS.getStrings(), mapId);
        Configs.Tracking.TRACKED_GROUPS.setStrings(updated);
        refreshSnapshot();
        DebugLog.tracking("auto-removed the group holding map " + mapId + ", " + updated.size() + " groups left");
    }

    private void refreshSnapshot() {
        List<String> current = Configs.Tracking.TRACKED_GROUPS.getStrings();
        if (current.equals(this.snapshotSource)) return;
        this.snapshotSource = List.copyOf(current);
        this.groupById = TrackedGroups.byId(TrackedGroups.decode(current));
        this.trackedIds = this.groupById.keySet();
        DebugLog.tracking("tracked ID snapshot rebuilt, " + this.trackedIds.size() + " IDs");
    }

    /**
     * Coarse Minecraft-side signal for TrackingScope.classify(). A shulker box
     * gets its own dedicated ScreenHandlerType; a plain chest, an ender chest,
     * and a generic server GUI (e.g. the Auction House) all share the same
     * generic 9xN handler type on the wire and are only told apart by title,
     * which classify() handles from here.
     */
    public static TrackingScope.ContainerKind classifyContainerKind(HandledScreen<?> screen) {
        // The player inventory (and creative) handler has no registered type and
        // throws from getType() rather than returning null.
        ScreenHandlerType<?> type;
        try {
            type = screen.getScreenHandler().getType();
        } catch (UnsupportedOperationException e) {
            return TrackingScope.ContainerKind.OTHER;
        }
        if (type == ScreenHandlerType.SHULKER_BOX) return TrackingScope.ContainerKind.SHULKER_BOX;
        if (isGenericContainer(type)) return TrackingScope.ContainerKind.GENERIC_CONTAINER;
        return TrackingScope.ContainerKind.OTHER;
    }

    private static boolean isGenericContainer(ScreenHandlerType<?> type) {
        return type == ScreenHandlerType.GENERIC_9X1
            || type == ScreenHandlerType.GENERIC_9X2
            || type == ScreenHandlerType.GENERIC_9X3
            || type == ScreenHandlerType.GENERIC_9X4
            || type == ScreenHandlerType.GENERIC_9X5
            || type == ScreenHandlerType.GENERIC_9X6;
    }

    private static boolean isScopeAllowed(TrackingScope scope) {
        return switch (scope) {
            case CHEST, ENDER_CHEST, SHULKER_BOX -> Configs.Tracking.TRACK_STORAGE.getBooleanValue();
            case AUCTION_HOUSE -> Configs.Tracking.TRACK_AUCTION_AND_ORDERS.getBooleanValue();
            case OTHER -> Configs.Tracking.TRACK_OTHER.getBooleanValue();
        };
    }
}
