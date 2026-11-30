package pro.gravit.launchserver.modules.profilemods;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProfileLookupTest {
    record P(String title, String dir, String uuid) {
    }

    private static final P SKY_NEW = new P("Sky-Tecnhologies-2.0", "Sky-Tecnhologies", "11111111-1111-1111-1111-111111111111");
    private static final P SKY_OLD = new P("Sky-Tecnhologies", "Sky-Tecnhologies-old", "22222222-2222-2222-2222-222222222222");
    private static final List<P> PROD = List.of(SKY_NEW, SKY_OLD);

    private static ProfileLookup.Match<P> find(List<P> profiles, String query) {
        return ProfileLookup.find(profiles, query, P::title, P::dir, P::uuid);
    }

    @Test
    void titleWinsOverAnotherProfilesDir() {
        // the order of profiles must not matter
        for (List<P> profiles : List.of(PROD, List.of(SKY_OLD, SKY_NEW))) {
            ProfileLookup.Match<P> match = find(profiles, "Sky-Tecnhologies");
            assertEquals(SKY_OLD, match.profile());
            assertEquals("title", match.rule());
            assertEquals(1, match.notes().size());
            assertTrue(match.notes().get(0).contains("Sky-Tecnhologies-2.0"), match.notes().get(0));

            assertEquals(SKY_NEW, find(profiles, "Sky-Tecnhologies-2.0").profile());
            assertEquals(SKY_OLD, find(profiles, "Sky-Tecnhologies-old").profile());
            assertEquals(SKY_NEW, find(profiles, "11111111-1111-1111-1111-111111111111").profile());
        }
    }

    @Test
    void exactCaseBeforeAnyCase() {
        P lower = new P("sky", "a", "u1");
        P upper = new P("Sky", "b", "u2");
        assertEquals(upper, find(List.of(lower, upper), "Sky").profile());
        assertEquals(lower, find(List.of(lower, upper), "sky").profile());
        assertThrows(IllegalArgumentException.class, () -> find(List.of(lower, upper), "SKY"));
    }

    @Test
    void dirOnlyWhenNoTitleMatches() {
        ProfileLookup.Match<P> match = find(PROD, "sky-tecnhologies-old");
        assertEquals(SKY_OLD, match.profile());
        assertEquals("title (any case)", find(PROD, "sky-tecnhologies").rule());
        assertEquals(SKY_OLD, find(PROD, "sky-tecnhologies").profile());
    }

    @Test
    void ambiguityIsAnError() {
        P a = new P("Same", "dirA", "u1");
        P b = new P("Same", "dirB", "u2");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> find(List.of(a, b), "Same"));
        assertTrue(e.getMessage().contains("2 profiles"), e.getMessage());
        assertEquals(b, find(List.of(a, b), "u2").profile());

        P c = new P("C", "dirX", "u3");
        P d = new P("D", "dirx", "u4");
        assertThrows(IllegalArgumentException.class, () -> find(List.of(c, d), "DIRX"));
    }

    @Test
    void sharedDirIsNotAmbiguous() {
        P a = new P("A", "shared", "u1");
        P b = new P("B", "shared", "u2");
        assertEquals("shared", find(List.of(a, b), "shared").profile().dir());
        assertEquals(List.of(b), ProfileLookup.sharingDir(List.of(a, b), a, P::dir));
    }

    @Test
    void notFoundListsProfiles() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> find(PROD, "nope"));
        assertTrue(e.getMessage().contains("Sky-Tecnhologies-2.0 (dir Sky-Tecnhologies)"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> find(PROD, " "));
    }
}
