package com.hqn.packshelf;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.List;
import java.util.Locale;

/**
 * 配置快照（启动时读一次）。
 *
 * <p>只有三块：「存档位置」「抓取策略」「自身更新」。
 */
public record PluginConfig(String world, Remote remote, Update update, Audit audit) {

    /** 第三方数据包抓取策略。 */
    public record Remote(
            int targetPackFormat,
            long maxMegabytes,
            int maxEntries,
            List<String> restartRegistries,
            String token) {

        public long maxBytes() {
            return Math.max(1L, maxMegabytes) * 1024L * 1024L;
        }
    }

    /** 审计日志：谁在什么时候装了/停用/删除了哪个包。 */
    public record Audit(boolean enabled, long maxMegabytes) {
    }

    /** 插件自身更新。 */
    public record Update(
            boolean enabled,
            String owner,
            String repo,
            int firstCheckSeconds,
            long intervalMinutes,
            Mode mode,
            String token) {

        public enum Mode {
            NOTIFY, DOWNLOAD, SWAP;

            static Mode parse(String raw) {
                if (raw == null) {
                    return DOWNLOAD;
                }
                return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                    case "notify" -> NOTIFY;
                    case "swap", "download-and-swap" -> SWAP;
                    default -> DOWNLOAD;
                };
            }
        }
    }

    public static PluginConfig load(FileConfiguration c) {
        List<String> registries = c.getStringList("remote.restart-registries");
        if (registries.isEmpty()) {
            registries = List.of("dialog", "enchantment", "worldgen", "dimension", "dimension_type");
        }
        return new PluginConfig(
                c.getString("world", "auto"),
                new Remote(
                        c.getInt("remote.target-pack-format", 121),
                        Math.max(1L, c.getLong("remote.max-megabytes", 50L)),
                        Math.max(100, c.getInt("remote.max-entries", 5000)),
                        List.copyOf(registries),
                        c.getString("remote.token", "")),
                new Update(
                        c.getBoolean("update.enabled", true),
                        c.getString("update.owner", "Hqn233Ling"),
                        c.getString("update.repo", "packshelf"),
                        Math.max(5, c.getInt("update.first-check-seconds", 30)),
                        Math.max(0L, c.getLong("update.interval-minutes", 360L)),
                        Update.Mode.parse(c.getString("update.mode", "download")),
                        c.getString("update.token", "")),
                new Audit(
                        c.getBoolean("audit.enabled", true),
                        Math.max(1L, c.getLong("audit.max-megabytes", 2L))));
    }
}
