package com.hqn.packshelf;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 配置版本与旧键处理。
 *
 * <p>**不改写文件**：{@code config.yml} 里写了大量注释，{@code saveConfig()} 会把注释全部丢掉。
 * 所以迁移只在内存里清掉废弃段、把非法值拉回默认，并把「你该手动改什么」打成日志。
 *
 * <p>版本历史：
 * <ul>
 *   <li>0（无 {@code config-version}）= 0.1.x，含 {@code bundled} 段（内置数据包，已移除）；</li>
 *   <li>2 = 只有 {@code world} / {@code remote} / {@code update}；</li>
 *   <li>3 = 当前，新增可选的 {@code audit} 段（缺省启用）。</li>
 * </ul>
 */
public final class ConfigMigration {

    /** 当前配置结构版本。 */
    public static final int CURRENT_VERSION = 3;

    private static final Set<String> KNOWN_TOP_LEVEL = Set.of("config-version", "world", "remote", "update", "audit");

    private ConfigMigration() {
    }

    /**
     * @param from   文件里声明的版本（缺失按 0 处理）
     * @param to     本次运行实际使用的版本
     * @param notes  需要打给管理员看的提示，已去重
     */
    public record Result(int from, int to, List<String> notes) {
        public boolean legacy() {
            return from < CURRENT_VERSION;
        }
    }

    public static Result migrate(FileConfiguration cfg) {
        List<String> notes = new ArrayList<>();
        int from = cfg.getInt("config-version", 0);

        // 1) 已废弃的 bundled 段（0.1.x 的内置数据包功能）
        if (cfg.contains("bundled")) {
            cfg.set("bundled", null);
            notes.add("检测到废弃的 bundled 段（内置数据包功能已移除），本次运行已忽略；请手动删除该段，"
                    + "数据包改用 /packshelf pack fetch 安装");
        }

        // 2) 未知顶层键：多半是拼写错误，只提示、不删除（免得掩盖真实配置）
        for (String key : cfg.getKeys(false)) {
            if (!KNOWN_TOP_LEVEL.contains(key)) {
                notes.add("未知配置键 " + key + "（可能是拼写错误），已忽略");
            }
        }

        // 3) 缺版本号
        if (from == 0 && !cfg.contains("config-version")) {
            notes.add("config.yml 没有 config-version，按旧版处理；建议在文件顶部加一行 config-version: "
                    + CURRENT_VERSION);
        }

        // 4) 数值兜底（越界值拉回默认，避免下游出现 0 或负数）
        normalise(cfg, "remote.target-pack-format", 121, notes);
        normalise(cfg, "remote.max-megabytes", 50, notes);
        normalise(cfg, "remote.max-entries", 5000, notes);

        // 5) 文件来自更新的插件版本：不降级版本号，只提示
        if (from > CURRENT_VERSION) {
            notes.add("config-version=" + from + " 高于本插件支持的 " + CURRENT_VERSION
                    + "，可能有本版本不认识的键；请对照 README 检查");
            return new Result(from, from, List.copyOf(notes));
        }

        if (from < CURRENT_VERSION && from != 0) {
            notes.add("配置版本 " + from + " → 按 " + CURRENT_VERSION + " 解释（建议手动更新 config-version）");
        }
        return new Result(from, CURRENT_VERSION, List.copyOf(notes));
    }

    /** 值非法（≤0）时改回默认，返回是否动过。 */
    private static boolean normalise(FileConfiguration cfg, String path, int fallback, List<String> notes) {
        if (!cfg.contains(path)) {
            return false;
        }
        int value = cfg.getInt(path, fallback);
        if (value > 0) {
            return false;
        }
        cfg.set(path, fallback);
        notes.add(path + "=" + value + " 非法，本次运行按 " + fallback + " 处理");
        return true;
    }
}
