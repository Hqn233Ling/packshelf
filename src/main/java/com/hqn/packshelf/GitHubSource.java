package com.hqn.packshelf;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 从 GitHub 抓一个数据包。
 *
 * <p>流程（默认链接形态 = 仓库根目录）：
 * <pre>
 *   https://github.com/{owner}/{repo}
 *     → 解析默认分支 → 解析 commit sha（可被 --ref 覆盖，始终落成 sha 冻结）
 *     → 下载 codeload.github.com/{owner}/{repo}/zip/{sha}
 *     → 解压（体积/条目/越界三重校验）
 *     → 找 pack.mcmeta（深度 ≤3；多于一个要求 --path）
 *     → 校验格式范围（min_format/max_format 或 pack_format）
 *     → 白名单重打包到 cache/{id}（只有 pack.mcmeta 与 data/**）
 *     → 内容哈希 + 「需重启」判定 + 写 pending 状态
 * </pre>
 *
 * <p>抓取阶段**完全不碰** world/datapacks，启用是另一条命令。
 */
public final class GitHubSource {

    private static final Pattern REPO_URL =
            Pattern.compile("^https://github\\.com/([A-Za-z0-9][A-Za-z0-9-]{0,38})/([A-Za-z0-9._-]{1,100})/?$");
    private static final int MAX_DEPTH = 3;

    private final JavaPlugin plugin;
    private final HttpClient http;

