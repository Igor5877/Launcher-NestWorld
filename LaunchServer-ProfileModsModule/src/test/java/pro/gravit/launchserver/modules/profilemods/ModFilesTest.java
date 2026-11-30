package pro.gravit.launchserver.modules.profilemods;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pro.gravit.launchserver.modules.profilemods.TestJars.forge;
import static pro.gravit.launchserver.modules.profilemods.TestJars.plain;

class ModFilesTest {
    @TempDir
    Path tmp;

    private Path mods() throws IOException {
        return Files.createDirectories(tmp.resolve("updates/Profile/mods"));
    }

    private Path backup() {
        return tmp.resolve("updates-replaced/Profile/20260101-000000");
    }

    private static List<String> names(Path dir) throws IOException {
        return ModFiles.list(dir, "").stream().map(p -> ModFiles.relative(dir, p)).toList();
    }

    /** Every file under the dir with its content md5, hidden ones too. */
    private static Map<String, String> snapshot(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).collect(java.util.stream.Collectors.toMap(
                    p -> dir.relativize(p).toString(), p -> {
                        try {
                            return ModFiles.info(p).md5();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    }));
        }
    }

    private ModFiles.Result put(Path mods, Path source) throws IOException {
        return ModFiles.apply(ModFiles.plan(mods, source), backup());
    }

    private static List<String> movedNames(ModFiles.Result result) {
        return result.moved().stream().map(m -> m.jar().relative()).toList();
    }

    @Test
    void modKeyDropsTheVersion() {
        assertEquals("forgeclientresetpacket", ModFiles.modKey("ForgeClientResetPacket-0.2.1.jar"));
        assertEquals("forgeclientresetpacket", ModFiles.modKey("ForgeClientResetPacket-0.3.1.jar"));
        assertEquals("nestworld-integrity-client", ModFiles.modKey("nestworld-integrity-client-0.6.1.jar"));
        assertEquals("mekanism_extras", ModFiles.modKey("mekanism_extras-1.20.1-1.4.6.jar"));
        assertEquals("ae2-forge", ModFiles.modKey("ae2-forge-15.0.jar"));
        assertEquals("somemod", ModFiles.modKey("somemod_v2.jar"));
        assertEquals("noversion", ModFiles.modKey("NoVersion.jar"));
        assertNotEquals(ModFiles.modKey("mekanism-1.20.1-10.4.jar"), ModFiles.modKey("mekanism_extras-1.20.1-1.4.6.jar"));
    }

    @Test
    void sameModIdWithAnotherFileNameIsMoved() throws IOException {
        Path mods = mods();
        forge(mods.resolve("ForgeClientResetPacket-0.2.1.jar"), "old", "clientresetpacket");
        forge(mods.resolve("other-1.0.jar"), "other", "other");
        Path source = forge(tmp.resolve("in/ClientReset-NEW.jar"), "new", "clientresetpacket");

        ModFiles.Result result = put(mods, source);

        assertEquals(List.of("ClientReset-NEW.jar", "other-1.0.jar"), names(mods));
        assertEquals(List.of("ForgeClientResetPacket-0.2.1.jar"), movedNames(result));
        assertEquals("same mod id clientresetpacket", result.moved().get(0).reason());
        assertEquals(List.of("ForgeClientResetPacket-0.2.1.jar"), names(result.backupDir()));
        assertEquals(ModFiles.info(source).md5(), result.installed().md5());
        assertTrue(Files.exists(source), "the source file stays where it was");
    }

    @Test
    void similarNameWithAnotherModIdIsNotMoved() throws IOException {
        Path mods = mods();
        forge(mods.resolve("mekanism-1.20.1-10.4.jar"), "core", "mekanism");
        forge(mods.resolve("mekanism-1.20.1-generators.jar"), "gen", "mekanismgenerators");
        plain(mods.resolve("mekanism-1.20.1-noid.jar"), "noid");
        Path source = forge(tmp.resolve("in/mekanism-1.20.1-10.5.jar"), "core2", "mekanism");

        ModFiles.Plan plan = ModFiles.plan(mods, source);

        assertEquals(List.of("mekanism-1.20.1-10.4.jar"), plan.moves().stream().map(m -> m.jar().relative()).toList());
        assertEquals(1, plan.warnings().size(), plan.warnings().toString());
        assertTrue(plan.warnings().get(0).startsWith("mekanism-1.20.1-noid.jar has a similar name"));
        ModFiles.apply(plan, backup());
        assertEquals(List.of("mekanism-1.20.1-10.5.jar", "mekanism-1.20.1-generators.jar", "mekanism-1.20.1-noid.jar"), names(mods));
    }

    @Test
    void multiModJarMovesEveryJarSharingAnId() throws IOException {
        Path mods = mods();
        forge(mods.resolve("core-1.jar"), "c", "core");
        forge(mods.resolve("addon-1.jar"), "a", "addon");
        forge(mods.resolve("bundle-old.jar"), "b", "core", "extra");
        forge(mods.resolve("unrelated.jar"), "u", "unrelated");
        Path source = forge(tmp.resolve("in/bundle-2.jar"), "new", "core", "addon");

        ModFiles.Plan plan = ModFiles.plan(mods, source);
        assertEquals(List.of("addon-1.jar", "bundle-old.jar", "core-1.jar"),
                plan.moves().stream().map(m -> m.jar().relative()).toList());
        assertTrue(plan.warnings().stream().anyMatch(w -> w.contains("bundle-old.jar also declares [extra]")), plan.warnings().toString());
        assertEquals(List.of("bundle-old.jar"), plan.removingOtherMods().stream().map(m -> m.jar().relative()).toList());
        assertEquals(java.util.Set.of("extra"), plan.removingOtherMods().get(0).alsoRemoves());

        ModFiles.apply(plan, backup());
        assertEquals(List.of("bundle-2.jar", "unrelated.jar"), names(mods));
    }

    @Test
    void jarWithoutIdUsesTheNameRule() throws IOException {
        Path mods = mods();
        plain(mods.resolve("somelib-1.0.jar"), "old");
        forge(mods.resolve("somelib-addon-1.0.jar"), "x", "somelibaddon");
        Path source = plain(tmp.resolve("in/somelib-1.1.jar"), "new");

        ModFiles.Result result = put(mods, source);

        assertEquals(List.of("somelib-1.0.jar"), movedNames(result));
        assertTrue(result.moved().get(0).reason().startsWith("same name key 'somelib'"));
        assertEquals(List.of("somelib-1.1.jar", "somelib-addon-1.0.jar"), names(mods));
    }

    @Test
    void sameFileNameIsAlwaysReplacedEvenWithAnotherId() throws IOException {
        Path mods = mods();
        Path old = forge(mods.resolve("mod-1.0.jar"), "old", "oldid");
        String oldMd5 = ModFiles.info(old).md5();
        forge(mods.resolve("MOD-1.0.JAR"), "upper", "upperid");
        Path source = forge(tmp.resolve("in/mod-1.0.jar"), "rebuilt", "newid");

        ModFiles.Result result = put(mods, source);

        assertEquals(List.of("mod-1.0.jar"), names(mods));
        assertEquals(2, result.moved().size());
        assertTrue(result.moved().stream().allMatch(m -> m.reason().equals("same file name")));
        assertEquals(ModFiles.info(source).md5(), result.installed().md5());
        assertEquals(oldMd5, ModFiles.info(result.backupDir().resolve("mod-1.0.jar")).md5());
    }

    @Test
    void fileAlreadyInModsOnlyLosesItsOtherVersions() throws IOException {
        Path mods = mods();
        forge(mods.resolve("mod-1.0.jar"), "old", "mod");
        Path placed = forge(mods.resolve("mod-1.1.jar"), "new", "mod");

        ModFiles.Plan plan = ModFiles.plan(mods, placed);
        assertTrue(plan.alreadyThere());
        ModFiles.Result result = ModFiles.apply(plan, backup());

        assertEquals(List.of("mod-1.1.jar"), names(mods));
        assertEquals(List.of("mod-1.0.jar"), movedNames(result));
    }

    @Test
    void identicalJarIsNotCopiedOrMoved() throws IOException {
        Path mods = mods();
        forge(mods.resolve("mod-1.0.jar"), "same", "mod");
        Path source = forge(tmp.resolve("in/mod-1.0.jar"), "same", "mod");
        ModFiles.Plan plan = ModFiles.plan(mods, source);
        assertTrue(plan.alreadyThere());
        assertTrue(plan.moves().isEmpty());
    }

    @Test
    void nestedJarsAreScannedAndKeepTheirPathInBackup() throws IOException {
        Path mods = mods();
        forge(mods.resolve("1.20.1/jei-old.jar"), "old", "jei");
        Path source = forge(tmp.resolve("in/jei-new.jar"), "new", "jei");

        ModFiles.Result result = put(mods, source);

        assertEquals(List.of("jei-new.jar"), names(mods));
        assertTrue(Files.exists(result.backupDir().resolve("1.20.1/jei-old.jar")));
    }

    @Test
    void sourceInsideModsSubdirIsRefused() throws IOException {
        Path mods = mods();
        Path nested = forge(mods.resolve("sub/x.jar"), "x", "x");
        IOException e = assertThrows(IOException.class, () -> ModFiles.plan(mods, nested));
        assertTrue(e.getMessage().contains("already inside the mods dir"), e.getMessage());
    }

    @Test
    void dryRunPlanChangesNothing() throws IOException {
        Path mods = mods();
        forge(mods.resolve("a-1.jar"), "a", "a");
        forge(mods.resolve("b-1.jar"), "b", "b");
        Path source = forge(tmp.resolve("in/a-2.jar"), "a2", "a");
        Map<String, String> before = snapshot(tmp);

        ModFiles.Plan plan = ModFiles.plan(mods, source);

        assertEquals(1, plan.moves().size());
        assertEquals(before, snapshot(tmp));
        assertFalse(Files.exists(tmp.resolve("updates-replaced")));
    }

    @Test
    void failureWhileMovingPutsEverythingBack() throws IOException {
        Path mods = mods();
        forge(mods.resolve("a-1.jar"), "a1", "a");
        forge(mods.resolve("a-1b.jar"), "a1b", "a");
        forge(mods.resolve("keep.jar"), "k", "keep");
        Path source = forge(tmp.resolve("in/a-2.jar"), "a2", "a");
        Map<String, String> before = snapshot(mods);
        ModFiles.Plan plan = ModFiles.plan(mods, source);
        assertEquals(2, plan.moves().size());

        AtomicInteger calls = new AtomicInteger();
        IOException e = assertThrows(IOException.class, () -> ModFiles.apply(plan, backup(), (from, to) -> {
            if (calls.incrementAndGet() == 2) throw new IOException("disk full");
            Files.move(from, to);
        }));

        assertTrue(e.getMessage().contains("disk full") && e.getMessage().contains("as it was before"), e.getMessage());
        assertEquals(before, snapshot(mods), "no temp file left, old files back");
        try (Stream<Path> left = Files.walk(tmp.resolve("updates-replaced"))) {
            assertTrue(left.noneMatch(Files::isRegularFile));
        }
    }

    @Test
    void unwritableBackupChangesNothing() throws IOException {
        Path mods = mods();
        forge(mods.resolve("a-1.jar"), "a1", "a");
        Path source = forge(tmp.resolve("in/a-2.jar"), "a2", "a");
        Map<String, String> before = snapshot(mods);
        Path blocker = tmp.resolve("blocker");
        Files.writeString(blocker, "a file where the backup dir should go");

        ModFiles.Plan plan = ModFiles.plan(mods, source);
        assertThrows(IOException.class, () -> ModFiles.apply(plan, blocker.resolve("Profile/stamp")));

        assertEquals(before, snapshot(mods));
    }

    @Test
    void earlierBackupIsNeverOverwritten() throws IOException {
        Path mods = mods();
        forge(mods.resolve("a-1.jar"), "first", "a");
        ModFiles.Result first = put(mods, forge(tmp.resolve("in1/a-1.jar"), "second", "a"));
        ModFiles.Result second = put(mods, forge(tmp.resolve("in2/a-1.jar"), "third", "a"));

        assertNotEquals(first.backupDir(), second.backupDir());
        assertTrue(second.backupDir().getFileName().toString().endsWith("-2"));
        assertEquals(List.of("a-1.jar"), names(first.backupDir()));
        assertEquals(List.of("a-1.jar"), names(second.backupDir()));
    }

    @Test
    void damagedJarChangesNothing() throws IOException {
        Path mods = mods();
        forge(mods.resolve("mod-1.0.jar"), "old", "mod");
        Path broken = tmp.resolve("in/mod-1.1.jar");
        Files.createDirectories(broken.getParent());
        Files.writeString(broken, "this is not a zip archive");
        StringBuilder noise = new StringBuilder();
        java.util.Random random = new java.util.Random(1);
        for (int i = 0; i < 20000; i++) noise.append((char) ('a' + random.nextInt(26)));
        Path good = forge(tmp.resolve("in/good.jar"), noise.toString(), "good");
        byte[] bytes = Files.readAllBytes(good);
        bytes[bytes.length / 3] ^= 0x55; // damage inside the data, the central directory stays readable
        Path corrupted = Files.write(tmp.resolve("in/mod-1.2.jar"), bytes);

        assertThrows(IOException.class, () -> ModFiles.plan(mods, broken));
        assertThrows(IOException.class, () -> ModFiles.plan(mods, corrupted));
        assertThrows(IOException.class, () -> ModFiles.plan(mods, tmp.resolve("in/readme.txt")));
        assertThrows(IOException.class, () -> ModFiles.plan(mods, tmp.resolve("in/missing.jar")));

        assertEquals(List.of("mod-1.0.jar"), names(mods));
        assertFalse(Files.exists(tmp.resolve("updates-replaced")));
    }

    @Test
    void duplicateReports() throws IOException {
        Path mods = mods();
        forge(mods.resolve("ForgeClientResetPacket-0.2.1.jar"), "a", "clientresetpacket");
        forge(mods.resolve("ForgeClientResetPacket-0.3.1.jar"), "b", "clientresetpacket");
        plain(mods.resolve("lib-1.jar"), "c");
        plain(mods.resolve("lib-2.jar"), "d");
        forge(mods.resolve("lib-3.jar"), "e", "libmod");

        List<ModFiles.Jar> jars = ModFiles.scan(mods, "");
        assertEquals(Map.of("clientresetpacket", 2), count(ModFiles.duplicateIds(jars)));
        assertEquals(Map.of("lib", 2), count(ModFiles.duplicateNamesWithoutIds(jars)));
    }

    private static Map<String, Integer> count(Map<String, List<ModFiles.Jar>> groups) {
        return groups.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> e.getValue().size()));
    }

    @Test
    void listFiltersByPartOfTheName() throws IOException {
        Path mods = tmp.resolve("mods");
        plain(mods.resolve("ForgeClientResetPacket-0.2.1.jar"), "a");
        plain(mods.resolve("jei-1.20.1.jar"), "b");
        plain(mods.resolve("sub/deep-1.jar"), "c");
        Files.writeString(mods.resolve("notes.txt"), "x");

        assertEquals(1, ModFiles.list(mods, "reset").size());
        assertEquals(1, ModFiles.list(mods, "sub/").size());
        assertEquals(3, ModFiles.list(mods, null).size());
    }
}
