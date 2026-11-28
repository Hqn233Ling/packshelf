package com.hqn.packshelf;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * 数据包落盘与启用的唯一实现。
 *
 * <p>包的来源只有一种：{@link GitHubSource} 抓下来、重打包进 cache 目录的那份。
 * 走同一套落盘/校验/启用逻辑，区别只在来源。
 *
 * <p>两条硬规则：
 * <ol>
 *   <li>落盘只写 {@code pack.mcmeta} 与 {@code data/**}（白名单），不做「整包搬运」；</li>
 *   <li>替换目标目录时旧目录一律移出 {@code world/datapacks}（挪到插件目录的 backup/），
 *       否则残留目录会被服务端当成第二个数据包加载。</li>
 * </ol>
 */
public final class PackInstaller {

    private final JavaPlugin plugin;
    private PluginConfig config;

    public PackInstaller(JavaPlugin plugin, PluginConfig config) {
        this.plugin = plugin;
        this.config = config;
    }

    public void reloadConfig(PluginConfig next) {
        this.config = next;
    }

    // ── 路径 ────────────────────────────────────────────────────────────────

    public Path dataDir() {
        return plugin.getDataFolder().toPath().toAbsolutePath().normalize();
    }

    /**
     * 所有运行期产物（cache / state / backup / work / update）的唯一容器。
     *
     * <p>放在 {@code plugins/PackShelf/data/} 下，而不是直接摊在插件数据目录里：
     * 后者会和服务端/其它插件产生的同名目录（cache、state、backup…）混在一起，看着分不清归属。
     * {@code config.yml} 仍由 Bukkit 放在数据目录根上。
     */
    public Path storageDir() {
        return dataDir().resolve("data");
    }

    public Path cacheDir(String id) {
        return storageDir().resolve("cache").resolve(id);
    }

    public Path backupDir(String id) {
        return storageDir().resolve("backup").resolve(id + "-" + Instant.now().toEpochMilli());
    }

    public Path backupRoot() {
        return storageDir().resolve("backup");
    }

    public Path stateFile(String id) {
        return storageDir().resolve("state").resolve(id + ".json");
    }

    public Path stateDir() {
        return storageDir().resolve("state");
    }

    public Path workspacesDir() {
        return storageDir().resolve("work");
    }

    public Path updateDir() {
        return storageDir().resolve("update");
    }

    public Path auditFile() {
        return storageDir().resolve("audit.log");
    }

    /** 存档根目录：向上找含 level.dat 的那一层（26.x 的世界目录会指向 dimensions 子目录）。 */
    public Path worldRoot(String configuredWorld) {
        String wanted = configuredWorld == null ? "auto" : configuredWorld.trim();
        World world = null;
        if (!wanted.isEmpty() && !"auto".equalsIgnoreCase(wanted)) {
            world = Bukkit.getWorld(wanted);
            if (world == null) {
                plugin.getLogger().warning("配置里的世界不存在：" + wanted + "，回退到主世界");
            }
        }
        if (world == null) {
            List<World> worlds = Bukkit.getWorlds();
            if (worlds.isEmpty()) {
                throw new IllegalStateException("服务器还没有加载任何世界");
            }
            world = worlds.get(0);
        }
        return findLevelRoot(world.getWorldFolder().toPath().toAbsolutePath().normalize());
    }

    public static Path findLevelRoot(Path start) {
        Path p = start;
        for (int depth = 0; depth < 4 && p != null; depth++) {
            if (Files.isRegularFile(p.resolve("level.dat"))) {
                return p;
            }
            p = p.getParent();
        }
        return start;
    }

    public Path targetDir(String id) {
        return worldRoot(config.world()).resolve("datapacks").resolve(id);
    }

    // ── 落盘 / 启用 ─────────────────────────────────────────────────────────

    /**
     * 把 cache 里的包换进 world/datapacks。
     *
     * <p>旧目录移到插件目录的 backup/（而不是留在 datapacks 下，否则会被当成第二个包加载）。
     */
    public void swapIntoWorld(String id, Path cache) throws IOException {
        Path target = targetDir(id);
        Files.createDirectories(target.getParent());
        if (Files.exists(target)) {
            Path backup = backupDir(id);
            Files.createDirectories(backup.getParent());
            Files.move(target, backup);
            plugin.getLogger().info("旧版本已备份到 " + backup);
        }
        copyPackWhitelisted(cache, target);
        if (!Files.isRegularFile(target.resolve("pack.mcmeta"))) {
            throw new IOException("落盘后仍没有 pack.mcmeta：" + target);
        }
    }

    public boolean tryEnableDatapack(String id) {
        Object manager = datapackManager();
        if (manager == null) {
            return Bukkit.getServer().dispatchCommand(Bukkit.getConsoleSender(),
                    "datapack enable \"file/" + id + "\"");
        }
        try {
            Object pack = findPack(manager, id);
            if (pack == null) {
                plugin.getLogger().warning("DatapackManager 里找不到 " + id + "（可能目录还没被扫描）");
                return false;
            }
            boolean enabled = (boolean) pack.getClass().getMethod("isEnabled").invoke(pack);
            if (!enabled) {
                pack.getClass().getMethod("enable").invoke(pack);
            }
            return true;
        } catch (Exception e) {
            plugin.getLogger().warning("启用 " + id + " 失败：" + e.getClass().getSimpleName() + " " + e.getMessage());
            return false;
        }
    }

    /** 查询启用状态；null = 服务端没有 DatapackManager。 */
    public Boolean isEnabled(String id) {
        Object manager = datapackManager();
        if (manager == null) {
            return null;
        }
        try {
            Object pack = findPack(manager, id);
            return pack != null && (boolean) pack.getClass().getMethod("isEnabled").invoke(pack);
        } catch (Exception e) {
            return false;
        }
    }

    public boolean reloadServer() {
        return Bukkit.getServer().dispatchCommand(Bukkit.getConsoleSender(), "minecraft:reload");
    }

    // ── 状态 ────────────────────────────────────────────────────────────────

    public PackState readState(String id) {
        try {
            return PackState.read(stateFile(id));
        } catch (IOException e) {
            plugin.getLogger().warning("读状态失败：" + e.getMessage());
            return null;
        }
    }

    public void writeState(PackState state) throws IOException {
        state.write(stateFile(state.id()));
    }

    public List<PackState> listStates() {
        List<PackState> out = new ArrayList<>();
        if (!Files.isDirectory(stateDir())) {
            return out;
        }
        try (Stream<Path> stream = Files.list(stateDir())) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                if (!p.getFileName().toString().endsWith(".json")) {
                    continue;
                }
                try {
                    PackState s = PackState.read(p);
                    if (s != null) {
                        out.add(s);
                    }
                } catch (IOException e) {
                    plugin.getLogger().warning("跳过坏状态文件 " + p.getFileName() + "：" + e.getMessage());
                }
            }
        } catch (IOException e) {
            plugin.getLogger().warning("列状态失败：" + e.getMessage());
        }
        out.sort(java.util.Comparator.comparing(PackState::id));
        return out;
    }

    /**
     * 停用一个包（可逆）：目录移出 datapacks（挪到 backup），状态置 disabled，
     * **cache 与 state 都保留**，所以 {@code pack list} 里仍然看得到它。
     */
    public void disableInWorld(String id) throws IOException {
        Path target = targetDir(id);
        if (Files.isDirectory(target)) {
            Path backup = backupDir(id);
            Files.createDirectories(backup.getParent());
            Files.move(target, backup);
        }
        PackState state = readState(id);
        if (state != null) {
            state.withStatus(PackState.STATUS_DISABLED).write(stateFile(id));
        }
    }

    /**
     * 彻底删除一个包（不可逆）：世界目录、cache、state、以及它的所有 backup 一起清掉。
     * 删完 {@code pack list} 里就不会再有它。
     *
     * @return 给命令输出用的摘要
     */
    public String purge(String id) throws IOException {
        List<String> done = new ArrayList<>();

        Path target = targetDir(id);
        if (Files.exists(target)) {
            deleteRecursively(target);
            done.add("世界目录");
        }

        Path cache = cacheDir(id);
        if (Files.exists(cache)) {
            deleteRecursively(cache);
            done.add("cache");
        }

        Path state = stateFile(id);
        if (Files.deleteIfExists(state)) {
            done.add("state");
        }

        // 该 id 的所有历史备份（<id>-<epoch>）
        Path backupRoot = backupRoot();
        if (Files.isDirectory(backupRoot)) {
            int backups = 0;
            try (Stream<Path> list = Files.list(backupRoot)) {
                for (Path p : (Iterable<Path>) list::iterator) {
                    if (Files.isDirectory(p) && p.getFileName().toString().startsWith(id + "-")) {
                        deleteRecursively(p);
                        backups++;
                    }
                }
            }
            if (backups > 0) {
                done.add(backups + " 份 backup");
            }
        }
        return done.isEmpty() ? "什么都没删（该 id 既不在世界也没有缓存/状态）" : String.join("、", done) + " 已删除";
    }

    /** 该 id 的目录当前是否在 world/datapacks 下且是合法包。 */
    public boolean isInWorld(String id) {
        return Files.isRegularFile(targetDir(id).resolve("pack.mcmeta"));
    }

    /** world/datapacks 里存在、但 state 里没有登记为“已启用”的目录（手工拷进去的包）。 */
    public List<String> unregisteredWorldDirs() {
        List<String> out = new ArrayList<>();
        Path root = worldRoot(config.world()).resolve("datapacks");
        if (!Files.isDirectory(root)) {
            return out;
        }
        try (Stream<Path> list = Files.list(root)) {
            for (Path p : (Iterable<Path>) list::iterator) {
                if (!Files.isDirectory(p) || !Files.isRegularFile(p.resolve("pack.mcmeta"))) {
                    continue;
                }
                String id = p.getFileName().toString();
                PackState state = readState(id);
                if (state == null || !PackState.STATUS_ENABLED.equals(state.status())) {
                    out.add(id);
                }
            }
        } catch (IOException e) {
            plugin.getLogger().warning("扫描 world/datapacks 失败：" + e.getMessage());
        }
        out.sort(String::compareTo);
        return out;
    }

    // ── 校验 / 工具 ─────────────────────────────────────────────────────────

    public record RestartCheck(boolean needed, List<String> reasons) {
    }

    /** 包里出现这些注册表目录时，必须完整重启（`/reload` 不生效）。 */
    public RestartCheck detectRestart(Path packRoot) {
        try {
            return scanRegistries(packRoot, config.remote().restartRegistries());
        } catch (IOException e) {
            plugin.getLogger().warning("扫描注册表目录失败：" + e.getMessage());
            return new RestartCheck(false, List.of());
        }
    }

    /** 纯逻辑版本（可单测）：扫 data/<ns>/<注册表>，返回命中的注册表名。 */
    static RestartCheck scanRegistries(Path packRoot, List<String> registries) throws IOException {
        List<String> hits = new ArrayList<>();
        Path dataDir = packRoot.resolve("data");
        if (!Files.isDirectory(dataDir)) {
            return new RestartCheck(false, List.of());
        }
        try (Stream<Path> namespaces = Files.list(dataDir)) {
            for (Path ns : (Iterable<Path>) namespaces::iterator) {
                if (!Files.isDirectory(ns)) {
                    continue;
                }
                try (Stream<Path> regs = Files.list(ns)) {
                    for (Path reg : (Iterable<Path>) regs::iterator) {
                        String name = reg.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (Files.isDirectory(reg) && registries.contains(name) && !hits.contains(name)) {
                            hits.add(name);
                        }
                    }
                }
            }
        }
        hits.sort(String::compareTo);
        return new RestartCheck(!hits.isEmpty(), List.copyOf(hits));
    }

    /** pack.mcmeta 的格式范围必须包含服务端格式。返回 null = 通过，否则是拒绝原因。 */
    public static String validatePackMeta(Path packRoot, int targetFormat) {
        Path meta = packRoot.resolve("pack.mcmeta");
        if (!Files.isRegularFile(meta)) {
            return "没有 pack.mcmeta";
        }
        try {
            JsonObject root = JsonParser.parseString(Files.readString(meta, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject pack = root.has("pack") ? root.getAsJsonObject("pack") : null;
            if (pack == null) {
                return "pack.mcmeta 缺 pack 字段";
            }
            Integer min = intField(pack, "min_format");
            Integer max = intField(pack, "max_format");
            if (min == null && max == null) {
                Integer single = intField(pack, "pack_format");
                if (single == null) {
                    return "pack.mcmeta 既没有 pack_format 也没有 min/max_format";
                }
                if (single != targetFormat) {
                    return "pack_format=" + single + "，服务端需要 " + targetFormat;
                }
                return null;
            }
            int lo = min == null ? 0 : min;
            int hi = max == null ? Integer.MAX_VALUE : max;
            if (targetFormat < lo || targetFormat > hi) {
                return "包声明范围 [" + lo + "," + hi + "]，服务端需要 " + targetFormat;
            }
            return null;
        } catch (Exception e) {
            return "pack.mcmeta 解析失败：" + e.getMessage();
        }
    }

    /** min_format / max_format 既可能是整数，也可能是 [主, 次] 数组。 */
    private static Integer intField(JsonObject o, String key) {
        if (!o.has(key) || o.get(key).isJsonNull()) {
            return null;
        }
        JsonElement e = o.get(key);
        if (e.isJsonArray()) {
            JsonArray arr = e.getAsJsonArray();
            return arr.isEmpty() ? null : arr.get(0).getAsInt();
        }
        return e.getAsInt();
    }

    /** 白名单：pack.mcmeta 与 data/**。 */
    public static boolean isPackFile(String rel) {
        String p = rel.replace('\\', '/');
        return p.equals("pack.mcmeta") || p.startsWith("data/");
    }

    public int copyPackWhitelisted(Path src, Path dst) throws IOException {
        int[] count = {0};
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                if (Files.isDirectory(p)) {
                    continue;
                }
                String rel = src.relativize(p).toString().replace('\\', '/');
                if (!isPackFile(rel)) {
                    continue;
                }
                Path out = dst.resolve(rel).normalize();
                if (!out.startsWith(dst)) {
                    throw new IOException("越界路径：" + rel);
                }
                Files.createDirectories(out.getParent());
                Files.copy(p, out, StandardCopyOption.REPLACE_EXISTING);
                count[0]++;
            }
        }
        return count[0];
    }

    public int countFiles(Path dir) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            return (int) walk.filter(Files::isRegularFile).count();
        } catch (IOException e) {
            return 0;
        }
    }

    /** 内容哈希（相对路径 + 内容，按路径排序），用于判断「同一次抓取」与幂等重装。 */
    public static String hashTree(Path root) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
            for (Path p : files) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                md.update(rel.getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(Files.readAllBytes(p));
                md.update((byte) 0);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    public static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public Path selfJar() {
        try {
            URI uri = getClass().getProtectionDomain().getCodeSource().getLocation().toURI();
            return Path.of(uri);
        } catch (Exception e) {
            return Path.of(".");
        }
    }

    // ── 反射拿 Paper 的 DatapackManager ──────────────────────────────────────

    private Object datapackManager() {
        Object server = Bukkit.getServer();
        for (Class<?> c : new Class<?>[]{server.getClass(), org.bukkit.Server.class}) {
            try {
                Object manager = c.getMethod("getDatapackManager").invoke(server);
                if (manager != null) {
                    return manager;
                }
            } catch (NoSuchMethodException ignored) {
                // 换下一个候选
            } catch (Exception e) {
                plugin.getLogger().warning("查询 DatapackManager 失败：" + e.getClass().getSimpleName());
            }
        }
        return null;
    }

    private static Object findPack(Object manager, String id) {
        for (String key : new String[]{"file/" + id, id}) {
            try {
                Object pack = manager.getClass().getMethod("getDatapack", String.class).invoke(manager, key);
                if (pack != null) {
                    return pack;
                }
            } catch (Exception ignored) {
                // 换下一个写法
            }
        }
        try {
            Object packs = manager.getClass().getMethod("getPacks").invoke(manager);
            if (packs instanceof Iterable<?> iterable) {
                for (Object pack : iterable) {
                    String name = String.valueOf(pack.getClass().getMethod("getName").invoke(pack));
                    if (name.equals(id) || name.endsWith("/" + id)) {
                        return pack;
                    }
                }
            }
        } catch (Exception ignored) {
            // 没有 getPacks 就到此为止
        }
        return null;
    }
}
