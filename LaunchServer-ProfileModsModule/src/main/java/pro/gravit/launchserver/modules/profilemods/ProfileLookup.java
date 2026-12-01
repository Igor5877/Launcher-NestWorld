package pro.gravit.launchserver.modules.profilemods;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.function.BiPredicate;
import java.util.function.Function;

/**
 * Finds the profile a console argument means. A title and a dir of two different profiles can be equal
 * (title "Sky-Tecnhologies-2.0" with dir "Sky-Tecnhologies", title "Sky-Tecnhologies" with dir "Sky-Tecnhologies-old"),
 * so the rules are tried in a fixed order and the first rule that matches decides:
 * exact title, uuid, title ignoring case, exact dir, dir ignoring case.
 * Two profiles matched by one rule is an error, except for dir rules when both use the same dir.
 */
public final class ProfileLookup {
    private ProfileLookup() {
    }

    /**
     * @param profile the profile found
     * @param rule    how it was found, for the console
     * @param notes   things the user should know: another profile has this name as dir, the dir is shared
     */
    public record Match<T>(T profile, String rule, List<String> notes) {
    }

    public static <T> Match<T> find(Collection<T> profiles, String query, Function<T, String> title,
                                    Function<T, String> dir, Function<T, String> uuid) {
        if (query == null || query.isBlank()) throw new IllegalArgumentException("Profile name is empty");
        record Rule<T>(String name, Function<T, String> field, BiPredicate<String, String> eq, boolean byDir) {
        }
        BiPredicate<String, String> exact = String::equals;
        BiPredicate<String, String> anyCase = String::equalsIgnoreCase;
        List<Rule<T>> rules = List.of(
                new Rule<>("title", title, exact, false),
                new Rule<>("uuid", uuid, anyCase, false),
                new Rule<>("title (any case)", title, anyCase, false),
                new Rule<>("dir", dir, exact, true),
                new Rule<>("dir (any case)", dir, anyCase, true));
        for (Rule<T> rule : rules) {
            List<T> found = new ArrayList<>();
            for (T profile : profiles) {
                String value = rule.field().apply(profile);
                if (value != null && rule.eq().test(query, value)) found.add(profile);
            }
            if (found.isEmpty()) continue;
            T chosen = found.get(0);
            List<String> notes = new ArrayList<>();
            if (found.size() > 1) {
                boolean oneDir = rule.byDir() && found.stream().map(dir).distinct().count() == 1;
                if (!oneDir) {
                    throw new IllegalArgumentException("'" + query + "' matches " + found.size() + " profiles by " + rule.name()
                            + ": " + describe(found, title, dir, uuid) + ". Use the uuid of the one you mean");
                }
            }
            if (!rule.byDir()) {
                for (T other : profiles) {
                    if (other != chosen && query.equalsIgnoreCase(String.valueOf(dir.apply(other)))) {
                        notes.add("'" + query + "' is also the dir of another profile, " + describe(List.of(other), title, dir, uuid)
                                + "; this command uses the profile titled '" + title.apply(chosen) + "'");
                    }
                }
            }
            return new Match<>(chosen, rule.name(), notes);
        }
        List<String> known = new ArrayList<>();
        for (T profile : profiles) known.add(title.apply(profile) + " (dir " + dir.apply(profile) + ")");
        throw new IllegalArgumentException("Profile '" + query + "' not found. Profiles: " + known);
    }

    /** Other profiles whose dir is the same as the dir of this one, ignoring case (players on Windows). */
    public static <T> List<T> sharingDir(Collection<T> profiles, T profile, Function<T, String> dir) {
        String own = String.valueOf(dir.apply(profile)).toLowerCase(Locale.ROOT);
        List<T> result = new ArrayList<>();
        for (T other : profiles) {
            if (other != profile && own.equals(String.valueOf(dir.apply(other)).toLowerCase(Locale.ROOT))) result.add(other);
        }
        return result;
    }

    public static <T> String describe(Collection<T> profiles, Function<T, String> title, Function<T, String> dir,
                                      Function<T, String> uuid) {
        List<String> parts = new ArrayList<>();
        for (T p : profiles) parts.add("'" + title.apply(p) + "' (dir " + dir.apply(p) + ", uuid " + uuid.apply(p) + ")");
        return String.join(", ", parts);
    }
}
