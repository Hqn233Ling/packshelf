package com.hqn.packshelf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 审计日志：行格式、字段清洗、轮转、读取。 */
class AuditLogTest {

    @TempDir
    Path tmp;

    private static AuditLog.Entry entry() {
        return new AuditLog.Entry("CONSOLE", "fetch", "ht-test", "4980fb1f2c", "ok", "需重启(dialog)");
    }

    @Test
    void formatIsTabSeparatedSingleLine() {
        String line = AuditLog.format(Instant.parse("2026-11-28T17:40:12Z"), entry());

        String[] parts = line.lines().findFirst().orElseThrow().split("\t", -1);
        assertEquals(7, parts.length, line);
        assertEquals("2026-11-28T17:40:12Z", parts[0]);
        assertEquals("CONSOLE", parts[1]);
        assertEquals("fetch", parts[2]);
        assertEquals("ht-test", parts[3]);
        assertEquals("4980fb1f2c", parts[4]);
        assertEquals("ok", parts[5]);
        assertEquals("需重启(dialog)", parts[6]);
        assertTrue(line.endsWith("\n") || line.endsWith("\r\n"));
    }

    @Test
    void fieldsCannotBreakTheLine() {
        AuditLog.Entry nasty = new AuditLog.Entry("PLAYER:a\tb", "fetch\nrm -rf", "id", "ref", "ok",
                "note\twith\ttabs\r\nand newline");
        String line = AuditLog.format(Instant.EPOCH, nasty);

        assertEquals(1, line.lines().count(), line);
        assertEquals(7, line.lines().findFirst().orElseThrow().split("\t", -1).length, line);
        assertFalse(line.contains("\nrm"), line);
    }

    @Test
    void nullFieldsBecomeEmpty() {
        AuditLog.Entry e = new AuditLog.Entry(null, null, null, null, null, null);
        String line = AuditLog.format(Instant.EPOCH, e);
        String body = line.lines().findFirst().orElseThrow();
        assertEquals(7, body.split("\t", -1).length, body);
        assertTrue(body.endsWith("\t\t"), body);
    }

    @Test
    void appendWritesLinesInOrder() throws IOException {
        AuditLog log = new AuditLog(tmp.resolve("data/audit.log"), 1024 * 1024);
        try {
            log.append(new AuditLog.Entry("CONSOLE", "fetch", "a", "r1", "ok", ""));
            log.append(new AuditLog.Entry("RCON", "enable", "a", "r1", "staged", "dialog"));
        } finally {
            log.close();
        }
        List<String> lines = Files.readAllLines(tmp.resolve("data/audit.log"), StandardCharsets.UTF_8);
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).contains("\tfetch\t"), lines.get(0));
        assertTrue(lines.get(1).contains("\tenable\t"), lines.get(1));
    }

    @Test
    void rotatesWhenOverLimit() throws IOException {
        Path file = tmp.resolve("audit.log");
        AuditLog log = new AuditLog(file, 64 * 1024);
        // 先写到刚好超过下限（构造函数把上限抬到 64 KB）→ 用 64 KB 内的多条记录撑满
        String filler = "x".repeat(1000);
        int guard = 0;
        while (!Files.isRegularFile(file) || Files.size(file) < 64 * 1024) {
            log.append(new AuditLog.Entry("CONSOLE", "fetch", "id-" + guard, "r", "ok", filler));
            if (++guard > 200) {
                break;
            }
        }
        log.append(new AuditLog.Entry("CONSOLE", "fetch", "after-rotate", "r", "ok", ""));
        log.close();

        assertTrue(Files.isRegularFile(file.resolveSibling("audit.log.1")), "超过上限应轮转");
        assertTrue(Files.size(file) < 64 * 1024, "轮转后当前文件应重新从小开始");
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertTrue(lines.get(lines.size() - 1).contains("after-rotate"), lines.get(lines.size() - 1));
    }

    @Test
    void tailReturnsLastEntries() throws IOException {
        AuditLog log = new AuditLog(tmp.resolve("audit.log"), 1024 * 1024);
        for (int i = 0; i < 5; i++) {
            log.append(new AuditLog.Entry("CONSOLE", "fetch", "id" + i, "r", "ok", ""));
        }
        log.close();

        List<String> tail = log.tail(2);
        assertEquals(2, tail.size());
        assertTrue(tail.get(0).contains("id3"), tail.toString());
        assertTrue(tail.get(1).contains("id4"), tail.toString());
    }

    @Test
    void tailOnMissingFileIsEmpty() throws IOException {
        AuditLog log = new AuditLog(tmp.resolve("nope.log"), 1024 * 1024);
        try {
            assertEquals(List.of(), log.tail(10));
        } finally {
            log.close();
        }
    }

    @Test
    void asyncRecordEventuallyLands() throws Exception {
        AuditLog log = new AuditLog(tmp.resolve("audit.log"), 1024 * 1024);
        try {
            log.record(new AuditLog.Entry("RCON", "remove", "hq", "r", "removed", "缓存与状态已删"));
            for (int i = 0; i < 50 && log.tail(1).isEmpty(); i++) {
                Thread.sleep(20);
            }
            assertEquals(1, log.tail(1).size(), "异步写入应在合理时间内落盘");
        } finally {
            log.close();
        }
    }
}
