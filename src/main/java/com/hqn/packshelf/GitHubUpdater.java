package com.hqn.packshelf;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 插件自身更新（GitHub Releases）。
 *
 * <p>与数据包抓取不同：这里只关心本插件的 jar。数据包的安装/更新走
 * {@link GitHubSource} + {@link PackInstaller} 的两步流程。
 */
public final class GitHubUpdater {

    private static final String API = "https://api.github.com/repos/%s/%s/releases/latest";

    private final JavaPlugin plugin;
    private final HttpClient http;
    private final AtomicReference<Release> lastKnown = new AtomicReference<>();

    public GitHubUpdater(JavaPlugin plugin) {
        this.plugin = plugin;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public record Asset(String name, String url, long size) {
    }

    public record Release(String tag, String name, String body, String htmlUrl, List<Asset> assets) {
        public Optional<Asset> findPluginAsset() {
            return assets.stream()
                    .filter(a -> a.name().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .findFirst();
        }
    }

    public Optional<Release> lastKnown() {
        return Optional.ofNullable(lastKnown.get());
    }

    public CompletableFuture<Optional<Release>> fetchLatest(PluginConfig.Update cfg) {
        URI uri = URI.create(String.format(API, cfg.owner(), cfg.repo()));
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "PackShelf/" + plugin.getPluginMeta().getVersion())
                .GET();
        if (cfg.token() != null && !cfg.token().isBlank()) {
            b.header("Authorization", "Bearer " + cfg.token().trim());
        }
        HttpRequest request = b.build();
        return CompletableFuture.supplyAsync(() -> {
            try {
                HttpResponse<String> resp = Http.retrying(http, request, HttpResponse.BodyHandlers.ofString(),
                        Http.RetryPolicy.defaults(), msg -> plugin.getLogger().info("[更新] " + msg));
                if (resp.statusCode() == 404) {
                    plugin.getLogger().info("上游暂无 release（" + cfg.owner() + "/" + cfg.repo() + "）");
                    return Optional.<Release>empty();
                }
                if (resp.statusCode() != 200) {
                    plugin.getLogger().warning("检查更新失败：HTTP " + resp.statusCode());
                    return Optional.<Release>empty();
                }
                Release release = parse(resp.body());
                if (release != null) {
                    lastKnown.set(release);
                }
                return Optional.ofNullable(release);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.<Release>empty();
            } catch (IOException e) {
                plugin.getLogger().warning("检查更新出错：" + rootCause(e));
                return Optional.empty();
            }
        });
    }

    private Release parse(String body) {
        try {
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            String tag = root.has("tag_name") ? root.get("tag_name").getAsString() : null;
            if (tag == null || tag.isBlank()) {
                return null;
            }
            List<Asset> assets = new ArrayList<>();
            JsonArray arr = root.has("assets") && root.get("assets").isJsonArray()
                    ? root.getAsJsonArray("assets") : new JsonArray();
            for (JsonElement el : arr) {
                JsonObject a = el.getAsJsonObject();
                if (a.has("name") && a.has("browser_download_url")) {
                    assets.add(new Asset(a.get("name").getAsString(),
                            a.get("browser_download_url").getAsString(),
                            a.has("size") ? a.get("size").getAsLong() : -1));
                }
            }
            return new Release(tag,
                    root.has("name") ? root.get("name").getAsString() : tag,
                    root.has("body") ? root.get("body").getAsString() : "",
                    root.has("html_url") ? root.get("html_url").getAsString() : "",
                    List.copyOf(assets));
        } catch (RuntimeException e) {
            plugin.getLogger().warning("解析 release JSON 失败：" + rootCause(e));
            return null;
        }
    }

    /** 版本比较：只比数字段（tag 可带 v 前缀或其它后缀）。 */
    public static boolean isNewer(String remote, String local) {
        List<Integer> r = numbers(remote);
        List<Integer> l = numbers(local);
        for (int i = 0; i < Math.max(r.size(), l.size()); i++) {
            int rv = i < r.size() ? r.get(i) : 0;
            int lv = i < l.size() ? l.get(i) : 0;
            if (rv != lv) {
                return rv > lv;
            }
        }
        return false;
    }

    static List<Integer> numbers(String version) {
        List<Integer> out = new ArrayList<>();
        if (version == null) {
            return out;
        }
        // 预发布/构建后缀（-rc1、+build7）不代表更新，先切掉再取数字段
        String core = version.split("[-+]", 2)[0];
        for (String part : core.split("[^0-9]+")) {
            if (!part.isEmpty()) {
                try {
                    out.add(Integer.parseInt(part));
                } catch (NumberFormatException ignored) {
                    // 超长数字段忽略
                }
            }
        }
        return out;
    }

    public CompletableFuture<Path> download(Asset asset, Path dest) {
        try {
            Files.createDirectories(dest.getParent());
        } catch (IOException e) {
            return CompletableFuture.failedFuture(e);
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(asset.url()))
                .timeout(Duration.ofMinutes(5))
                .header("User-Agent", "PackShelf")
                .GET()
                .build();
        return CompletableFuture.supplyAsync(() -> {
            try {
                HttpResponse<byte[]> resp = Http.retrying(http, request,
                        HttpResponse.BodyHandlers.ofByteArray(), Http.RetryPolicy.defaults(),
                        msg -> plugin.getLogger().info("[更新] " + msg));
                if (resp.statusCode() != 200) {
                    plugin.getLogger().warning("下载 " + asset.name() + " 失败：HTTP " + resp.statusCode());
                    return null;
                }
                try {
                    Files.write(dest, resp.body(), StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
                    return dest;
                } catch (IOException e) {
                    plugin.getLogger().warning("写入 " + dest + " 失败：" + rootCause(e));
                    return null;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (IOException e) {
                plugin.getLogger().warning("下载 " + asset.name() + " 失败：" + rootCause(e));
                return null;
            }
        });
    }

    /** 用已下载的 jar 替换当前插件文件（停服阶段尝试；Windows 运行中通常失败）。 */
    public boolean swapPluginJar(Path staged, Path selfJar) {
        if (staged == null || !Files.isRegularFile(staged)) {
            return false;
        }
        if (Files.isDirectory(selfJar)) {
            plugin.getLogger().warning("以解压目录运行，跳过自动替换：" + selfJar);
            return false;
        }
        try {
            Files.copy(staged, selfJar, StandardCopyOption.REPLACE_EXISTING);
            plugin.getLogger().info("插件 jar 已替换为 " + staged.getFileName() + "，下次启动生效");
            return true;
        } catch (IOException e) {
            plugin.getLogger().warning("自动替换失败（" + e.getMessage() + "）；新文件：" + staged);
            return false;
        }
    }

    public void runOnMain(Consumer<Void> ignored, Runnable task) {
        plugin.getServer().getScheduler().runTask(plugin, task);
    }

    private static String rootCause(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c.getClass().getSimpleName() + (c.getMessage() == null ? "" : ": " + c.getMessage());
    }
}
