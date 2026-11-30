package pro.gravit.launchserver.components;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Reader;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Stream;

/**
 * Sends stored crash reports to the site's Integrity plugin. Every report gets a state file in {@code stateDir}
 * (mirroring its path under the crash directory), so a site outage or a restart never loses a report.
 * The player's IP is never sent: the crash part is the original report without the LaunchServer header.
 */
public class CrashReportForwarder implements AutoCloseable {
    private static final Logger logger = LogManager.getLogger();
    private static final Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    static final Duration FIRST_RETRY = Duration.ofMinutes(1);
    static final Duration MAX_RETRY = Duration.ofHours(6);
    static final Duration MAX_CRASH_AGE = Duration.ofDays(30);
    private static final int MAX_ERROR_LENGTH = 500;

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_SENT = "sent";
    public static final String STATUS_REJECTED = "rejected";
    public static final String STATUS_FAILED = "failed";

    /**
     * Contents of one state file
     */
    public static class State {
        public JsonObject meta;
        public String crashFile;
        public String status;
        public int attempts;
        public String lastError;
        public String key;
        public String number;
        public Boolean duplicate;
        public String url;
        public long nextAttemptAt;
    }

    private final URI url;
    private final String token;
    private final Duration timeout;
    private final int maxAttempts;
    private final Path crashDir;
    private final Path stateDir;
    private final Executor executor;
    private final Clock clock;
    private final HttpClient httpClient;
    private volatile boolean closed;

