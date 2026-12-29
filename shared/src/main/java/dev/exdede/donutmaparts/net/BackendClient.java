package dev.exdede.donutmaparts.net;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.exdede.donutmaparts.queue.MapCapture;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Thin async client for the mod-facing backend API. Pure Java, no
 * Minecraft imports, fully covered by unit tests against a stub server.
 */
public class BackendClient {
    public record ItemResult(int mapId, String status) {}

    /** The handshake was refused because another device holds this account (HTTP 403). */
    public static final class DeviceMismatch extends RuntimeException {
        public DeviceMismatch() {
            super("account registered to a different device", null, false, false);
        }
    }

    /** The wall is too busy, or takes nothing right now (HTTP 429 or 503). Asking again later can work. */
    public static final class TryLater extends RuntimeException {
        /** A longer Retry-After is cut to this, so one odd answer cannot stop uploads for good. */
        public static final long MAX_RETRY_AFTER_MILLIS = 3_600_000;

        private final long retryAfterMillis;

        TryLater(String message, String retryAfter) {
            super(message, null, false, false);
            this.retryAfterMillis = parse(retryAfter);
        }

        /** 0 when the wall gave no time in seconds. */
        public long retryAfterMillis() { return retryAfterMillis; }

        /** The TryLater behind a failed future, or null when it failed for another reason. */
        public static TryLater in(Throwable e) {
            if (e instanceof CompletionException && e.getCause() != null) e = e.getCause();
            return e instanceof TryLater later ? later : null;
        }

        private static long parse(String seconds) {
            if (seconds == null || !seconds.trim().matches("[0-9]+")) return 0;
            String digits = seconds.trim();
            if (digits.length() > 9) return MAX_RETRY_AFTER_MILLIS;
            return Math.min(Long.parseLong(digits) * 1000, MAX_RETRY_AFTER_MILLIS);
        }
    }

    /** The wall broke while answering (any 5xx but 503). */
    static final class ServerError extends RuntimeException {
        private final int status;

        ServerError(String message, int status) {
            super(message, null, false, false);
            this.status = status;
        }
    }

    /** Whether the same request can work later: busy, broken or not reachable, but no refusal. */
    public static boolean isTemporary(Throwable e) {
        if (e instanceof CompletionException && e.getCause() != null) e = e.getCause();
        return e instanceof TryLater || e instanceof ServerError || e instanceof IOException;
    }

    /**
     * Whether the wall itself never answered: no connection, or something in front of it says it is
     * down (502, 504, Cloudflare's 520 to 524). A 500 is not one: that request itself may be the reason.
     */
    public static boolean isUnreachable(Throwable e) {
        if (e instanceof CompletionException && e.getCause() != null) e = e.getCause();
        return e instanceof IOException || (e instanceof ServerError error
            && (error.status == 502 || error.status == 504 || (error.status >= 520 && error.status <= 524)));
    }

    /** How the wall answered one "add this map to my collection". */
    public record CollectAnswer(Kind kind, long retryAfterMillis) {
        public enum Kind {
            ADDED,
            /** Asking again would get the same answer. */
            REFUSED,
            /** The wall does not have this map, or not yet (404). */
            NOT_ON_WALL,
            /** Too busy for any request right now (429 or 503). */
            TRY_LATER,
            /** This one request went wrong: another 5xx, or no answer. */
            FAILED
        }
    }

    private final String baseUrl;
    private final HttpClient http;

    public BackendClient(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    }

    /**
     * A single-use server id for the Mojang session proof: the game joins it
     * with Mojang, and the backend asks Mojang who did. Fails on a backend
     * that predates the proof, and the caller then handshakes without one.
     */
    public CompletableFuture<String> challenge() {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/mod/handshake/challenge"))
            .timeout(Duration.ofSeconds(15))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build();
        return send(req).thenApply(json -> {
            String challenge = json.get("challenge").getAsString();
            if (!challenge.matches("[0-9a-f]{40}")) throw new IllegalStateException("malformed challenge");
            return challenge;
        });
    }

