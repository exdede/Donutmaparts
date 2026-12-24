package dev.exdede.donutmaparts.session;

import dev.exdede.donutmaparts.net.BackendClient;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Logs in to the wall for one visit: challenge, handshake, status. When the
 * wall is busy, broken or not reachable it tries again later, and the visit
 * counts as "login running" until then, so held maps wait. A refusal is final.
 * Leaving the server or switching capturing off ends the tries. Pure Java, no
 * Minecraft imports, unit tested against a stub server.
 */
final class WallLogin {
    /** Wait before each further try, the last one again and again. The wall can ask for more. */
    static final long[] RETRY_MILLIS = {10_000, 30_000, 120_000, 300_000};
    /** About 45 minutes. After that the next join starts over. */
    static final int MAX_TRIES = 12;

    record Player(String uuid, String ign, String hwidHash, String modVersion) {}

    /** Runs a task once after the given time, on any thread. */
    interface Timer {
        void runLater(Runnable task, long millis);
    }

    /**
     * proveSession makes the Mojang proof for a challenge and may block. The
     * two others run at most once per login, on an HTTP thread.
     */
    record Callbacks(Predicate<String> proveSession, Runnable onRestricted, Runnable onDeviceMismatch) {}

    private final SessionState state;
    private final BooleanSupplier captureEnabled;
    private final Timer timer;
    private final Consumer<String> log;

    WallLogin(SessionState state, BooleanSupplier captureEnabled, Timer timer, Consumer<String> log) {
        this.state = state;
        this.captureEnabled = captureEnabled;
        this.timer = timer;
        this.log = log;
    }

    void start(int visit, BackendClient wall, Player player, Callbacks callbacks) {
        state.startLogin(wall);
        attempt(1, visit, wall, player, callbacks);
    }

    private void attempt(int number, int visit, BackendClient wall, Player player, Callbacks callbacks) {
        wall.challenge()
            // Async: the proof is a blocking call to Mojang and must stay off the game thread.
            // Skipped once the player has left: the game may be logging in to the next server through Mojang right now.
            .thenApplyAsync(challenge ->
                state.isCurrent(visit) && callbacks.proveSession().test(challenge) ? challenge : null)
            .exceptionally(e -> {
                // Without the proof a new PC is refused for good, so a busy wall is asked again.
                if (number < MAX_TRIES && BackendClient.isTemporary(e)) throw asCompletion(e);
                log.accept("no session challenge, handshaking without proof: " + e.getMessage());
                return null;
            })
            .thenCompose(challenge -> {
                state.requireCurrent(visit);
                return wall.handshake(player.uuid(), player.ign(), player.hwidHash(), player.modVersion(), challenge);
            })
            .thenCompose(token -> {
                state.acceptToken(visit, token);
                log.accept("handshake ok");
                return wall.status(token, player.modVersion());
            })
            .thenAccept(isRestricted -> {
                state.acceptStatus(visit, isRestricted);
                if (isRestricted) {
                    log.accept("status restricted, uploads paused");
                    callbacks.onRestricted().run();
                } else {
                    log.accept("status ok, session active");
                }
            })
            .exceptionally(e -> {
                if (!state.isCurrent(visit)) {
                    log.accept("dropped a late login answer: the player left that server");
                } else if (number < MAX_TRIES && BackendClient.isTemporary(e)) {
                    long wait = RETRY_MILLIS[Math.min(number, RETRY_MILLIS.length) - 1];
                    BackendClient.TryLater later = BackendClient.TryLater.in(e);
                    if (later != null) wait = Math.max(wait, later.retryAfterMillis());
                    log.accept("login failed, next try in " + wait / 1000 + " s: " + e.getMessage());
                    timer.runLater(() -> retry(number + 1, visit, wall, player, callbacks), wait);
                } else {
                    // The session stays inactive, uploads simply do not happen.
                    state.loginFailed(visit);
                    log.accept("login failed: " + e.getMessage());
                    Throwable cause = e instanceof CompletionException ? e.getCause() : e;
                    if (cause instanceof BackendClient.DeviceMismatch) callbacks.onDeviceMismatch().run();
                }
                return null;
            });
    }

    private static CompletionException asCompletion(Throwable e) {
        return e instanceof CompletionException already ? already : new CompletionException(e);
    }

    private void retry(int number, int visit, BackendClient wall, Player player, Callbacks callbacks) {
        if (!state.isCurrent(visit)) return;
        if (!captureEnabled.getAsBoolean()) {
            state.loginFailed(visit);
            return;
        }
        attempt(number, visit, wall, player, callbacks);
    }
}
