# PackShelf

Paper 26.3 数据包管理插件（作者 **Hqn**）。**不内置任何数据包**：

1. 给一个 **GitHub 仓库根链接**，抓取 → 校验 → 重打包；
2. 由**人工第二步**把包写进 `<存档>/datapacks/` 并（按需）启用。

下载与启用是两个独立动作，中间留给管理员检查；所有会改动世界的命令**只接受控制台 / RCON**。

## 构建

```powershell
# 需要 JDK 25 + Gradle 9.x
gradle build
# 产物：build/libs/packshelf-<ver>.jar
```

## 命令（`/packshelf`，别名 `/ps`）

| 命令 | 执行者 | 作用 |
| --- | --- | --- |
| `status` | 控制台 / RCON / 玩家 | 存档根、已登记包数量、待重启提示、未登记的 world 目录 |
| `pack list` | 同上 | 列出登记的数据包（id / 状态 / 是否需重启 / 是否在世界 / ref） |
| `pack fetch <url> [--path 子目录] [--ref sha] [--as id]` | 仅控制台 / RCON | 抓取到 cache，状态 `pending`，**不碰世界** |
| `pack enable <id>` | 仅控制台 / RCON | 写入 `<存档>/datapacks/<id>`，按需启用 |
| `pack disable <id>` | 仅控制台 / RCON | 停用：移出 datapacks（进 backup/），保留 cache/state，可再 enable |
| `pack remove <id>` | 仅控制台 / RCON | 删除：世界目录 + cache + state + 历史备份，`list` 不再出现 |
| `audit [n]` | 控制台 / RCON / 玩家 | 看最近 n 条操作审计（默认 20） |
| `update [check\|apply]` | 仅控制台 / RCON | 插件自身更新 |

「仅控制台 / RCON」按 **sender 类型**判定，不依赖权限节点：数据包等价于权限等级 2 的命令执行权。

## 抓取流程

```
https://github.com/<owner>/<repo>          ← 只接受仓库根链接
  → 解析默认分支 → 冻结 commit sha（--ref 可覆盖）
  → codeload zip 下载（zipslip / 体积 50MB / 条目 5000 三重校验）
  → 按 pack.mcmeta 定位包根（深度 ≤3；多候选取 --path，否则报错列出候选）
  → 校验格式范围（min_format/max_format 或 pack_format vs remote.target-pack-format=121）
  → 白名单重打包：只留 pack.mcmeta + data/**（丢弃 doc/ tools/ .github/ 等）
  → 失败自动重试：网络异常 / 5xx 最多 3 次（500ms→1s 退避 + 抖动，读 Retry-After）
  → 限流不重试（429，或 403 且配额为 0）：直接报「多久后重置 + 建议配 remote.token」
  → 内容哈希 + 「需重启」判定 → state=pending
```

抓取阶段**完全不碰** `world/datapacks`，可以先去 `plugins/PackShelf/data/cache/<id>/` 看文件。

## 启用与「必须重启」

`/reload` 会重新扫描 `datapacks/` 并启用新包，但 **`dialog`、`enchantment` 等注册表不随 reload 生效**：

| 判定 | 依据 | 行为 |
| --- | --- | --- |
| 需重启 | 包内出现 `data/*/dialog|enchantment|worldgen|dimension|dimension_type`（可配置） | 落盘 + 状态 `staged`，**不调 `/reload`**，明确要求重启 |
| 可热载 | 以上目录都不存在 | 落盘 → `datapack enable` → `minecraft:reload`，状态 `enabled` |

## 审计日志

每次 fetch / enable / disable / remove 都记一行到 `data/audit.log`（制表符分隔，方便 grep）：

```
2026-11-28T17:40:12.345Z	CONSOLE	fetch	ht-test	4980fb1f2c9e	ok	需重启(dialog)
2026-11-28T17:41:03.120Z	RCON	enable	ht-test	4980fb1f2c9e	staged	需重启(dialog)
2026-11-28T17:42:11.004Z	RCON	remove	ht-test	-	removed	cache、state、1 份 backup 已删除
```

