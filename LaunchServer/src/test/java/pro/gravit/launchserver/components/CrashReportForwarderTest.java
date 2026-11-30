package pro.gravit.launchserver.components;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.gravit.launchserver.socket.Client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

public class CrashReportForwarderTest {
    private static final String IP = "203.0.113.77";
    private static final String TOKEN = "test-secret-token";
    private static final String REPORT = "---- Minecraft Crash Report ----\n// Shall we play a game?\n\nTime: 2026-01-01\nDescription: Ticking entity\n\njava.lang.NullPointerException\n\tat net.minecraft.world.World.tick(World.java:1)\n";
    private static final Executor DIRECT = Runnable::run;

    @TempDir
    Path dir;
    CrashReportComponent component;
    HttpServer server;
    URI url;
    MutableClock clock;
    final List<Received> requests = new CopyOnWriteArrayList<>();
    final ArrayDeque<Reply> replies = new ArrayDeque<>();

    record Received(String token, String contentType, String body) {
    }

    record Reply(int code, String body, String retryAfter) {
    }

    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-06-01T12:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    @BeforeEach
    public void setUp() throws Exception {
        component = new CrashReportComponent();
        component.cleanupOldReports = false; // no scheduler needed
        component.storagePath = dir.resolve("crash").toString();
        component.init(null);
        clock = new MutableClock();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/integrity/launcher/crash", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            requests.add(new Received(exchange.getRequestHeaders().getFirst("X-Launcher-Token"),
                    exchange.getRequestHeaders().getFirst("Content-Type"), new String(body, StandardCharsets.UTF_8)));
            Reply reply;
            synchronized (replies) {
                reply = replies.isEmpty() ? new Reply(201, "{\"key\":\"k\",\"number\":\"NW-00000000\",\"duplicate\":false}", null) : replies.poll();
            }
            if (reply.retryAfter() != null) {
                exchange.getResponseHeaders().add("Retry-After", reply.retryAfter());
            }
            byte[] out = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.code(), out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/integrity/launcher/crash");
    }

    @AfterEach
    public void tearDown() {
        server.stop(0);
        component.close();
    }

    void reply(int code, String body) {
        reply(code, body, null);
    }

    void reply(int code, String body, String retryAfter) {
        synchronized (replies) {
            replies.add(new Reply(code, body, retryAfter));
        }
    }

    /**
     * The header exactly as CrashReportResponse writes it, with every optional line present
     */
    static String header(String report, String username, String ip, String projectName) {
        return CrashReportComponent.withHeader(report, username, ip, projectName, LocalDateTime.now(),
                "crash-2026-06-01_11.59.59-fml.txt", "1.20.1", "47.2.0", 1780315199000L);
    }

    /**
     * Writes like CrashReportResponse.writeUnique: a new file, never overwriting
     */
    static Path write(Path userDir, String name, byte[] data) throws IOException {
        Path file = userDir.resolve(name);
        for (int i = 1; Files.exists(file); i++) {
            file = userDir.resolve(name.replace(".txt", "-" + i + ".txt"));
        }
        Files.write(file, data, java.nio.file.StandardOpenOption.CREATE_NEW);
        return file;
    }

    CrashReportForwarder forwarder() {
        return new CrashReportForwarder(url, TOKEN, Duration.ofSeconds(5), 20, component.getCrashDir(),
                component.getIntegrityDir(), DIRECT, clock);
    }

    /**
     * Stores a report like CrashReportResponse does and queues it
     */
    Path storeAndEnqueue(CrashReportForwarder forwarder, String report) throws IOException {
        Path userDir = component.getUserCrashDir("Sky", "Steve");
        String stored = header(report, "Steve", IP, "NestWorld");
        Path file = write(userDir, "crash-2026-06-01_12.00.00.txt", stored.getBytes(StandardCharsets.UTF_8));
        JsonObject meta = CrashReportForwarder.buildMeta(UUID.fromString("0AF1C3E5-1111-2222-3333-444455556666"), "Steve",
                "Sky", UUID.randomUUID(), "Sky", "1.20.1", "47.2.0", clock.millis() - 1000, clock.instant(),
                file.getFileName().toString());
        forwarder.enqueue(meta, file, report);
        return file;
    }

    CrashReportForwarder.State state(CrashReportForwarder forwarder, Path file) throws IOException {
        return CrashReportForwarder.readState(forwarder.statePathFor(file));
    }

    static String part(String body, String name) {
        int start = body.indexOf("name=\"" + name + "\"");
        Assertions.assertTrue(start >= 0, "missing part " + name);
        int dataStart = body.indexOf("\r\n\r\n", start) + 4;
        int dataEnd = body.indexOf("\r\n--", dataStart);
        return body.substring(dataStart, dataEnd);
    }

    @Test
    public void successSavesKeyNumberAndUrl() throws Exception {
        reply(201, "{\"key\":\"abc\",\"number\":\"NW-12345678\",\"duplicate\":false,\"url\":\"https://site/r/abc\"}");
        CrashReportForwarder forwarder = forwarder();
        Path file = storeAndEnqueue(forwarder, REPORT);
        CrashReportForwarder.State state = state(forwarder, file);
        Assertions.assertEquals(CrashReportForwarder.STATUS_SENT, state.status);
        Assertions.assertEquals("abc", state.key);
        Assertions.assertEquals("NW-12345678", state.number);
        Assertions.assertEquals(Boolean.FALSE, state.duplicate);
        Assertions.assertEquals("https://site/r/abc", state.url);
        Assertions.assertEquals(1, state.attempts);
        Assertions.assertEquals("Sky/Steve/" + file.getFileName(), state.crashFile);
        Assertions.assertTrue(Files.exists(dir.resolve("crash-integrity/Sky/Steve/" + file.getFileName() + ".json")));
    }

    @Test
    public void duplicateIsSuccessAndUrlIsOptional() throws Exception {
        reply(200, "{\"key\":\"abc\",\"number\":\"NW-12345678\",\"duplicate\":true}");
        CrashReportForwarder forwarder = forwarder();
        Path file = storeAndEnqueue(forwarder, REPORT);
        CrashReportForwarder.State state = state(forwarder, file);
        Assertions.assertEquals(CrashReportForwarder.STATUS_SENT, state.status);
        Assertions.assertEquals(Boolean.TRUE, state.duplicate);
        Assertions.assertNull(state.url);
    }

    @Test
    public void requestHasTokenPartsAndNoIp() throws Exception {
        CrashReportForwarder forwarder = forwarder();
        Path file = storeAndEnqueue(forwarder, REPORT);
        Assertions.assertTrue(Files.readString(file).contains(IP), "the stored header keeps the IP");
        Assertions.assertEquals(1, requests.size());
        Received request = requests.get(0);
        Assertions.assertEquals(TOKEN, request.token());
        Assertions.assertTrue(request.contentType().startsWith("multipart/form-data; boundary="));
        Assertions.assertTrue(request.body().contains("Content-Disposition: form-data; name=\"meta\"; filename=\"meta.json\"\r\nContent-Type: application/json\r\n"));
        Assertions.assertTrue(request.body().contains("Content-Disposition: form-data; name=\"crash\"; filename=\"crash.txt\"\r\nContent-Type: text/plain; charset=utf-8\r\n"));
        Assertions.assertFalse(request.body().contains(IP));
        Assertions.assertFalse(request.body().contains(TOKEN));
        Assertions.assertEquals(REPORT, part(request.body(), "crash"));

        JsonObject meta = JsonParser.parseString(part(request.body(), "meta")).getAsJsonObject();
        Assertions.assertEquals("0af1c3e5-1111-2222-3333-444455556666", meta.get("player_uuid").getAsString());
        Assertions.assertEquals("Steve", meta.get("username").getAsString());
        Assertions.assertEquals("Sky", meta.get("profile").getAsString());
        Assertions.assertEquals("1.20.1", meta.get("game_version").getAsString());
        Assertions.assertEquals("47.2.0", meta.get("forge_version").getAsString());
        Assertions.assertEquals("launcher", meta.get("source").getAsString());
        Assertions.assertEquals(file.getFileName().toString(), meta.get("filename").getAsString());
        Assertions.assertEquals(CrashReportForwarder.sha256(REPORT.getBytes(StandardCharsets.UTF_8)), meta.get("sha256").getAsString());
        Assertions.assertEquals("2026-06-01T11:59:59Z", meta.get("crash_time").getAsString());
        Assertions.assertEquals("2026-06-01T12:00:00Z", meta.get("received_at").getAsString());
    }

    @Test
    public void serverErrorStaysPendingAndIsSentLater() throws Exception {
        reply(500, "oops");
        CrashReportForwarder forwarder = forwarder();
        Path file = storeAndEnqueue(forwarder, REPORT);
        CrashReportForwarder.State state = state(forwarder, file);
        Assertions.assertEquals(CrashReportForwarder.STATUS_PENDING, state.status);
        Assertions.assertEquals(1, state.attempts);
        Assertions.assertTrue(state.lastError.contains("500"));

        forwarder.runDue(); // not due yet
        Assertions.assertEquals(1, requests.size());

        clock.advance(Duration.ofMinutes(1));
        forwarder.runDue();
        Assertions.assertEquals(2, requests.size());
        state = state(forwarder, file);
        Assertions.assertEquals(CrashReportForwarder.STATUS_SENT, state.status);
        Assertions.assertEquals(2, state.attempts);
        // the retry reads the stored file back: still the original report, still no IP
        Assertions.assertEquals(REPORT, part(requests.get(1).body(), "crash"));
        Assertions.assertFalse(requests.get(1).body().contains(IP));
    }

    @Test
    public void forbiddenIsRejectedAndNotRetried() throws Exception {
        reply(403, "x".repeat(800));
        CrashReportForwarder forwarder = forwarder();
        Path file = storeAndEnqueue(forwarder, REPORT);
        CrashReportForwarder.State state = state(forwarder, file);
        Assertions.assertEquals(CrashReportForwarder.STATUS_REJECTED, state.status);
        Assertions.assertTrue(state.lastError.startsWith("HTTP 403: xxx"));
        Assertions.assertEquals("HTTP 403: ".length() + 500, state.lastError.length());
        clock.advance(Duration.ofDays(1));
        forwarder.runDue();
        Assertions.assertEquals(1, requests.size());
    }

    @Test
    public void giveUpAfterMaxAttempts() throws Exception {
        for (int i = 0; i < 3; i++) reply(503, "down");
        CrashReportForwarder forwarder = new CrashReportForwarder(url, TOKEN, Duration.ofSeconds(5), 3,
                component.getCrashDir(), component.getIntegrityDir(), DIRECT, clock);
        Path file = storeAndEnqueue(forwarder, REPORT);
        for (int i = 0; i < 5; i++) {
            clock.advance(Duration.ofHours(6));
            forwarder.runDue();
        }
        Assertions.assertEquals(3, requests.size());
        Assertions.assertEquals(CrashReportForwarder.STATUS_FAILED, state(forwarder, file).status);
    }

    @Test
    public void retryAfterIsHonoured() throws Exception {
        reply(429, "slow down", "600");
        CrashReportForwarder forwarder = forwarder();
        Path file = storeAndEnqueue(forwarder, REPORT);
        CrashReportForwarder.State state = state(forwarder, file);
        Assertions.assertEquals(CrashReportForwarder.STATUS_PENDING, state.status);
        Assertions.assertEquals(clock.millis() + 600_000, state.nextAttemptAt);

        clock.advance(Duration.ofMinutes(5)); // normal backoff would be due already
        forwarder.runDue();
        Assertions.assertEquals(1, requests.size());
        clock.advance(Duration.ofMinutes(5));
        forwarder.runDue();
        Assertions.assertEquals(2, requests.size());
        Assertions.assertEquals(CrashReportForwarder.STATUS_SENT, state(forwarder, file).status);
    }

    @Test
    public void retryAfterIsCappedAndIgnoredWhenBroken() throws Exception {
        reply(429, "", "99999999");
        CrashReportForwarder forwarder = forwarder();
        Path file = storeAndEnqueue(forwarder, REPORT);
        Assertions.assertEquals(clock.millis() + Duration.ofHours(6).toMillis(), state(forwarder, file).nextAttemptAt);

        reply(429, "", "Wed, 21 Oct 2015 07:28:00 GMT");
        clock.advance(Duration.ofHours(6));
        forwarder.runDue();
        Assertions.assertEquals(clock.millis() + CrashReportForwarder.backoff(2).toMillis(), state(forwarder, file).nextAttemptAt);
    }

    @Test
    public void backoffDoublesUpToSixHours() {
        Assertions.assertEquals(Duration.ofMinutes(1), CrashReportForwarder.backoff(1));
        Assertions.assertEquals(Duration.ofMinutes(2), CrashReportForwarder.backoff(2));
        Assertions.assertEquals(Duration.ofMinutes(256), CrashReportForwarder.backoff(9));
        Assertions.assertEquals(Duration.ofHours(6), CrashReportForwarder.backoff(10));
        Assertions.assertEquals(Duration.ofHours(6), CrashReportForwarder.backoff(100));
    }

    @Test
    public void pendingStateIsPickedUpAfterRestart() throws Exception {
        CrashReportForwarder first = forwarder();
        first.close(); // shut down before it could send
        Path file = storeAndEnqueue(first, REPORT);
        Assertions.assertEquals(0, requests.size());
        Assertions.assertEquals(CrashReportForwarder.STATUS_PENDING, state(first, file).status);

        CrashReportForwarder second = forwarder();
        second.runDue();
        Assertions.assertEquals(1, requests.size());
        Assertions.assertEquals(REPORT, part(requests.get(0).body(), "crash"));
        Assertions.assertFalse(requests.get(0).body().contains(IP));
        Assertions.assertEquals(CrashReportForwarder.STATUS_SENT, state(second, file).status);
    }

    @Test
    public void missingCrashFileMarksFailed() throws Exception {
        reply(500, "");
        CrashReportForwarder forwarder = forwarder();
        Path file = storeAndEnqueue(forwarder, REPORT);
        Files.delete(file);
        clock.advance(Duration.ofHours(1));
        forwarder.runDue();
        Assertions.assertEquals(1, requests.size());
        CrashReportForwarder.State state = state(forwarder, file);
        Assertions.assertEquals(CrashReportForwarder.STATUS_FAILED, state.status);
    }

    @Test
    public void stateDoesNotCountTowardsCrashStorage() throws Exception {
        component.maxReportsPerUser = 1;
        reply(500, "");
        CrashReportForwarder forwarder = forwarder();
        Path file = storeAndEnqueue(forwarder, REPORT);
        try (var files = Files.list(file.getParent())) {
            Assertions.assertEquals(1, files.count(), "state must live outside the crash directory");
        }
        Assertions.assertFalse(forwarder.statePathFor(file).startsWith(component.getCrashDir()));
    }

    @Test
    public void cleanupRemovesOldState() throws Exception {
        CrashReportForwarder forwarder = forwarder();
        Path file = storeAndEnqueue(forwarder, REPORT);
        Path state = forwarder.statePathFor(file);
        Files.setLastModifiedTime(state, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 40L * 24 * 3600 * 1000));
        component.cleanupOldReports();
        Assertions.assertFalse(Files.exists(state));
        Assertions.assertFalse(Files.exists(state.getParent()));
        Assertions.assertTrue(Files.exists(file), "the report itself is recent");
    }

    @Test
    public void crashTimeFallsBackToReceiveTime() {
        Instant received = Instant.parse("2026-06-01T12:00:00Z");
        Assertions.assertEquals(received, CrashReportForwarder.crashTime(0, received));
        Assertions.assertEquals(received, CrashReportForwarder.crashTime(received.plusSeconds(60).toEpochMilli(), received));
        Assertions.assertEquals(received, CrashReportForwarder.crashTime(received.minus(Duration.ofDays(31)).toEpochMilli(), received));
        Instant hourAgo = received.minus(Duration.ofHours(1));
        Assertions.assertEquals(hourAgo, CrashReportForwarder.crashTime(hourAgo.toEpochMilli(), received));
    }

    @Test
    public void insecureUrlIsRefused() {
        Assertions.assertNotNull(CrashReportForwarder.checkUrl(URI.create("http://nestworld.site/api/integrity/launcher/crash")));
        Assertions.assertNotNull(CrashReportForwarder.checkUrl(URI.create("http://127.0.0.1.nip.io/x")));
        Assertions.assertNotNull(CrashReportForwarder.checkUrl(URI.create("ftp://127.0.0.1/x")));
        Assertions.assertNull(CrashReportForwarder.checkUrl(URI.create("https://nestworld.site/api/integrity/launcher/crash")));
        Assertions.assertNull(CrashReportForwarder.checkUrl(URI.create("http://localhost:8080/x")));
        Assertions.assertNull(CrashReportForwarder.checkUrl(URI.create("http://[::1]:8080/x")));
        Assertions.assertThrows(IllegalArgumentException.class, () -> new CrashReportForwarder(
                URI.create("http://nestworld.site/x"), TOKEN, Duration.ofSeconds(1), 1, component.getCrashDir(),
                component.getIntegrityDir(), DIRECT, clock));

        component.integrityUrl = "http://nestworld.site/api/integrity/launcher/crash";
        component.integrityToken = TOKEN;
        component.startForwarder(clock);
        Assertions.assertNull(component.getForwarder());
    }

    Client client() {
        Client client = new Client();
        client.username = "Steve";
        client.uuid = UUID.randomUUID();
        client.ipAddress = IP;
        return client;
    }

    void forwardThroughComponent(Client client) throws IOException {
        Path userDir = component.getUserCrashDir("Sky", "Steve");
        String stored = header(REPORT, "Steve", IP, "NestWorld");
        Path file = write(userDir, "crash-x.txt", stored.getBytes(StandardCharsets.UTF_8));
        component.forward(client, "Sky", "1.20.1", null, 0, REPORT, file);
    }

    @Test
    public void emptyTokenOrUrlSendsNothing() throws Exception {
        component.integrityUrl = url.toString();
        component.integrityToken = "";
        component.startForwarder(clock);
        Assertions.assertNull(component.getForwarder());
        forwardThroughComponent(client());

        component.integrityUrl = "";
        component.integrityToken = TOKEN;
        component.startForwarder(clock);
        Assertions.assertNull(component.getForwarder());
        forwardThroughComponent(client());

        Assertions.assertEquals(0, requests.size());
        Assertions.assertFalse(Files.exists(component.getIntegrityDir()));
    }

    @Test
    public void componentForwardsInBackground() throws Exception {
        CountDownLatch received = new CountDownLatch(1);
        server.createContext("/component", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(new Received(exchange.getRequestHeaders().getFirst("X-Launcher-Token"), null, body));
            byte[] out = "{\"key\":\"k\",\"number\":\"NW-1\",\"duplicate\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(201, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
            received.countDown();
        });
        component.integrityUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/component";
        component.integrityToken = TOKEN;
        component.startForwarder(Clock.systemUTC());
        Assertions.assertNotNull(component.getForwarder());

        Client noUuid = client();
        noUuid.uuid = null;
        forwardThroughComponent(noUuid); // skipped: no player uuid
        forwardThroughComponent(client());
        Assertions.assertTrue(received.await(10, TimeUnit.SECONDS));
        Assertions.assertEquals(1, requests.size());
        Assertions.assertEquals(TOKEN, requests.get(0).token());
        Assertions.assertFalse(requests.get(0).body().contains(IP));
        component.close();
        Assertions.assertNull(component.getForwarder());
    }

    /**
     * Starts the component's forwarder against a handler that holds the request until {@code release} opens
     */
    CountDownLatch startSlowForwarder(CountDownLatch arrived, CountDownLatch release) {
        server.createContext("/slow", exchange -> {
            exchange.getRequestBody().readAllBytes();
            arrived.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            byte[] out = "{\"key\":\"k\",\"number\":\"NW-2\",\"duplicate\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(201, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        component.integrityUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/slow";
        component.integrityToken = TOKEN;
        component.startForwarder(Clock.systemUTC());
        return arrived;
    }

    Path storedCrashFile() throws IOException {
        try (var files = Files.walk(component.getCrashDir())) {
            return files.filter(Files::isRegularFile).findFirst().orElseThrow();
        }
    }

    @Test
    public void closeWaitsForTheRunningSend() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        startSlowForwarder(arrived, release);
        CrashReportForwarder forwarder = component.getForwarder();
        forwardThroughComponent(client());
        Assertions.assertTrue(arrived.await(10, TimeUnit.SECONDS));
        new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
            }
            release.countDown();
        }).start();
        component.close();
        // close returned: the result is already on disk and nothing writes there any more
        CrashReportForwarder.State state = CrashReportForwarder.readState(forwarder.statePathFor(storedCrashFile()));
        Assertions.assertEquals(CrashReportForwarder.STATUS_SENT, state.status);
        Assertions.assertEquals("NW-2", state.number);
    }

    @Test
    public void interruptedSendStaysPending() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        startSlowForwarder(arrived, release);
        CrashReportForwarder forwarder = component.getForwarder();
        forwardThroughComponent(client());
        Assertions.assertTrue(arrived.await(10, TimeUnit.SECONDS));
        try {
            component.close(); // the site does not answer: the send is interrupted
        } finally {
            release.countDown();
        }
        Path file = storedCrashFile();
        CrashReportForwarder.State state = CrashReportForwarder.readState(forwarder.statePathFor(file));
        Assertions.assertEquals(CrashReportForwarder.STATUS_PENDING, state.status);
        Assertions.assertEquals(0, state.attempts);
        try (var files = Files.list(forwarder.statePathFor(file).getParent())) {
            Assertions.assertEquals(1, files.count(), "no temp state files may be left behind");
        }
    }

    @Test
    public void stripHeaderRemovesOnlyTheLaunchServerHeader() {
        String stored = header(REPORT, "Steve", IP, "NestWorld");
        Assertions.assertTrue(stored.contains(IP));
        Assertions.assertTrue(stored.contains("// Forge version: 47.2.0\n// Client-reported time: "));
        // optional lines left out (no filename, versions or client time)
        String minimal = CrashReportComponent.withHeader(REPORT, "Steve", IP, "NestWorld", LocalDateTime.now(), null, null, null, 0);
        Assertions.assertFalse(minimal.contains("Game version"));
        Assertions.assertEquals(REPORT, CrashReportComponent.stripHeader(minimal));
        Assertions.assertEquals(REPORT, CrashReportComponent.stripHeader(stored));

        // the report itself starts with "//" lines and even with an empty line
        String commentFirst = "// Who set us up the TNT?\n// second\n\n---- Minecraft Crash Report ----\n";
        Assertions.assertEquals(commentFirst, CrashReportComponent.stripHeader(
                header(commentFirst, "Steve", IP, "NestWorld")));
        String blankFirst = "\n// x\n";
        Assertions.assertEquals(blankFirst, CrashReportComponent.stripHeader(
                header(blankFirst, "Steve", IP, "NestWorld")));
        // a report that copies our own first header line
        String copied = "// Crash report submitted via GravitLauncher\n// Client IP: 1.2.3.4\n\nrest";
        Assertions.assertEquals(copied, CrashReportComponent.stripHeader(
                header(copied, "Steve", IP, "NestWorld")));
        Assertions.assertEquals("", CrashReportComponent.stripHeader(
                header("", "Steve", IP, "NestWorld")));
        // line breaks in header values cannot end the header early
        // game version, forge version and filename come from the client
        String evil = CrashReportComponent.withHeader(REPORT, "Ste\nve", "1.1.1.1\n\nfake", "Nest\r\nWorld", LocalDateTime.now(),
                "crash\n\n// x.txt", "1.20.1\n\nfake", "47\r\n\r\n// Client IP: 9.9.9.9", 1);
        Assertions.assertEquals(REPORT, CrashReportComponent.stripHeader(evil));

        // no header: unchanged; broken header: refused
        Assertions.assertEquals(REPORT, CrashReportComponent.stripHeader(REPORT));
        Assertions.assertNull(CrashReportComponent.stripHeader("// Crash report submitted via GravitLauncher\n// Client IP: 1.2.3.4\nno blank line"));
        Assertions.assertNull(CrashReportComponent.stripHeader("// Crash report submitted via GravitLauncher\n// Client IP: 1.2.3.4"));
    }
}
