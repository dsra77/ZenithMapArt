# ZenithMapArt — 制图师（ZenithProxy 版）

把彗星 Meteor 插件 **Lotus** 里的「制图师」模块移植成 ZenithProxy 插件，用代理号（bot）
在 Lotus 制图平台上自动打印地毯地图画，并自动绘制、锁定、命名、入库。

- 目标 ZenithProxy 版本：**3.8.2+java.1.21.4**（`mc=1.21.4`，java 通道）
- 产物：`build/libs/ZenithMapArt-<版本>.jar`（当前版本 2.9.6）

---

## 一、安装

1. ZenithProxy 必须运行在 **java 通道**（linux 原生通道不支持插件）：

```
channel set java 1.21.4
```

2. 把 `ZenithMapArt-<版本>.jar` 放进 ZenithProxy 根目录下的 `plugins/` 文件夹
   （和启动器同级，没有就新建），重启 ZenithProxy。

3. 启动日志里应能看到：

```
[Plugin] [INFO] Loading Plugin: mapart-cartographer
[Plugin.mapart-cartographer] [INFO] MapArt cartographer loaded
```

4. 配置文件会自动生成：`mapart-cartographer.json`。

---

## 二、准备投影

插件读的是 **Litematica `.litematic`** 投影（和原版一致）。

```
<ZenithProxy 工作目录>/schematics/lotus/map/*.litematic
```

也就是**和 `ZenithProxy.jar` 启动目录同级**的 `schematics/lotus/map/`，
例如你在 `/root/zenith` 里启动，就是 `/root/zenith/schematics/lotus/map/`。

- 目录可在配置/命令里改：`mapart dir schematics/lotus/map`（相对路径或绝对路径都行）
- 支持通配符：`mapart schematics myart_*`，会按 `1_1 → 1_2 → … → 8_8` 自然排序展开
- 投影原点必须是**左上角**（和原版要求一样）
- 只识别 XYZ 三种地毯（`*_carpet`），其它方块会被忽略
- 投影尺寸建议正好 128×128（单张地图）

---

## 三、平台要求（和 Lotus 配套平台一致）

bot 站上平台后，插件按下面的规则自动识别平台：

| 结构 | 识别方式 |
|---|---|
| 128×128 打印平台 | 以 bot 所在位置对齐到地图区块（`floor((x+64)/128)*128-64`），Y 取 bot 脚部高度 |
| 补给箱（地图、玻璃板、经验瓶） | 展示框放 `mapSupplyItem` 配置标记物，默认是红石粉 |
| 输出箱（成品） | 展示框放已绘制地图，默认自动识别 `filled_map` |
| 清毯触发器 | 陷阱箱旁的展示框放红石块；入库后插件会打开并关闭陷阱箱，触发发射器清理画板 |
| 16 色地毯补给箱 | 展示框里放对应颜色地毯，每个颜色至少要有一个箱子 |
| 制图台 | 地图中心（原点 +64,+64）附近 8 格内 |
| 铁砧 | 地图中心附近 8 格内 |

> 平台必须是 Lotus 那套（展示框挂在箱子正面）。缺失时日志会直接指明缺哪一项。

补给箱需要同时备好空地图、玻璃板和经验瓶；地毯补给箱按颜色在展示框中放对应地毯。
如平台使用了不同的补给箱标记物，可在 `mapart-cartographer.json` 中修改 `mapSupplyItem`；
发射器清毯等待时间可通过 `waterCleanupTicks` 调整（默认 80 tick）。

---

## 四、命令

```
mapart                       # 查看状态
mapart on / off              # 开关模块
mapart start                 # 开始按配置的投影列表打印
mapart stop                  # 中止，停止寻路
mapart status                # 当前状态 / 进度
mapart schematics a,b,c      # 投影名（不带扩展名，逗号分隔，按顺序打印）
mapart schematics myart_*    # 支持通配符，自动按自然顺序展开
mapart dir schematics/lotus/map
mapart list                  # 列出目录里的 .litematic
mapart printOnly true|false  # 只打印地毯，不画图/不锁图/不命名/不入库
mapart autoRename true|false # 是否用铁砧把成品改名成投影名
mapart pause 200             # 每张画完后等多少 tick
mapart restock 32            # 补货时多补的数量（预留）
```

典型流程：

