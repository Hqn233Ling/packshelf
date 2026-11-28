package com.hqn.packshelf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 追加式审计日志：谁、什么时候、对哪个包、做了什么、结果如何。
 *
 * <p>数据包等价于权限等级 2 的命令执行权，所以「包是被谁装的、装在哪个 ref」比拦截更实用。
 * 格式是 <b>制表符分隔</b>的单行，方便 {@code Select-String} / {@code grep} 直接筛：
 *
 * <pre>2026-11-28T17:40:12.345Z	CONSOLE	fetch	ht-test	4980fb1f...	ok	需重启(dialog)</pre>
 *
 * <p>写入在**单独线程**里做（不占主线程），超过上限时轮转成 {@code audit.log.1}，只保留一份。
 * 审计写失败不影响业务：异常被吞掉。
 */
public final class AuditLog implements AutoCloseable {

    /** 一条记录；字段里的制表符/换行会被清洗，避免破坏行结构。 */
    public record Entry(String actor, String action, String id, String ref, String result, String note) {

        public Entry {
            actor = clean(actor);
            action = clean(action);
            id = clean(id);
            ref = clean(ref);
            result = clean(result);
            note = clean(note);
        }
    }

    static final String SEP = "\t";

    private final Path file;
    private final long maxBytes;
    private final ExecutorService writer;

    public AuditLog(Path file, long maxBytes) {
        this.file = file;
        this.maxBytes = Math.max(64L * 1024L, maxBytes);
        this.writer = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "PackShelf-Audit");
            thread.setDaemon(true);
            return thread;
        });
    }

    public Path file() {
        return file;
    }

    /** 异步追加一条。 */
    public void record(Entry entry) {
        if (entry == null) {
            return;
        }
        writer.submit(() -> {
            try {
                append(entry);
            } catch (IOException ignored) {
                // 审计失败不能影响安装流程
            }
        });
    }

    /** 同步追加，供测试与关服前使用。 */
    void append(Entry entry) throws IOException {
        rotateIfNeeded();
        Files.createDirectories(file.getParent());
        Files.writeString(file, format(Instant.now(), entry), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
    }

    /** 读最近 {@code count} 行（新→旧顺序保持文件原顺序）。 */
    public List<String> tail(int count) throws IOException {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<String> all = Files.readAllLines(file, StandardCharsets.UTF_8);
        int from = Math.max(0, all.size() - Math.max(1, count));
        return List.copyOf(all.subList(from, all.size()));
    }

    static String format(Instant at, Entry entry) {
        return at + SEP + entry.actor() + SEP + entry.action() + SEP + entry.id()
                + SEP + entry.ref() + SEP + entry.result() + SEP + entry.note() + System.lineSeparator();
    }

    private void rotateIfNeeded() throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) < maxBytes) {
            return;
        }
        Path old = file.resolveSibling(file.getFileName() + ".1");
        Files.deleteIfExists(old);
        Files.move(file, old, StandardCopyOption.REPLACE_EXISTING);
    }

    static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim();
    }

    @Override
    public void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(2, TimeUnit.SECONDS)) {
                writer.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writer.shutdownNow();
        }
    }
}
