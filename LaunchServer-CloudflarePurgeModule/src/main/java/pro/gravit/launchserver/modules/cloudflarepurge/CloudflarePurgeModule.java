package pro.gravit.launchserver.modules.cloudflarepurge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import pro.gravit.launcher.base.modules.LauncherInitContext;
import pro.gravit.launcher.base.modules.LauncherModule;
import pro.gravit.launcher.base.modules.LauncherModuleInfo;
import pro.gravit.launchserver.LaunchServer;
import pro.gravit.launchserver.modules.events.LaunchServerFullInitEvent;
import pro.gravit.launchserver.modules.events.LaunchServerProfilesSyncEvent;
import pro.gravit.launchserver.modules.events.LaunchServerUpdatesSyncEvent;
import pro.gravit.utils.Version;
import pro.gravit.utils.command.Command;
import pro.gravit.utils.command.CommandHandler;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Drops the Cloudflare cache of the launcher host after LaunchServer publishes new updates or profiles,
 * so players do not get a stale file from the CDN.
 */
public class CloudflarePurgeModule extends LauncherModule {
    private static final String MODULE_NAME = "CloudflarePurgeModule";
    private static final Version MODULE_VERSION = new Version(1, 0, 0);

    private final Logger logger = LogManager.getLogger();
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private CloudflarePurgeConfig config;
    private LaunchServer server;
    private String zoneId;
    private String token;
    private ScheduledFuture<?> pending;

    public CloudflarePurgeModule() {
        super(new LauncherModuleInfo(MODULE_NAME, MODULE_VERSION));
    }

    @Override
    public void init(LauncherInitContext initContext) {
        registerEvent(this::finishInit, LaunchServerFullInitEvent.class);
        registerEvent(e -> schedule("updates synced"), LaunchServerUpdatesSyncEvent.class);
        registerEvent(e -> schedule("profiles synced"), LaunchServerProfilesSyncEvent.class);
    }

    private void finishInit(LaunchServerFullInitEvent event) {
        this.server = event.server;
        loadConfig();

        if (!config.enabled) {
            logger.info("CloudflarePurgeModule is disabled");
            return;
        }

        zoneId = firstNonEmpty(System.getenv("CF_ZONE_ID"), config.zoneId);
        token = firstNonEmpty(System.getenv("CF_TOKEN"), config.apiToken);

        if (!PurgeRequest.validZoneId(zoneId) || token.isEmpty()) {
            logger.error("CloudflarePurgeModule: zone_id (32 hex characters) and api_token are not set, "
                    + "put them into the module config or the CF_ZONE_ID / CF_TOKEN environment. Disabled");
            config.enabled = false;
            return;
        }

        registerCommand("purgecdn", new Command() {
            @Override
            public String getArgsDescription() {
                return null;
            }

            @Override
            public String getUsageDescription() {
                return "Drop the Cloudflare cache of the launcher host now";
            }

            @Override
            public void invoke(String... args) {
                purge("command");
            }
        });
        wrapCommands();
        logger.info("CloudflarePurgeModule started: {}", config.purgeEverything ? "whole zone" : config.hosts);
    }

    /**
     * The type of LaunchServer.commandHandler differs between LaunchServer builds, so it is read by name.
     */
    private void registerCommand(String name, Command command) {
        try {
            Object handler = LaunchServer.class.getField("commandHandler").get(server);
            ((CommandHandler) handler).registerCommand(name, command);
        } catch (ReflectiveOperationException | ClassCastException e) {
            logger.warn("CloudflarePurgeModule: cannot register the command '{}' ({}), the automatic purge still works", name, e.toString());
        }
    }

    /**
     * The base category of the handler is searched before the others, so a wrapper registered there replaces
     * the original command. The original stays inside the wrapper and does the real work.
     */
    private void wrapCommands() {
        CommandHandler handler;
        try {
            handler = (CommandHandler) LaunchServer.class.getField("commandHandler").get(server);
        } catch (ReflectiveOperationException | ClassCastException e) {
            logger.warn("CloudflarePurgeModule: cannot reach the command handler ({}), commands are not wrapped", e.toString());
            return;
        }
        for (String name : config.purgeAfterCommands) {
            Command original = handler.findCommand(name);
            if (original == null) {
                logger.warn("CloudflarePurgeModule: command '{}' not found, the cache is not purged after it", name);
                continue;
            }
            if (original instanceof PurgeOnSuccessCommand) continue;
            handler.registerCommand(name, new PurgeOnSuccessCommand(original, () -> schedule("command " + name)));
        }
    }

    /**
     * Restarts the timer on every call: a burst of syncs ends in one purge.
     */
    private synchronized void schedule(String reason) {
        if (config == null || !config.enabled || server == null) return;
        if (pending != null) pending.cancel(false);
        int delay = Math.max(1, config.delaySeconds);
        pending = server.service.schedule(() -> purge(reason), delay, TimeUnit.SECONDS);
    }

    private void purge(String reason) {
        if (!config.enabled) return;
        try {
            HttpRequest request = HttpRequest.newBuilder(PurgeRequest.uri(zoneId))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(PurgeRequest.body(config.hosts, config.purgeEverything)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 == 2) {
                logger.info("CloudflarePurgeModule: cache purged ({})", reason);
            } else {
                // the body names the problem (bad token, missing permission, host purge not on the plan...) and never contains the token
                logger.error("CloudflarePurgeModule: purge failed, HTTP {}: {}", response.statusCode(), response.body());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.error("CloudflarePurgeModule: purge failed: {}", e.toString());
        }
    }

    private static String firstNonEmpty(String first, String second) {
        if (first != null && !first.isBlank()) return first.trim();
        return second == null ? "" : second.trim();
    }

    private void loadConfig() {
        Path configPath = modulesConfigManager.getModuleConfig(MODULE_NAME);
        try {
            if (!Files.exists(configPath)) {
                config = new CloudflarePurgeConfig();
                if (configPath.getParent() != null) Files.createDirectories(configPath.getParent());
                try (BufferedWriter out = Files.newBufferedWriter(configPath)) {
                    gson.toJson(config, out);
                }
            } else {
                try (BufferedReader in = Files.newBufferedReader(configPath)) {
                    config = gson.fromJson(in, CloudflarePurgeConfig.class);
                }
                if (config == null) config = new CloudflarePurgeConfig();
            }
        } catch (IOException e) {
            logger.error("CloudflarePurgeModule: cannot read the config", e);
            config = new CloudflarePurgeConfig();
        }
        if (config.hosts == null) config.hosts = new java.util.ArrayList<>();
        if (config.purgeAfterCommands == null) config.purgeAfterCommands = new java.util.ArrayList<>();
    }
}
