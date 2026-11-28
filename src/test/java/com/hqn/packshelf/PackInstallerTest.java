package com.hqn.packshelf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 落盘与校验里的纯逻辑：格式范围、白名单、内容哈希、存档根、注册表扫描。 */
class PackInstallerTest {

    @TempDir
    Path tmp;

    private Path pack(String metaJson) throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("pack-" + Math.abs(metaJson.hashCode())));
        Files.writeString(dir.resolve("pack.mcmeta"), metaJson, StandardCharsets.UTF_8);
        return dir;
    }

    // ── 格式范围 ────────────────────────────────────────────────────────────

    @Test
    void validateRejectsMissingMeta() {
        assertEquals("没有 pack.mcmeta", PackInstaller.validatePackMeta(tmp, 121));
    }

    @Test
    void validateAcceptsExactPackFormat() throws IOException {
        assertNull(PackInstaller.validatePackMeta(pack("{\"pack\":{\"pack_format\":121}}"), 121));
    }

    @Test
    void validateRejectsOtherPackFormat() throws IOException {
        String why = PackInstaller.validatePackMeta(pack("{\"pack\":{\"pack_format\":107}}"), 121);
        assertNotNull(why);
        assertTrue(why.contains("107"), why);
        assertTrue(why.contains("121"), why);
    }

    @Test
    void validateAcceptsArrayMinFormat() throws IOException {
        assertNull(PackInstaller.validatePackMeta(
                pack("{\"pack\":{\"min_format\":[121,0],\"max_format\":121}}"), 121));
    }

    @Test
    void validateRespectsDeclaredRange() throws IOException {
        Path inRange = pack("{\"pack\":{\"min_format\":100,\"max_format\":130}}");
        assertNull(PackInstaller.validatePackMeta(inRange, 121));
        Path outOfRange = pack("{\"pack\":{\"min_format\":130,\"max_format\":140}}");
        assertNotNull(PackInstaller.validatePackMeta(outOfRange, 121));
    }

    @Test
    void validateHandlesOpenEndedBounds() throws IOException {
        assertNull(PackInstaller.validatePackMeta(pack("{\"pack\":{\"min_format\":100}}"), 121));
        assertNull(PackInstaller.validatePackMeta(pack("{\"pack\":{\"max_format\":200}}"), 121));
        assertNotNull(PackInstaller.validatePackMeta(pack("{\"pack\":{\"min_format\":130}}"), 121));
    }

    @Test
    void validateRejectsMetaWithoutAnyFormat() throws IOException {
        String why = PackInstaller.validatePackMeta(pack("{\"pack\":{}}"), 121);
        assertNotNull(why);
        assertTrue(why.contains("pack_format"), why);
    }

    @Test
    void validateRejectsMetaWithoutPackObject() throws IOException {
        String why = PackInstaller.validatePackMeta(pack("{}"), 121);
        assertNotNull(why);
        assertTrue(why.contains("pack"), why);
    }

    @Test
    void validateRejectsBrokenJson() throws IOException {
        String why = PackInstaller.validatePackMeta(pack("{ not json"), 121);
        assertNotNull(why);
        assertTrue(why.contains("解析失败"), why);
    }

    // ── 白名单 ──────────────────────────────────────────────────────────────

    @Test
    void isPackFileAllowsOnlyMetaAndData() {
        assertTrue(PackInstaller.isPackFile("pack.mcmeta"));
        assertTrue(PackInstaller.isPackFile("data/minecraft/function/x.mcfunction"));
        assertTrue(PackInstaller.isPackFile("data\\minecraft\\tags\\a.json"));
        assertFalse(PackInstaller.isPackFile("data"));
        assertFalse(PackInstaller.isPackFile("datax/y.json"));
        assertFalse(PackInstaller.isPackFile("pack.mcmeta.bak"));
        assertFalse(PackInstaller.isPackFile("doc/readme.md"));
        assertFalse(PackInstaller.isPackFile(".github/workflows/build.yml"));
        assertFalse(PackInstaller.isPackFile("plugin/src/Main.java"));
    }

    // ── 内容哈希 ────────────────────────────────────────────────────────────

    @Test
    void hashTreeIsContentAddressed() throws IOException {
        Path a = Files.createDirectories(tmp.resolve("a"));
        Files.writeString(a.resolve("pack.mcmeta"), "{}");
        Files.createDirectories(a.resolve("data/x"));
        Files.writeString(a.resolve("data/x/f.mcfunction"), "say hi");

        Path b = Files.createDirectories(tmp.resolve("b"));
        Files.createDirectories(b.resolve("data/x"));
        Files.writeString(b.resolve("data/x/f.mcfunction"), "say hi");
        Files.writeString(b.resolve("pack.mcmeta"), "{}");

        assertEquals(PackInstaller.hashTree(a), PackInstaller.hashTree(b));

        Files.writeString(b.resolve("data/x/f.mcfunction"), "say bye");
        assertNotEquals(PackInstaller.hashTree(a), PackInstaller.hashTree(b));
    }

    @Test
    void hashTreeChangesWhenFileMoves() throws IOException {
        Path a = Files.createDirectories(tmp.resolve("a"));
        Files.writeString(a.resolve("pack.mcmeta"), "{}");
        Path data = Files.createDirectories(a.resolve("data"));
        Files.writeString(data.resolve("x.mcfunction"), "say hi");
        String before = PackInstaller.hashTree(a);
        Files.move(data.resolve("x.mcfunction"), data.resolve("y.mcfunction"));
        assertNotEquals(before, PackInstaller.hashTree(a));
    }

    // ── 存档根 ──────────────────────────────────────────────────────────────

    @Test
    void findLevelRootWalksUp() throws IOException {
        Path level = Files.createDirectories(tmp.resolve("world"));
        Files.writeString(level.resolve("level.dat"), "x");
        Path deep = Files.createDirectories(level.resolve("dimensions/minecraft/overworld"));
        assertEquals(level, PackInstaller.findLevelRoot(deep));
    }

    @Test
    void findLevelRootFallsBackToStart() throws IOException {
        Path orphan = Files.createDirectories(tmp.resolve("no-level"));
        assertEquals(orphan, PackInstaller.findLevelRoot(orphan));
    }

    // ── 需重启判定 ──────────────────────────────────────────────────────────

    @Test
    void scanRegistriesFindsRestartRequiredRegistries() throws IOException {
        Path pack = Files.createDirectories(tmp.resolve("p"));
        Files.createDirectories(pack.resolve("data/ns/dialog"));
        Files.createDirectories(pack.resolve("data/ns2/enchantment"));
        Files.createDirectories(pack.resolve("data/ns/function"));

        PackInstaller.RestartCheck check =
                PackInstaller.scanRegistries(pack, List.of("dialog", "enchantment"));
        assertTrue(check.needed());
        assertEquals(List.of("dialog", "enchantment"), check.reasons());
    }

    @Test
    void scanRegistriesIgnoresHotLoadablePacks() throws IOException {
        Path pack = Files.createDirectories(tmp.resolve("p"));
        Files.createDirectories(pack.resolve("data/ns/function"));
        Files.createDirectories(pack.resolve("data/ns/loot_table"));

        PackInstaller.RestartCheck check =
                PackInstaller.scanRegistries(pack, List.of("dialog", "enchantment"));
        assertFalse(check.needed());
        assertTrue(check.reasons().isEmpty());
    }

    @Test
    void scanRegistriesHandlesPackWithoutDataDir() throws IOException {
        Path pack = Files.createDirectories(tmp.resolve("p"));
        PackInstaller.RestartCheck check = PackInstaller.scanRegistries(pack, List.of("dialog"));
        assertFalse(check.needed());
    }

    @Test
    void scanRegistriesDeduplicatesAcrossNamespaces() throws IOException {
        Path pack = Files.createDirectories(tmp.resolve("p"));
        Files.createDirectories(pack.resolve("data/one/dialog"));
        Files.createDirectories(pack.resolve("data/two/dialog"));
        PackInstaller.RestartCheck check = PackInstaller.scanRegistries(pack, List.of("dialog"));
        assertEquals(List.of("dialog"), check.reasons());
    }
}
