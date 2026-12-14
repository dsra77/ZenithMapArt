# v6-lotus-merge — 吸取 LotusZenith 优点的实验分支

基于 `v5-current`（1.1.3）复制，版本号 **2.0.0**，反编译对比后只挑「投入产出比最高」的三条优点合并。
**本分支未上传、未部署**，产物仅在 `build/libs/ZenithMapArt-2.0.0.jar`。

---

## 已合并（3 项）

### 1. 进度持久化（对照 `lotus-zenith-progress.txt`）
- 新增 `PROGRESS_FILE = plugins/config/mapart-progress.txt`，记录**当前正在打印的投影路径**、总格数、写入时间。
- `start()` 时会先读进度文件：若该投影仍在队列里，就**插到队首**优先续打。
- 加载该投影后调用 `refillForVerify()`，用**世界实际方块**裁掉已铺好的格子，`placedCount = totalTargets - missing`，只补缺的。
- 入库并记录 completed 后删除进度文件。
- 与竞品的区别：竞品存 `tile/row/point`，我们存“投影名 + 以世界为准”，不依赖严格顺序（我们的 `deferTarget` 会打乱顺序，存索引反而不安全）。

### 2. CacheFix（对照 `PlacementEngine.cacheFixes`）
- 新增 `record CacheFix(pos, stateId, dueTick)` 与 `cacheFixes` 列表。
- 每次 `BARITONE.placeBlock` 成功确认后，把该格登记为待修复（`dueTick = stateTicks + 20`）。
- 20 tick 后若本地缓存仍是空气/不同 stateId，就 `World.setBlockState(x,y,z,stateId)` 直接补正缓存。
- 解决两个真实问题：日志里同一坐标连续 2~3 条 `Placed block`（服务端没回方块更新 → 模块重发）、以及 verify 阶段把已放好的格误判为缺失。

### 3. 入库 3 tick 稳定确认（对照 `CHEST_DEPOSIT`）
- `tickDeposit` 原先是“看到一次满足就判定成功”，现改为**连续 3 tick 都满足**（`depositConfirmTicks`）才算转移完成，单次丢包/延迟不再误判。
- 确认失败时计数器归零，继续等到 60 tick 超时才 `failRecover`。

---

## 未合并（后续候选）

| 竞品能力 | 为什么先不做 |
|---|---|
| 终检分片 `finalScanBudget=1024/tick` | 我们 `refillForVerify()` 扫 16384 格是一次性循环，实测开销不大；真正缺的是“未知区块走过去加载”，单独做更划算 |
| `gaps` / `repair` / `clean` 命令 | 独立功能，改动面在命令层，适合单独一轮 |
| 空格化打印机 `PrinterModule`（platform / antispaw 模式） | 与地图画目标无关，属于扩展功能 |
| `blocksPerTick=2 + autoWalk` 边走边放 | 需要重写放置调度，风险高；应先修“封包放置命中率” |
| 平台偏移量配置化（`centerOffset`/`endingOffset`） | 我们已用制图台锚定，比填坐标更省事，不回退 |

---

## 构建

```bash
cd ZenithMapArt
./gradlew build --offline
# 产物: build/libs/ZenithMapArt-2.0.0.jar
```

## 首次试用注意

1. 由于版本号变了（2.0.0），部署时必须把 `plugins/ZenithMapArt-1.1.3.jar` 移出，否则同 plugin id 双加载。
2. 进度文件写在 `plugins/config/mapart-progress.txt`；想强制从头打某张图，删掉它即可。
3. CacheFix 会“相信”自己的放置结果并补正本地缓存 —— 若服务端确实拒绝了某次放置，该格会被掩盖，靠最终 verify 的区块实际读取兜底（与竞品同样的取舍）。
