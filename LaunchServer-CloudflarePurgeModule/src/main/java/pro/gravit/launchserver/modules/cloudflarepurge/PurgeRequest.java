package pro.gravit.launchserver.modules.cloudflarepurge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.net.URI;
import java.util.List;

/**
 * Pure helpers for the Cloudflare "purge cache" call, kept apart from the module so they can be tested without a network.
 */
public final class PurgeRequest {
    private PurgeRequest() {
    }

    public static URI uri(String zoneId) {
        return URI.create("https://api.cloudflare.com/client/v4/zones/" + zoneId + "/purge_cache");
    }

    public static String body(List<String> hosts, boolean everything) {
        JsonObject json = new JsonObject();
        if (everything) {
            json.addProperty("purge_everything", true);
        } else {
            JsonArray array = new JsonArray();
            hosts.forEach(array::add);
            json.add("hosts", array);
        }
        return json.toString();
    }

    /**
     * Zone ids are 32 hex characters; checking it keeps a typo from becoming a request to some other path.
     */
    public static boolean validZoneId(String zoneId) {
        return zoneId != null && zoneId.matches("[0-9a-fA-F]{32}");
    }
}
