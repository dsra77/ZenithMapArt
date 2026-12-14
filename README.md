# ZenithMapArt — 制图师（ZenithProxy 版）

参考彗星 Meteor 插件 **Lotus** 的「制图师」模块，制作出适用于 ZenithProxy 的地毯地图画插件：
用代理号（bot）在 Lotus 制图平台上自动打印地毯地图画，并自动完成绘制、锁定、命名和入库。

| 项目 | 说明 |
|---|---|
| 目标环境 | ZenithProxy **3.8.2+java.1.21.4**（MC 1.21.4，必须为 **java 通道**） |
| 当前版本 | **2.9.6** |
| 插件 ID | `mapart-cartographer` |
| 构建产物 | `build/libs/ZenithMapArt-<版本>.jar` |

---

## 一、安装

1. 确认 ZenithProxy 运行在 **java 通道**（Linux 原生通道不支持插件）：

   ```
   channel set java 1.21.4
   ```

2. 把 `ZenithMapArt-<版本>.jar` 放进 ZenithProxy 根目录下的 `plugins/` 文件夹
   （与启动目录同级，没有就新建），然后重启 ZenithProxy。

3. 启动日志中应出现插件加载信息：

   ```
   [Plugin] [INFO] Loading Plugin: mapart-cartographer
   [Plugin.mapart-cartographer] [INFO] MapArt cartographer loaded
   ```

4. 首次加载会自动生成配置文件 `mapart-cartographer.json`。

---

## 二、准备投影

插件读取 **Litematica `.litematic`** 投影文件，默认目录为
`<ZenithProxy 工作目录>/schematics/lotus/`。

```text
schematics/lotus/
├── myart/
│   ├── myart_1_1.litematic
│   ├── myart_1_2.litematic
│   └── ...
└── other/
    └── ...
```

- 目录可通过命令或配置修改：`mapart dir schematics/lotus/map`（相对路径基于工作目录，也可填绝对路径）
- 可以直接把 `.litematic` 放在根目录，也可以按子文件夹分组为「文件包」
- 支持通配符：`mapart schematics myart_*`，按自然顺序展开（`_1_2` 排在 `_1_10` 之前）
- 也可以直接选择整个文件包：`mapart schematics myart` 会按顺序打印该文件夹内全部投影
- 投影原点必须为**左上角**（与 Lotus 原版要求一致）
- 仅识别 XYZ 三种颜色地毯（`*_carpet`），其它方块会被忽略
- 单张投影尺寸建议正好 **128×128**

在完整流程中，每张地图入库并清理完成后，插件会在投影所在文件夹记录 `.mapart-completed`
内容指纹；重启后已完成且内容未变的投影会跳过。整个文件夹全部完成后会改名为 `<原名>-over`
（如 `myart` → `myart-over`）。

---

## 三、平台要求

平台需为 Lotus 配套的制图平台（展示框挂在箱子正面）。bot 站上平台后，插件按以下规则自动识别：

| 结构 | 识别方式 |
|---|---|
| 128×128 打印平台 | 以 bot 所在位置对齐到地图区块（`floor((x+64)/128)*128-64`），Y 取 bot 脚部高度 |
| 制图物资箱（空地图、玻璃板、经验瓶） | 展示框放 `mapSupplyItem` 标记物，默认红石粉 |
| 成品输出箱 | 展示框放已绘制地图，默认自动识别 `filled_map` |
| 水清理触发器 | 陷阱箱旁的展示框放红石块；入库后插件开关该陷阱箱，触发发射器清理画板 |
| 16 色地毯补给箱 | 展示框放对应颜色地毯，每种颜色至少一个箱子 |
| 制图台 | 地图中心（原点 +64, +64）附近 8 格内 |
| 铁砧 | 地图中心附近 8 格内（自动命名需要） |

