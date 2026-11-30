package pro.gravit.launchserver.modules.cloudflarepurge;

import com.google.gson.annotations.SerializedName;

import java.util.ArrayList;
import java.util.List;

public class CloudflarePurgeConfig {
    @SerializedName("enabled")
    public boolean enabled = true;

    /**
     * Zone ID of the site (Overview page of the domain in Cloudflare). Environment variable CF_ZONE_ID overrides it.
     */
    @SerializedName("zone_id")
    public String zoneId = "";

    /**
     * API token with the single permission Zone > Cache Purge > Purge. Environment variable CF_TOKEN overrides it,
     * prefer it: this file is readable by whoever can read the LaunchServer directory.
     */
    @SerializedName("api_token")
    public String apiToken = "";

    /**
     * Hostnames whose cache is dropped. Used when purge_everything is false.
     */
    @SerializedName("hosts")
    public List<String> hosts = new ArrayList<>(List.of("launcher.nestworld.site"));

    /**
     * Drop the whole zone cache instead of the listed hosts (a fallback if the host purge is not allowed on the plan).
     */
    @SerializedName("purge_everything")
    public boolean purgeEverything = false;

    /**
     * Syncs that come in a burst (build, syncup, syncprofiles) produce a single purge this long after the last one.
     */
    @SerializedName("delay_seconds")
    public int delaySeconds = 10;

    /**
     * Console commands after which the cache is dropped (build, sync: updates, profiles and binaries are changed by them,
     * but LaunchServer sends no event for most of them). Empty list: only the events and the purgecdn command.
     */
    @SerializedName("purge_after_commands")
    public List<String> purgeAfterCommands = new ArrayList<>(List.of("build", "sync"));
}
