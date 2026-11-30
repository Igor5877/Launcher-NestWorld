package pro.gravit.launchserver.modules.profilemods;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModIdsTest {
    @TempDir
    Path tmp;

    @Test
    void tomlTakesOnlyModsTables() {
        String toml = """
                modLoader="javafml"
                loaderVersion="[47,)"
                license="MIT"
                [[mods]]
                modId="clientresetpacket"
                version="0.3.1"
                [[dependencies.clientresetpacket]]
                    modId="forge"
                    mandatory=true
                [[dependencies.clientresetpacket]]
                    modId="minecraft"
                """;
        assertEquals(List.of("clientresetpacket"), ModIds.parseModsToml(toml));
    }

    @Test
    void tomlQuotesSpacesCommentsAndCrlf() {
        String toml = "# comment [[mods]] modId=\"nope\"\r\n"
                + "[[mods]]   # first mod\r\n"
                + "  modId   =   'single_quoted'   # trailing comment\r\n"
                + "displayName = \"A # not a comment\"\r\n"
                + "[[ mods ]]\r\n"
                + "\"modId\"=\"quoted_key\"\r\n"
                + "[modproperties.single_quoted]\r\n"
                + "modId = \"not_a_mod\"\r\n"
                + "[[mods]]\r\n"
                + "modId=\"with\\\"escape\"\r\n";
        assertEquals(List.of("single_quoted", "quoted_key", "with\"escape"), ModIds.parseModsToml(toml));
    }

    @Test
    void tomlSkipsMultilineStrings() {
        String toml = """
                [[mods]]
                modId="real"
                description='''
                Copy this into your mods.toml:
                [[mods]]
                modId="fake_in_description"
                '''
                [[mods]]
                modId = "second" # two mods in one jar
                description=\"\"\"one line\"\"\"
                credits=\"\"\"
                modId="fake2"
                \"\"\"
                """;
        assertEquals(List.of("real", "second"), ModIds.parseModsToml(toml));
    }

    @Test
    void tomlWithoutModsTableHasNoIds() {
        assertEquals(List.of(), ModIds.parseModsToml("modLoader=\"lowcodefml\"\nloaderVersion=\"[1,)\"\n"));
        assertEquals(List.of(), ModIds.parseModsToml(""));
    }

    @Test
    void readsForgeAndNeoForgeDescriptors() throws IOException {
        Path forge = TestJars.forge(tmp.resolve("a.jar"), "x", "alpha", "beta");
        assertEquals(Set.of("alpha", "beta"), ModIds.read(forge).ids());
        assertEquals(List.of("META-INF/mods.toml"), ModIds.read(forge).sources());

        Path neo = TestJars.jar(tmp.resolve("n.jar"), Map.of("META-INF/neoforge.mods.toml", "[[mods]]\nmodId=\"neo\"\n"));
        assertEquals(Set.of("neo"), ModIds.read(neo).ids());
    }

    @Test
    void readsFabricQuiltAndMcmodInfo() throws IOException {
        Path fabric = TestJars.jar(tmp.resolve("f.jar"), Map.of("fabric.mod.json",
                "{\n  \"schemaVersion\": 1,\n  \"id\": \"sodium\",\n  \"depends\": {\"fabricloader\": \">=0.12\"}\n}"));
        assertEquals(Set.of("sodium"), ModIds.read(fabric).ids());

        Path quilt = TestJars.jar(tmp.resolve("q.jar"), Map.of("quilt.mod.json",
                "{\"schema_version\":1,\"quilt_loader\":{\"group\":\"x\",\"id\":\"quiltmod\"}}"));
        assertEquals(Set.of("quiltmod"), ModIds.read(quilt).ids());

        Path oldArray = TestJars.jar(tmp.resolve("o1.jar"), Map.of("mcmod.info", "[{\"modid\":\"oldmod\",\"name\":\"Old\"}]"));
        assertEquals(Set.of("oldmod"), ModIds.read(oldArray).ids());
        Path oldList = TestJars.jar(tmp.resolve("o2.jar"), Map.of("mcmod.info",
                "{\"modListVersion\":2,\"modList\":[{\"modid\":\"a\"},{\"modid\":\"b\"}]}"));
        assertEquals(Set.of("a", "b"), ModIds.read(oldList).ids());
    }

    @Test
    void fallsBackWhenNothingIsReadable() throws IOException {
        assertFalse(ModIds.read(TestJars.plain(tmp.resolve("p.jar"), "x")).hasIds());

        ModIds.Result broken = ModIds.read(TestJars.jar(tmp.resolve("b.jar"), Map.of("fabric.mod.json", "{ not json at all [")));
        assertFalse(broken.hasIds());
        assertNotNull(broken.problem());

        Path placeholder = TestJars.jar(tmp.resolve("t.jar"), Map.of("META-INF/mods.toml", "[[mods]]\nmodId=\"${mod_id}\"\n"));
        assertFalse(ModIds.read(placeholder).hasIds(), "an unexpanded placeholder is not an id");

        Path notZip = tmp.resolve("z.jar");
        Files.writeString(notZip, "not a zip");
        ModIds.Result unreadable = ModIds.read(notZip);
        assertFalse(unreadable.hasIds());
        assertTrue(unreadable.problem().contains("cannot read the jar"));
    }
}