```
mapart on
mapart dir schematics/lotus/map
mapart schematics myart1,myart2
# 站到平台上，确认脚下是要打印的地图区块
mapart start
mapart status
```

---

## 五、工作流程（对应原版状态机）

1. **SCAN** — 扫平台（展示框→箱子、制图台、铁砧），量出地图区块原点
2. **PRINT** — 按投影逐块放地毯：
   - 目标格已有别的方块（上次残留的地毯等）→ 先打掉再放
   - 目标格有水 → 跳过该格并告警
   - 某个颜色用完 → 自动去对应补给箱拿货（Shift 快速移动）
   - 同一格 4 次失败 → 跳过并记录，最后汇总告警
3. **DRAW** — 走到地图中心，手持空地图右键绘制，等待 `pauseTicks`
4. **LOCK** — 制图台：地图 + 玻璃板 → 取出锁定后的地图
5. **RENAME** — 铁砧改名（等级不够会先喝经验瓶）
6. **DEPOSIT** — 成品放进输出箱
7. **WATER_CLEANUP** — 打开并关闭红石块标记的陷阱箱，等待发射器清理地毯
8. **NEXT** — 队列里还有投影就继续，否则结束

每个阶段都有超时保护，异常会 `warn/error` 并停止（`stopOnError`）。

---

## 六、和原版的差异（重要）

| 项 | 原版（Meteor + Litematica） | 本插件 |
|---|---|---|
| 运行环境 | 客户端 | 代理号（无客户端） |
| 寻路 | Baritone（Meteor） | ZenithProxy 内置 Baritone 移植 |
| 放置 | Meteor Printer 批量放置 | `BARITONE.placeBlock` 逐格放置（自带走到射程内、自动换手持物） |
| 补货 | 展示框 + 箱子 + 快捷物品操作 | 展示框识别 + 容器 Shift 快速移动 |
| 清理残留 | 水流冲刷 + 破坏 | 直接破坏目标格上的错误方块（不依赖水流） |
| 物品整理 | 原版有「快捷物品操作」模块 | 地图阶段会丢弃多余地毯腾出补给空间；普通杂物仍不会自动整理 |
| 地图命名 | 铁砧 GUI 输入 | `RenameItem` 容器动作 |

**多张地图（8×8 之类）**

`myart_8x8` 这种是 8×8=64 个 `.litematic`，每张 128×128=16384 格全地毯。
插件会一张一张打印：打完 → 画图 → 锁图 → 改名 → 入库 → 下一张。
总量约 105 万次放置，即使开快速放置也要按「天」算，建议先用单张试跑。

**已知限制**

- 逐格放置：射程内且手持颜色正确时走「快速放置」（直接右键，`fastPlace=true`），否则交给寻路器走过去再放。
- 地图阶段若背包被已铺完的地毯占满，会丢弃地毯腾出空位；若被其他杂物占满，补货会停止并报错。
- 放置失败会重试并复查；复查时会加载未检查的区块。多轮后仍缺块会停止，不会绘图或入库。
- 不会自动攻击挡路的流浪商人等生物；插件会等待并重试，若目标仍被阻挡则报告坐标并停止。
- `printOnly` 只做打印，适合先验证平台和投影是否正确。
- 未实现「多张地图拼 2×2」的自动排布，一张投影对应一张地图。

---

## 七、自己重新构建

需要 JDK 21（本项目已把 toolchain 设为 21）：

```bash
./gradlew build           # 产物在 build/libs/
./gradlew run             # 本地起一个 ZenithProxy 测试插件加载
```

`gradle.properties` 里可改：

```
plugin_version=2.9.6
plugin_name=ZenithMapArt
plugin_id=mapart-cartographer
mc=1.21.4
maven_group=com.xiaohe66.mapart
```

---

## 八、代码结构

```
com.xiaohe66.mapart
├── MapArtPlugin.java                     插件入口（@Plugin，注册 config/module/command）
├── MapArtConfig.java                     配置 POJO（JSON）
├── command/MapArtCommand.java            mapart 命令
├── module/CartographerModule.java         制图师状态机（扫描/打印/补货/画图/锁图/改名/入库）
└── litematic/
    ├── Nbt.java                           精简 NBT 读取器（gzip + 全类型）
    └── Litematic.java                     .litematic 解析（调色板 + 位数组，已按 Litematica 打包规则验证）
```