    public CrashReportForwarder(URI url, String token, Duration timeout, int maxAttempts,
                                Path crashDir, Path stateDir, Executor executor, Clock clock) {
        String error = checkUrl(url);
        if (error != null) {
            throw new IllegalArgumentException(error);
        }
        if (token == null || token.isEmpty()) {
            throw new IllegalArgumentException("Token is empty");
        }
        this.url = url;
        this.token = token;
        this.timeout = timeout;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.crashDir = crashDir.toAbsolutePath().normalize();
        this.stateDir = stateDir.toAbsolutePath().normalize();
        this.executor = executor;
        this.clock = clock;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * @return null if the URL may be used, otherwise the reason (https is required unless the host is loopback)
     */
    public static String checkUrl(URI url) {
        if (url == null || url.getScheme() == null || url.getHost() == null) {
            return "Invalid URL";
        }
        String scheme = url.getScheme().toLowerCase();
        if (scheme.equals("https")) {
            return null;
        }
        if (scheme.equals("http") && isLoopback(url.getHost())) {
            return null;
        }
        return "URL must use https unless the host is loopback: " + url;
    }

    private static boolean isLoopback(String host) {
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (h.equalsIgnoreCase("localhost")) {
            return true;
        }
        // only literal addresses, never a DNS lookup
        if (!h.matches("[0-9.]+") && !h.contains(":")) {
            return false;
        }
        try {
            return InetAddress.getByName(h).isLoopbackAddress();
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Builds meta.json for a report. {@code playerUuid} must not be null. The sha256 field is filled in when sending.
     */
    public static JsonObject buildMeta(UUID playerUuid, String username, String profile, UUID profileUuid, String profileDir,
                                       String gameVersion, String forgeVersion, long clientTimestamp, Instant receivedAt,
                                       String filename) {
        JsonObject meta = new JsonObject();
        meta.addProperty("player_uuid", playerUuid.toString().toLowerCase());
        addIfNotNull(meta, "username", username);
        addIfNotNull(meta, "profile", profile);
        addIfNotNull(meta, "profile_uuid", profileUuid == null ? null : profileUuid.toString().toLowerCase());
        addIfNotNull(meta, "profile_dir", profileDir);
        addIfNotNull(meta, "game_version", gameVersion);
        addIfNotNull(meta, "forge_version", forgeVersion);
        meta.addProperty("crash_time", crashTime(clientTimestamp, receivedAt).toString());
        meta.addProperty("received_at", receivedAt.truncatedTo(ChronoUnit.MILLIS).toString());
        meta.addProperty("filename", filename);
        meta.addProperty("source", "launcher");
        return meta;
    }

    /**
     * The client's time is used only if it is plausible: not zero, not in the future and not older than 30 days
     */
    static Instant crashTime(long clientTimestamp, Instant receivedAt) {
        if (clientTimestamp > 0) {
            Instant time = Instant.ofEpochMilli(clientTimestamp);
            if (!time.isAfter(receivedAt) && !time.isBefore(receivedAt.minus(MAX_CRASH_AGE))) {
                return time;
            }
        }
        return receivedAt.truncatedTo(ChronoUnit.MILLIS);
    }

    private static void addIfNotNull(JsonObject object, String name, String value) {
        if (value != null) {
            object.addProperty(name, value);
        }
    }

    /**
     * Records the report as pending and tries to send it in the background.
     *
     * @param storedFile the stored crash file (with the LaunchServer header)
     * @param content    the original report, exactly as the client sent it
     */
    public void enqueue(JsonObject meta, Path storedFile, String content) throws IOException {
        Path statePath = statePathFor(storedFile);
        State state = new State();
        state.meta = meta;
        state.crashFile = crashDir.relativize(storedFile.toAbsolutePath().normalize()).toString().replace('\\', '/');
        state.status = STATUS_PENDING;
        state.nextAttemptAt = clock.millis();
        writeState(statePath, state);
        if (closed) {
            return; // picked up on the next start
        }
        byte[] crash = content.getBytes(StandardCharsets.UTF_8);
        try {
            executor.execute(() -> {
                try {
                    process(statePath, crash);
                } catch (Exception e) {
                    logger.error("Crash report forwarding failed: {}", statePath, e);
                }
            });
        } catch (RejectedExecutionException e) {
            logger.debug("Crash report forwarding is shut down, {} stays pending", statePath);
        }
    }

    Path statePathFor(Path storedFile) throws IOException {
        Path file = storedFile.toAbsolutePath().normalize();
        if (!file.startsWith(crashDir)) {
            throw new IOException("Crash file is outside of the crash directory");
        }
        return stateDir.resolve(crashDir.relativize(file).toString() + ".json");
    }

    /**
     * Sends every pending report whose next attempt is due. Called periodically and once at startup.
     */
    public void runDue() {
        if (closed || !Files.isDirectory(stateDir)) {
            return;
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(stateDir)) {
            files = walk.filter(p -> p.getFileName().toString().endsWith(".json") && Files.isRegularFile(p)).toList();
        } catch (IOException e) {
            logger.warn("Failed to list crash report forwarding state", e);
            return;
        }
        for (Path statePath : files) {
            if (closed) {
                return;
            }
            try {
                process(statePath, null);
            } catch (Exception e) {
                logger.error("Crash report forwarding failed: {}", statePath, e);
            }
        }
    }

    /**
     * Safe to run from a scheduled task: never throws
     */
    public void runDueSafely() {
        try {
            runDue();
        } catch (Throwable e) {
            logger.error("Crash report forwarding pass failed", e);
        }
    }

    private void process(Path statePath, byte[] crash) throws IOException {
        State state;
        try {
            state = readState(statePath);
        } catch (NoSuchFileException e) {
            return; // cleaned up meanwhile
        }
        if (state == null || !STATUS_PENDING.equals(state.status) || state.nextAttemptAt > clock.millis()) {
            return;
        }
        if (crash == null) {
            Path stored = crashDir.resolve(state.crashFile).normalize();
            if (!stored.startsWith(crashDir) || !Files.isRegularFile(stored)) {
                finish(statePath, state, STATUS_FAILED, "Stored crash file is gone");
                return;
            }
            String original = CrashReportComponent.stripHeader(Files.readString(stored, StandardCharsets.UTF_8));
            if (original == null) {
                finish(statePath, state, STATUS_FAILED, "Stored crash file has no complete LaunchServer header");
                return;
            }
            crash = original.getBytes(StandardCharsets.UTF_8);
        }
        state.meta.addProperty("sha256", sha256(crash));
        state.attempts++;

        HttpResponse<String> response;
        try {
            response = send(state.meta, crash);
        } catch (IOException e) {
            retry(statePath, state, e.toString(), null);
            return;
        } catch (InterruptedException e) {
            // shutting down: the state file on disk is untouched and still pending, it is sent after a restart
            Thread.currentThread().interrupt();
            return;
        }
        int code = response.statusCode();
        if (code >= 200 && code < 300) {
            parseSuccess(state, response.body());
            state.status = STATUS_SENT;
            state.lastError = null;
            writeState(statePath, state);
            logger.info("Crash report {} sent to the site: number {}, duplicate {}", state.crashFile, state.number, state.duplicate);
        } else if (code == 408 || code == 429 || code >= 500 || code < 400) {
            retry(statePath, state, "HTTP " + code + ": " + truncate(response.body()), retryAfter(response));
        } else {
            finish(statePath, state, STATUS_REJECTED, "HTTP " + code + ": " + truncate(response.body()));
        }
    }

    private void retry(Path statePath, State state, String error, Duration retryAfter) throws IOException {
        if (state.attempts >= maxAttempts) {
            finish(statePath, state, STATUS_FAILED, error);
            return;
        }
        Duration delay = backoff(state.attempts);
        if (retryAfter != null && retryAfter.compareTo(delay) > 0) {
            delay = retryAfter.compareTo(MAX_RETRY) > 0 ? MAX_RETRY : retryAfter;
        }
        state.lastError = error;
        state.nextAttemptAt = clock.millis() + delay.toMillis();
        writeState(statePath, state);
        logger.debug("Crash report {} not sent (attempt {}): {}, next try in {}", state.crashFile, state.attempts, error, delay);
    }

    private void finish(Path statePath, State state, String status, String error) throws IOException {
        state.status = status;
        state.lastError = error;
        writeState(statePath, state);
        if (STATUS_REJECTED.equals(status)) {
            logger.warn("Crash report {} rejected by the site: {}", state.crashFile, error);
        } else {
            logger.warn("Crash report {} not sent after {} attempts: {}", state.crashFile, state.attempts, error);
        }
    }

    /**
     * 1 minute after the first attempt, doubled each time, at most 6 hours
     */
    static Duration backoff(int attempts) {
        int shift = Math.max(0, attempts - 1);
        if (shift >= 20) {
            return MAX_RETRY;
        }
        Duration delay = FIRST_RETRY.multipliedBy(1L << shift);
        return delay.compareTo(MAX_RETRY) > 0 ? MAX_RETRY : delay;
    }

    private static Duration retryAfter(HttpResponse<?> response) {
        if (response.statusCode() != 429) {
            return null;
        }
        Optional<String> value = response.headers().firstValue("Retry-After");
        if (value.isEmpty()) {
            return null;
        }
        try {
            long seconds = Long.parseLong(value.get().trim());
            return seconds > 0 ? Duration.ofSeconds(Math.min(seconds, MAX_RETRY.toSeconds())) : null;
        } catch (NumberFormatException e) {
            return null; // HTTP date form is not used by the site
        }
    }

    private static void parseSuccess(State state, String body) {
        try {
            JsonElement element = JsonParser.parseString(body == null ? "" : body);
            if (!element.isJsonObject()) {
                return;
            }
            JsonObject object = element.getAsJsonObject();
            state.key = string(object, "key");
            state.number = string(object, "number");
            state.url = string(object, "url");
            if (object.has("duplicate") && object.get("duplicate").isJsonPrimitive()) {
                state.duplicate = object.get("duplicate").getAsBoolean();
            }
        } catch (RuntimeException e) {
            logger.warn("Unexpected response of the site for crash report {}: {}", state.crashFile, truncate(body));
        }
    }

    private static String string(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    private HttpResponse<String> send(JsonObject meta, byte[] crash) throws IOException, InterruptedException {
        String boundary = "----NestWorldCrash" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream body = new ByteArrayOutputStream(crash.length + 2048);
        writePart(body, boundary, "meta", "meta.json", "application/json", gson.toJson(meta).getBytes(StandardCharsets.UTF_8));
        writePart(body, boundary, "crash", "crash.txt", "text/plain; charset=utf-8", crash);
        body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(url)
                .timeout(timeout)
                .header("X-Launcher-Token", token)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void writePart(ByteArrayOutputStream out, String boundary, String name, String filename,
                                  String contentType, byte[] data) throws IOException {
        String head = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: " + contentType + "\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > MAX_ERROR_LENGTH ? text.substring(0, MAX_ERROR_LENGTH) : text;
    }

    public static State readState(Path statePath) throws IOException {
        try (Reader reader = Files.newBufferedReader(statePath, StandardCharsets.UTF_8)) {
            return gson.fromJson(reader, State.class);
        } catch (RuntimeException e) {
            throw new IOException("Broken state file " + statePath, e);
        }
    }

    /**
     * Temp file and rename, so a crash never leaves a half written state
     */
    static void writeState(Path statePath, State state) throws IOException {
        Files.createDirectories(statePath.getParent());
        Path tmp = Files.createTempFile(statePath.getParent(), ".state-", ".tmp");
        try {
            Files.writeString(tmp, gson.toJson(state), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, statePath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, statePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public Path getStateDir() {
        return stateDir;
    }

    @Override
    public void close() {
        closed = true;
    }
}
