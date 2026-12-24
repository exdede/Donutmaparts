package dev.exdede.donutmaparts.session;

import dev.exdede.donutmaparts.net.BackendClient;
import dev.exdede.donutmaparts.queue.Uploader;

/**
 * What the upload session knows about the server the player is on right now.
 * Every join and every leave starts a new visit, and an answer from the wall
 * only counts for the visit that asked for it. Without that, a slow handshake
 * that finished after the player had moved on switched capturing on for a
 * server that is not DonutSMP. Pure Java, no Minecraft imports, unit tested.
 */
final class SessionState {
    private int visit;
    private boolean active;
    private boolean loginRunning;
    private boolean restricted;
    private boolean onDonutSmp;
    private String apiToken;
    private BackendClient client;

    synchronized boolean isActive() { return active && apiToken != null; }
    synchronized boolean isRestricted() { return restricted; }
    synchronized boolean isOnDonutSmp() { return onDonutSmp; }
    synchronized String token() { return apiToken; }
    synchronized BackendClient client() { return client; }

    synchronized Visit current() {
        if (isActive()) return new Visit(visit, Visit.Login.DONE);
        return new Visit(visit, loginRunning ? Visit.Login.RUNNING : Visit.Login.NONE);
    }

    /** Where uploads go right now, null when they may not go anywhere. */
    synchronized Uploader.Target uploadTarget(boolean captureEnabled, String brandHint) {
        if (!captureEnabled || !isActive() || client == null) return null;
        return new Uploader.Target(client, apiToken, brandHint);
    }

    /** Forgets everything about the last server. Returns the number of the new visit. */
    synchronized int startVisit() {
        active = false;
        loginRunning = false;
        restricted = false;
        onDonutSmp = false;
        apiToken = null;
        client = null;
        return ++visit;
    }

    synchronized void enterDonutSmp() { onDonutSmp = true; }

    synchronized void startLogin(BackendClient backend) {
        client = backend;
        loginRunning = true;
    }

    /** Does nothing when the player has already left the server this visit was for. */
    synchronized void loginFailed(int visitNumber) {
        if (visitNumber == visit) loginRunning = false;
    }

    synchronized boolean isCurrent(int visitNumber) { return visitNumber == visit; }

    /** Throws when the player has left the server this visit was for. */
    synchronized void requireCurrent(int visitNumber) {
        if (visitNumber != visit) throw new IllegalStateException("left the server before the wall answered");
    }

    synchronized void acceptToken(int visitNumber, String token) {
        requireCurrent(visitNumber);
        apiToken = token;
    }

    synchronized void acceptStatus(int visitNumber, boolean isRestricted) {
        requireCurrent(visitNumber);
        loginRunning = false;
        restricted = isRestricted;
        active = !isRestricted;
    }
}
