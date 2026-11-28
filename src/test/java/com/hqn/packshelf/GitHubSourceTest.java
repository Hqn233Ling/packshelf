package com.hqn.packshelf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 抓取链路里**不联网、不碰服务端**的那部分：URL 解析、包根定位、解压校验。
 */
class GitHubSourceTest {

    @TempDir
    Path tmp;

    // ── URL 解析 ────────────────────────────────────────────────────────────

    @Test
    void parseAcceptsRepoRoot() {
        GitHubSource.Source s = GitHubSource.parse("https://github.com/Hqn233Ling/hardtrauma");
        assertEquals("Hqn233Ling", s.owner());
        assertEquals("hardtrauma", s.repo());
        assertEquals("Hqn233Ling/hardtrauma", s.slug());
    }

    @Test
    void parseAcceptsTrailingSlash() {
        assertEquals("a/b", GitHubSource.parse("https://github.com/a/b/").slug());
    }

    @Test
    void parseRejectsEverythingElse() {
        String[] bad = {
                "",
                "not-a-url",
                "github.com/a/b",                        // 没有协议
                "http://github.com/a/b",                 // 非 https
                "https://gitlab.com/a/b",                // 非 github
                "https://github.com/a/b/tree/main",      // 子路径
                "https://github.com/a",                  // 缺 repo
                "https://github.com/a/b/c",
                "https://raw.githubusercontent.com/a/b/main/pack.mcmeta",
                "https://gist.github.com/a/b",
                "https://github.com/a/b.git",            // 不接受 .git 后缀的裸 URL 形式之争，这里按“多出的 .git 视为 repo 名一部分”之外的情形
        };
        for (String url : bad) {
            // 只断言它会抛异常或解析结果不是我们要的形状；.git 那条允许通过但 repo 名带后缀
            if (url.endsWith(".git")) {
                assertEquals("b", GitHubSource.parse(url).repo(), "解析时会去掉 .git 后缀");
                continue;
            }
            assertThrows(IllegalArgumentException.class, () -> GitHubSource.parse(url), url);
        }
    }

    @Test
    void parseRejectsOwnerStartingWithDash() {
        assertThrows(IllegalArgumentException.class,
                () -> GitHubSource.parse("https://github.com/-bad/repo"));
    }

    // ── id 规范化 ───────────────────────────────────────────────────────────

    @Test
    void sanitizeIdNormalises() {
        assertEquals("my-pack", GitHubSource.sanitizeId("My Pack!"));
        assertEquals("a-b", GitHubSource.sanitizeId("a---b"));
        assertEquals("pack", GitHubSource.sanitizeId("!!!"));
        assertEquals("pack", GitHubSource.sanitizeId(""));
        assertEquals("a_b-c", GitHubSource.sanitizeId("A_B-C"));
    }

    // ── zip 顶层剥离 ────────────────────────────────────────────────────────

    @Test
    void stripTopLevelRemovesRepoFolder() {
        assertEquals("data/x.json", GitHubSource.stripTopLevel("repo-abc123/data/x.json"));
        assertEquals("", GitHubSource.stripTopLevel("no-slash"));
        assertEquals("", GitHubSource.stripTopLevel("top/"));
    }

    // ── 包根定位 ────────────────────────────────────────────────────────────

    @Test
    void locatePackRootAtRepoRoot() throws IOException {
        Files.writeString(tmp.resolve("pack.mcmeta"), "{}");
        assertEquals(tmp, GitHubSource.locatePackRoot(tmp, null));
    }

    @Test
    void locatePackRootNestedWithinDepth() throws IOException {
        Path nested = Files.createDirectories(tmp.resolve("a/b/c"));
        Files.writeString(nested.resolve("pack.mcmeta"), "{}");
        assertEquals(nested, GitHubSource.locatePackRoot(tmp, null));
    }

    @Test
    void locatePackRootTooDeepIsNotFound() throws IOException {
        Path deep = Files.createDirectories(tmp.resolve("a/b/c/d"));
        Files.writeString(deep.resolve("pack.mcmeta"), "{}");
        IOException e = assertThrows(IOException.class, () -> GitHubSource.locatePackRoot(tmp, null));
        assertTrue(e.getMessage().contains("找不到 pack.mcmeta"), e.getMessage());
    }

