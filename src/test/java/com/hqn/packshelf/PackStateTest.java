package com.hqn.packshelf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 状态文件的构造、状态迁移与 JSON 往返。 */
class PackStateTest {

    @TempDir
    Path tmp;

    @Test
    void pendingSetsRemoteDefaults() {
        PackState s = PackState.pending("ht", "Hqn233Ling/hardtrauma", "abc123", "deadbeef", true,
                List.of("dialog"));
        assertEquals("ht", s.id());
        assertEquals(PackState.KIND_REMOTE, s.kind());
        assertEquals(PackState.STATUS_PENDING, s.status());
        assertTrue(s.needsRestart());
        assertEquals(List.of("dialog"), s.restartReasons());
        assertFalse(s.installedAt().isBlank(), "installedAt 应自动填充");
    }

    @Test
    void pendingCopiesReasonsSoCallerCannotMutate() {
        List<String> mutable = new java.util.ArrayList<>(List.of("dialog"));
        PackState s = PackState.pending("id", "o/r", "ref", "sha", true, mutable);
        mutable.add("enchantment");
        assertEquals(List.of("dialog"), s.restartReasons());
    }

    @Test
    void withStatusOnlyChangesStatus() {
        PackState s = PackState.pending("id", "o/r", "ref", "sha", false, List.of());
        PackState staged = s.withStatus(PackState.STATUS_STAGED);
        assertEquals(PackState.STATUS_STAGED, staged.status());
        assertEquals(s.id(), staged.id());
        assertEquals(s.ref(), staged.ref());
        assertEquals(s.sha256(), staged.sha256());
        assertEquals(s.needsRestart(), staged.needsRestart());
    }

    @Test
    void writeThenReadRoundTrips() throws IOException {
        Path file = tmp.resolve("state/id.json");
        PackState original = PackState.pending("id", "owner/repo", "0123456789abcdef", "sha256", true,
                List.of("dialog", "enchantment"));
        original.write(file);

        PackState read = PackState.read(file);
        assertEquals(original, read);
    }

    @Test
    void writeCreatesParentDirectories() throws IOException {
        Path file = tmp.resolve("a/b/c/id.json");
        PackState.pending("id", "o/r", "r", "s", false, List.of()).write(file);
        assertTrue(Files.isRegularFile(file));
    }

    @Test
    void readReturnsNullForMissingFile() throws IOException {
        assertNull(PackState.read(tmp.resolve("nope.json")));
    }

    @Test
    void readRejectsBrokenJson() throws IOException {
        Path file = tmp.resolve("bad.json");
        Files.writeString(file, "{ not json");
        assertThrows(IOException.class, () -> PackState.read(file));
    }

    @Test
    void describeIsSingleLineSummary() {
        PackState s = PackState.pending("hardtrauma", "o/r", "0123456789abcdef", "sha", true,
                List.of("dialog"));
        String text = s.describe();
        assertTrue(text.contains("hardtrauma"), text);
        assertTrue(text.contains(PackState.STATUS_PENDING), text);
        assertTrue(text.contains("需重启"), text);
        assertTrue(text.contains("dialog"), text);
        assertNotEquals(-1, text.indexOf("0123456789ab"), "ref 应截断到 12 字符：" + text);
    }
}