    /**
     * The server id the game joins for a challenge: a hash of it under our own
     * label, never the challenge itself. A backend that could pick the exact
     * server id could hand out a real server's login hash and log in there as
     * the player. The backend computes the same value for Mojang's hasJoined.
     */
    public static String proofServerId(String challenge) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                .digest(("donutmaparts-proof:" + challenge).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** mojangChallenge is null when the session proof was not made. */
    public CompletableFuture<String> handshake(String minecraftUuid, String ign, String hwidHash, String modVersion,
                                               String mojangChallenge) {
        JsonObject body = new JsonObject();
        body.addProperty("minecraft_uuid", minecraftUuid);
        body.addProperty("ign", ign);
        body.addProperty("hwid_hash", hwidHash);
        body.addProperty("mod_version", modVersion);
        if (mojangChallenge != null) body.addProperty("mojang_challenge", mojangChallenge);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/mod/handshake"))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build();
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
            .thenApply(resp -> {
                if (resp.statusCode() == 403) throw new DeviceMismatch();
                return json(req, resp).get("api_token").getAsString();
            });
    }

    public CompletableFuture<Boolean> status(String apiToken, String modVersion) {
        String query = "?mod_version=" + URLEncoder.encode(modVersion, StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/mod/status" + query))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bearer " + apiToken)
            .GET()
            .build();
        return send(req).thenApply(json -> json.get("restricted").getAsBoolean());
    }

    public CompletableFuture<List<ItemResult>> uploadBatch(String apiToken, List<MapCapture> items, String serverBrandHint) {
        JsonArray arr = new JsonArray();
        for (MapCapture c : items) {
            JsonObject o = new JsonObject();
            o.addProperty("minecraft_map_id", c.mapId());
            o.addProperty("pixel_data", Base64.getEncoder().encodeToString(c.pixels()));
            if (serverBrandHint != null && !serverBrandHint.isBlank()) {
                o.addProperty("server_brand_hint", serverBrandHint);
            }
            arr.add(o);
        }
        JsonObject body = new JsonObject();
        body.add("items", arr);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/mod/upload-batch"))
            .timeout(Duration.ofSeconds(60))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiToken)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build();
        return send(req).thenApply(json -> {
            List<ItemResult> out = new ArrayList<>();
            for (var el : json.getAsJsonArray("results")) {
                JsonObject o = el.getAsJsonObject();
                out.add(new ItemResult(o.get("minecraft_map_id").getAsInt(), o.get("status").getAsString()));
            }
            return out;
        });
    }

    /**
     * Submits a single "add this map to my collection" event. Idempotent
     * server-side (INSERT OR IGNORE), so sending one twice does no harm.
     * No answer is an error for this feature, so the future always resolves:
     * whatever is not a 200 and has no kind of its own (403 unverified account)
     * is REFUSED.
     */
    public CompletableFuture<CollectAnswer> submitCollectionEvent(String apiToken, int minecraftMapId) {
        JsonObject body = new JsonObject();
        body.addProperty("minecraft_map_id", minecraftMapId);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/mod/collections/add"))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiToken)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build();
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).handle((resp, failure) -> {
            if (failure != null) return new CollectAnswer(CollectAnswer.Kind.FAILED, 0);
            int status = resp.statusCode();
            if (status == 429 || status == 503) {
                return new CollectAnswer(CollectAnswer.Kind.TRY_LATER, tryLater(req, resp).retryAfterMillis());
            }
            CollectAnswer.Kind kind = status == 200 ? CollectAnswer.Kind.ADDED
                : status == 404 ? CollectAnswer.Kind.NOT_ON_WALL
                : status >= 500 ? CollectAnswer.Kind.FAILED
                : CollectAnswer.Kind.REFUSED;
            return new CollectAnswer(kind, 0);
        });
    }

    /** How the wall answered an account link code. */
    public enum LinkAnswer {
        LINKED,
        /** Mojang did not confirm this login, so no code can work before the next join (403). */
        REJOIN,
        /** Busy, broken, not reachable, or Mojang was. Says nothing about the code. */
        TRY_LATER,
        /**
         * Invalid, expired or used code (400), or already linked (409). The wall
         * does not say which on purpose, so nobody can probe codes.
         */
        REFUSED
    }

    /** Submits the account link code the player typed in. Never fails. */
    public CompletableFuture<LinkAnswer> submitLinkCode(String apiToken, String code) {
        JsonObject body = new JsonObject();
        body.addProperty("code", code);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/mod/link"))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiToken)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build();
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).handle((resp, failure) -> {
            if (failure != null) return LinkAnswer.TRY_LATER;
            int status = resp.statusCode();
            return status == 200 ? LinkAnswer.LINKED
                : status == 403 ? LinkAnswer.REJOIN
                : status == 429 || status >= 500 ? LinkAnswer.TRY_LATER
                : LinkAnswer.REFUSED;
        });
    }

    private CompletableFuture<JsonObject> send(HttpRequest req) {
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenApply(resp -> json(req, resp));
    }

    private static TryLater tryLater(HttpRequest req, HttpResponse<String> resp) {
        return new TryLater("HTTP " + resp.statusCode() + " from " + req.uri().getPath(),
            resp.headers().firstValue("Retry-After").orElse(null));
    }

    private static JsonObject json(HttpRequest req, HttpResponse<String> resp) {
        if (resp.statusCode() == 429 || resp.statusCode() == 503) throw tryLater(req, resp);
        String error = "HTTP " + resp.statusCode() + " from " + req.uri().getPath();
        if (resp.statusCode() >= 500) throw new ServerError(error, resp.statusCode());
        if (resp.statusCode() != 200) throw new IllegalStateException(error);
        return JsonParser.parseString(resp.body()).getAsJsonObject();
    }
}