    public GitHubSource(JavaPlugin plugin) {
        this.plugin = plugin;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** 解析后的来源。 */
    public record Source(String owner, String repo, String url) {
        public String slug() {
            return owner + "/" + repo;
        }
    }

    /** 抓取完成后的结果（已落在 cache，状态为 pending）。 */
    public record Prepared(String id, String ref, String sha256, Path cache,
                           boolean needsRestart, List<String> reasons) {
    }

    // ── URL ─────────────────────────────────────────────────────────────────

    public static Source parse(String url) {
        String trimmed = url == null ? "" : url.trim();
        Matcher m = REPO_URL.matcher(trimmed);
        if (!m.matches()) {
            throw new IllegalArgumentException(
                    "只接受仓库根目录链接：https://github.com/<owner>/<repo>（子目录请用 --path）");
        }
        String repo = m.group(2);
        if (repo.endsWith(".git")) {
            repo = repo.substring(0, repo.length() - 4);
        }
        return new Source(m.group(1), repo, trimmed);
    }

    // ── 抓取 ────────────────────────────────────────────────────────────────

    public CompletableFuture<Prepared> fetch(Source src, String subPath, String refOverride,
                                             String idOverride, PackInstaller installer, PluginConfig cfg) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                String ref = refOverride == null || refOverride.isBlank() ? null : refOverride.trim();
                String sha = resolveSha(src, ref, cfg.remote().token());
                Path work = Files.createTempDirectory("packshelf-");
                try {
                    Path zip = work.resolve("source.zip");
                    download(URI.create("https://codeload.github.com/" + src.slug() + "/zip/" + sha),
                            zip, cfg.remote().maxBytes(), cfg.remote().token(), true);
                    Path extracted = work.resolve("unpacked");
                    int entries = extractZip(work, zip, extracted, cfg.remote());
                    if (entries == 0) {
                        throw new IOException("压缩包里没有文件");
                    }
                    Path packRoot = locatePackRoot(extracted, subPath);
                    String rejected = PackInstaller.validatePackMeta(packRoot, cfg.remote().targetPackFormat());
                    if (rejected != null) {
                        throw new IOException("包不可用：" + rejected);
                    }
                    String id = (idOverride == null || idOverride.isBlank())
                            ? deriveId(src, subPath)
                            : sanitizeId(idOverride);
                    Path cache = installer.cacheDir(id);
                    PackInstaller.deleteRecursively(cache);
                    Files.createDirectories(cache);
                    installer.copyPackWhitelisted(packRoot, cache);
                    String hash = PackInstaller.hashTree(cache);
                    PackInstaller.RestartCheck restart = installer.detectRestart(cache);
                    PackState.pending(id, src.url(), sha, hash, restart.needed(), restart.reasons())
                            .write(installer.stateFile(id));
                    plugin.getLogger().info("已抓取 " + src.slug() + "@" + sha.substring(0, 8)
                            + " → cache/" + id + "（" + (restart.needed() ? "需重启" : "可热载") + "）");
                    return new Prepared(id, sha, hash, cache, restart.needed(), restart.reasons());
                } finally {
                    PackInstaller.deleteRecursively(work);
                }
            } catch (Exception e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        });
    }

    private String resolveSha(Source src, String ref, String token) throws IOException {
        String targetRef = ref;
        if (targetRef == null) {
            JsonObject repo = getJson("https://api.github.com/repos/" + src.slug(), token);
            targetRef = repo.has("default_branch") ? repo.get("default_branch").getAsString() : "main";
        }
        JsonObject commit = getJson("https://api.github.com/repos/" + src.slug() + "/commits/" + targetRef, token);
        if (!commit.has("sha")) {
            throw new IOException("解析 " + src.slug() + "@" + targetRef + " 失败：响应里没有 sha");
        }
        return commit.get("sha").getAsString();
    }

    private JsonObject getJson(String url, String token) throws IOException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "PackShelf")
                .GET();
        if (token != null && !token.isBlank()) {
            b.header("Authorization", "Bearer " + token.trim());
        }
        try {
            HttpResponse<String> resp = Http.retrying(http, b.build(), HttpResponse.BodyHandlers.ofString(),
                    Http.RetryPolicy.defaults(), msg -> plugin.getLogger().info("[HTTP] " + msg));
            if (resp.statusCode() == 404) {
                throw new IOException("GitHub 上找不到该仓库或引用（404）");
            }
            if (resp.statusCode() == 403) {
                throw new IOException("GitHub API 拒绝访问（403）：token 无效/权限不足，或该仓库未授权给这个 token");
            }
            if (resp.statusCode() != 200) {
                throw new IOException("GitHub API 返回 HTTP " + resp.statusCode());
            }
            return JsonParser.parseString(resp.body()).getAsJsonObject();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("请求被中断", e);
        }
    }

    /** 下载到文件，边写边记账，超过上限立即中止。 */
    private void download(URI uri, Path dest, long maxBytes, String token, boolean followManual) throws IOException {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMinutes(3))
                .header("User-Agent", "PackShelf")
                .GET();
        if (token != null && !token.isBlank()) {
            b.header("Authorization", "Bearer " + token.trim());
        }
        try {
            HttpResponse<InputStream> resp = Http.retrying(http, b.build(),
                    HttpResponse.BodyHandlers.ofInputStream(), Http.RetryPolicy.defaults(),
                    msg -> plugin.getLogger().info("[HTTP] " + msg));
            if (resp.statusCode() >= 300 && resp.statusCode() < 400) {
                String location = resp.headers().firstValue("location").orElse(null);
                if (!followManual || location == null) {
                    throw new IOException("下载被重定向且无法跟随（HTTP " + resp.statusCode() + "）");
                }
                URI next = URI.create(location);
                if (!isAllowedHost(next.getHost())) {
                    throw new IOException("重定向到非白名单域名：" + next.getHost());
                }
                download(next, dest, maxBytes, token, false);
                return;
            }
            if (resp.statusCode() != 200) {
                throw new IOException("下载失败：HTTP " + resp.statusCode());
            }
            long written = 0;
            try (InputStream in = resp.body();
                 var out = Files.newOutputStream(dest, StandardOpenOption.CREATE,
                         StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    written += n;
                    if (written > maxBytes) {
                        throw new IOException("超过体积上限 " + (maxBytes / 1024 / 1024) + " MB");
                    }
                    out.write(buf, 0, n);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("下载被中断", e);
        }
    }

    private static boolean isAllowedHost(String host) {
        if (host == null) {
            return false;
        }
        return host.equals("codeload.github.com")
                || host.equals("objects.githubusercontent.com")
                || host.equals("github.com");
    }

    /** 解压（zipslip / 体积 / 条目三重校验），并剥掉 tar/zip 的顶层目录。 */
    static int extractZip(Path work, Path zip, Path dest, PluginConfig.Remote cfg) throws IOException {
        Files.createDirectories(dest);
        int count = 0;
        long total = 0;
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (entry.isDirectory() || name.isEmpty()) {
                    continue;
                }
                String rel = stripTopLevel(name);
                if (rel.isEmpty()) {
                    continue;
                }
                Path out = dest.resolve(rel).normalize();
                if (!out.startsWith(dest)) {
                    throw new IOException("压缩包内含越界路径：" + name);
                }
                if (++count > cfg.maxEntries()) {
                    throw new IOException("条目数超过上限 " + cfg.maxEntries());
                }
                Files.createDirectories(out.getParent());
                try (var os = Files.newOutputStream(out, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = zis.read(buf)) > 0) {
                        total += n;
                        if (total > cfg.maxBytes()) {
                            throw new IOException("解压后超过体积上限 " + (cfg.maxBytes() / 1024 / 1024) + " MB");
                        }
                        os.write(buf, 0, n);
                    }
                }
            }
        }
        return count;
    }

    /** GitHub 的 zip 顶层固定是 {@code repo-sha/}，统一剥掉。 */
    static String stripTopLevel(String name) {
        int slash = name.indexOf('/');
        return slash < 0 ? "" : name.substring(slash + 1);
    }

    /** 找含 pack.mcmeta 的目录（深度 ≤3）；多个候选时报错要求 --path。 */
    static Path locatePackRoot(Path root, String subPath) throws IOException {
        if (subPath != null && !subPath.isBlank()) {
            Path candidate = root.resolve(subPath.trim()).normalize();
            if (!candidate.startsWith(root)) {
                throw new IOException("--path 越界：" + subPath);
            }
            if (!Files.isRegularFile(candidate.resolve("pack.mcmeta"))) {
                throw new IOException("--path 指定的目录里没有 pack.mcmeta：" + subPath);
            }
            return candidate;
        }
        List<Path> found = new ArrayList<>();
        collectPackRoots(root, root, 0, found);
        if (found.isEmpty()) {
            throw new IOException("仓库里找不到 pack.mcmeta（不是数据包仓库？）");
        }
        if (found.size() > 1) {
            StringBuilder sb = new StringBuilder("仓库里有多个数据包，请用 --path 指定其一：");
            for (Path p : found) {
                sb.append("\n  ").append(root.relativize(p).toString().replace('\\', '/'));
            }
            throw new IOException(sb.toString());
        }
        return found.get(0);
    }

    private static void collectPackRoots(Path root, Path dir, int depth, List<Path> found) {
        if (depth > MAX_DEPTH || !Files.isDirectory(dir)) {
            return;
        }
        if (Files.isRegularFile(dir.resolve("pack.mcmeta"))) {
            found.add(dir);
            return;
        }
        try (var children = Files.list(dir)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                if (Files.isDirectory(child) && !child.getFileName().toString().startsWith(".")) {
                    collectPackRoots(root, child, depth + 1, found);
                }
            }
        } catch (IOException ignored) {
            // 不可读子目录直接跳过
        }
    }

    /** 显式 id 的规范化（小写、只留 [a-z0-9_-]）。 */
    static String sanitizeId(String raw) {
        String id = String.valueOf(raw).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_-]", "-")
                .replaceAll("-{2,}", "-")
                .replaceAll("^-|-$", "");
        return id.isEmpty() ? "pack" : id;
    }

    /** 包 id：取 --path 的最后一段，否则取仓库名；规范化为小写 [a-z0-9_-]。 */
    private static String deriveId(Source src, String subPath) {
        String raw = (subPath == null || subPath.isBlank())
                ? src.repo()
                : subPath.replace('\\', '/').replaceAll("/+$", "");
        int slash = raw.lastIndexOf('/');
        if (slash >= 0) {
            raw = raw.substring(slash + 1);
        }
        return sanitizeId(raw);
    }
}