- 执行者：`CONSOLE` / `RCON` / `PLAYER:<名字>` / `PLUGIN`（启停）；
- 写盘在独立线程，**不占主线程**；写入失败不影响安装流程；
- 超过 `audit.max-megabytes` 轮转成 `audit.log.1`（只保留一份）；
- `/packshelf audit 50` 直接在游戏/控制台里看最近 50 条。

## 目录布局

```
plugins/PackShelf/
  config.yml                  ← 只有配置在数据目录根上（Bukkit 约定）
  data/                       ← 运行期产物统一收在这里
    cache/<id>/               白名单重打包后的包（未进世界）
    state/<id>.json           id/kind/source/ref/sha256/status/needsRestart/…
    backup/<id>-<ts>/         被替换或停用的旧目录（不留在 datapacks 下，避免被当第二个包加载）
    update/                   已下载的插件 jar
    work/                     预留的临时解压目录
world/datapacks/<id>/         ← 实际生效的数据包
```

状态机：`pending → staged → enabled`，`disabled`（被 disable，可恢复）。`remove` 会删掉 state 文件，所以它不在状态机里。

## 配置要点（`config.yml`）

| 键 | 说明 |
| --- | --- |
| `world` | 安装到哪个存档（`auto` = 第一个世界所在存档） |
| `remote.target-pack-format` | 服务端数据包格式（26.3 = 121） |
| `remote.max-megabytes` / `max-entries` | 体积与条目上限 |
| `remote.restart-registries` | 判定「需重启」的注册表目录名 |
| `remote.token` | 私有仓库或高配额时需要；公开仓库留空 |
| `update.*` | 插件自身更新（Releases），`mode: notify\|download\|swap` |
| `config-version` | 配置结构版本（当前 `3`）。插件**不改写** config.yml（会丢注释），旧键/非法值只在启动日志里提示并临时忽略 |
| `audit.enabled` / `audit.max-megabytes` | 审计日志开关与轮转上限（默认 1 / 2 MB） |

## 测试

48 个 JUnit 5 测试，**全部是纯逻辑**（不启动服务端、不联网）：

```powershell
.\gradlew.bat test      # 或 build（build 会带上 test）
```

覆盖：仓库链接解析与 id 规范化、包根定位（深度上限 / 多候选 / `--path`）、zip 解压三重校验（zipslip / 体积 / 条目）、`pack.mcmeta` 格式范围、落盘白名单、内容哈希、存档根探测、需重启注册表扫描、状态文件 JSON 往返、版本比较（含 `v` 前缀与 `-rc1` 这类后缀）。

CI 在 `.github/workflows/build.yml`：`build`（含 test）→ 上传测试报告与 jar；打 `v*` tag 时再发 Release。

## 发布

CI 在 `.github/workflows/build.yml`：push/PR 出构建产物，打 `v*` tag 自动发 Release（附 `packshelf-<ver>.jar`）。
插件自身更新读的就是这个 Release（`update.owner` / `update.repo`）。

```bash
git tag v0.1.0 && git push origin v0.1.0
```

## 已知限制

- 只接受 `https://github.com/<owner>/<repo>`；`/tree/…`、raw、gist 一律拒绝（子目录用 `--path`）。
- 私有仓库需要 `remote.token`（只存在本机配置里，不进仓库）。
- 停用/删除**不会清理数据包留下的记分项与标签**（数据包之间没有隔离），之后建议重启。
- 不做「自动安装」：抓取与启用是两条命令。
- 首次安装到新世界时，服务端在插件 `onEnable` 之前就扫描完 `datapacks/`，因此**需要重启一次**才会被加载。

## 相关项目

配套数据包 **hardtrauma**（伤情系统）在另一个仓库：[`Hqn233Ling/hardtrauma`](https://github.com/Hqn233Ling/hardtrauma)，本仓库不含任何数据包内容。
