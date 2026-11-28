package com.hqn.packshelf;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.command.TabCompleter;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * {@code /packshelf}：状态、GitHub 抓取与启停。
 *
 * <p>**所有会改动世界的子命令只允许控制台 / RCON 下发**。判断依据是 sender 类型，
 * 而不是权限节点——数据包等价于权限等级 2 的命令执行权，不该存在“玩家点一下”的入口。
 */
public final class PackShelfCommand implements CommandExecutor, TabCompleter {

    private final PackShelfPlugin plugin;

    public PackShelfCommand(PackShelfPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        String head = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);

        // 只读命令允许任何有权限的人；其余一律控制台/RCON
        boolean readOnly = head.equals("status") || head.equals("audit")
                || (head.equals("pack") && args.length > 1 && args[1].equalsIgnoreCase("list"));
        if (!readOnly && !isConsole(sender)) {
            sender.sendMessage(Component.text("[PackShelf] 该命令只能由控制台或 RCON 执行", NamedTextColor.RED));
            plugin.getLogger().warning("拒绝玩家 " + sender.getName() + " 执行 /" + label
                    + " " + String.join(" ", args));
            return true;
        }

        switch (head) {
            case "status" -> status(sender);
            case "audit" -> audit(sender, args);
            case "pack" -> pack(sender, args);
            case "update" -> update(sender, args);
            default -> usage(sender, label);
        }
        return true;
    }

    private static boolean isConsole(CommandSender sender) {
        return sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender;
    }

    /** 审计里的执行者：CONSOLE / RCON / PLAYER:<name>。 */
    private static String actor(CommandSender sender) {
        if (sender instanceof RemoteConsoleCommandSender) {
            return "RCON";
        }
        if (sender instanceof ConsoleCommandSender) {
            return "CONSOLE";
        }
        return "PLAYER:" + sender.getName();
    }

    private void record(CommandSender sender, String action, String id, String ref,
                        String result, String note) {
        AuditLog log = plugin.audit();
        if (log != null) {
            log.record(new AuditLog.Entry(actor(sender), action, id, ref, result, note));
        }
    }

    // ── audit ───────────────────────────────────────────────────────────────

    private void audit(CommandSender sender, String[] args) {
        AuditLog log = plugin.audit();
        if (log == null) {
            warn(sender, "审计日志未启用（config.yml 的 audit.enabled）");
            return;
        }
        int count = 20;
        if (args.length > 1) {
            try {
                count = Math.clamp(Integer.parseInt(args[1]), 1, 200);
            } catch (NumberFormatException e) {
                warn(sender, "条数要是数字：" + args[1]);
                return;
            }
        }
        try {
            List<String> lines = log.tail(count);
            if (lines.isEmpty()) {
                info(sender, "审计日志还是空的（" + log.file() + "）");
                return;
            }
            info(sender, "最近 " + lines.size() + " 条（" + log.file() + "）");
            for (String line : lines) {
                info(sender, line.replace('\t', ' '));
            }
        } catch (IOException e) {
            warn(sender, "读取审计日志失败：" + e.getMessage());
        }
    }

    // ── status ──────────────────────────────────────────────────────────────

    private void status(CommandSender sender) {
        PackInstaller installer = plugin.installer();
        info(sender, "PackShelf " + plugin.getPluginMeta().getVersion()
                + "   存档根：" + installer.worldRoot(plugin.settings().world()));
        List<PackState> all = installer.listStates();
        long pending = all.stream().filter(s -> PackState.STATUS_PENDING.equals(s.status())).count();
        long staged = all.stream().filter(s -> PackState.STATUS_STAGED.equals(s.status())).count();
        info(sender, "已登记数据包 " + all.size() + " 个（pending " + pending + " / staged " + staged + "）");
        if (staged > 0) {
            warn(sender, "有 staged 的包还没通过重启生效——重启前它们的行为不可信");
        }
        List<String> orphans = installer.unregisteredWorldDirs();
        if (!orphans.isEmpty()) {
            warn(sender, "world/datapacks 里有 " + orphans.size() + " 个未登记（或非 enabled）的目录："
                    + String.join(", ", orphans));
        }
        plugin.updater().lastKnown().ifPresent(r ->
                info(sender, "上游 release：" + r.tag() + "  " + r.htmlUrl()));
    }

    // ── pack ────────────────────────────────────────────────────────────────

    private void pack(CommandSender sender, String[] args) {
        String sub = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "list";
        switch (sub) {
            case "list" -> {
                List<PackState> states = plugin.installer().listStates();
                if (states.isEmpty()) {
                    info(sender, "还没有登记任何数据包");
                    return;
                }
                info(sender, "id               状态     热载     世界  引用");
                for (PackState s : states) {
                    String inWorld = plugin.installer().isInWorld(s.id()) ? "是" : "否";
                    info(sender, String.format("%-16s %-8s %-8s %-4s %s",
                            s.id(), s.status(), s.needsRestart() ? "需重启" : "可热载", inWorld,
                            (s.ref() == null || s.ref().isBlank() ? "-" : s.ref().substring(0, Math.min(12, s.ref().length())))
                                    + (s.restartReasons() == null || s.restartReasons().isEmpty() ? ""
                                    : "  (" + String.join(",", s.restartReasons()) + ")")));
                }
            }
            case "fetch" -> fetch(sender, args);
            case "enable" -> enable(sender, args);
            case "disable" -> disable(sender, args);
            case "remove" -> remove(sender, args);
            default -> info(sender, "用法：/packshelf pack <list|fetch|enable|disable|remove>");
        }
    }

    private void fetch(CommandSender sender, String[] args) {
        if (args.length < 3) {
            info(sender, "用法：/packshelf pack fetch <https://github.com/owner/repo> [--path 子目录] [--ref sha] [--as id]");
            return;
        }
        String url = args[2];
        String path = null;
        String ref = null;
        String asId = null;
        for (int i = 3; i < args.length; i++) {
            if (args[i].equalsIgnoreCase("--path") && i + 1 < args.length) {
                path = args[++i];
            } else if (args[i].equalsIgnoreCase("--ref") && i + 1 < args.length) {
                ref = args[++i];
            } else if (args[i].equalsIgnoreCase("--as") && i + 1 < args.length) {
                asId = args[++i];
            }
        }
        GitHubSource.Source source;
        try {
            source = GitHubSource.parse(url);
        } catch (IllegalArgumentException e) {
            warn(sender, e.getMessage());
            return;
        }
        info(sender, "开始抓取 " + source.slug() + (path == null ? "" : "（子目录 " + path + "）") + " …");
        final String fPath = path;
        final String fRef = ref;
        final String fAs = asId;
        plugin.github().fetch(source, fPath, fRef, fAs, plugin.installer(), plugin.settings())
                .thenAccept(prepared -> plugin.runOnMainThread(() -> {
                    info(sender, "抓取完成：id=" + prepared.id()
                            + "  ref=" + prepared.ref().substring(0, 8)
                            + "  文件 hash=" + prepared.sha256().substring(0, 12));
                    if (prepared.needsRestart()) {
                        warn(sender, "该包含 " + String.join("/", prepared.reasons())
                                + "，启用后必须完整重启才能生效");
                    } else {
                        info(sender, "该包可热载（启用后会自动 reload）");
                    }
                    info(sender, "下一步：/packshelf pack enable " + prepared.id()
                            + "（下载与启用是两步，enable 之前不会碰世界）");
                    record(sender, "fetch", prepared.id(), prepared.ref(), "ok",
                            prepared.needsRestart() ? "需重启(" + String.join(",", prepared.reasons()) + ")" : "可热载");
                }))
                .exceptionally(ex -> {
                    String msg = rootMessage(ex);
                    plugin.runOnMainThread(() -> warn(sender, "抓取失败：" + msg));
                    record(sender, "fetch", "-", "-", "fail", msg);
                    plugin.getLogger().warning("抓取失败：" + msg);
                    return null;
                });
    }

    private void enable(CommandSender sender, String[] args) {
        if (args.length < 3) {
            info(sender, "用法：/packshelf pack enable <id>");
            return;
        }
        String id = args[2].toLowerCase(Locale.ROOT);
        PackInstaller installer = plugin.installer();
        PackState state = installer.readState(id);
        if (state == null) {
            warn(sender, "没有这个数据包：" + id + "（先 /packshelf pack list）");
            return;
        }
        Path cache = installer.cacheDir(id);
        if (!Files.isDirectory(cache)) {
            warn(sender, "cache 里没有 " + id + " 的内容，请重新 fetch");
            return;
        }
        try {
            installer.swapIntoWorld(id, cache);
            if (state.needsRestart()) {
                installer.writeState(state.withStatus(PackState.STATUS_STAGED));
                record(sender, "enable", id, state.ref(), "staged",
                        "需重启(" + String.join(",", state.restartReasons()) + ")");
                warn(sender, "已落地到 " + installer.targetDir(id));
                warn(sender, "该包含 " + String.join("/", state.restartReasons())
                        + "，**必须完整重启服务端**；重启前请勿让玩家使用该包的功能");
                return;
            }
            boolean enabled = installer.tryEnableDatapack(id);
            boolean reloaded = installer.reloadServer();
            installer.writeState(state.withStatus(PackState.STATUS_ENABLED));
            info(sender, "已启用 " + id + (enabled ? "" : "（DatapackManager 未确认，已尝试命令）")
                    + (reloaded ? "，并触发 minecraft:reload" : "，但 reload 分发失败"));
            record(sender, "enable", id, state.ref(), "enabled", enabled ? "" : "DatapackManager 未确认");
        } catch (IOException e) {
            record(sender, "enable", id, state.ref(), "fail", e.getMessage());
            warn(sender, "写入 datapacks 或写状态失败：" + e.getMessage());
        }
    }

    /** 停用：移出 datapacks，保留 cache/state，可再次 enable。 */
    private void disable(CommandSender sender, String[] args) {
        if (args.length < 3) {
            info(sender, "用法：/packshelf pack disable <id>");
            return;
        }
        String id = args[2].toLowerCase(Locale.ROOT);
        PackState state = plugin.installer().readState(id);
        if (state == null) {
            warn(sender, "没有这个数据包：" + id + "（先 /packshelf pack list）");
            return;
        }
        try {
            plugin.installer().disableInWorld(id);
            record(sender, "disable", id, state.ref(), "disabled", "");
            info(sender, "已停用 " + id + "：目录已移出 datapacks（备份在插件目录 backup/），cache 与状态保留");
            info(sender, "它仍会出现在 pack list（状态 disabled），需要时可直接 pack enable 恢复");
            warn(sender, "停用同样要重启才彻底生效（记分项/标签不会被自动清理）");
        } catch (IOException e) {
            record(sender, "disable", id, state.ref(), "fail", e.getMessage());
            warn(sender, "停用失败：" + e.getMessage());
        }
    }

    /** 删除：世界目录 + cache + state + 历史备份全部清掉，之后 pack list 里不再出现。 */
    private void remove(CommandSender sender, String[] args) {
        if (args.length < 3) {
            info(sender, "用法：/packshelf pack remove <id>");
            return;
        }
        String id = args[2].toLowerCase(Locale.ROOT);
        try {
            String summary = plugin.installer().purge(id);
            record(sender, "remove", id, "-", "removed", summary);
            info(sender, "已删除 " + id + "：" + summary);
            if (plugin.installer().isInWorld(id)) {
                warn(sender, "注意：世界目录仍在（删除失败？），请检查 " + plugin.installer().targetDir(id));
            } else {
                info(sender, "pack list 里不会再出现该 id；世界目录已不存在");
            }
            warn(sender, "如果它此前在运行中被加载过，仍需重启才能清掉它的记分项/标签残留");
        } catch (IOException e) {
            record(sender, "remove", id, "-", "fail", e.getMessage());
            warn(sender, "删除失败：" + e.getMessage());
        }
    }

    // ── update（插件自身）──────────────────────────────────────────────────

    private void update(CommandSender sender, String[] args) {
        String action = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "check";
        switch (action) {
            case "check" -> {
                info(sender, "正在检查上游 release…");
                plugin.checkForUpdates(result -> result.ifPresentOrElse(r -> {
                    boolean newer = GitHubUpdater.isNewer(r.tag(), plugin.getPluginMeta().getVersion());
                    info(sender, "上游最新：" + r.tag() + (newer ? "（有更新）" : "（与当前一致或更旧）") + "  " + r.htmlUrl());
                }, () -> info(sender, "没有可用的 release（或检查失败，见控制台）")));
            }
            case "apply" -> {
                Path jar = plugin.stagedPluginJar();
                if (jar == null) {
                    info(sender, "没有已下载的插件更新");
                    return;
                }
                boolean swapped = plugin.updater().swapPluginJar(jar, plugin.installer().selfJar());
                if (swapped) {
                    warn(sender, "插件 jar 已替换，重启后生效");
                } else {
                    info(sender, "未替换（运行中通常无法覆盖），新文件：" + jar);
                }
            }
            default -> info(sender, "用法：/packshelf update [check|apply]");
        }
    }

    // ── 输出与补全 ──────────────────────────────────────────────────────────

    private static void info(CommandSender sender, String message) {
        sender.sendMessage(Component.text(message, NamedTextColor.GRAY));
    }

    private static void warn(CommandSender sender, String message) {
        sender.sendMessage(Component.text(message, NamedTextColor.YELLOW));
    }

    private static void usage(CommandSender sender, String label) {
        info(sender, "用法：/" + label + " <status|audit|pack|update>");
        info(sender, "  status                      查看状态");
        info(sender, "  audit [n]                   看最近 n 条操作审计（默认 20）");
        info(sender, "  pack list                   列出已登记的数据包");
        info(sender, "  pack fetch <url> [...]      从 GitHub 抓取（不碰世界）");
        info(sender, "  pack enable <id>            写入 datapacks 并（按需）启用");
        info(sender, "  pack disable <id>           停用（移出 datapacks，保留 cache/state，可再 enable）");
        info(sender, "  pack remove <id>            删除（世界目录 + cache + state + 备份，list 不再出现）");
        info(sender, "  update [check|apply]        插件自身更新");
    }

    private static String rootMessage(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c.getMessage() == null ? c.getClass().getSimpleName() : c.getMessage();
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        List<String> candidates;
        if (args.length == 1) {
            candidates = List.of("status", "audit", "pack", "update");
        } else if (args.length == 2) {
            candidates = switch (args[0].toLowerCase(Locale.ROOT)) {
                case "pack" -> List.of("list", "fetch", "enable", "disable", "remove");
                case "update" -> List.of("check", "apply");
                default -> List.of();
            };
        } else if (args.length == 3 && "pack".equalsIgnoreCase(args[0])
                && ("enable".equalsIgnoreCase(args[1]) || "disable".equalsIgnoreCase(args[1]) || "remove".equalsIgnoreCase(args[1]))) {
            candidates = new ArrayList<>();
            for (PackState s : plugin.installer().listStates()) {
                candidates.add(s.id());
            }
        } else {
            candidates = List.of();
        }
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        return candidates.stream().filter(c -> c.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }

    /** 供测试/诊断：把参数数组拆成「位置参数 + 选项」的形式。 */
    static List<String> positional(String[] args) {
        return Arrays.stream(args).filter(a -> !a.startsWith("--")).toList();
    }
}
