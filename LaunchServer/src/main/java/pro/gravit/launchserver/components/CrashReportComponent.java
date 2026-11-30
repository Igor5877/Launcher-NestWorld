package pro.gravit.launchserver.components;

import com.google.gson.JsonObject;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import pro.gravit.launcher.base.profiles.ClientProfile;
import pro.gravit.launchserver.LaunchServer;
import pro.gravit.launchserver.socket.Client;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

public class CrashReportComponent extends Component implements AutoCloseable {
    private static final Logger logger = LogManager.getLogger();
    private static final long HOUR_IN_MILLIS = 3600000L;
    /**
     * Header written by {@link #withHeader}: every line starts with this prefix, an empty line ends the header
     */
    static final String HEADER_LINE_PREFIX = "// ";
    static final String HEADER_FIRST_LINE = HEADER_LINE_PREFIX + "Crash report submitted via GravitLauncher";
    public static final String INTEGRITY_TOKEN_ENV = "NESTWORLD_INTEGRITY_LAUNCHER_TOKEN";
    public static final String INTEGRITY_URL_ENV = "NESTWORLD_INTEGRITY_LAUNCHER_URL";

    // Конфігурація
    public boolean enabled = true;
    public long maxFileSize = 20971520; // 20MB за замовчуванням
    public String storagePath = "crash";
    public boolean requireAuth = true;
    public int rateLimitPerHour = 10;
    public int maxReportsPerUser = 100;
    public boolean cleanupOldReports = true;
    public int maxReportAgeDays = 30;
    // Forwarding to the site (Integrity plugin); off while the URL or the token is empty
    public String integrityUrl = "";
    public String integrityToken = "";
    public int integrityTimeoutSeconds = 15;
    public int integrityMaxAttempts = 20;

    // Для rate limiting (фіксоване вікно на годину)
    private static final class RateWindow {
        long windowStart;
        int count;
    }

    private final transient ConcurrentHashMap<String, RateWindow> userReports = new ConcurrentHashMap<>();

    private transient LaunchServer server;
    private transient Path crashDir;
    private transient CrashReportForwarder forwarder;
    private transient ScheduledExecutorService forwarderExecutor;

    @Override
    public void init(LaunchServer launchServer) {
        this.server = launchServer;

        // Читаємо конфігурацію з системних властивостей
        this.maxFileSize = Long.parseLong(System.getProperty("crash.max.file.size", String.valueOf(this.maxFileSize)));
        this.storagePath = System.getProperty("crash.storage.path", this.storagePath);
        this.enabled = Boolean.parseBoolean(System.getProperty("crash.enabled", String.valueOf(this.enabled)));

        if (!enabled) {
            logger.info("CrashReportComponent is disabled");
            return;
        }

        // Створюємо директорію для crash reports
        crashDir = Paths.get(storagePath).toAbsolutePath().normalize();
        try {
            if (!Files.exists(crashDir)) {
                Files.createDirectories(crashDir);
                logger.info("Created crash reports directory: {}", crashDir);
            }
        } catch (IOException e) {
            logger.error("Failed to create crash reports directory", e);
            throw new RuntimeException("Failed to initialize crash reports directory", e);
        }

        logger.info("CrashReportComponent initialized:");
        logger.info("  Max file size: {} bytes", maxFileSize);
        logger.info("  Storage path: {}", crashDir);
        logger.info("  Rate limit: {} reports per hour", rateLimitPerHour);
        logger.info("  Max reports per user: {}", maxReportsPerUser);

        String envToken = System.getenv(INTEGRITY_TOKEN_ENV);
        if (envToken != null && !envToken.isBlank()) {
            integrityToken = envToken.trim();
        }
        String envUrl = System.getenv(INTEGRITY_URL_ENV);
        if (envUrl != null && !envUrl.isBlank()) {
            integrityUrl = envUrl.trim();
        }
        startForwarder(Clock.systemUTC());

        // Запускаємо cleanup task якщо увімкнено
        if (cleanupOldReports) {
            startCleanupTask();
        }
    }

