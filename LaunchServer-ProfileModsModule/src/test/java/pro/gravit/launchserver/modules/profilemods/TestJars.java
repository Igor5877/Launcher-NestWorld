package pro.gravit.launchserver.modules.profilemods;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class TestJars {
    private TestJars() {
    }

    /** A jar with the given entries (name to text content). */
    static Path jar(Path file, Map<String, String> entries) throws IOException {
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return file;
    }

    /** A jar without a mod descriptor. */
    static Path plain(Path file, String content) throws IOException {
        return jar(file, Map.of("content.txt", content));
    }

    /** A Forge jar declaring the given mod ids. */
    static Path forge(Path file, String content, String... ids) throws IOException {
        StringBuilder toml = new StringBuilder("modLoader=\"javafml\"\nloaderVersion=\"[47,)\"\n");
        for (String id : ids) {
            toml.append("[[mods]]\nmodId=\"").append(id).append("\"\nversion=\"1\"\n")
                    .append("[[dependencies.").append(id).append("]]\nmodId=\"forge\"\nmandatory=true\n");
        }
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("META-INF/mods.toml", toml.toString());
        entries.put("content.txt", content);
        return jar(file, entries);
    }
}
