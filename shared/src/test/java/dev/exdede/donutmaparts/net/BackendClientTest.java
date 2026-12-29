package dev.exdede.donutmaparts.net;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import dev.exdede.donutmaparts.net.BackendClient.LinkAnswer;
import dev.exdede.donutmaparts.queue.MapCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class BackendClientTest {
    HttpServer server;
    String baseUrl;
    AtomicReference<String> lastAuth = new AtomicReference<>();
    AtomicReference<JsonObject> lastBody = new AtomicReference<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    void respondWith(String path, String json) {
        server.createContext(path, ex -> {
            lastAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] req = ex.getRequestBody().readAllBytes();
            if (req.length > 0) {
                lastBody.set(JsonParser.parseString(new String(req, StandardCharsets.UTF_8)).getAsJsonObject());
            }
            byte[] out = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
    }

    @Test
    void handshakeSendsIdentityAndReturnsToken() throws Exception {
        respondWith("/api/mod/handshake", "{\"api_token\":\"" + "a".repeat(64) + "\"}");
        BackendClient client = new BackendClient(baseUrl);
        String token = client.handshake(
            "11111111-2222-3333-4444-555555555555", "ExDeDe", "b".repeat(64), "0.1.0", null).get();
        assertEquals("a".repeat(64), token);
        JsonObject body = lastBody.get();
        assertEquals("11111111-2222-3333-4444-555555555555", body.get("minecraft_uuid").getAsString());
        assertEquals("ExDeDe", body.get("ign").getAsString());
        assertEquals("b".repeat(64), body.get("hwid_hash").getAsString());
        assertEquals("0.1.0", body.get("mod_version").getAsString());
        assertFalse(body.has("hash"), "must never send a client-side hash");
        assertFalse(body.has("mojang_challenge"), "no proof made, no challenge sent");
    }

    @Test
    void challengeThenHandshakeSendsTheChallengeBack() throws Exception {
        String challenge = "c".repeat(40);
        respondWith("/api/mod/handshake/challenge", "{\"challenge\":\"" + challenge + "\"}");
        respondWith("/api/mod/handshake", "{\"api_token\":\"" + "a".repeat(64) + "\"}");
        BackendClient client = new BackendClient(baseUrl);
        String got = client.challenge().get();
        assertEquals(challenge, got);
        client.handshake("11111111-2222-3333-4444-555555555555", "ExDeDe", "b".repeat(64), "0.1.0", got).get();
        assertEquals(challenge, lastBody.get().get("mojang_challenge").getAsString());
    }

    @Test
    void proofServerIdMatchesTheBackend() {
        // Same vector as backend/test/handshake.test.ts.
        assertEquals("d7ef61ff5317c6092d9023593c1a2cfcfa710d22", BackendClient.proofServerId("c".repeat(40)));
    }

    @Test
    void malformedChallengeIsRefused() {
        respondWith("/api/mod/handshake/challenge", "{\"challenge\":\"not-hex\"}");
        BackendClient client = new BackendClient(baseUrl);
        assertThrows(ExecutionException.class, () -> client.challenge().get());
    }

    @Test
    void handshake403IsADeviceMismatch() {
        server.createContext("/api/mod/handshake", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(403, -1);
            ex.close();
        });
        BackendClient client = new BackendClient(baseUrl);
        ExecutionException e = assertThrows(ExecutionException.class, () -> client.handshake(
            "11111111-2222-3333-4444-555555555555", "ExDeDe", "b".repeat(64), "0.1.0", null).get());
        assertInstanceOf(BackendClient.DeviceMismatch.class, e.getCause());
    }

    @Test
    void statusSendsBearerTokenAndParsesRestricted() throws Exception {
        respondWith("/api/mod/status", "{\"restricted\":true}");
        BackendClient client = new BackendClient(baseUrl);
        boolean restricted = client.status("c".repeat(64), "0.1.0").get();
        assertTrue(restricted);
        assertEquals("Bearer " + "c".repeat(64), lastAuth.get());
    }

    @Test
    void uploadBatchSendsBase64PixelsAndParsesResults() throws Exception {
        respondWith("/api/mod/upload-batch",
            "{\"results\":[{\"minecraft_map_id\":5,\"status\":\"uploaded\"}]}");
        BackendClient client = new BackendClient(baseUrl + "/");
        byte[] pixels = new byte[16384];
        var results = client.uploadBatch("c".repeat(64),
            List.of(new MapCapture(5, "d".repeat(64), pixels)), "Paper").get();
        assertEquals(1, results.size());
        assertEquals(5, results.get(0).mapId());
        assertEquals("uploaded", results.get(0).status());
        JsonObject body = lastBody.get();
        var item = body.getAsJsonArray("items").get(0).getAsJsonObject();
        assertEquals(5, item.get("minecraft_map_id").getAsInt());
        assertEquals(21848, item.get("pixel_data").getAsString().length());
        assertEquals("Paper", item.get("server_brand_hint").getAsString());
        assertFalse(item.has("hash"), "must never send a client-side hash");
    }

    @Test
    void non200CompletesExceptionally() throws Exception {
        server.createContext("/api/mod/status", ex -> {
            ex.sendResponseHeaders(401, -1);
            ex.close();
        });
        BackendClient client = new BackendClient(baseUrl);
        assertThrows(Exception.class, () -> client.status("c".repeat(64), "0.1.0").get());
    }

    void refuseWith(String path, int status, String retryAfter) {
        server.createContext(path, ex -> {
            ex.getRequestBody().readAllBytes();
            if (retryAfter != null) ex.getResponseHeaders().set("Retry-After", retryAfter);
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
    }

    BackendClient.TryLater refusedUpload(int status, String retryAfter) {
        String path = "/s" + status + "-" + java.util.UUID.randomUUID();
        refuseWith(path + "/api/mod/upload-batch", status, retryAfter);
        ExecutionException e = assertThrows(ExecutionException.class, () -> new BackendClient(baseUrl + path)
            .uploadBatch("c".repeat(64), List.of(new MapCapture(5, "d".repeat(64), new byte[16384])), null).get());
        return BackendClient.TryLater.in(e.getCause());
    }

    @Test
    void upload429And503AskToTryLater() {
        assertEquals(60_000, refusedUpload(429, "60").retryAfterMillis());
        assertEquals(300_000, refusedUpload(503, " 300 ").retryAfterMillis());
        assertEquals(0, refusedUpload(503, null).retryAfterMillis());
        assertEquals(0, refusedUpload(503, "soon").retryAfterMillis());
        assertEquals(0, refusedUpload(503, "-5").retryAfterMillis());
        assertEquals(3_600_000, refusedUpload(503, "86400").retryAfterMillis());
        assertEquals(3_600_000, refusedUpload(503, "9".repeat(40)).retryAfterMillis());
        assertNull(refusedUpload(500, "60"));
        assertNull(refusedUpload(400, null));
    }

    BackendClient.CollectAnswer collect(int status, String retryAfter) throws Exception {
        String path = "/c" + status;
        refuseWith(path + "/api/mod/collections/add", status, retryAfter);
        return new BackendClient(baseUrl + path).submitCollectionEvent("c".repeat(64), 5).get();
    }

    @Test
    void submitCollectionEventTellsEveryKindOfNoApart() throws Exception {
        for (int status : new int[] {400, 401, 403}) {
            assertEquals(BackendClient.CollectAnswer.Kind.REFUSED, collect(status, null).kind(), "HTTP " + status);
        }
        assertEquals(BackendClient.CollectAnswer.Kind.NOT_ON_WALL, collect(404, null).kind());
        for (int status : new int[] {500, 502}) {
            assertEquals(BackendClient.CollectAnswer.Kind.FAILED, collect(status, null).kind(), "HTTP " + status);
        }
        assertEquals(BackendClient.CollectAnswer.Kind.TRY_LATER, collect(503, null).kind());
        assertEquals(new BackendClient.CollectAnswer(BackendClient.CollectAnswer.Kind.TRY_LATER, 60_000),
            collect(429, "60"));
        server.stop(0);
        assertEquals(BackendClient.CollectAnswer.Kind.FAILED,
            new BackendClient(baseUrl).submitCollectionEvent("c".repeat(64), 5).get().kind(), "no connection");
    }

    @Test
    void submitCollectionEventSendsBearerTokenAndMapIdAndResolvesAddedOn200() throws Exception {
        respondWith("/api/mod/collections/add", "{\"ok\":true}");
        BackendClient client = new BackendClient(baseUrl);
        var answer = client.submitCollectionEvent("c".repeat(64), 5).get();
        assertEquals(BackendClient.CollectAnswer.Kind.ADDED, answer.kind());
        assertEquals("Bearer " + "c".repeat(64), lastAuth.get());
        assertEquals(5, lastBody.get().get("minecraft_map_id").getAsInt());
    }

    @Test
    void submitLinkCodeSendsBearerTokenAndCodeAndResolvesTrueOn200() throws Exception {
        respondWith("/api/mod/link", "{\"ok\":true,\"display_name\":\"ExDeDe\"}");
        BackendClient client = new BackendClient(baseUrl);
        assertEquals(LinkAnswer.LINKED, client.submitLinkCode("c".repeat(64), "A1B2C3D4").get());
        assertEquals("Bearer " + "c".repeat(64), lastAuth.get());
        assertEquals("A1B2C3D4", lastBody.get().get("code").getAsString());
    }

    private LinkAnswer linkAnswerFor(int status) throws Exception {
        server.createContext("/api/mod/link", ex -> {
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
        LinkAnswer answer = new BackendClient(baseUrl).submitLinkCode("c".repeat(64), "A1B2C3D4").get();
        server.removeContext("/api/mod/link");
        return answer;
    }

    @Test
    void aCodeTheWallDoesNotTakeIsRefusedWithoutAReason() throws Exception {
        // 400 (invalid, expired or used code) and 409 (already linked).
        for (int status : new int[] {400, 409}) assertEquals(LinkAnswer.REFUSED, linkAnswerFor(status));
    }

    @Test
    void aLoginMojangDidNotConfirmNeedsARejoinNotAnotherCode() throws Exception {
        assertEquals(LinkAnswer.REJOIN, linkAnswerFor(403));
    }

    @Test
    void aBusyWallOrMojangBeingDownDoesNotBlameTheCode() throws Exception {
        // 502 is the wall not reaching Mojang. The code is still good after all of these.
        for (int status : new int[] {429, 500, 502, 503}) assertEquals(LinkAnswer.TRY_LATER, linkAnswerFor(status));
        String gone = baseUrl;
        server.stop(0);
        assertEquals(LinkAnswer.TRY_LATER, new BackendClient(gone).submitLinkCode("c".repeat(64), "A1B2C3D4").get());
    }
}
