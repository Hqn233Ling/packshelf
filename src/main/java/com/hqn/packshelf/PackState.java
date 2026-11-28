package com.hqn.packshelf;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * 一个数据包的安装状态。
 *
 * <p>状态机（「下载」与「启用」是两步，中间可停）：
 * <pre>
 *   PENDING  fetch 完成，只在 cache/ 里，未触碰世界
 *   STAGED   已落到 world/datapacks，等重启（或已 reload）
 *   ENABLED  已确认启用
 *   DISABLED 从世界移除过，cache 保留
 * </pre>
 */
public record PackState(
        String id,
        String kind,
        String source,
        String ref,
        String sha256,
        String status,
        boolean needsRestart,
        List<String> restartReasons,
        String installedAt) {

    public static final String KIND_REMOTE = "remote";

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_STAGED = "staged";
    public static final String STATUS_ENABLED = "enabled";
    public static final String STATUS_DISABLED = "disabled";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static PackState pending(String id, String source, String ref, String sha, boolean needsRestart,
                                    List<String> reasons) {
        return new PackState(id, KIND_REMOTE, source, ref, sha, STATUS_PENDING, needsRestart,
                List.copyOf(reasons), Instant.now().toString());
    }

    public PackState withStatus(String newStatus) {
        return new PackState(id, kind, source, ref, sha256, newStatus, needsRestart, restartReasons,
                Instant.now().toString());
    }

    public static PackState read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), PackState.class);
        } catch (JsonSyntaxException e) {
            throw new IOException("状态文件不是合法 JSON：" + file, e);
        }
    }

    public void write(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, GSON.toJson(this), StandardCharsets.UTF_8);
    }

    /** 给命令输出用的一行摘要。 */
    public String describe() {
        String flag = needsRestart ? "需重启" : "可热载";
        return String.format("%-16s %-8s %-8s %s%s", id, status, flag,
                ref == null || ref.isBlank() ? "-" : ref.substring(0, Math.min(12, ref.length())),
                restartReasons == null || restartReasons.isEmpty() ? "" : "  (" + String.join(",", restartReasons) + ")");
    }
}
