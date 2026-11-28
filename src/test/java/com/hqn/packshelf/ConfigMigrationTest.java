package com.hqn.packshelf;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 配置版本与旧键：清掉废弃段、提示拼写错误、把非法数值拉回默认。 */
class ConfigMigrationTest {

    private static YamlConfiguration yaml(String text) {
        YamlConfiguration cfg = new YamlConfiguration();
        try {
            cfg.loadFromString(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return cfg;
    }

    @Test
    void removesLegacyBundledSection() {
        YamlConfiguration cfg = yaml("""
                bundled:
                  id: hardtrauma
                  enabled: true
                world: auto
                remote:
                  target-pack-format: 121
                """);
        ConfigMigration.Result r = ConfigMigration.migrate(cfg);

        assertFalse(cfg.contains("bundled"), "bundled 段应在内存里被移除");
        assertEquals(0, r.from());
        assertEquals(ConfigMigration.CURRENT_VERSION, r.to());
        assertTrue(r.legacy());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("bundled")), r.notes().toString());
    }

    @Test
    void currentVersionHasNothingToSay() {
        YamlConfiguration cfg = yaml("config-version: " + ConfigMigration.CURRENT_VERSION + "\n" + """
                world: auto
                remote:
                  target-pack-format: 121
                  max-megabytes: 50
                """);
        ConfigMigration.Result r = ConfigMigration.migrate(cfg);

        assertEquals(ConfigMigration.CURRENT_VERSION, r.from());
        assertFalse(r.legacy());
        assertTrue(r.notes().isEmpty(), r.notes().toString());
    }

    @Test
    void missingVersionIsReportedOnce() {
        YamlConfiguration cfg = yaml("""
                world: auto
                """);
        ConfigMigration.Result r = ConfigMigration.migrate(cfg);

        assertEquals(1, r.notes().stream().filter(n -> n.contains("config-version")).count());
        assertTrue(r.notes().get(0).contains("config-version"), r.notes().toString());
    }

    @Test
    void unknownTopLevelKeyIsReportedButKept() {
        YamlConfiguration cfg = yaml("config-version: " + ConfigMigration.CURRENT_VERSION + "\n" + """
                remot:
                  target-pack-format: 121
                """);
        ConfigMigration.Result r = ConfigMigration.migrate(cfg);

        assertNotNull(cfg.get("remot"), "拼写错误的键不该被删（免得掩盖问题）");
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("remot")), r.notes().toString());
    }

    @Test
    void invalidNumbersFallBackToDefaults() {
        YamlConfiguration cfg = yaml("config-version: " + ConfigMigration.CURRENT_VERSION + "\n" + """
                remote:
                  target-pack-format: 0
                  max-megabytes: -5
                  max-entries: 0
                """);
        ConfigMigration.Result r = ConfigMigration.migrate(cfg);

        assertEquals(121, cfg.getInt("remote.target-pack-format"));
        assertEquals(50, cfg.getInt("remote.max-megabytes"));
        assertEquals(5000, cfg.getInt("remote.max-entries"));
        assertEquals(3, r.notes().stream().filter(n -> n.contains("非法")).count(), r.notes().toString());
    }

    @Test
    void newerConfigVersionIsNotDowngraded() {
        YamlConfiguration cfg = yaml("""
                config-version: 9
                world: auto
                """);
        ConfigMigration.Result r = ConfigMigration.migrate(cfg);

        assertEquals(9, r.from());
        assertEquals(9, r.to());
        assertEquals(9, cfg.getInt("config-version"));
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("高于")), r.notes().toString());
    }

    @Test
    void legacyVersionIsInterpretedAsCurrent() {
        YamlConfiguration cfg = yaml("""
                config-version: 1
                world: auto
                """);
        ConfigMigration.Result r = ConfigMigration.migrate(cfg);

        assertEquals(1, r.from());
        assertEquals(ConfigMigration.CURRENT_VERSION, r.to());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("1 →")), r.notes().toString());
    }

    @Test
    void missingOptionalKeysProduceNoNoise() {
        YamlConfiguration cfg = yaml("config-version: " + ConfigMigration.CURRENT_VERSION + "\n" + """
                """);
        ConfigMigration.Result r = ConfigMigration.migrate(cfg);
        assertEquals(List.of(), r.notes());
        assertNull(cfg.get("remote.target-pack-format"), "缺失的键不该被写入默认值");
    }
}