    @Test
    void locatePackRootRejectsAmbiguousRepo() throws IOException {
        Files.writeString(Files.createDirectories(tmp.resolve("one")).resolve("pack.mcmeta"), "{}");
        Files.writeString(Files.createDirectories(tmp.resolve("two")).resolve("pack.mcmeta"), "{}");
        IOException e = assertThrows(IOException.class, () -> GitHubSource.locatePackRoot(tmp, null));
        assertTrue(e.getMessage().contains("--path"), e.getMessage());
        assertTrue(e.getMessage().contains("one"), e.getMessage());
        assertTrue(e.getMessage().contains("two"), e.getMessage());
    }

    @Test
    void locatePackRootHonoursSubPath() throws IOException {
        Path want = Files.createDirectories(tmp.resolve("packs/a"));
        Files.writeString(want.resolve("pack.mcmeta"), "{}");
        Files.writeString(Files.createDirectories(tmp.resolve("packs/b")).resolve("pack.mcmeta"), "{}");
        assertEquals(want, GitHubSource.locatePackRoot(tmp, "packs/a"));
    }

    @Test
    void locatePackRootRejectsBadSubPath() throws IOException {
        Files.writeString(tmp.resolve("pack.mcmeta"), "{}");
        assertThrows(IOException.class, () -> GitHubSource.locatePackRoot(tmp, ".."));
        assertThrows(IOException.class, () -> GitHubSource.locatePackRoot(tmp, "nope"));
    }

    // ── 解压 ────────────────────────────────────────────────────────────────

    private Path zip(String... entriesInOrder) throws IOException {
        Path zip = tmp.resolve("in.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (int i = 0; i < entriesInOrder.length; i++) {
                String name = entriesInOrder[i];
                String body = name.endsWith("/") ? "" : "entry-" + i;
                if (body.isEmpty()) {
                    continue;
                }
                zos.putNextEntry(new ZipEntry(name));
                zos.write(body.getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return zip;
    }

    private static PluginConfig.Remote limits(int maxEntries, long maxMegabytes) {
        return new PluginConfig.Remote(121, maxMegabytes, maxEntries, List.of("dialog"), "");
    }

    @Test
    void extractZipStripsRepoPrefix() throws IOException {
        Path zip = zip("repo-sha/pack.mcmeta", "repo-sha/data/minecraft/function/x.mcfunction");
        Path dest = Files.createDirectories(tmp.resolve("out"));
        int n = GitHubSource.extractZip(tmp, zip, dest, limits(100, 10));
        assertEquals(2, n);
        assertTrue(Files.isRegularFile(dest.resolve("pack.mcmeta")));
        assertTrue(Files.isRegularFile(dest.resolve("data/minecraft/function/x.mcfunction")));
        assertFalse(Files.exists(dest.resolve("repo-sha")));
    }

    @Test
    void extractZipRejectsZipSlip() throws IOException {
        Path zip = zip("repo-sha/../../evil.txt");
        Path dest = Files.createDirectories(tmp.resolve("out"));
        IOException e = assertThrows(IOException.class,
                () -> GitHubSource.extractZip(tmp, zip, dest, limits(100, 10)));
        assertTrue(e.getMessage().contains("越界"), e.getMessage());
    }

    @Test
    void extractZipEnforcesEntryCap() throws IOException {
        Path zip = zip("r/a", "r/b", "r/c");
        Path dest = Files.createDirectories(tmp.resolve("out"));
        IOException e = assertThrows(IOException.class,
                () -> GitHubSource.extractZip(tmp, zip, dest, limits(2, 10)));
        assertTrue(e.getMessage().contains("条目数"), e.getMessage());
    }

    @Test
    void extractZipEnforcesSizeCap() throws IOException {
        Path zip = tmp.resolve("big.zip");
        byte[] big = new byte[2 * 1024 * 1024];   // 2 MB > maxMegabytes 下限 1 MB
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            zos.putNextEntry(new ZipEntry("r/big.bin"));
            zos.write(big);
            zos.closeEntry();
        }
        Path dest = Files.createDirectories(tmp.resolve("out"));
        IOException e = assertThrows(IOException.class,
                () -> GitHubSource.extractZip(tmp, zip, dest, limits(100, 1)));
        assertTrue(e.getMessage().contains("体积上限"), e.getMessage());
    }
}
