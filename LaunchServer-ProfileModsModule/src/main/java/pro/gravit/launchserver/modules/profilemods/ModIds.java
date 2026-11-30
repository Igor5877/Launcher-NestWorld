package pro.gravit.launchserver.modules.profilemods;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads the mod ids a jar declares. Two jars that declare the same mod id are versions of one mod.
 * Sources: META-INF/mods.toml and META-INF/neoforge.mods.toml (Forge, NeoForge), fabric.mod.json, quilt.mod.json,
 * mcmod.info (old Forge). Ids of all descriptors found are joined. Jars nested inside the jar (jar-in-jar) are not read.
 */
public final class ModIds {
    /** A descriptor larger than this is not read: real ones are a few KB. */
    private static final int MAX_DESCRIPTOR = 1 << 20;

    private ModIds() {
    }

    /**
     * @param ids     declared mod ids, in file order; empty when nothing readable was found
     * @param sources descriptor files the ids came from
     * @param problem why the jar or a descriptor could not be read, or null
     */
    public record Result(Set<String> ids, List<String> sources, String problem) {
        public boolean hasIds() {
            return !ids.isEmpty();
        }
    }

    public static Result read(Path jar) {
        Set<String> ids = new LinkedHashSet<>();
        List<String> sources = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (String name : List.of("META-INF/mods.toml", "META-INF/neoforge.mods.toml")) {
                String text = text(zip, name);
                if (text != null && addAll(ids, parseModsToml(text))) sources.add(name);
            }
            String fabric = text(zip, "fabric.mod.json");
            if (fabric != null) {
                try {
                    if (addAll(ids, parseFabric(fabric))) sources.add("fabric.mod.json");
                } catch (RuntimeException e) {
                    problems.add("fabric.mod.json: " + e.getMessage());
                }
            }
            String quilt = text(zip, "quilt.mod.json");
            if (quilt != null) {
                try {
                    if (addAll(ids, parseQuilt(quilt))) sources.add("quilt.mod.json");
                } catch (RuntimeException e) {
                    problems.add("quilt.mod.json: " + e.getMessage());
                }
            }
            String mcmod = text(zip, "mcmod.info");
            if (mcmod != null) {
                try {
                    if (addAll(ids, parseMcmodInfo(mcmod))) sources.add("mcmod.info");
                } catch (RuntimeException e) {
                    problems.add("mcmod.info: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            problems.add("cannot read the jar: " + e.getMessage());
        }
        return new Result(Collections.unmodifiableSet(ids), List.copyOf(sources),
                problems.isEmpty() ? null : String.join("; ", problems));
    }

    private static boolean addAll(Set<String> ids, List<String> found) {
        boolean any = false;
        for (String id : found) {
            // an unexpanded build placeholder such as ${mod_id} would make unrelated jars look like one mod
            if (id == null || id.isBlank() || id.contains("${")) continue;
            ids.add(id.trim());
            any = true;
        }
        return any;
    }

    private static String text(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null || entry.isDirectory()) return null;
        try (InputStream in = zip.getInputStream(entry)) {
            byte[] bytes = in.readNBytes(MAX_DESCRIPTOR + 1);
            if (bytes.length > MAX_DESCRIPTOR) return null;
            String text = new String(bytes, StandardCharsets.UTF_8);
            return text.startsWith("﻿") ? text.substring(1) : text;
        }
    }

    /**
     * The modId of every [[mods]] table. Not a full TOML parser: it knows tables, comments, quoted strings
     * and multi-line strings, which is enough to never take a modId of [[dependencies.x]] for a declared mod.
     */
    public static List<String> parseModsToml(String text) {
        List<String> ids = new ArrayList<>();
        boolean inMods = false;
        String multiline = null; // closing delimiter of the multi-line string we are in
        for (String raw : text.lines().toList()) {
            String line = raw;
            if (multiline != null) {
                // the rest of the line after the closing delimiter is at most a comment
                if (line.contains(multiline)) multiline = null;
                continue;
            }
            StringBuilder code = new StringBuilder();
            char quote = 0;
            for (int i = 0; i < line.length(); i++) {
                char ch = line.charAt(i);
                if (quote == 0) {
                    if (ch == '#') break;
                    if ((ch == '"' || ch == '\'') && line.startsWith(String.valueOf(ch).repeat(3), i)) {
                        String delimiter = String.valueOf(ch).repeat(3);
                        int end = line.indexOf(delimiter, i + 3);
                        if (end < 0) {
                            multiline = delimiter;
                            break;
                        }
                        code.append("\"\""); // a multi-line value is never a mod id we need
                        i = end + 2;
                        continue;
                    }
                    if (ch == '"' || ch == '\'') quote = ch;
                } else if (ch == quote) {
                    quote = 0;
                } else if (ch == '\\' && quote == '"' && i + 1 < line.length()) {
                    code.append(ch).append(line.charAt(++i));
                    continue;
                }
                code.append(ch);
            }
            String stmt = code.toString().trim();
            if (stmt.isEmpty()) continue;
            if (stmt.startsWith("[[")) {
                int end = stmt.indexOf("]]");
                String table = unquote(stmt.substring(2, end < 0 ? stmt.length() : end).trim());
                inMods = table.equals("mods");
                continue;
            }
            if (stmt.startsWith("[")) {
                inMods = false;
                continue;
            }
            if (!inMods) continue;
            int eq = stmt.indexOf('=');
            if (eq <= 0) continue;
            if (!unquote(stmt.substring(0, eq).trim()).equals("modId")) continue;
            String value = stringValue(stmt.substring(eq + 1).trim());
            if (value != null) ids.add(value);
        }
        return ids;
    }

    private static String unquote(String key) {
        if (key.length() >= 2 && (key.charAt(0) == '"' || key.charAt(0) == '\'') && key.charAt(key.length() - 1) == key.charAt(0)) {
            return key.substring(1, key.length() - 1);
        }
        return key;
    }

    private static String stringValue(String value) {
        if (value.isEmpty()) return null;
        char q = value.charAt(0);
        if (q == '\'') {
            int end = value.indexOf('\'', 1);
            return end < 0 ? null : value.substring(1, end);
        }
        if (q == '"') {
            StringBuilder out = new StringBuilder();
            for (int i = 1; i < value.length(); i++) {
                char ch = value.charAt(i);
                if (ch == '"') return out.toString();
                if (ch == '\\' && i + 1 < value.length()) {
                    char next = value.charAt(++i);
                    out.append(switch (next) {
                        case 'n' -> '\n';
                        case 't' -> '\t';
                        default -> next;
                    });
                } else {
                    out.append(ch);
                }
            }
            return null;
        }
        // not valid TOML, but take a bare word rather than nothing
        String bare = value.split("\\s")[0];
        return bare.isEmpty() ? null : bare;
    }

    public static List<String> parseFabric(String json) {
        JsonElement root = JsonParser.parseString(json);
        if (root.isJsonObject()) {
            String id = string(root.getAsJsonObject(), "id");
            if (id != null) return List.of(id);
        }
        return List.of();
    }

    public static List<String> parseQuilt(String json) {
        JsonElement root = JsonParser.parseString(json);
        if (root.isJsonObject() && root.getAsJsonObject().get("quilt_loader") instanceof JsonObject loader) {
            String id = string(loader, "id");
            if (id != null) return List.of(id);
        }
        return List.of();
    }

    /** Old Forge: a JSON array of mods, or {"modListVersion": 2, "modList": [...]}. */
    public static List<String> parseMcmodInfo(String json) {
        JsonElement root = JsonParser.parseString(json);
        JsonArray list = null;
        if (root.isJsonArray()) list = root.getAsJsonArray();
        else if (root.isJsonObject() && root.getAsJsonObject().get("modList") instanceof JsonArray array) list = array;
        List<String> ids = new ArrayList<>();
        if (list == null) return ids;
        for (JsonElement element : list) {
            if (element.isJsonObject()) {
                String id = string(element.getAsJsonObject(), "modid");
                if (id != null) ids.add(id);
            }
        }
        return ids;
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : null;
    }
}