    public Path getCrashDir() {
        return crashDir;
    }

    Path getIntegrityDir() {
        return crashDir.resolveSibling(crashDir.getFileName() + "-integrity");
    }

    /**
     * Starts forwarding to the site if integrityUrl and integrityToken are set and the URL is acceptable
     */
    void startForwarder(Clock clock) {
        String url = integrityUrl == null ? "" : integrityUrl.trim();
        String token = integrityToken == null ? "" : integrityToken.trim();
        if (url.isEmpty() || token.isEmpty()) {
            logger.info("  Crash report forwarding to the site is off (integrityUrl or integrityToken is empty)");
            return;
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            logger.error("Crash report forwarding is off: invalid integrityUrl {}", url);
            return;
        }
        String error = CrashReportForwarder.checkUrl(uri);
        if (error != null) {
            logger.error("Crash report forwarding is off: {}", error);
            return;
        }
        forwarderExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "CrashReportForwarder");
            thread.setDaemon(true);
            return thread;
        });
        forwarder = new CrashReportForwarder(uri, token, Duration.ofSeconds(Math.max(1, integrityTimeoutSeconds)),
                integrityMaxAttempts, crashDir, getIntegrityDir(), forwarderExecutor, clock);
        // first pass right away picks up what was left pending before a restart
        forwarderExecutor.scheduleWithFixedDelay(forwarder::runDueSafely, 0, 1, TimeUnit.MINUTES);
        logger.info("  Crash report forwarding to {}", uri);
    }

    CrashReportForwarder getForwarder() {
        return forwarder;
    }

    /**
     * Queues a stored report for the site. Never throws: forwarding problems must not affect the player.
     *
     * @param profileTitle the profile name used for the storage folder
     * @param storedFile   the stored file (with the LaunchServer header)
     * @param content      the report as sent by the client (without the LaunchServer header)
     */
    public void forward(Client client, String profileTitle, String gameVersion, String forgeVersion,
                        long clientTimestamp, String content, Path storedFile) {
        CrashReportForwarder current = forwarder;
        if (current == null) {
            return;
        }
        if (client.uuid == null) {
            logger.debug("Crash report {} is not forwarded: the player has no uuid", storedFile);
            return;
        }
        try {
            ClientProfile profile = client.profile != null ? client.profile : findProfile(profileTitle);
            String version = gameVersion;
            if (version == null && profile != null && profile.getVersion() != null) {
                version = profile.getVersion().toString();
            }
            JsonObject meta = CrashReportForwarder.buildMeta(client.uuid, client.username, profileTitle,
                    profile == null ? null : profile.getUUID(), profile == null ? null : profile.getDir(),
                    version, forgeVersion, clientTimestamp, Instant.now(),
                    storedFile.getFileName().toString());
            current.enqueue(meta, storedFile, content);
        } catch (Exception e) {
            logger.error("Failed to queue crash report {} for the site", storedFile, e);
        }
    }

    /**
     * The session may have no profile bound: the client-sent name is matched against the server's profiles
     */
    private ClientProfile findProfile(String title) {
        if (title == null || server == null || server.config == null || server.config.profileProvider == null) {
            return null;
        }
        try {
            return server.config.profileProvider.getProfile(title);
        } catch (RuntimeException e) {
            logger.debug("Profile lookup for crash report failed: {}", e.toString());
            return null;
        }
    }

    /**
     * Adds the LaunchServer header to a report. {@link #stripHeader} must stay in sync with it.
     * Optional values (null or 0) are left out.
     */
    public static String withHeader(String content, String username, String ip, String projectName, LocalDateTime time,
                                    String filename, String gameVersion, String forgeVersion, long clientTimestamp) {
        StringBuilder enriched = new StringBuilder();
        enriched.append(HEADER_FIRST_LINE).append("\n");
        enriched.append(HEADER_LINE_PREFIX).append("Submitted by: ").append(oneLine(username)).append("\n");
        enriched.append(HEADER_LINE_PREFIX).append("Client IP: ").append(oneLine(ip)).append("\n");
        enriched.append(HEADER_LINE_PREFIX).append("Submission time: ").append(time).append("\n");
        enriched.append(HEADER_LINE_PREFIX).append("Launcher version: ").append(oneLine(projectName)).append("\n");
        if (filename != null) {
            enriched.append(HEADER_LINE_PREFIX).append("Original filename: ").append(oneLine(filename)).append("\n");
        }
        if (gameVersion != null) {
            enriched.append(HEADER_LINE_PREFIX).append("Game version: ").append(oneLine(gameVersion)).append("\n");
        }
        if (forgeVersion != null) {
            enriched.append(HEADER_LINE_PREFIX).append("Forge version: ").append(oneLine(forgeVersion)).append("\n");
        }
        if (clientTimestamp > 0) {
            enriched.append(HEADER_LINE_PREFIX).append("Client-reported time: ").append(Instant.ofEpochMilli(clientTimestamp)).append("\n");
        }
        enriched.append("\n");
        enriched.append(content);
        return enriched.toString();
    }

    /**
     * Removes the header added by {@link #withHeader}: the leading block of lines starting with "// " and the one
     * empty line after it. Lines of the original report are never touched.
     *
     * @return the original report, the text itself if it has no header, or null if the header is not terminated
     */
    public static String stripHeader(String stored) {
        if (!stored.startsWith(HEADER_FIRST_LINE + "\n")) {
            return stored;
        }
        int pos = 0;
        while (true) {
            int end = stored.indexOf('\n', pos);
            if (end < 0) {
                return null;
            }
            if (end == pos) {
                return stored.substring(end + 1); // the empty line ends the header
            }
            if (!stored.startsWith(HEADER_LINE_PREFIX, pos)) {
                return null;
            }
            pos = end + 1;
        }
    }

    /**
     * A line break in a value would end the header early
     */
    private static String oneLine(String value) {
        return value == null ? "null" : value.replaceAll("[\\r\\n]", " ");
    }

    /**
     * Атомарно перевіряє rate limit і займає слот для звіту.
     */
    public boolean tryAcquireReportSlot(String username) {
        if (!enabled) return false;

        long currentTime = System.currentTimeMillis();
        RateWindow window = userReports.computeIfAbsent(username, k -> new RateWindow());
        synchronized (window) {
            if (currentTime - window.windowStart >= HOUR_IN_MILLIS) {
                window.windowStart = currentTime;
                window.count = 0;
            }
            if (window.count >= rateLimitPerHour) {
                logger.warn("Rate limit exceeded for user: {}", username);
                return false;
            }
            window.count++;
            return true;
        }
    }

    public boolean isValidCrashReport(String content) {
        if (content == null || content.trim().isEmpty()) {
            return false;
        }

        // Перевіряємо що це схоже на Minecraft crash report
        return content.contains("Minecraft Crash Report") ||
               content.contains("java.lang.Exception") ||
               content.contains("at net.minecraft") ||
               content.contains("at net.minecraftforge");
    }

    public Path getUserCrashDir(String clientName, String username) throws IOException {
        String safeClientName = sanitizeName(clientName);
        String safeUsername = sanitizeName(username);
        Path userDir = crashDir.resolve(safeClientName).resolve(safeUsername).normalize();
        // Захист від path traversal: результат зобов'язаний лишатися всередині crashDir
        if (!userDir.startsWith(crashDir)) {
            throw new IOException("Invalid crash report path for client '" + clientName + "', user '" + username + "'");
        }
        if (!Files.exists(userDir)) {
            Files.createDirectories(userDir);
        }
        return userDir;
    }

    private static String sanitizeName(String name) {
        if (name == null) return "_";
        String safe = name.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.isEmpty() || safe.chars().allMatch(c -> c == '.')) {
            return "_";
        }
        return safe;
    }

    /**
     * Перевіряє, чи не перевищено загальний ліміт збережених звітів користувача.
     */
    public boolean isUserQuotaExceeded(Path userDir) {
        try (Stream<Path> stream = Files.list(userDir)) {
            return stream.count() >= maxReportsPerUser;
        } catch (IOException e) {
            logger.warn("Failed to count crash reports in {}", userDir, e);
            return false;
        }
    }

    public boolean validateClient(Client client) {
        if (!enabled) return false;

        if (requireAuth && !client.isAuth) {
            logger.warn("Unauthenticated client attempted to send crash report from IP: {}", client.ipAddress);
            return false;
        }

        return true;
    }

    private void startCleanupTask() {
        // Запускаємо задачу очищення старих звітів кожні 24 години
        server.service.scheduleAtFixedRate(() -> {
            try {
                cleanupOldReports();
                cleanupStaleRateWindows();
            } catch (Exception e) {
                logger.error("Failed to cleanup old crash reports", e);
            }
        }, 24, 24, java.util.concurrent.TimeUnit.HOURS);
    }

    void cleanupOldReports() {
        if (!Files.exists(crashDir)) return;

        long maxAge = System.currentTimeMillis() - (maxReportAgeDays * 24L * 60L * 60L * 1000L);

        try (Stream<Path> stream = Files.walk(crashDir)) {
            stream
                .filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().startsWith("crash-"))
                .filter(path -> {
                    try {
                        return Files.getLastModifiedTime(path).toMillis() < maxAge;
                    } catch (IOException e) {
                        return false;
                    }
                })
                .forEach(path -> {
                    try {
                        Files.delete(path);
                        logger.debug("Deleted old crash report: {}", path);
                    } catch (IOException e) {
                        logger.warn("Failed to delete old crash report: {}", path);
                    }
                });
        } catch (IOException e) {
            logger.error("Failed to cleanup old crash reports", e);
        }

        cleanupForwardingState(maxAge);
    }

    /**
     * Forwarding state lives next to the crash directory, so it is cleaned separately
     */
    private void cleanupForwardingState(long maxAge) {
        Path stateDir = getIntegrityDir();
        if (!Files.isDirectory(stateDir)) return;
        try (Stream<Path> walk = Files.walk(stateDir)) {
            for (Path path : walk.filter(Files::isRegularFile).toList()) {
                try {
                    if (Files.getLastModifiedTime(path).toMillis() < maxAge) {
                        Files.delete(path);
                    }
                } catch (IOException e) {
                    logger.debug("Failed to delete old forwarding state: {}", path);
                }
            }
        } catch (IOException e) {
            logger.warn("Failed to cleanup crash report forwarding state", e);
        }
        try (Stream<Path> walk = Files.walk(stateDir)) {
            for (Path dir : walk.filter(Files::isDirectory).sorted(Comparator.reverseOrder()).toList()) {
                if (dir.equals(stateDir)) continue;
                try (Stream<Path> children = Files.list(dir)) {
                    if (children.findAny().isEmpty()) {
                        Files.delete(dir);
                    }
                } catch (IOException ignored) {
                    // directory is in use or already gone
                }
            }
        } catch (IOException e) {
            logger.warn("Failed to remove empty forwarding state directories", e);
        }
    }

    private void cleanupStaleRateWindows() {
        long cutoff = System.currentTimeMillis() - 2 * HOUR_IN_MILLIS;
        userReports.entrySet().removeIf(entry -> {
            synchronized (entry.getValue()) {
                return entry.getValue().windowStart < cutoff;
            }
        });
    }

    @Override
    public void close() {
        if (forwarder != null) {
            forwarder.close();
            forwarder = null;
        }
        if (forwarderExecutor != null) {
            // let a running send finish and record its result, then interrupt; return only when the thread is done
            forwarderExecutor.shutdown();
            try {
                if (!forwarderExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                    forwarderExecutor.shutdownNow();
                    if (!forwarderExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                        logger.warn("Crash report forwarding thread did not stop in time");
                    }
                }
            } catch (InterruptedException e) {
                forwarderExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
            forwarderExecutor = null;
        }
        logger.info("CrashReportComponent closed");
    }
}
