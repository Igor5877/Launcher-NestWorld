package pro.gravit.launchserver.modules.cloudflarepurge;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PurgeRequestTest {
    @Test
    void hostsBody() {
        assertEquals("{\"hosts\":[\"launcher.nestworld.site\"]}", PurgeRequest.body(List.of("launcher.nestworld.site"), false));
    }

    @Test
    void everythingBody() {
        assertEquals("{\"purge_everything\":true}", PurgeRequest.body(List.of("a"), true));
    }

    @Test
    void uriContainsZone() {
        assertEquals("https://api.cloudflare.com/client/v4/zones/0123456789abcdef0123456789abcdef/purge_cache",
                PurgeRequest.uri("0123456789abcdef0123456789abcdef").toString());
    }

    @Test
    void zoneIdValidation() {
        assertTrue(PurgeRequest.validZoneId("0123456789abcdef0123456789abcdef"));
        assertFalse(PurgeRequest.validZoneId("../x"));
        assertFalse(PurgeRequest.validZoneId(""));
        assertFalse(PurgeRequest.validZoneId(null));
    }
}
