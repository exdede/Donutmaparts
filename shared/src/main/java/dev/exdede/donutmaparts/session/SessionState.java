package dev.exdede.donutmaparts.session;

import dev.exdede.donutmaparts.net.BackendClient;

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
    private boolean restricted;
    private boolean onDonutSmp;
    private String apiToken;
    private BackendClient client;

    synchronized boolean isActive() { return active && apiToken != null; }
    synchronized boolean isRestricted() { return restricted; }
    synchronized boolean isOnDonutSmp() { return onDonutSmp; }
    synchronized String token() { return apiToken; }
    synchronized BackendClient client() { return client; }

    /** Forgets everything about the last server. Returns the number of the new visit. */
    synchronized int startVisit() {
        active = false;
        restricted = false;
        onDonutSmp = false;
        apiToken = null;
        client = null;
        return ++visit;
    }

    synchronized void enterDonutSmp() { onDonutSmp = true; }
    synchronized void useClient(BackendClient backend) { client = backend; }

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
        restricted = isRestricted;
        active = !isRestricted;
    }
}