- 制图物资箱需同时备好空地图、玻璃板和经验瓶
- 若平台使用了不同标记物，可在 `mapart-cartographer.json` 中修改 `mapSupplyItem` / `outputItem`
- 发射器清毯等待时间由 `waterCleanupTicks` 控制（默认 80 tick）
- 平台结构缺失时，日志会直接指出缺少哪一项

---

## 四、命令

### 常用命令

| 命令 | 作用 |
|---|---|
| `mapart` | 查看当前配置与状态 |
| `mapart on` / `mapart off` | 启用 / 关闭模块（`off` 会同时停止任务） |
| `mapart start` | 按当前目录与投影选择开始（或恢复）打印 |
| `mapart startClean` | 先触发一次水清理，再开始队列 |
| `mapart stop` | 停止任务并清空内存队列 |
| `mapart status` | 查看阶段、当前投影、进度、位置与背包状态 |
| `mapart schematics a,b,c` | 指定投影或文件包（不带扩展名，逗号分隔，按顺序打印） |
| `mapart schematics myart_*` | 通配符选择，自动按自然顺序展开 |
| `mapart dir <路径>` | 设置投影根目录 |
| `mapart list` | 列出目录中可识别的 `.litematic` |
| `mapart printOnly true\|false` | 只打印地毯，不绘图、不锁图、不命名、不入库 |
| `mapart autoRename true\|false` | 是否用铁砧把成品改名为投影名 |
| `mapart pause <ticks>` | 每张地图完成后的等待刻数（20 tick ≈ 1 秒） |
| `mapart speed <1-20>` | 直接放置模式下每 tick 最多放置数量 |
| `mapart restock <数量>` | 补货时额外多取的数量（预留） |
| `mapart frames` | 列出识别到的展示框与相邻容器，便于排查平台标记 |
| `mapart where` | 输出当前位置及附近方块，供排障使用 |
| `mapart pillar` | 尝试用铁砧垫高脱困（会改变方块，确认安全再用） |
| `mapart unstuck` | 尝试移动跳跃脱困（确认周围安全再用） |

### 典型流程

```
mapart on
mapart dir schematics/lotus
mapart schematics myart
# 站到平台上，确认脚下是要打印的地图区块
mapart start
mapart status
```

---

## 五、工作流程

1. **SCAN** — 扫描平台（展示框 → 箱子、制图台、铁砧），量出地图区块原点
2. **PRINT** — 按投影逐格放置地毯：
   - 目标格已有其它方块（上次残留等）→ 先破坏再放
   - 目标格有水 → 跳过该格并告警
   - 某种颜色用完 → 自动前往对应补给箱取货（Shift 快速移动）
   - 单格多次失败 → 跳过并记录，结束后汇总告警
   - 放置后会复查画板，缺失或颜色错误的位置会尝试补齐
3. **RESTOCK** — 补货：按后续需求从同色补给箱取地毯；背包满时会丢弃多余地毯腾出空间
4. **DRAW** — 走到地图中心，手持空地图右键绘制并等待
5. **LOCK** — 在制图台用地图 + 玻璃板锁定地图
6. **RENAME** — 在铁砧改为投影名（经验不足会先喝经验瓶）
7. **DEPOSIT** — 将成品放入输出箱
8. **WATER_CLEANUP** — 打开并关闭红石块标记的陷阱箱，等待发射器清理地毯
9. **NEXT** — 继续队列中的下一张，或结束

每个阶段都有超时保护；无法恢复的异常会记录 `warn` / `error` 并停止。

---

## 六、与 Lotus 原版的差异

| 项目 | 原版（Meteor + Litematica） | 本插件 |
|---|---|---|
| 运行环境 | 客户端 | 代理号（无客户端） |
| 寻路 | Baritone（Meteor） | ZenithProxy 内置 Baritone 移植 |
| 放置 | Meteor Printer 批量放置 | `BARITONE.placeBlock` 逐格放置，射程内可快速放置 |
| 补货 | 展示框 + 箱子 + 快捷物品操作 | 展示框识别 + 容器 Shift 快速移动 |
| 残留清理 | 水流冲刷 + 破坏 | 破坏目标格上的错误方块，水清理由平台发射器完成 |
| 物品整理 | 原版快捷物品操作 | 地图阶段会丢弃多余地毯腾空位；普通杂物不自动整理 |
| 地图命名 | 铁砧 GUI 输入 | `RenameItem` 容器动作 |

