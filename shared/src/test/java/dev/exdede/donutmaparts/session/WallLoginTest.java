package dev.exdede.donutmaparts.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.exdede.donutmaparts.capture.CaptureGate;
import dev.exdede.donutmaparts.capture.SettleTracker;
import dev.exdede.donutmaparts.net.BackendClient;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The login against a stub wall, with the waiting done by hand. */
class WallLoginTest {
    private record Waiting(Runnable task, long millis) {}

    private HttpServer server;
    private volatile int handshakeStatus = 200;
    private volatile int statusStatus = 200;
    private volatile int challengeStatus = 404;
    private volatile String retryAfter;
    private volatile boolean restricted;
    /** When set, the handshake is only answered once this opens. */
    private volatile CountDownLatch holdHandshake;
    private final AtomicInteger handshakes = new AtomicInteger();
    private final AtomicInteger restrictedNotices = new AtomicInteger();
    private final AtomicInteger deviceNotices = new AtomicInteger();
    private final BlockingQueue<Waiting> timer = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> log = new LinkedBlockingQueue<>();
    private volatile boolean captureEnabled = true;

    private final SessionState state = new SessionState();
    private final CaptureGate gate = new CaptureGate(state::current);
    private final WallLogin login = new WallLogin(state, () -> captureEnabled,
        (task, millis) -> timer.add(new Waiting(task, millis)), log::add);

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/api/mod/handshake", ex -> {
            ex.getRequestBody().readAllBytes();
            if (ex.getRequestURI().getPath().endsWith("/challenge")) {
                answer(ex, challengeStatus, "{\"server_id\":\"c\",\"challenge\":\"c\"}");
                return;
            }
            handshakes.incrementAndGet();
            CountDownLatch hold = holdHandshake;
            try {
                if (hold != null) hold.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            answer(ex, handshakeStatus, "{\"api_token\":\"token\"}");
        });
        server.createContext("/api/mod/status", ex ->
            answer(ex, statusStatus, "{\"restricted\":" + restricted + "}"));
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void answer(com.sun.net.httpserver.HttpExchange ex, int code, String json) throws java.io.IOException {
        if (retryAfter != null) ex.getResponseHeaders().set("Retry-After", retryAfter);
        byte[] out = json.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(code, out.length);
        ex.getResponseBody().write(out);
        ex.close();
    }

    private int join() {
        int visit = state.startVisit();
        state.enterDonutSmp();
        login.start(visit, new BackendClient("http://127.0.0.1:" + server.getAddress().getPort()),
            new WallLogin.Player("uuid", "ExDeDe", "b".repeat(64), "0.7.0"),
            new WallLogin.Callbacks(challenge -> false,
                restrictedNotices::incrementAndGet, deviceNotices::incrementAndGet));
        return visit;
    }

    private Waiting nextTry() throws Exception {
        Waiting next = timer.poll(10, TimeUnit.SECONDS);
        assertNotNull(next, "no further try was planned, log: " + log);
        return next;
    }

    private void awaitLog(String start) throws Exception {
        for (String line; (line = log.poll(10, TimeUnit.SECONDS)) != null; ) {
            if (line.startsWith(start)) return;
        }
        throw new AssertionError("never logged: " + start);
    }

    private void see(int mapId) {
        byte[] pixels = new byte[16384];
        Arrays.fill(pixels, (byte) mapId);
        gate.onUpdate(true, mapId, pixels, 0);
    }

    private List<Integer> captured() {
        gate.tick(true, 1_000, 100);
        return gate.tick(true, 2_000, 100).stream().map(SettleTracker.Promotion::mapId).sorted().toList();
    }

    @Test
    void aBusyHandshakeIsTriedAgainAndHeldMapsWait() throws Exception {
        handshakeStatus = 429;
        join();
        see(1);
        Waiting second = nextTry();
        assertEquals(10_000, second.millis());
        assertEquals(Visit.Login.RUNNING, state.current().login());
        assertEquals(List.of(), captured());
        see(2);

        retryAfter = "60";
        handshakeStatus = 503;
        second.task().run();
        Waiting third = nextTry();
        assertEquals(60_000, third.millis(), "the wall's own time counts when it is longer");

        handshakeStatus = 200;
        third.task().run();
        awaitLog("status ok");
        assertEquals(List.of(1, 2), captured());
        assertTrue(timer.isEmpty());
    }

    @Test
    void aBrokenStatusAnswerIsTriedAgain() throws Exception {
        statusStatus = 500;
        join();
        see(1);
        Waiting second = nextTry();
        assertFalse(state.isActive());
        statusStatus = 200;
        second.task().run();
        awaitLog("status ok");
        assertEquals(List.of(1), captured());
    }

    @Test
    void anUnreachableWallIsTriedAgainButNotForever() throws Exception {
        server.stop(0);
        join();
        see(1);
        long total = 0;
        for (int i = 1; i < WallLogin.MAX_TRIES; i++) {
            Waiting next = nextTry();
            assertEquals(WallLogin.RETRY_MILLIS[Math.min(i, 4) - 1], next.millis());
            total += next.millis();
            next.task().run();
        }
        awaitLog("login failed: ");
        assertTrue(timer.isEmpty());
        assertTrue(total > 1_800_000 && total < 3_600_000, "somewhere between half an hour and an hour");
        assertEquals(Visit.Login.NONE, state.current().login());
        assertEquals(List.of(), captured());
    }

    @Test
    void aRefusalIsFinal() throws Exception {
        handshakeStatus = 403;
        join();
        see(1);
        awaitLog("login failed: ");
        assertEquals(Visit.Login.NONE, state.current().login());
        handshakeStatus = 401;
        join();
        awaitLog("login failed: ");
        assertEquals(Visit.Login.NONE, state.current().login());
        restricted = true;
        handshakeStatus = 200;
        join();
        awaitLog("status restricted");
        assertEquals(Visit.Login.NONE, state.current().login());
        assertEquals(List.of(), captured());
        assertTrue(timer.isEmpty());
        assertEquals(3, handshakes.get());
    }

    @Test
    void theDeviceNoticeComesOnlyForA403() throws Exception {
        handshakeStatus = 429;
        join();
        Waiting second = nextTry();
        assertEquals(0, deviceNotices.get());
        handshakeStatus = 403;
        second.task().run();
        for (int i = 0; i < 1_000 && deviceNotices.get() == 0; i++) Thread.sleep(10);
        assertEquals(1, deviceNotices.get());
        assertEquals(0, restrictedNotices.get());
    }

    @Test
    void aBusyChallengeIsTriedAgainInsteadOfLoggingInWithoutProof() throws Exception {
        challengeStatus = 503;
        handshakeStatus = 403; // what a new PC gets without the proof
        join();
        see(1);
        Waiting second = nextTry();
        assertEquals(0, handshakes.get());
        assertEquals(0, deviceNotices.get());

        challengeStatus = 200;
        handshakeStatus = 200;
        second.task().run();
        awaitLog("status ok");
        assertEquals(List.of(1), captured());
    }

    @Test
    void leavingEndsTheTries() throws Exception {
        handshakeStatus = 503;
        join();
        see(1);
        Waiting second = nextTry();
        state.startVisit(); // another server
        handshakeStatus = 200;
        second.task().run();
        assertEquals(1, handshakes.get(), "nothing is sent for the old visit");
        assertFalse(state.isActive());
        assertNull(state.client());
        assertEquals(List.of(), captured());
    }

    @Test
    void aRetryThatIsAnsweredOnAnotherServerDoesNotStartCapturingThere() throws Exception {
        handshakeStatus = 503;
        join();
        Waiting second = nextTry();
        handshakeStatus = 200;
        holdHandshake = new CountDownLatch(1);
        second.task().run();
        for (int i = 0; i < 1_000 && handshakes.get() < 2; i++) Thread.sleep(10);
        state.startVisit(); // another server, while the answer is on its way
        holdHandshake.countDown();
        awaitLog("dropped a late login answer");
        see(1);
        assertFalse(state.isActive());
        assertNull(state.token());
        assertEquals(List.of(), captured());
        assertTrue(timer.isEmpty());
    }

    @Test
    void switchingCapturingOffEndsTheTries() throws Exception {
        handshakeStatus = 503;
        join();
        Waiting second = nextTry();
        captureEnabled = false;
        second.task().run();
        assertEquals(1, handshakes.get());
        assertEquals(Visit.Login.NONE, state.current().login());
    }
}
