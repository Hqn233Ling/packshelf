package com.hqn.packshelf;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.IOException;
import java.nio.file.Files;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * PackShelf 入口。
 *
 * <p>不内置任何数据包：包来自 GitHub 抓取（{@code pack fetch}），
 * 再由人工第二步写入世界并启用（{@code pack enable}）。
 *
 * <p>启用策略受注册表限制：含 {@code dialog}/{@code enchantment} 等目录的包在
 * {@code /reload} 后不生效，只能完整重启——这一判定由 {@link PackInstaller#detectRestart} 给出。
 */
public final class PackShelfPlugin extends JavaPlugin {

    private PluginConfig settings;
    private PackInstaller installer;
    private GitHubSource github;
    private GitHubUpdater updater;
    private AuditLog audit;
    private BukkitTask autoCheckTask;
    private final AtomicReference<Path> stagedPluginJar = new AtomicReference<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        ConfigMigration.Result migration = ConfigMigration.migrate(getConfig());
        for (String note : migration.notes()) {
            getLogger().warning("[配置] " + note);
        }
        settings = PluginConfig.load(getConfig());
        installer = new PackInstaller(this, settings);
        if (settings.audit().enabled()) {
            audit = new AuditLog(installer.auditFile(), settings.audit().maxMegabytes() * 1024L * 1024L);
            audit.record(new AuditLog.Entry("PLUGIN", "start", "-", getPluginMeta().getVersion(),
                    "ok", "审计已启用"));
            getLogger().info("审计日志：" + installer.auditFile());
        } else {
            getLogger().info("审计日志已关闭（audit.enabled=false）");
        }
        github = new GitHubSource(this);
        updater = new GitHubUpdater(this);

        PluginCommand command = getCommand("packshelf");
        if (command == null) {
            getLogger().warning("plugin.yml 里没有 packshelf 命令");
        } else {
            PackShelfCommand executor = new PackShelfCommand(this);
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }

        scanStagedPluginJar();
        scheduleUpdateChecks();
    }

    @Override
    public void onDisable() {
        if (audit != null) {
            audit.record(new AuditLog.Entry("PLUGIN", "stop", "-", "-", "ok", ""));
            audit.close();
            audit = null;
        }
        if (autoCheckTask != null) {
            autoCheckTask.cancel();
            autoCheckTask = null;
        }
        Path jar = stagedPluginJar.get();
        if (jar != null && settings != null && settings.update().mode() == PluginConfig.Update.Mode.SWAP) {
            updater.swapPluginJar(jar, installer.selfJar());
        }
    }

    // ── 对外 ────────────────────────────────────────────────────────────────

    public PluginConfig settings() {
        return settings;
    }

    public AuditLog audit() {
        return audit;
    }

    public PackInstaller installer() {
        return installer;
    }

    public GitHubSource github() {
        return github;
    }

    public GitHubUpdater updater() {
        return updater;
    }

    public Path stagedPluginJar() {
        return stagedPluginJar.get();
    }

    public void runOnMainThread(Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else {
            getServer().getScheduler().runTask(this, task);
        }
    }

    // ── 插件自身更新 ────────────────────────────────────────────────────────

    private void scheduleUpdateChecks() {
        PluginConfig.Update cfg = settings.update();
        if (!cfg.enabled()) {
            getLogger().info("插件更新检查已关闭（update.enabled=false）");
            return;
        }
        long firstDelay = cfg.firstCheckSeconds() * 20L;
        Runnable check = () -> checkForUpdates(null);
        if (cfg.intervalMinutes() <= 0) {
            autoCheckTask = Bukkit.getScheduler().runTaskLaterAsynchronously(this, check, firstDelay);
        } else {
            autoCheckTask = Bukkit.getScheduler().runTaskTimerAsynchronously(this, check,
                    firstDelay, cfg.intervalMinutes() * 60L * 20L);
        }
    }

    public void checkForUpdates(Consumer<Optional<GitHubUpdater.Release>> callback) {
        updater.fetchLatest(settings.update()).thenAccept(result -> runOnMainThread(() -> {
            result.ifPresent(this::handleRelease);
            if (callback != null) {
                callback.accept(result);
            }
        }));
    }

    private void handleRelease(GitHubUpdater.Release release) {
        String current = getPluginMeta().getVersion();
        if (!GitHubUpdater.isNewer(release.tag(), current)) {
            getLogger().info("已是最新版本（当前 " + current + "，上游 " + release.tag() + "）");
            return;
        }
        getLogger().info("发现新版本 " + release.tag() + "（当前 " + current + "）：" + release.htmlUrl());
        broadcastToAdmins(Component.text("[PackShelf] 发现新版本 " + release.tag()
                + "（当前 " + current + "）：" + release.htmlUrl(), NamedTextColor.YELLOW));

        if (settings.update().mode() == PluginConfig.Update.Mode.NOTIFY) {
            return;
        }
        release.findPluginAsset().ifPresent(asset -> {
            Path dest = installer.updateDir().resolve(asset.name());
            getLogger().info("下载 " + asset.name() + " → " + dest);
            updater.download(asset, dest).thenAccept(path -> runOnMainThread(() -> {
                if (path == null) {
                    return;
                }
                stagedPluginJar.set(path);
                getLogger().info("新版本已下载：" + path
                        + (settings.update().mode() == PluginConfig.Update.Mode.SWAP
                        ? "（停服时尝试替换 jar）" : "（/packshelf update apply 或手工替换）"));
            }));
        });
    }

    private void scanStagedPluginJar() {
        Path dir = installer.updateDir();
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar"))
                    .findFirst()
                    .ifPresent(stagedPluginJar::set);
        } catch (IOException e) {
            getLogger().warning("扫描 update/ 失败：" + e.getMessage());
        }
    }

    private void broadcastToAdmins(Component message) {
        Bukkit.getOnlinePlayers().stream()
                .filter(p -> p.hasPermission("packshelf.admin"))
                .forEach(p -> p.sendMessage(message));
    }
}