### 多张地图（8×8 之类）

`myart_8x8` 这类文件包包含 8×8 = 64 个 `.litematic`，每张 128×128 = 16384 格全地毯。
插件会逐张处理：打印 → 画图 → 锁图 → 改名 → 入库 → 清理 → 下一张。
总量约 105 万次放置，即使开启快速放置也需按「天」计算，建议先用单张试跑。

### 已知限制

- 逐格放置：射程内且手持颜色正确时直接快速放置（`fastPlace=true`），否则交由寻路器走过去再放
- 地图阶段若背包被已铺完的地毯占满，会丢弃地毯腾出空位；若被其它杂物占满，补货会停止并报错
- 放置失败会重试并复查；复查时会加载未检查的区块，多轮后仍缺块则停止，不会绘图或入库
- 不会自动攻击挡路的流浪商人等生物；被阻挡时会等待重试，仍被阻挡则报告并停止
- `printOnly` 只做打印，适合先验证平台和投影是否正确
- 未实现多张地图拼 2×2 的自动排布，一张投影对应一张地图

---

## 七、主要配置项

配置文件：`mapart-cartographer.json`

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `false` | 模块总开关 |
| `schematicDir` | `schematics/lotus` | 投影目录（工作目录相对路径或绝对路径） |
| `schematics` | 空 | 投影/文件包选择，逗号分隔，支持通配符 |
| `printOnly` | `false` | 仅打印地毯 |
| `autoRename` | `true` | 铁砧自动命名 |
| `pauseTicks` | `200` | 每张结束后的等待 tick |
| `waterCleanupTicks` | `80` | 水清理等待 tick |
| `extraRestock` | `32` | 额外补货数量 |
| `fastPlace` | `true` | 射程内直接右键快速放置 |
| `placementsPerTick` | `4` | 快速放置每 tick 上限（1–20） |
| `standToPlace` | `true` | 放置前要求站定约 3 tick |
| `mapSupplyItem` | `minecraft:redstone` | 制图物资箱展示框标记物 |
| `outputItem` | `minecraft:filled_map` | 输出箱展示框标记物 |
| `stallTimeoutTicks` | `200` | 卡住多久后尝试恢复，0 为关闭 |
| `stopOnError` | `false` | 不可恢复错误时是否停止整个代理 |
| `debug` | `false` | 详细日志 |

修改配置前建议先 `mapart stop` 并备份配置文件。

---

## 八、自行构建

需要 **JDK 21**（Gradle toolchain 已设为 21）：

```bash
./gradlew build           # 产物输出到 build/libs/
./gradlew run             # 本地启动 ZenithProxy 测试插件加载
```

`gradle.properties` 中的主要字段：

```properties
plugin_version=2.9.6
plugin_name=ZenithMapArt
plugin_id=mapart-cartographer
mc=1.21.4
maven_group=com.xiaohe66.mapart
```

---

## 九、代码结构

```
com.xiaohe66.mapart
├── MapArtPlugin.java                 插件入口（@Plugin，注册配置/模块/命令）
├── MapArtConfig.java                 配置 POJO（JSON）
├── command/MapArtCommand.java        mapart 命令
├── module/CartographerModule.java    制图师状态机（扫描/打印/补货/画图/锁图/改名/入库/清理）
├── litematic/
│   ├── Nbt.java                      精简 NBT 读取器（gzip + 全类型）
│   └── Litematic.java                .litematic 解析（调色板 + 位数组）
└── util/SchematicFinder.java         投影发现、通配符解析与自然排序
```

---

## 十、文档

- `使用说明.md` — 更详细的运行说明、排障与当前配置示例
- `CHANGELOG.md` — 版本更新与修复记录
