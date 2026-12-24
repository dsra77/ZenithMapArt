package com.dsra77.zenithmapart.module;

import com.github.rfresh2.EventConsumer;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.zenith.cache.data.entity.Entity;
import com.zenith.cache.data.inventory.Container;
import com.zenith.feature.inventory.InventoryActionRequest;
import com.zenith.feature.inventory.actions.ClickItem;
import com.zenith.feature.inventory.actions.CloseContainer;
import com.zenith.feature.inventory.actions.MoveToHotbarSlot;
import com.zenith.feature.inventory.actions.RenameItem;
import com.zenith.feature.inventory.actions.SetHeldItem;
import com.zenith.feature.inventory.actions.ShiftClick;
import com.zenith.feature.inventory.util.InventoryUtil;
import com.zenith.feature.pathfinder.PathingRequestFuture;
import com.zenith.feature.pathfinder.goals.GoalBlock;
import com.zenith.feature.pathfinder.goals.GoalNear;
import com.zenith.feature.player.ClickResult.RightClickResult;
import com.zenith.feature.player.ClickTarget;
import com.zenith.feature.player.Input;
import com.zenith.feature.player.InputRequest;
import com.zenith.feature.player.InputRequestFuture;
import com.zenith.feature.player.RotationHelper;
import com.zenith.feature.player.raycast.BlockOrEntityRaycastResult;
import com.zenith.feature.player.raycast.BlockRaycastResult;
import com.zenith.feature.player.raycast.RayIntersection;
import com.zenith.module.api.Module;
import com.zenith.mc.block.Block;
import com.zenith.mc.block.BlockPos;
import com.zenith.mc.block.BlockRegistry;
import com.zenith.mc.block.Direction;
import com.zenith.mc.item.ItemData;
import com.zenith.mc.item.ItemRegistry;
import com.dsra77.zenithmapart.MapArtConfig;
import com.dsra77.zenithmapart.MapArtPlugin;
import com.dsra77.zenithmapart.litematic.Litematic;
import com.dsra77.zenithmapart.util.SchematicFinder;
import net.kyori.adventure.text.Component;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.Hand;
import org.geysermc.mcprotocollib.protocol.data.game.entity.type.EntityType;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.MoveToHotbarAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ContainerActionType;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ContainerType;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ClickItemAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.DropItemAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ShiftClickItemAction;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.ServerboundContainerClickPacket;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import org.geysermc.mcprotocollib.protocol.data.game.item.component.DataComponentTypes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import it.unimi.dsi.fastutil.ints.Int2ObjectArrayMap;
import java.util.TreeMap;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.BARITONE;
import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.INVENTORY;
import static com.zenith.Globals.INPUTS;
import static com.zenith.Globals.MODULE;

/**
 * Cartographer / map art printer.
 *
 * <p>The bot reproduces a carpet map art from a Litematica schematic on top of a 128x128
 * printing platform, then draws, locks and (optionally) renames the maps and stores them
 * in the output chest.</p>
 *
 * <p>Platform layout expected:</p>
 * <ul>
 *     <li>a flat 128x128 platform aligned to a map region, the bot stands on it</li>
 *     <li>item frames on chests/barrels around the platform:</li>
 *     <ul>
 *         <li>frame holding an empty map -&gt; map supply chest</li>
 *         <li>frame holding a filled map -&gt; finished map output chest</li>
 *         <li>frame holding a carpet -&gt; supply chest for that carpet colour</li>
 *     </ul>
 *     <li>a cartography table and an anvil near the map centre</li>
 * </ul>
 */
public class CartographerModule extends Module {

    /** side length of one map region */
    private static final int REGION = 128;

    private enum State {
        IDLE,
        SCAN,
        PRINT,
        RESTOCK,
        DRAW,
        LOCK,
        RENAME,
        DEPOSIT,
        WATER_CLEANUP,
        NEXT,
        ERROR
    }

    private record Target(BlockPos pos, Block block, ItemData item, String name) {
    }

    private record Supply(String blockName, ItemData item, List<BlockPos> containers) {
    }

    private static final double CHEST_TOP_HEIGHT = 0.875;

    private record TopFaceClickTarget(BlockPos pos) implements ClickTarget {
        @Override
        public BlockOrEntityRaycastResult raycast(double blockReach, double entityReach) {
            // Use the marker frame to locate the chest, then interact only with the block.
            var hit = new BlockRaycastResult(true,
                pos.x(), pos.y(), pos.z(),
                new RayIntersection(pos.x() + 0.5, pos.y() + CHEST_TOP_HEIGHT, pos.z() + 0.5, Direction.UP),
                BlockRegistry.TRAPPED_CHEST);
            return BlockOrEntityRaycastResult.wrap(hit);
        }
    }

    // ---- session state ---------------------------------------------------
    private State state = State.IDLE;
    private int originX;
    private int originY;
    private int originZ;
    private BlockPos center;
    private BlockPos mapSupplyPos;
    private BlockPos outputPos;
    private BlockPos waterCleanupPos;
    private BlockPos cartographyPos;
    private BlockPos anvilPos;
    private final Map<String, Supply> supply = new LinkedHashMap<>();
    /** every supply chest any item frame points at, used to probe chests whose colour is unknown */
    private final List<BlockPos> probeBoxes = new ArrayList<>();
    /** chests of the supply area the current restock trip is working in */
    private final List<BlockPos> tripArea = new ArrayList<>();
    private BlockPos tripAnchor;
    /** areas already visited during this trip, so a full area is not entered twice */
    private final Set<BlockPos> visitedAreaBoxes = new HashSet<>();
    /** anchor the accumulated supply boxes belong to; a new anchor restarts the scan */
    private BlockPos scanAnchor;
    /** position in {@link #SCAN_STOPS} the chunk-loading walk is heading to */
    private int scanStopIndex;
    /** true while the rim walk is running to force-load the chunks a scan is missing */
    private boolean scanWalking;
    private int scanStopWait;
    private int scanRounds;
    private int scanWalkTicks;
    private int scanTableRetryTicks;
    private int scanNoTableWaitTicks;
    /** rim stops relative to the map centre, walked when a scan comes back incomplete */
    private static final int[][] SCAN_STOPS = {
        {-56, -56}, {56, -56}, {56, 56}, {-56, 56}, {-56, 0}, {56, 0}, {0, -56}, {0, 56}, {0, 0}
    };
    /** true when the next scan pass is the first one after rejoining / restarting */
    private boolean resumePrint;
    /** schematic recorded in the progress file, resumed after a proxy restart */
    private String resumeFromDisk;
    private static final Path PROGRESS_FILE = Path.of("plugins", "config", "mapart-progress.txt");
    /**
     * JSON snapshot consumed by the WebUI plugin (GET /api/mapart/status).
     * Written atomically so the WebUI never reads a half-written file.
     */
    private static final Path STATUS_FILE = Path.of("plugins", "config", "mapart-status.json");
    private static final Gson STATUS_GSON = new GsonBuilder().serializeNulls().create();
    private int statusSnapshotTicks;
    private List<String> statusNamesCache = List.of();
    private String statusNamesCacheKey = "";
    private long statusNamesCachedAt;
    private final Map<String, String> statusCompletionStamp = new HashMap<>();
    private final Map<String, Boolean> statusCompletionCache = new HashMap<>();
    private boolean statusFinishedPackage;

    private final Deque<String> schematicQueue = new ArrayDeque<>();
    private String currentName = "";
    private String currentSchematicPath = "";
    private boolean cleanBeforeStart;
    private boolean initialCleanup;
    private boolean mapDeposited;
    /** Boxes whose contents were checked or which could not be opened on this trip. */
    private final Set<BlockPos> attemptedSupplyBoxes = new HashSet<>();
    /** 一次补给里换过几个区域，超过上限就放弃本趟，避免满地图绕路 */
    private int areaSwitchesThisTrip;
    private final List<Target> remaining = new ArrayList<>();
    private final List<Target> allTargets = new ArrayList<>();
    private int verifyPasses;
    private int totalTargets;

    private PathingRequestFuture pending;
    private int pendingTicks;
    private int stateTicks;
    private int waitTicks;
    private BlockPos activeSupplyPos;
    private ItemData restockItem;
    private int takeOnePhase;
    private int takeOneWaited;
    private int takeOneCursorBefore;
    private int takeOneChestSlot = -1;
    private int takeOnePlayerSlot = -1;
    private final java.util.ArrayDeque<Take> clickQueue = new java.util.ArrayDeque<>();

    /** one queued shift-click: the chest slot and the item the slot must still hold */
    private record Take(int slot, int itemId) {
    }

    private final java.util.ArrayDeque<Integer> dropQueue = new java.util.ArrayDeque<>();
    /** 腾位时把多余地毯"放回箱子"而不是丢地上（丢地上会被 bot 自己捡回来） */
    private final java.util.ArrayDeque<Integer> returnQueue = new java.util.ArrayDeque<>();
    /** 丢弃后需要后退的 tick 数与丢弃时所在的位置 */
    private int dropRetreatTicks;
    /** 腾位流程：1=关箱 2=转身 3=丢 4=重新开箱 */
    private int freeStage;
    private final java.util.ArrayDeque<Integer> freeSlotQueue = new java.util.ArrayDeque<>();
    private int freeStageTicks;
    private double dropRetreatX, dropRetreatZ;
    private final java.util.ArrayDeque<ItemData> preloadQueue = new java.util.ArrayDeque<>();
    private boolean preloading;
    private com.zenith.util.RequestFuture pendingInv;
    private int pendingInvTicks;
    private int chainedRestocks;
    private final java.util.Set<String> failedRestock = new java.util.HashSet<>();
    /** 颜色 -> 解禁 tick；到期后允许再次尝试，避免整张图后半程都不去补这个颜色 */
    private final Map<String, Integer> failedRestockUntil = new HashMap<>();
    private int pendingCloseTicks;
    private int restockPhase;
    private int dropRounds;
    /** frozen-visit watchdog for the restock stage (activity based, never wall clock) */
    private int lastRestockPhase = -1;
    private int lastRestockClicks = -1;
    private int lastRestockDrops = -1;
    private int lastRestockProgressTick;
    private double lastRestockX = Double.NaN;
    private double lastRestockZ = Double.NaN;
    /** the current restock visit takes nothing and must just close the chest again */
    private boolean abortRestock;
    private int clickTicks;
    private int retries;
    private State restockReturnState = State.PRINT;
    private int failureCount;
    private String lastMessage = "";
    /** clicks for one restock visit are planned exactly once */
    private boolean restockPlanned;
    /** item ids the current visit is fetching, used to verify that something really arrived */
    private final Set<Integer> plannedItems = new HashSet<>();
    /** consecutive errors the cartographer recovered from without human help */
    private int recoverableFailures;
    /** automatic restarts used after the run landed in ERROR */
    private int errorRestarts;
    /** best "missing blocks" count seen by the verify passes, to detect real progress */
    private int lastVerifyMissing = Integer.MAX_VALUE;
    private int verifyNoImprovement;
    private BlockPos sneakedPlacementPos;
    private int sneakedPlacementPhase;
    private int sneakedPlacementTicks;
    private BlockPos fastGiveUpPos;
    private int fastCycles;
    private long lastClickTick = -100L;
    /** tick of the last placement / movement, used by the print-stage watchdog */
    private int lastProgressTick;
    /** 只在"从世界确认铺成一格"时更新；stall 看门狗不会动它，供自愈判断用 */
    private long lastRealProgressTick;
    private long sessionTick;
    private long nextFoodRestockTick;
    private long nextTotemRestockTick;
    private int progressSinceLog;
    private int stallRecoveries;
    private double lastWatchX = Double.NaN;
    private double lastWatchZ = Double.NaN;
    private BlockPos stuckTargetPos;
    private int stuckTargetTicks;
    private int invBusyTicks;
    /** ticks to stay away from the inventory after a request that never reported completion */
    private int invCooldownTicks;
    private BlockPos carpetWaypoint;
    private BlockPos carpetRouteTarget;
    private int carpetWaypointTicks;
    private final Map<BlockPos, Integer> placementRecoveries = new HashMap<>();
    private final java.util.Set<BlockPos> blockedWaypoints = new java.util.HashSet<>();
    private boolean repositionForRetry;
    private int unstuckTicks;
    private int unstuckPhase;
    private int pillarTicks;
    private int pillarBase;
    private int pillarCount;
    private boolean pillarPlaced;
    private Target inFlight;
    private long confirmationDeadline;
    private BlockPos returnAfterRestock;
    private boolean returningToPrint;
    private BlockPos stepAsideGoal;
    private int stepAsideTicks;
    /** tick of the last path request for the current step-aside goal (debounce) */
    private int stepAsidePathTick;
    /** how often a target had to be deferred, to avoid cycling forever */
    private final Map<BlockPos, Integer> deferCounts = new HashMap<>();
    private final Deque<BlockPos> restockWalk = new ArrayDeque<>();
    private BlockPos restockWalkTarget;
    private int restockWalkStuck;
    private double restockWalkX = Double.NaN, restockWalkZ = Double.NaN;
    /** how many times the level route failed, so the pathfinder can take over */
    private int restockWalkFails;
    /** position watchdog so a chest is only clicked once the bot stands still */
    private double stillX = Double.NaN, stillZ = Double.NaN;
    private int stillTicks;

    // ---- config helper ---------------------------------------------------
    private MapArtConfig.Cartographer cfg() {
        return MapArtPlugin.CONFIG.cartographer;
    }

    private void debugLog(String msg, Object... args) {
        if (cfg().debug) {
            debug(msg, args);
        }
    }

    // =====================================================================
    // lifecycle
    // =====================================================================

    @Override
    public boolean enabledSetting() {
        return MapArtPlugin.CONFIG.cartographer.enabled;
    }

    @Override
    public List<EventConsumer<?>> registerEvents() {
        return List.of(
            of(com.zenith.event.client.ClientBotTick.class, this::onTick),
            of(com.zenith.event.client.ClientBotTick.class, -9999, this::applyPrintSneak),
            of(com.zenith.event.client.ClientBotTick.Starting.class, this::onBotStarting)
        );
    }

    @Override
    public void onEnable() {
        if (!CACHE.getPlayerCache().isAlive()) {
            warn("player is not alive, waiting for the next tick cycle");
        }
        stateTicks = 0;
        autoStartPending = cfg().enabled;
    }

    @Override
    public void onDisable() {
        if (pending != null) {
            BARITONE.stop();
            pending = null;
        }
        remaining.clear();
        supply.clear();
        probeBoxes.clear();
        setForcedSneak(false);
        state = State.IDLE;
        autoStartPending = false;
    }

    private void onBotStarting(com.zenith.event.client.ClientBotTick.Starting event) {
        // Never wipe the printed progress on a reconnect / respawn / dimension change: keep the
        // schematic, the remaining targets and the counters and just re-verify the platform.
        if (state == State.IDLE || state == State.NEXT || (allTargets.isEmpty() && schematicQueue.isEmpty())) {
            return;
        }
        inFlight = null;
        freeStage = 0;
        freeSlotQueue.clear();
        returningToPrint = false;
        lastWalkGoal = null;
        warn("bot tick restarted in state {}, resuming the session instead of resetting", state);
        pending = null;
        pendingTicks = 0;
        pendingInv = null;
        pendingInvTicks = 0;
        clickQueue.clear();
        dropQueue.clear();
        dropRounds = 0;
        restockPlanned = false;
        restockPhase = 0;
        restockItem = null;
        activeSupplyPos = null;
        abortRestock = false;
        takeOnePhase = 0;
        chainedRestocks = 0;
        BARITONE.stop();
        setForcedSneak(false);
        waitTicks = 40;
        if (allTargets.isEmpty() || mapDeposited || initialCleanup) {
            resumePrint = false;
            setState(State.SCAN);
            return;
        }
        resumePrint = true;
        setState(State.SCAN);
    }

    private void resetSession() {
        mapDeposited = false;
        inFlight = null;
        batchAttempts.clear();
        freeSlotQueue.clear();
        freeStage = 0;
        lastRealProgressTick = sessionTick;
        nextFoodRestockTick = 0;
        nextTotemRestockTick = 0;
        nextExperienceRestockTick = 0;
        baselineCaptured = false;
        baselineCaptureTicks = 0;
        baselineItems.clear();
        junkWarned.clear();
        remaining.clear();
        pending = null;
        pendingTicks = 0;
        stateTicks = 0;
        waitTicks = 0;
        restockPhase = 0;
        restockItem = null;
        activeSupplyPos = null;
        restockPlanned = false;
        abortRestock = false;
        recoverableFailures = 0;
        errorRestarts = 0;
        lastVerifyMissing = Integer.MAX_VALUE;
        verifyNoImprovement = 0;
        verifyPasses = 0;
        resumePrint = false;
        tripArea.clear();
        tripAnchor = null;
        visitedAreaBoxes.clear();
        attemptedSupplyBoxes.clear();
        scanStopIndex = 0;
        sneakedPlacementPos = null;
        sneakedPlacementPhase = 0;
        sneakedPlacementTicks = 0;
        setForcedSneak(false);
        BARITONE.stop();
        state = schematicQueue.isEmpty() ? State.IDLE : State.SCAN;
    }

    // =====================================================================
    // public control surface (used by the command)
    // =====================================================================

    /** (re)starts a session with the configured schematic list. */
    public String start() {
        MapArtConfig.Cartographer c = cfg();
        schematicQueue.clear();
        List<String> unresolved = new ArrayList<>();
        List<String> names = SchematicFinder.resolve(c.schematicDir, c.schematics, unresolved);
        for (String name : names) {
            if (!isCompletedSchematic(name)) schematicQueue.add(name);
        }
        for (String missing : unresolved) {
            warn("schematic not found in {}: {}", c.schematicDir, missing);
        }
        // resume the map that was being printed when the proxy stopped, before anything else
        resumeFromDisk = readProgressSchematic();
        if (resumeFromDisk != null) {
            if (schematicQueue.remove(resumeFromDisk)) {
                schematicQueue.addFirst(resumeFromDisk);
                info("resuming the unfinished map [{}] from the progress file", resumeFromDisk);
            } else {
                info("progress file points at [{}] which is not in the queue (already done?), ignoring",
                    resumeFromDisk);
                resumeFromDisk = null;
            }
        }
        resetSession();
        if (!schematicQueue.isEmpty()) {
            state = State.SCAN;
            writeStatusSnapshot();
            return "queued " + schematicQueue.size() + " schematic(s)"
                + (unresolved.isEmpty() ? "" : ", " + unresolved.size() + " missing");
        }
        return "no schematics found (dir=" + c.schematicDir + ", spec=" + c.schematics + ")";
    }

    public String startWithCleanup() {
        String result = start();
        if (!schematicQueue.isEmpty()) cleanBeforeStart = true;
        return result;
    }

    public void stop() {
        autoStartPending = false;
        shelfStop();
    }

    private void shelfStop() {
        cleanBeforeStart = false;
        initialCleanup = false;
        BARITONE.stop();
        pending = null;
        schematicQueue.clear();
        remaining.clear();
        resetSneakedPlacement();
        lastWalkGoal = null;
        carpetWaypoint = null;
        carpetRouteTarget = null;
        carpetWaypointTicks = 0;
        placementRecoveries.clear();
        blockedWaypoints.clear();
        repositionForRetry = false;
        returnAfterRestock = null;
        returningToPrint = false;
        fastGiveUpPos = null;
        fastCycles = 0;
        stuckTargetPos = null;
        stuckTargetTicks = 0;
        setForcedSneak(false);
        state = State.IDLE;
        writeStatusSnapshot();
    }

    /**
     * Build a 1-3 block pillar under the bot: jump, then place a full block in the cell it just
     * left. Used when it ends up in a one block wide hole it can not walk out of.
     */
    public String pillar() {
        if (!hasItem(ItemRegistry.ANVIL)) {
            return "no anvil (full block) in the inventory to pillar with";
        }
        hold(ItemRegistry.ANVIL);
        pillarBase = (int) Math.floor(BOT.getY());
        pillarPlaced = false;
        pillarCount = 0;
        pillarTicks = 160;
        return "pillaring from y=" + pillarBase;
    }

    /** dump the blocks around the bot - used when it refuses to move */
    public String where() {
        int fx = (int) Math.floor(BOT.getX());
        int fy = (int) Math.floor(BOT.getY());
        int fz = (int) Math.floor(BOT.getZ());
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%.2f,%.2f,%.2f onGround=%s sneaking=%s pose=%s yaw=%.1f pitch=%.1f"
                + " sleeping=%s vehicle=%s health=%.1f food=%d",
            BOT.getX(), BOT.getY(), BOT.getZ(), BOT.isOnGround(),
            CACHE.getPlayerCache().isSneaking(), BOT.getPose(), BOT.getYaw(), BOT.getPitch(),
            CACHE.getPlayerCache().getThePlayer().isSleeping(),
            CACHE.getPlayerCache().getThePlayer().getVehicleId(),
            CACHE.getPlayerCache().getThePlayer().getHealth(),
            CACHE.getPlayerCache().getThePlayer().getFood()));
        String[][] dirs = {{"feet", "0"}, {"head", "1"}, {"below", "-1"},
            {"N", "n"}, {"S", "s"}, {"E", "e"}, {"W", "w"},
            {"N+1", "n1"}, {"S+1", "s1"}, {"E+1", "e1"}, {"W+1", "w1"}};
        for (String[] d : dirs) {
            BlockPos p;
            switch (d[1]) {
                case "0" -> p = new BlockPos(fx, fy, fz);
                case "1" -> p = new BlockPos(fx, fy + 1, fz);
                case "-1" -> p = new BlockPos(fx, fy - 1, fz);
                case "n" -> p = new BlockPos(fx, fy, fz - 1);
                case "s" -> p = new BlockPos(fx, fy, fz + 1);
                case "e" -> p = new BlockPos(fx + 1, fy, fz);
                case "w" -> p = new BlockPos(fx - 1, fy, fz);
                case "n1" -> p = new BlockPos(fx, fy + 1, fz - 1);
                case "s1" -> p = new BlockPos(fx, fy + 1, fz + 1);
                case "e1" -> p = new BlockPos(fx + 1, fy + 1, fz);
                default -> p = new BlockPos(fx - 1, fy + 1, fz);
            }
            Block b = blockAt(p);
            sb.append(", ").append(d[0]).append('=').append(b == null ? "unloaded" : b.name());
        }
        return sb.toString();
    }

    /** try to wiggle free: jump + walk in all four directions for a few seconds each */
    public String unstuck() {
        if (unstuckTicks > 0) {
            return "already unsticking (" + unstuckTicks + " ticks left)";
        }
        unstuckTicks = 80;
        unstuckPhase = 0;
        return "unsticking at " + String.format("%.1f,%.1f,%.1f", BOT.getX(), BOT.getY(), BOT.getZ());
    }

    public String status() {
        StringBuilder sb = new StringBuilder();
        sb.append("state=").append(state);
        if (!currentName.isEmpty()) {
            sb.append(", schematic=").append(currentName);
        }
        if (totalTargets > 0 && state != State.IDLE) {
            sb.append(", progress=").append(totalTargets - remaining.size()).append('/').append(totalTargets);
        }
        if (!remaining.isEmpty()) {
            BlockPos target = remaining.get(0).pos();
            sb.append(", target=").append(target.x()).append(',').append(target.y()).append(',').append(target.z());
        }
        sb.append(", pos=").append(String.format("%.2f,%.2f,%.2f", BOT.getX(), BOT.getY(), BOT.getZ()));
        if (center != null) {
            sb.append(", center=").append(center.x()).append(',').append(center.y()).append(',').append(center.z());
        }
        if (!supply.isEmpty()) {
            sb.append(", supplies=").append(supply.size());
        }
        sb.append(", openContainer=").append(CACHE.getPlayerCache().getInventoryCache().getOpenContainerId());
        sb.append(", freeSlots=").append(freeSlots());
        sb.append(", inv=").append(inventorySummary());
        sb.append(", sneaking=").append(BOT.isSneaking());
        if (state == State.PRINT) {
            sb.append(", printTicks=").append(stateTicks)
                .append(", placementPhase=").append(sneakedPlacementPhase)
                .append(", clickWait=").append(Math.max(0L, 2L - (stateTicks - lastClickTick)))
                .append(", returning=").append(returningToPrint)
                .append(", waypoint=").append(carpetWaypoint);
        }
        if (activeSupplyPos != null) {
            sb.append(", supplyDist=").append(String.format("%.1f", distanceTo(activeSupplyPos)));
        }
        if (!lastMessage.isEmpty()) {
            sb.append(", last=\"").append(lastMessage).append('"');
        }
        return sb.toString();
    }

    public int remaining() {
        return remaining.size();
    }

    public String currentSchematic() {
        return currentName;
    }

    /** names of the .litematic files in the configured folder, natural sorted */
    public List<String> availableSchematics() {
        return SchematicFinder.list(cfg().schematicDir);
    }

    /** resolves the configured list without starting a session, for `mapart plan` */
    public List<String> plannedSchematics() {
        return SchematicFinder.resolve(cfg().schematicDir, cfg().schematics, null);
    }

    // =====================================================================
    // status snapshot for WebUI (plugins/config/mapart-status.json)
    // =====================================================================

    /**
     * Writes a JSON snapshot of the current print progress for the WebUI plugin. Called every
     * second from the tick loop and on every state change; the WebUI serves it at
     * {@code GET /api/mapart/status}. Failures are swallowed so a read-only status file can
     * never interfere with printing.
     */
    public void writeStatusSnapshot() {
        if (MapArtPlugin.CONFIG == null || MapArtPlugin.CONFIG.cartographer == null) return;
        try {
            MapArtConfig.Cartographer c = cfg();
            long now = System.currentTimeMillis();
            List<String> names;
            boolean finishedPackage = false;
            String cacheKey = c.schematicDir + "|" + c.schematics;
            if (!cacheKey.equals(statusNamesCacheKey) || now - statusNamesCachedAt > 15_000L) {
                names = new ArrayList<>(SchematicFinder.resolve(c.schematicDir, c.schematics, null));
                if (names.isEmpty() && c.schematics != null) {
                    String spec = c.schematics.trim();
                    if (!spec.isEmpty() && !spec.contains(",") && !spec.contains("*") && !spec.contains("?")) {
                        Path overDir = Paths.get(c.schematicDir, spec + "-over");
                        if (Files.isDirectory(overDir)) {
                            try (java.util.stream.Stream<Path> overFiles = Files.list(overDir)) {
                                List<String> renamed = new ArrayList<>();
                                for (Path f : overFiles.toList()) {
                                    String n = f.getFileName().toString();
                                    if (Files.isRegularFile(f) && n.toLowerCase().endsWith(".litematic")) {
                                        renamed.add(spec + "-over/" + n.substring(0, n.length() - 10));
                                    }
                                }
                                if (!renamed.isEmpty()) {
                                    java.util.Collections.sort(renamed);
                                    names = renamed;
                                    finishedPackage = true;
                                }
                            }
                        }
                    }
                }
                if (!cacheKey.equals(statusNamesCacheKey) || !names.isEmpty()) {
                    statusNamesCache = names;
                } else {
                    names = statusNamesCache;
                }
                statusNamesCacheKey = cacheKey;
                statusNamesCachedAt = now;
                statusFinishedPackage = finishedPackage;
            } else {
                names = statusNamesCache;
                finishedPackage = statusFinishedPackage;
            }

            int completed = 0;
            for (String name : names) {
                if (finishedPackage || completedCached(name)) completed++;
            }

            boolean active = state != State.IDLE && !currentName.isEmpty() && totalTargets > 0;
            int placed = 0;
            if (active) {
                placed = mapDeposited ? totalTargets
                    : Math.max(0, Math.min(totalTargets, totalTargets - remaining.size()));
            }

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("schema", 1);
            root.put("updatedAt", now);
            root.put("updatedAtText", java.time.LocalDateTime.now().withNano(0).toString().replace('T', ' '));
            root.put("enabled", c.enabled);
            root.put("state", state.name());
            root.put("stateTicks", stateTicks);
            root.put("lastMessage", lastMessage == null ? "" : lastMessage);

            Map<String, Object> current = null;
            if (active) {
                current = new LinkedHashMap<>();
                current.put("name", currentName);
                current.put("path", currentSchematicPath);
                current.put("placed", placed);
                current.put("total", totalTargets);
                current.put("remaining", Math.max(0, totalTargets - placed));
                current.put("percent", totalTargets > 0 ? Math.round(placed * 1000.0 / totalTargets) / 10.0 : 0.0);
                current.put("deposited", mapDeposited);
            }
            root.put("current", current);

            int total = Math.max(names.size(), completed + (active ? 1 : 0) + schematicQueue.size());
            double doneFraction = completed + (active && totalTargets > 0 ? (double) placed / totalTargets : 0.0);
            Map<String, Object> job = new LinkedHashMap<>();
            job.put("schematicDir", c.schematicDir);
            job.put("schematics", c.schematics == null ? "" : c.schematics);
            job.put("autoRename", c.autoRename);
            job.put("printOnly", c.printOnly);
            job.put("total", total);
            job.put("completed", Math.min(completed, total));
            job.put("currentIndex", active ? Math.min(total, completed + 1) : Math.min(completed, total));
            job.put("overallPercent", total > 0 ? Math.round(doneFraction * 1000.0 / total) / 10.0 : 0.0);
            job.put("finishedPackage", finishedPackage);
            job.put("pending", new ArrayList<>(schematicQueue));
            root.put("job", job);

            try {
                Map<String, Object> pos = new LinkedHashMap<>();
                pos.put("x", Math.round(BOT.getX() * 100.0) / 100.0);
                pos.put("y", Math.round(BOT.getY() * 100.0) / 100.0);
                pos.put("z", Math.round(BOT.getZ() * 100.0) / 100.0);
                root.put("position", pos);
            } catch (Exception ignored) {
                root.put("position", null);
            }
            try {
                root.put("freeSlots", freeSlots());
            } catch (Exception ignored) {
                root.put("freeSlots", null);
            }
            root.put("supplies", supply.size());

            Files.createDirectories(STATUS_FILE.getParent());
            Path temporary = Files.createTempFile(STATUS_FILE.getParent(), "mapart-status-", ".tmp");
            try {
                Files.writeString(temporary, STATUS_GSON.toJson(root));
                Files.move(temporary, STATUS_FILE, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (Exception e) {
            debugLog("could not write mapart status snapshot: {}", e.toString());
        }
    }

    /** completion check cached by marker/file timestamps so the 1 Hz snapshot does not re-hash schematics */
    private boolean completedCached(String name) {
        Path marker = completionMarker(name);
        if (marker == null || !Files.isRegularFile(marker)) return false;
        try {
            Path file = Paths.get(cfg().schematicDir).resolve(name + ".litematic");
            String stamp = Files.getLastModifiedTime(file).toMillis() + ":" + Files.size(file)
                + ":" + Files.getLastModifiedTime(marker).toMillis() + ":" + Files.size(marker);
            String previous = statusCompletionStamp.get(name);
            if (stamp.equals(previous) && statusCompletionCache.containsKey(name)) {
                return statusCompletionCache.get(name);
            }
            boolean done = isCompletedSchematic(name);
            statusCompletionStamp.put(name, stamp);
            statusCompletionCache.put(name, done);
            return done;
        } catch (Exception e) {
            return false;
        }
    }

    // =====================================================================
    // tick
    // =====================================================================

    // InputManager consumes its selected request at priority -10000. Mutate the selected
    // input immediately before then so pathfinder clicks and rotations keep their futures.
    private static final java.lang.reflect.Field SELECTED_INPUT_REQUEST;
    private static final java.lang.reflect.Field REQUEST_INPUT;
    static {
        try {
            SELECTED_INPUT_REQUEST = com.zenith.feature.player.InputManager.class
                .getDeclaredField("currentMovementInputRequest");
            REQUEST_INPUT = InputRequest.class.getDeclaredField("input");
            SELECTED_INPUT_REQUEST.setAccessible(true);
            REQUEST_INPUT.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private void applyPrintSneak(com.zenith.event.client.ClientBotTick event) {
        if (state != State.PRINT || returningToPrint || pillarTicks > 0 || unstuckTicks > 0
            || !CACHE.getPlayerCache().isAlive() || sessionTick > interactiveSneakHoldUntil) return;
        synchronized (INPUTS) {
            try {
                if (!INPUTS.hasActiveRequest()) {
                    if (sessionTick <= interactiveSneakHoldUntil) holdSneakLate();
                    return;
                }
                InputRequest request = (InputRequest) SELECTED_INPUT_REQUEST.get(INPUTS);
                Input input = request.input();
                if (input == null) {
                    input = new Input();
                    REQUEST_INPUT.set(request, input);
                }
                // Sneak only while placing on an interactive block. Applying it to every
                // stationary print tick made normal carpet placement stall in a crouch loop.
                input.sneaking = input.sneaking || input.rightClick
                    || sessionTick <= interactiveSneakHoldUntil;
            } catch (IllegalAccessException e) {
                warn("could not preserve print sneak input: {}", e.toString());
            }
        }
    }

    private void holdSneakLate() {
        INPUTS.submit(InputRequest.builder().owner(this)
            .input(Input.builder().sneaking(true).build())
            .priority(priority() - 1).build());
    }

    /** Track a frozen position. Recovery actions are handled by the staged watchdog below. */
    private void healPositionDesync() {
        if (Math.abs(BOT.getX() - stillX) > 0.02 || Math.abs(BOT.getZ() - stillZ) > 0.02) {
            stillX = BOT.getX();
            stillZ = BOT.getZ();
            frozenTicks = 0;
        } else {
            frozenTicks++;
        }
    }
    private void onTick(com.zenith.event.client.ClientBotTick event) {
        sessionTick++;
        if (++statusSnapshotTicks >= 20) {
            statusSnapshotTicks = 0;
            writeStatusSnapshot();
        }
        placedThisTick = 0;
        healPositionDesync();
        tickStuckRecovery();
        tickJunkDrop();
        if (Math.abs(BOT.getX() - lastTickX) > 0.02 || Math.abs(BOT.getZ() - lastTickZ) > 0.02) {
            lastMoveTick = stateTicks;
        }
        lastTickX = BOT.getX();
        lastTickZ = BOT.getZ();
        if (!CACHE.getPlayerCache().isAlive()) {
            return;
        }
        if (autoStartPending && state == State.IDLE) {
            autoStartPending = false;
            info("automatic mapart start: {}", start());
        }
        // Wait for the login inventory packets to settle before taking the baseline. Capturing
        // on the first live tick can record an empty inventory and misclassify carried items.
        if (state != State.IDLE && !baselineCaptured && ++baselineCaptureTicks >= 100
            && baselineCaptureTicks % 100 == 0) {
            captureInventoryBaseline();
        }
        if (pillarTicks > 0) {
            tickPillar();
            return;
        }
        if (unstuckTicks > 0) {
            tickUnstuck();
            return;
        }
        if (waitTicks > 0) {
            waitTicks--;
            return;
        }
        boolean inventoryIsBusy = inventoryBusy();
        // A carpet hotbar swap can be started as the bot leaves the supply area. Let the flat
        // return walk continue while that request is in flight; printing itself still waits for
        // the swap to finish when the return point is reached.
        if (inventoryIsBusy && !(state == State.PRINT && returningToPrint)) {
            invBusyTicks++;
            return;
        }
        invBusyTicks = 0;
        if (pendingCloseTicks > 0) {
            if (--pendingCloseTicks == 0) {
                closeContainer();
            }
            return;
        }
        if (!returnQueue.isEmpty() || !dropQueue.isEmpty() || !clickQueue.isEmpty()) {
            // the proxy executes one inventory action per request and cancels pending ones when a
            // new request arrives, so submit them strictly one at a time
            if (!dropQueue.isEmpty()) {
                submitNextDrop();
            } else {
                submitNextShiftClick();
            }
            return;
        }
        stateTicks++;
        if (tickSurvivalRestock()) {
            return;
        }
        switch (state) {
            case IDLE -> {
            }
            case SCAN -> tickScan();
            case PRINT -> tickPrint();
            case RESTOCK -> tickRestock();
            case DRAW -> tickDraw();
            case LOCK -> tickLock();
            case RENAME -> tickRename();
            case DEPOSIT -> tickDeposit();
            case WATER_CLEANUP -> tickWaterCleanup();
            case NEXT -> tickNext();
            case ERROR -> tickError();
        }
    }

    /** how often a dead run may restart itself before it stays stopped for a human */
    private static final int MAX_ERROR_RESTARTS = 60;
    /** ticks (5 minutes) in ERROR before the automatic restart fires */
    private static final int ERROR_RESTART_TICKS = 20 * 60 * 5;
    private static final int SURVIVAL_RESTOCK_COOLDOWN_TICKS = 20 * 60 * 5;
    private static final int GOLDEN_CARROT_RESERVE = 16;
    private static final int TOTEM_RESERVE = 2;

    /**
     * Unattended operation: after an unrecoverable error the module waits five minutes and then
     * restarts the run by itself, keeping the current map's progress. Three automatic restarts in
     * a row are allowed; after that it stays in ERROR so a human can look at it.
     */
    private void tickError() {
        if (stateTicks < ERROR_RESTART_TICKS) {
            return;
        }
        if (errorRestarts >= MAX_ERROR_RESTARTS) {
            if (stateTicks % (20 * 60 * 10) == 0) {
                warn("still in ERROR ({}), {} automatic restarts already used - run /mapart start"
                    + " once the problem is fixed", lastMessage, errorRestarts);
            }
            return;
        }
        errorRestarts++;
        warn("automatic restart {}/{} after error: {}", errorRestarts, MAX_ERROR_RESTARTS, lastMessage);
        pending = null;
        pendingTicks = 0;
        pendingInv = null;
        pendingInvTicks = 0;
        clickQueue.clear();
        dropQueue.clear();
        restockPlanned = false;
        restockPhase = 0;
        restockItem = null;
        activeSupplyPos = null;
        abortRestock = false;
        recoverableFailures = 0;
        scanRounds = 0;
        scanWalking = false;
        scanStopIndex = 0;
        scanStopWait = 0;
        scanWalkTicks = 0;
        setForcedSneak(false);
        BARITONE.stop();
        // keep the map: the scan stage re-verifies the platform, then the print stage fixes only
        // what is missing (or goes straight to drawing when the board is already complete)
        resumePrint = !allTargets.isEmpty() && !mapDeposited && !initialCleanup;
        waitTicks = 40;
        setState(State.SCAN);
    }

    /**
     * Keep a reserve of the survival items stored in the empty-map supply chest. Zenith's
     * AutoEat module handles eating from the inventory; this only replenishes its food reserve
     * and keeps at least two totems available.
     */
    private boolean tickSurvivalRestock() {
        if (state != State.PRINT && state != State.DRAW && state != State.LOCK
            && state != State.RENAME && state != State.DEPOSIT) {
            return false;
        }
        if (preloading || returningToPrint || pending != null || inFlight != null
            || pendingInv != null || containerOpen() || inventoryBusy()
            || !clickQueue.isEmpty() || !dropQueue.isEmpty() || !returnQueue.isEmpty()
            || freeStage != 0) {
            return false;
        }

        ItemData food = itemByName("golden_carrot");
        if (food != null && countItems(food) < GOLDEN_CARROT_RESERVE
            && sessionTick >= nextFoodRestockTick) {
            nextFoodRestockTick = sessionTick + SURVIVAL_RESTOCK_COOLDOWN_TICKS;
            if (mapSupplyPos == null) {
                warn("golden carrot reserve is low, but the empty-map supply chest is not known yet");
                return false;
            }
            info("golden carrot reserve is {}, restocking from the empty-map supply chest",
                countItems(food));
            startRestock(food, mapSupplyPos, state);
            return state == State.RESTOCK;
        }

        ItemData totem = itemByName("totem_of_undying");
        long totemsCarried = totem == null ? 0 : countTotems(totem);
        if (totem != null && totemsCarried < TOTEM_RESERVE
            && sessionTick >= nextTotemRestockTick) {
            nextTotemRestockTick = sessionTick + SURVIVAL_RESTOCK_COOLDOWN_TICKS;
            if (mapSupplyPos == null) {
                warn("fewer than two totems carried, but the empty-map supply chest is not known yet");
                return false;
            }
            info("carrying {} totem(s), restocking to two from the empty-map supply chest",
                totemsCarried);
            startRestock(totem, mapSupplyPos, state);
            return state == State.RESTOCK;
        }
        return false;
    }

    private void tickPillar() {
        pillarTicks--;
        int fx = (int) Math.floor(BOT.getX());
        int fz = (int) Math.floor(BOT.getZ());
        if (pillarTicks <= 0 || pillarCount >= 3) {
            info("pillar finished at {} ({} blocks placed)",
                String.format("%.1f,%.1f,%.1f", BOT.getX(), BOT.getY(), BOT.getZ()), pillarCount);
            pillarTicks = 0;
            return;
        }
        if (!pillarPlaced && BOT.getY() > pillarBase + 0.7) {
            // aim at the block it is standing on, so the new block lands in the cell it left
            BlockPos support = new BlockPos(fx, pillarBase - 1, fz);
            sendPlacement(new BlockPos(fx, pillarBase, fz), support);
            pillarPlaced = true;
            pillarCount++;
            info("pillar: placed block {} at {},{}", pillarCount, fx, fz);
        } else if (pillarPlaced && BOT.getY() <= pillarBase + 0.1) {
            Block below = blockAt(new BlockPos(fx, pillarBase, fz));
            if (below != null && !below.isAir()) {
                pillarBase++;
                pillarPlaced = false;
            }
        }
        INPUTS.submit(InputRequest.builder().owner(this)
            .input(Input.builder().jumping(true).build())
            .priority(priority()).build());
    }

    private void tickUnstuck() {
        unstuckTicks--;
        // 0-19 forward, 20-39 back, 40-59 left, 60-79 right, always jumping
        int phase = (80 - unstuckTicks) / 20;
        INPUTS.submit(InputRequest.builder().owner(this)
            .input(Input.builder()
                .pressingForward(phase == 0)
                .pressingBack(phase == 1)
                .pressingLeft(phase == 2)
                .pressingRight(phase == 3)
                .jumping(true)
                .build())
            .priority(priority())
            .build());
        if (unstuckTicks == 0) {
            info("unstuck done at {}", String.format("%.1f,%.1f,%.1f", BOT.getX(), BOT.getY(), BOT.getZ()));
        }
    }

    private void setState(State next) {
        if (next == State.SCAN && state != State.SCAN) {
            scanTableRetryTicks = 0;
            scanNoTableWaitTicks = 0;
        }
        if (state == State.RESTOCK && next == State.PRINT) {
            lastRealProgressTick = sessionTick;
            stuckStage = 0;
        }
        if (state != next && next == State.WATER_CLEANUP) {
            waterCleanupPhase = CleanupPhase.APPROACH;
            waterCleanupAttempts = 0;
            waterCleanupCloseAttempts = 0;
            waterCleanupClickFuture = null;
            waterCleanupDeadline = sessionTick + WATER_CLEANUP_PATH_TIMEOUT_TICKS;
            waterCleanupNextPathTick = sessionTick;
            waterCleanupStand = null;
            waterCleanupTriedStands.clear();
            stillX = Double.NaN;
            stillTicks = 0;
        }
        if (state != next) {
            info("state {} -> {}", state, next);
            if (state == State.PRINT && next != State.PRINT) {
                aimTargetPos = null;
            }
            if (next == State.PRINT) {
                // Keep recovery timing across PRINT/SCAN transitions so repeated rescans
                // cannot postpone the reconnect stage during a position desync.
            }
            if (state == State.PRINT && next == State.RESTOCK) {
                returnAfterRestock = new BlockPos((int) Math.floor(BOT.getX()), originY,
                    (int) Math.floor(BOT.getZ()));
            }
            if (state == State.RESTOCK && next == State.PRINT && returnAfterRestock != null) {
                returningToPrint = true;
            }
        }
        if (state != next && (state == State.RESTOCK || next == State.RESTOCK)) {
            restockWalk.clear();
            restockWalkTarget = null;
            restockWalkStuck = 0;
            restockWalkFails = 0;
            restockWalkX = Double.NaN;
        }
        if (state == State.RESTOCK && next == State.PRINT) waitTicks = 0;
        if (state != next) { stepAsideGoal = null; stepAsideTicks = 0; }
        state = next;
        setForcedSneak(false);
        stateTicks = 0;
        lastClickTick = -100L;
        if (next == State.PRINT) {
            lastProgressTick = 0;
            lastWatchX = Double.NaN;   // re-arm the movement watchdog
            stallRecoveries = 0;
        }
        writeStatusSnapshot();
    }

    private void setForcedSneak(boolean sneaking) {
        BARITONE.getInputOverrideHandler().setInputForceState(
            com.zenith.feature.pathfinder.PathInput.SNEAK, sneaking);
    }

    /** how many self-recoveries are allowed before the stage is declared dead */
    private static final int MAX_RECOVERABLE_FAILURES = 8;

    private void fail(String message) {
        failFatal(message);
    }

    /** unrecoverable: bad schematic, destroyed platform, wrong configuration */
    private void failFatal(String message) {
        error(message);
        lastMessage = message;
        if (pending != null) {
            BARITONE.stop();
            pending = null;
        }
        setState(State.ERROR);
        if (cfg().stopOnError) {
            stop();
        }
    }

    /**
     * A failure the cartographer can retry on its own (container would not open, supply chest
     * empty for a moment, the target was temporarily unreachable, the click did not land...).
     * Cleans every transient state, backs off and re-enters the printing stage instead of ending
     * the run. Only repeated failures escalate to a hard error.
     */
    private void failRecover(String message) {
        error(message);
        lastMessage = message;
        if (++recoverableFailures > MAX_RECOVERABLE_FAILURES) {
            failFatal("giving up after " + recoverableFailures + " recoverable failures, last: " + message);
            return;
        }
        if (pending != null) {
            BARITONE.stop();
            pending = null;
        }
        pendingTicks = 0;
        pendingInv = null;
        pendingInvTicks = 0;
        clickQueue.clear();
        dropQueue.clear();
        dropRounds = 0;
        restockPlanned = false;
        restockPhase = 0;
        restockItem = null;
        activeSupplyPos = null;
        abortRestock = false;
        takeOnePhase = 0;
        failedRestock.clear();
        chainedRestocks = 0;
        if (containerOpen()) {
            closeContainer();
        }
        waitTicks = 40;
        info("recovering from: {} (recovery {}/{})", message, recoverableFailures, MAX_RECOVERABLE_FAILURES);
        // retry the stage that failed; printing asks for whatever it is missing again and the
        // scan stage picks the next map up once the board is finished
        State resume = switch (state) {
            case DRAW, LOCK, RENAME, DEPOSIT, WATER_CLEANUP, SCAN -> state;
            // a failed restock returns to whatever stage asked for the items, not blindly to PRINT
            case RESTOCK -> restockReturnState == null ? State.PRINT : restockReturnState;
            default -> allTargets.isEmpty() && remaining.isEmpty() ? State.SCAN : State.PRINT;
        };
        boolean sameStage = resume == state;
        setState(resume);
        if (sameStage) {
            // re-entering the same stage: setState() is a no-op, so reset its clock here or the
            // stage would time out again on the very next tick
            stateTicks = 0;
            lastProgressTick = 0;
            stallRecoveries = 0;
            waitTicks = 80;
        }
    }

    // =====================================================================
    // stage 1: scan the platform and load the next schematic
    // =====================================================================

    private void tickScan() {
        if (!scanPlatform()) {
            return;
        }
        if (!ensurePlatformAnvil()) {
            return;
        }
        if (mapDeposited || initialCleanup) {
            setState(State.WATER_CLEANUP);
            return;
        }
        if (resumePrint) {
            // a reconnect / respawn interrupted this map: keep everything and only fix what the
            // world lost, never restart the board from scratch
            resumePrint = false;
            verifyPasses = 0;
            lastVerifyMissing = Integer.MAX_VALUE;
            verifyNoImprovement = 0;
            int wrong = refillForVerify();
            lastRealProgressTick = sessionTick;
            stuckStage = 0;
            info("resuming [{}]: {} block(s) still missing or wrong, {} placed so far",
                currentName, wrong, placedCount);
            setState(State.PRINT);
            return;
        }
        String queued = schematicQueue.peek();
        boolean resumeDeposit = queued != null && queued.equals(resumeFromDisk) && hasDepositCheckpoint(queued);
        if (cleanBeforeStart && !resumeDeposit) {
            cleanBeforeStart = false;
            if (waterCleanupPos == null) {
                failRecover("cannot start: water-cleanup trigger not found");
                return;
            }
            initialCleanup = true;
            setState(State.WATER_CLEANUP);
            return;
        }
        if (schematicQueue.isEmpty()) {
            info("all schematics done");
            setState(State.IDLE);
            stop();
            return;
        }
        String name = schematicQueue.poll();
        currentSchematicPath = name;
        currentName = Paths.get(name).getFileName().toString();
        mapDeposited = false;
        if (!loadSchematic(name)) {
            fail("could not load schematic " + name);
            return;
        }
        if (resumeDeposit) {
            cleanBeforeStart = false;
            resumeFromDisk = null;
            mapDeposited = true;
            placedCount = totalTargets;
            remaining.clear();
            info("resuming platform cleanup for the already deposited map {}", name);
            setState(State.WATER_CLEANUP);
            return;
        }
        saveProgress(name);
        drawAttempts = 0;
        verifyPasses = 0;
        lastVerifyMissing = Integer.MAX_VALUE;
        verifyNoImprovement = 0;
        recoverableFailures = 0;
        if (resumeFromDisk != null && resumeFromDisk.equals(name)) {
            // a restart must not repaint a board that is already 80% done: the world is the
            // source of truth, so drop every cell that already holds the right carpet
            int missing = refillForVerify();
            placedCount = Math.max(0, totalTargets - missing);
            info("resumed [{}]: {} already placed, {} still missing", name, placedCount, missing);
        }
        resumeFromDisk = null;
        lastRealProgressTick = sessionTick;
        stuckStage = 0;
        info("start printing [{}], {} carpet blocks to place", name, totalTargets);
        if (!beginPreload()) {
            return;   // the map / xp / glass pane chest gets walled in once printing starts
        }
        setState(State.PRINT);
        BlockPos here = new BlockPos((int) Math.floor(BOT.getX()), originY, (int) Math.floor(BOT.getZ()));
        if (!isCarpet(blockAt(here))) {
            BlockPos nearest = null;
            double best = Double.MAX_VALUE;
            for (Target t : allTargets) {
                if (!isCarpet(blockAt(t.pos()))) continue;
                double d = distanceTo(t.pos());
                if (d < best) { best = d; nearest = t.pos(); }
            }
            if (nearest != null) {
                returnAfterRestock = nearest;
                returningToPrint = true;
                setForcedSneak(false);
                info("returning to printed carpet at {} before printing", nearest);
            }
        }
    }

    private boolean scanPlatform() {
        if (scanTableRetryTicks > 0) {
            scanTableRetryTicks--;
            return false;
        }
        int bx = (int) Math.floor(BOT.getX());
        int by = (int) Math.floor(BOT.getY());
        int bz = (int) Math.floor(BOT.getZ());
        BlockPos here = new BlockPos(bx, by, bz);

        // The board is wherever its cartography table is. No coordinate is stored or trusted:
        // The board is wherever its cartography table is - no coordinate is stored and no
        // platform is remembered. A locally visible table always wins, so swapping the board
        // just works; if there is no table at all the run stops right away.
        BlockPos tableAnchor = findNear(here, BlockRegistry.CARTOGRAPHY_TABLE,
            block -> block == BlockRegistry.CARTOGRAPHY_TABLE, 48);
        if (tableAnchor == null) {
            tableAnchor = findNear(here, BlockRegistry.CARTOGRAPHY_TABLE,
                block -> block == BlockRegistry.CARTOGRAPHY_TABLE, 96);
        }
        if (tableAnchor == null) {
            if (resumePrint || resumeFromDisk != null) {
                scanNoTableWaitTicks += 20;
                if (scanNoTableWaitTicks < 200) {
                    scanTableRetryTicks = 19;
                    if (scanNoTableWaitTicks == 20) {
                        info("waiting for the server to return the bot to the printing platform before resuming");
                    }
                    return false;
                }
            }
            failFatal("no cartography table within 96 blocks of " + here
                + " - the table marks the centre of the printing platform, stand the bot on the board");
            return false;
        }
        scanNoTableWaitTicks = 0;

        originX = tableAnchor.x() - REGION / 2;
        originZ = tableAnchor.z() - REGION / 2;
        originY = by;
        center = new BlockPos(originX + REGION / 2, originY, originZ + REGION / 2);
        if (cfg().debug) {
            String anchorKey = tableAnchor + "@" + center;
        if (!anchorKey.equals(anchorLogKey)) {
            anchorLogKey = anchorKey;
            info("using cartography table {} as platform anchor, centre {}", tableAnchor, center);
        }
        }
        if (scanWalking && !scanWalkTick()) {
            // still walking the rim to load the chunks this scan is missing
            return false;
        }

        // Accumulate the boxes across passes: a single pass only sees the chunks the server has
        // already sent, so the first scan after a join is often missing the far supply points.
        // Everything is thrown away only when the platform anchor itself changes.
        if (tableAnchor != null && !tableAnchor.equals(scanAnchor)) {
            scanAnchor = tableAnchor;
            supply.clear();
            probeBoxes.clear();
            chestColours.clear();
            chestColoursAt.clear();
            emptyRestockUntil.clear();
            mapSupplyPos = null;
            outputPos = null;
            waterCleanupPos = null;
            cartographyPos = null;
            anvilPos = null;
            scanStopIndex = 0;
        }

        for (Entity e : CACHE.getEntityCache().getEntities().values()) {
            EntityType type = e.getEntityType();
            if (type != EntityType.ITEM_FRAME && type != EntityType.GLOW_ITEM_FRAME) {
                continue;
            }
            if (Math.abs(e.getX() - bx) > REGION || Math.abs(e.getZ() - bz) > REGION) {
                continue;
            }
            if (e.getY() > by + 4 || e.getY() < by - 2) {
                continue;
            }
            ItemStack stack = itemInFrame(e);
            if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0) {
                continue;
            }
            BlockPos framePos = new BlockPos(
                (int) Math.floor(e.getX()),
                (int) Math.floor(e.getY()),
                (int) Math.floor(e.getZ())
            );
            BlockPos box = adjacentContainer(framePos);
            if (box == null) {
                // the frame may be mounted on a decorative block next to the chest instead of on
                // the chest itself, so look a little wider before giving up on this frame
                box = findContainerNear(framePos, 2);
            }
            if (box == null) {
                continue;
            }
            if (!probeBoxes.contains(box) && !isSpecialChest(box)) {
                probeBoxes.add(box);
            }
            ItemData data = ItemRegistry.REGISTRY.get(stack.getId());
            if (data == null) {
                continue;
            }
            String name = data.name();
            String supplyItem = normalize(cfg().mapSupplyItem);
            String outputItem = normalize(cfg().outputItem);
            if (normalize(name).equals("redstone_block")) {
                BlockPos trigger = adjacentTrappedChest(framePos);
                if (trigger != null && (waterCleanupPos == null || trigger.distance(center) < waterCleanupPos.distance(center))) {
                    waterCleanupPos = trigger;
                }
            }
            if (name.equals(supplyItem) || name.equals("minecraft:" + supplyItem)) {
                mapSupplyPos = box;
            } else if (name.equals(outputItem) || name.equals("minecraft:" + outputItem)) {
                outputPos = box;
            } else if (name.endsWith("carpet")) {
                List<BlockPos> boxes = supply
                    .computeIfAbsent(data.name(), k -> new Supply(data.name(), data, new ArrayList<>()))
                    .containers();
                if (!boxes.contains(box)) {
                    boxes.add(box);
                }
            }
        }

        if (outputPos == null) {
            outputPos = findNearestContainer(center, cfg().outputSearchRadius, mapSupplyPos, waterCleanupPos);
        }

        BlockPos table = tableAnchor != null ? tableAnchor
            : findNear(center, BlockRegistry.CARTOGRAPHY_TABLE, block -> block == BlockRegistry.CARTOGRAPHY_TABLE);
        BlockPos anvil = findNear(center, BlockRegistry.ANVIL, block ->
            block == BlockRegistry.ANVIL || block == BlockRegistry.CHIPPED_ANVIL || block == BlockRegistry.DAMAGED_ANVIL);

        // The anvil is repaired after the required containers and platform have been located.
        boolean needPostStages = !cfg().printOnly;
        boolean anvilRequired = needPostStages && cfg().autoRename;
        boolean complete = !supply.isEmpty() && table != null
            && (!needPostStages || (mapSupplyPos != null && outputPos != null));
        if (!complete) {
            String missing = describeScanGaps(needPostStages && mapSupplyPos == null,
                needPostStages && outputPos == null, table == null, needPostStages && anvil == null,
                supply.size());
            if (!scanWalking && scanRounds < 2) {
                // the frames live in chunks the server may not have sent yet - walk the platform
                // rim so every chunk gets loaded, then rescan instead of failing right away
                scanRounds++;
                scanWalking = true;
                scanStopIndex = 0;
                scanStopWait = 0;
                info("platform scan incomplete ({}); walking the platform rim to load the missing"
                    + " chunks (round {}/2)", missing, scanRounds);
                return false;
            }
            if (scanWalking) {
                return false;
            }
            if (anvilRequired && anvil == null && !anvilDegradedWarned) {
                anvilDegradedWarned = true;
                warn("no anvil within 96 blocks of the platform centre - place one there"
                    + " (auto-rename needs it), or run: mapart autoRename false");
            }
            boolean fatal = supply.isEmpty() || table == null
                || (needPostStages && (mapSupplyPos == null || outputPos == null));
            if (fatal) {
                failFatal("platform scan is incomplete: " + missing
                    + "; the bot is probably not standing on the printing platform at " + center);
                return false;
            }
            warn("platform scan is degraded ({}), continuing anyway", missing);
        } else {
            scanWalking = false;
            scanStopIndex = 0;
            scanStopWait = 0;
            scanRounds = 0;
        }

        // a carpet supply must always exist - otherwise the bot is not on the platform at all
        if (supply.isEmpty()) {
            failFatal("no carpet supply chest found here - the bot is probably not standing on the"
                + " printing platform");
            return false;
        }
        if (supply.size() < 16 && cfg().debug) {
            warn("only {} carpet supply chests found (16 expected)", supply.size());
        }
        if (!cfg().printOnly && waterCleanupPos == null) {
            warn("no water-cleanup trapped chest found (frame holding a redstone block next to a"
                + " trapped chest); the board will not be cleared between prints");
        }
        // the map supply chest, the output chest and the water-cleanup trapped chest are pointed
        // at by frames too - they must never be used as a carpet supply (opening the trapped
        // chest pulses the dispensers and floods the board mid print)
        probeBoxes.remove(mapSupplyPos);
        probeBoxes.remove(outputPos);
        probeBoxes.remove(waterCleanupPos);

        cartographyPos = table;
        anvilPos = anvil != null ? anvil
            : (anvilRequired ? table.add(2, 0, 0) : null);
        info("platform ready: table={} centre={}, carpet supplies={}, map supply={}, output={}"
            + " ({} probe chest(s))", tableAnchor, center, supply.size(), mapSupplyPos, outputPos,
            probeBoxes.size());
        return true;
    }

    private boolean ensurePlatformAnvil() {
        if (!cfg().autoRename || cfg().printOnly || anvilPos == null) {
            return true;
        }
        Block anvil = blockAt(anvilPos);
        if (isAnvil(anvil)) {
            return true;
        }
        if (pending != null) {
            tickPending();
            if (pending != null) {
                return false;
            }
            if (isAnvil(blockAt(anvilPos))) {
                info("replacement anvil placement confirmed at {}", anvilPos);
                return true;
            }
            failRecover("replacement anvil placement was not confirmed at " + anvilPos);
            return false;
        }
        if (anvil == null) {
            waitTicks = 5;
            return false;
        }
        if (!anvil.isAir() && !anvil.replaceable()) {
            failFatal("replacement anvil position " + anvilPos + " is occupied by " + anvil.name());
            return false;
        }
        if (!hasItem(ItemRegistry.ANVIL)) {
            if (mapSupplyPos == null) {
                failRecover("the platform anvil is gone and no map supply chest is available");
                return false;
            }
            warn("platform anvil is missing at {}; taking a spare before continuing", anvilPos);
            startRestock(ItemRegistry.ANVIL, mapSupplyPos, State.SCAN);
            return false;
        }
        info("placing a replacement anvil at {} before continuing the scan", anvilPos);
        pending = BARITONE.placeBlock(anvilPos.x(), anvilPos.y(), anvilPos.z(), ItemRegistry.ANVIL);
        pendingTicks = 0;
        waitTicks = 4;
        return false;
    }

    /** one step of the chunk-loading rim walk; true when the caller should scan right now */
    private boolean scanWalkTick() {
        if (scanStopIndex >= SCAN_STOPS.length) {
            scanWalking = false;
            return true;
        }
        int[] off = SCAN_STOPS[scanStopIndex];
        BlockPos stop = new BlockPos(center.x() + off[0], originY, center.z() + off[1]);
        if (distanceTo(stop) > 3.0) {
            if (++scanWalkTicks > 600) {
                scanWalkTicks = 0;
                scanWalking = false;
                warn("could not reach the scan stop {} within 30s; skipping the rest of the rim walk", stop);
                return true;
            }
            if (!BARITONE.isActive()) {
                pathNear(stop, 2);
            }
            return false;
        }
        scanWalkTicks = 0;
        if (BARITONE.isActive()) {
            BARITONE.stop();
        }
        if (scanStopWait < 12) {
            // give the server a moment to send the chunks around this corner
            scanStopWait++;
            return false;
        }
        scanStopWait = 0;
        scanStopIndex++;
        return true;
    }

    private String describeScanGaps(boolean noMapSupply, boolean noOutput, boolean noTable,
                                    boolean noAnvil, int carpetChests) {
        List<String> gaps = new ArrayList<>();
        if (carpetChests == 0) {
            gaps.add("no carpet supply chest");
        } else if (carpetChests < 16) {
            gaps.add(carpetChests + "/16 carpet supply chests");
        }
        if (noMapSupply) gaps.add("no map/xp/glass supply chest");
        if (noOutput) gaps.add("no output chest");
        if (noTable) gaps.add("no cartography table");
        if (noAnvil) gaps.add("no anvil");
        return String.join(", ", gaps);
    }

    /** dumps every nearby item frame and the item it holds (used by `mapart frames`) */
    public List<String> describeFrames() {
        List<String> out = new ArrayList<>();
        int bx = (int) Math.floor(BOT.getX());
        int by = (int) Math.floor(BOT.getY());
        int bz = (int) Math.floor(BOT.getZ());
        for (Entity e : CACHE.getEntityCache().getEntities().values()) {
            EntityType type = e.getEntityType();
            if (type != EntityType.ITEM_FRAME && type != EntityType.GLOW_ITEM_FRAME) {
                continue;
            }
            if (Math.abs(e.getX() - bx) > 128 || Math.abs(e.getZ() - bz) > 128
                || e.getY() > by + 4 || e.getY() < by - 2) {
                continue;
            }
            BlockPos framePos = new BlockPos((int) Math.floor(e.getX()), (int) Math.floor(e.getY()), (int) Math.floor(e.getZ()));
            BlockPos box = adjacentContainer(framePos);
            ItemStack stack = itemInFrame(e);
            String item = "-";
            if (stack != null && stack.getId() != 0) {
                ItemData data = ItemRegistry.REGISTRY.get(stack.getId());
                item = data == null ? ("id" + stack.getId()) : data.name();
            }
            if (!item.endsWith("carpet")) {
                info("non-carpet frame: {},{} {} item={} box={}", framePos.x(), framePos.z(), framePos.y(), item,
                    box == null ? "-" : (box.x() + "," + box.y() + "," + box.z()));
            }
            out.add(framePos.x() + "," + framePos.y() + "," + framePos.z()
                + " item=" + item
                + " box=" + (box == null ? "-" : box.x() + "," + box.y() + "," + box.z()));
        }
        return out;
    }

    private ItemStack itemInFrame(Entity e) {
        for (var md : e.getMetadata().values()) {
            Object value = md.getValue();
            if (value instanceof ItemStack stack) {
                return stack;
            }
        }
        return null;
    }

    private BlockPos adjacentContainer(BlockPos framePos) {
        BlockPos[] neighbours = {
            framePos.north(), framePos.south(), framePos.east(), framePos.west(), framePos.addY(1), framePos.addY(-1)
        };
        for (BlockPos p : neighbours) {
            Block b = blockAt(p);
            if (b == BlockRegistry.CHEST || b == BlockRegistry.TRAPPED_CHEST || b == BlockRegistry.BARREL) {
                return p;
            }
        }
        return null;
    }

    private BlockPos adjacentTrappedChest(BlockPos framePos) {
        BlockPos[] neighbours = {
            framePos.north(), framePos.south(), framePos.east(), framePos.west(), framePos.addY(1), framePos.addY(-1)
        };
        for (BlockPos p : neighbours) {
            if (blockAt(p) == BlockRegistry.TRAPPED_CHEST) {
                return p;
            }
        }
        return null;
    }

    /**
     * Chest / barrel close to a frame that is not necessarily mounted on it. Used when a supply
     * frame sits on a decorative block beside the chest, which used to make the whole supply
     * point invisible to the scan (and sent the bot to a far away one).
     */
    private BlockPos findContainerNear(BlockPos around, int radius) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int y = -1; y <= 1; y++) {
            for (int x = -radius; x <= radius; x++) {
                for (int z = -radius; z <= radius; z++) {
                    BlockPos p = around.add(x, y, z);
                    if (p.equals(around)) {
                        continue;
                    }
                    Block b = blockAt(p);
                    if (b != BlockRegistry.CHEST && b != BlockRegistry.TRAPPED_CHEST
                        && b != BlockRegistry.BARREL) {
                        continue;
                    }
                    double d = p.distance(around);
                    if (d < bestDist) {
                        bestDist = d;
                        best = p;
                    }
                }
            }
        }
        return best;
    }

    /** nearest chest / barrel around a position, used for the middle output chest */    private BlockPos findNearestContainer(BlockPos around, int radius, BlockPos... excluded) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int y = -3; y <= 2; y++) {
            for (int x = -radius; x <= radius; x++) {
                for (int z = -radius; z <= radius; z++) {
                    BlockPos p = around.add(x, y, z);
                    boolean excludedPosition = false;
                    for (BlockPos excludedPos : excluded) {
                        if (excludedPos != null && p.equals(excludedPos)) {
                            excludedPosition = true;
                            break;
                        }
                    }
                    if (excludedPosition) {
                        continue;
                    }
                    Block b = blockAt(p);
                    if (b != BlockRegistry.CHEST && b != BlockRegistry.TRAPPED_CHEST && b != BlockRegistry.BARREL) {
                        continue;
                    }
                    double d = p.distance(around);
                    if (d < bestDist) {
                        bestDist = d;
                        best = p;
                    }
                }
            }
        }
        return best;
    }

    private BlockPos findNear(BlockPos around, Block fallback, java.util.function.Predicate<Block> predicate) {
        return findNear(around, fallback, predicate, 8);
    }

    private BlockPos findNear(BlockPos around, Block fallback, java.util.function.Predicate<Block> predicate, int radius) {
        for (int y = -2; y <= 1; y++) {
            for (int x = -radius; x <= radius; x++) {
                for (int z = -radius; z <= radius; z++) {
                    BlockPos p = around.add(x, y, z);
                    Block b = blockAt(p);
                    if (b != null && predicate.test(b)) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    private Block blockAt(BlockPos p) {
        if (!com.zenith.feature.player.World.isChunkLoadedBlockPos(p.x(), p.z())) {
            return null;
        }
        return com.zenith.feature.player.World.getBlock(p.x(), p.y(), p.z());
    }

    // =====================================================================
    // stage 2: print the carpets
    // =====================================================================

    private boolean loadSchematic(String name) {
        Path dir = Paths.get(cfg().schematicDir);
        Path file = dir.resolve(name.endsWith(".litematic") ? name : name + ".litematic");
        if (!Files.isRegularFile(file)) {
            warn("schematic not found: {}", file.toAbsolutePath());
            return false;
        }
        Litematic schematic;
        try {
            schematic = Litematic.load(file);
        } catch (Exception ex) {
            error("failed to read {}: {}", file.getFileName(), ex.getMessage());
            return false;
        }
        remaining.clear();
        skipped.clear();
        failedRestock.clear();
        chainedRestocks = 0;
        placedCount = 0;
        lastTarget = null;
        targetAttempts = 0;
        fastGiveUpPos = null;
        fastCycles = 0;
        preloadQueue.clear();
        preloading = false;
        renameAttempts = 0;
        lastClickTick = -100L;
        stuckTargetPos = null;
        stuckTargetTicks = 0;
        resetSneakedPlacement();
        for (Litematic.Entry entry : schematic.entries()) {
            String blockName = normalize(entry.block());
            Block block = blockByName(blockName);
            ItemData item = itemByName(blockName);
            if (block == null || item == null) {
                debugLog("skipping unsupported block {}", blockName);
                continue;
            }
            BlockPos pos = new BlockPos(originX + entry.x(), originY + entry.y(), originZ + entry.z());
            remaining.add(new Target(pos, block, item, blockName));
        }
        totalTargets = remaining.size();
        if (remaining.isEmpty()) {
            warn("schematic {} contains no placeable blocks", name);
            return false;
        }
        allTargets.clear();
        allTargets.addAll(remaining);
        verifyPasses = 0;
        sortSerpentine(remaining);
        return true;
    }

    private static String normalize(String name) {
        return name.startsWith("minecraft:") ? name.substring("minecraft:".length()) : name;
    }

    private static Block blockByName(String name) {
        Block b = BlockRegistry.REGISTRY.get(name);
        if (b == null) {
            b = BlockRegistry.REGISTRY.get("minecraft:" + name);
        }
        return b;
    }

    private static ItemData itemByName(String name) {
        ItemData i = ItemRegistry.REGISTRY.get(name);
        if (i == null) {
            i = ItemRegistry.REGISTRY.get("minecraft:" + name);
        }
        return i;
    }

    private void tickPrint() {
        // No wall-clock cap here: a 128x128 board takes many hours by design and the old 8 hour
        // limit killed every large map on its own. Progress is guarded by the stall watchdog below.
        watchPrintProgress();
        if (cfg().stallTimeoutTicks > 0 && stateTicks - lastProgressTick > cfg().stallTimeoutTicks) {
            recoverFromStall();
            return;
        }
        if (containerOpen()) {
            closeContainer();
            return;
        }
        if (returningToPrint) {
            // Retry the early colour selection while walking in case the inventory manager was
            // still finishing a prior action when the supply visit ended.
            Target next = nextTarget();
            if (next != null && inventoryCount(next.item()) > 0 && !holdingItem(next.item())) {
                hold(next.item());
            }
            double dx = BOT.getX() - (returnAfterRestock.x() + 0.5);
            double dz = BOT.getZ() - (returnAfterRestock.z() + 0.5);
            if (dx * dx + dz * dz <= 2.25) {
                if (BARITONE.isActive()) BARITONE.stop();
                setForcedSneak(false);
                // Keep returningToPrint set while the early hotbar swap is pending. This lets the
                // inventory wait guard continue yielding ticks to the flat walk, and prevents the
                // bot from stopping at the arrival point before the swap completes.
                if (pendingInv != null || invCooldownTicks > 0) return;
                returningToPrint = false;
                returnAfterRestock = null;
                lastProgressTick = stateTicks;
                lastRealProgressTick = sessionTick;
                info("returned to the printed area; resuming print");
            } else {
                walkRestockFlat(returnAfterRestock, 1.0);
                return;
            }
        }
        if (resolveInFlight()) return;
        if (pending != null) {
            tickPending();
            return;
        }
        Target target = findAimTarget();
        if (target == null && (cfg().nearestSelection || cfg().fastPlace)) {
            // Work on a nearby target in the current five-row band, then advance in order.
            target = nearestPlaceable(Math.min(BOT.getBlockReachDistance() - 0.4, 4.0));
            if (target == null) {
                target = nextTarget();
            }
        } else if (target == null) {
            target = nextTarget();
        }
        if (target != null && (stepAsideGoal != null || isUnderBot(target.pos()))) {
            if (stepAsideFrom(target)) return;
        }
        if (remaining.isEmpty()) {
            int wrong = refillForVerify();
            if (wrong > 0) {
                if (wrong < lastVerifyMissing) {
                    verifyNoImprovement = 0;
                } else {
                    verifyNoImprovement++;
                }
                lastVerifyMissing = wrong;
                if (verifyPasses < 12 && verifyNoImprovement < 3) {
                    verifyPasses++;
                    info("verify pass {}: {} block(s) missing or wrong (best {}), fixing them",
                        verifyPasses, wrong, lastVerifyMissing);
                    waitTicks = 40;
                    setState(State.PRINT);
                    return;
                }
                String positions = remaining.stream().limit(8)
                    .map(t -> t.pos().x() + "," + t.pos().y() + "," + t.pos().z())
                    .collect(java.util.stream.Collectors.joining("; "));
                // do not draw a wrong map, but do not end the run either: back off, restock and
                // try again; only repeated failures escalate
                failRecover(wrong + " block(s) still missing or wrong after " + verifyPasses
                    + " verify passes. Positions: " + positions);
                return;
            }
            info("carpets printed ({} blocks), starting to draw the map", totalTargets);
            errorRestarts = 0;
            setState(State.DRAW);
            return;
        }
        if (target == null) {
            // nothing loaded around us, walk towards the next block to load its chunk
            BlockPos p = remaining.get(0).pos();
            if (stuckTargetPos == null || !stuckTargetPos.equals(p)) {
                stuckTargetPos = p;
                stuckTargetTicks = 0;
            }
            if (++stuckTargetTicks > 60) {
                // 60 tries x 20 ticks is about a minute of walking - give up on this position
                stuckTargetPos = null;
                stuckTargetTicks = 0;
                skipTarget(remaining.get(0), "chunk never loaded / position unreachable");
                return;
            }
            pathNear(p, 3);
            waitTicks = 20;
            return;
        }
        double distToTarget = distanceTo(target.pos());
        Block current = blockAt(target.pos());
        double placementRange = Math.min(BOT.getBlockReachDistance() - 0.4, 4.0);
        if (repositionForRetry || distToTarget > placementRange) {
            // 只在"带中间行"上横移：z 锁死在带内第 3 行，x 跟着目标走。
            // （以前这里会退回 walkOnCarpetToward(target)，它会走到目标自己那一行，
            //  于是 2/3/4 行之间来回折返——这正是看到的抖动）
            int walkBand = Math.floorDiv(target.pos().z() - originZ, 5);
            int walkZ = Math.min(originZ + walkBand * 5 + 2, originZ + REGION - 3);
            BlockPos walkTo = new BlockPos(target.pos().x(), originY, walkZ);
            carpetWaypoint = null;
            carpetRouteTarget = null;
            if (!walkTo.equals(lastWalkGoal)) {
                if (BARITONE.isActive()) BARITONE.stop();
                lastWalkGoal = walkTo;
                walkAnchorX = BOT.getX();
                walkAnchorZ = BOT.getZ();
                lastWalkMotionTick = sessionTick;
                nextWalkRequestTick = sessionTick;
            }
            if (Math.abs(BOT.getX() - walkAnchorX) + Math.abs(BOT.getZ() - walkAnchorZ) > 0.1) {
                walkAnchorX = BOT.getX();
                walkAnchorZ = BOT.getZ();
                lastWalkMotionTick = sessionTick;
            }
            if (sessionTick - lastWalkMotionTick >= 40) {
                walkRestockFlat(walkTo, 1.0);
                return;
            }
            if (!BARITONE.isActive() && sessionTick >= nextWalkRequestTick) {
                nextWalkRequestTick = sessionTick + 10;
                pathNear(walkTo, 1);
            }
            waitTicks = 2;
            return;
        }
        lastWalkGoal = null;
        carpetWaypoint = null;
        carpetRouteTarget = null;
        if (isInteractiveContainer(current)) {
            // the schematic is wrong at this cell (a chest/dispenser sits in the board): skip it
            // instead of aborting the whole map, the verify pass will report it at the end
            skipTarget(target, "target overlaps an interactive container");
            return;
        }
        if (current != null && !current.isAir() && current.id() != target.block().id()) {
            if (current == BlockRegistry.WATER) {
                skipTarget(target, "water at the target position");
                return;
            }
            // only carpets may be removed - everything else on the board is protected
            if (!isCarpet(current)) {
                skipTarget(target, "the block at this position may not be broken: " + current.name());
                return;
            }
            // leftover carpet from a previous print: clear it first
            if (!bumpAttempt(target)) {
                return;
            }
            pending = BARITONE.breakBlock(target.pos().x(), target.pos().y(), target.pos().z(), false);
            pendingTicks = 0;
            return;
        }
        if (!hasItem(target.item())) {
            if (sessionTick < emptyRestockUntil.getOrDefault(target.item().name(), 0L)) {
                lastProgressTick = stateTicks;
                lastRealProgressTick = sessionTick;
                waitTicks = 10;
                return;
            }
            startRestock(target.item());
            return;
        }
        // Both direct packets and Baritone placement must use the target colour. The old
        // fastPlace=false path skipped this hotbar synchronization and could place the previous
        // colour, forcing a break-and-replace cycle.
        if (!holdingItem(target.item())) {
            if (!hold(target.item())) waitTicks = 1;
            return;
        }
        if (eyeDistanceTo(target.pos()) > placementRange) {
            walkOnCarpetToward(target);
            return;
        }
        if (sendPlacement(target.pos(), target.pos().addY(-1))) {
            inFlight = target;
            confirmationDeadline = sessionTick + 20;
        }
    }

    /** any movement (walking, pathing) counts as progress so long walks do not trip the watchdog */
    private void watchPrintProgress() {
        if (Double.isNaN(lastWatchX)) {
            lastWatchX = BOT.getX();
            lastWatchZ = BOT.getZ();
            return;
        }
        if (Math.abs(BOT.getX() - lastWatchX) > 0.05 || Math.abs(BOT.getZ() - lastWatchZ) > 0.05) {
            lastWatchX = BOT.getX();
            lastWatchZ = BOT.getZ();
            lastProgressTick = stateTicks;
        }
    }

    /**
     * The print stage made no progress at all (no block placed, bot not moving) for a while.
     * Dump why, then clear every transient state that could be wedged - the old code could sit
     * here forever without a single log line.
     */
    private void recoverFromStall() {
        BlockPos head = remaining.isEmpty() ? null : remaining.get(0).pos();
        int openId = CACHE.getPlayerCache().getInventoryCache().getOpenContainerId();
        warn("print stall: no progress for {} ticks (state={}, pos={}, target={}, held={}, openContainer={}, "
                + "invBusy={}, invMgrBusy={}, pending={}, baritone={}); recovering (recovery {})",
            stateTicks - lastProgressTick, state, String.format("%.1f,%.1f,%.1f", BOT.getX(), BOT.getY(), BOT.getZ()),
            head, heldItemName(), openId, pendingInv != null, INVENTORY.hasActiveRequest(),
            pending != null, BARITONE.isActive(), stallRecoveries + 1);

        // 同一个目标反复触发停滞 = 这一格走不到/放不上，先跳过，让打印继续（verify 会回来补）
        if (head != null && head.equals(stallHeadPos)) {
            stallHeadCount++;
        } else {
            stallHeadPos = head;
            stallHeadCount = 1;
        }
        if (stallHeadCount >= 3 && !remaining.isEmpty()) {
            stallHeadPos = null;
            stallHeadCount = 0;
            skipTarget(remaining.get(0), "unreachable: stalled three times on this target");
        }

        lastProgressTick = stateTicks;
        lastWatchX = BOT.getX();
        lastWatchZ = BOT.getZ();
        pending = null;
        pendingTicks = 0;
        pendingInv = null;
        pendingInvTicks = 0;
        pendingCloseTicks = 0;
        clickQueue.clear();
        dropQueue.clear();
        waitTicks = 0;
        if (BARITONE.isActive()) {
            BARITONE.stop();
        }
        resetSneakedPlacement();
        carpetWaypoint = null;
        carpetRouteTarget = null;
        carpetWaypointTicks = 0;
        blockedWaypoints.clear();
        lastWalkGoal = null;
        repositionForRetry = false;
        if (containerOpen()) {
            closeContainer();
        }
        if (++stallRecoveries > 6) {
            // cleaning the transient state did not help six times in a row: re-scan the platform
            // and only refill the missing blocks instead of giving up on the whole map
            warn("print stage is still stuck after {} recoveries; re-scanning the platform", stallRecoveries);
            stallRecoveries = 0;
            resumePrint = true;
            waitTicks = 40;
            setState(State.SCAN);
        }
    }

    private String heldItemName() {
        int slot = CACHE.getPlayerCache().getHeldItemSlot();
        ItemStack stack = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory().getItemStack(36 + slot);
        if (stack == null || stack.getId() == 0) {
            return "empty";
        }
        ItemData data = ItemRegistry.REGISTRY.get(stack.getId());
        return data == null ? ("id" + stack.getId()) : data.name();
    }

    /** Keep shift pressed briefly when an interactive support block needs it. */
    private void holdSneak() {
        if (com.zenith.Globals.BARITONE.isActive()) {
            return;   // while walking, the pathfinder keeps the forced sneak state itself
        }
        INPUTS.submit(InputRequest.builder()
            .owner(this)
            .input(Input.builder().sneaking(true).build())
            .priority(priority() - 1)
            .build());
    }

    private boolean isUnderBot(BlockPos p) {
        return Math.abs(BOT.getX() - (p.x() + 0.5)) < 0.95
            && Math.abs(BOT.getZ() - (p.z() + 0.5)) < 0.95
            && (int) Math.floor(BOT.getY()) == p.y();
    }

    /** Move to an explicit adjacent tile before placing a carpet under the player. */
    private boolean stepAsideFrom(Target target) {
        if (stepAsideGoal != null) {
            // "arrived" and "path complete" must use the same test: the pathfinder reports
            // complete half a block short, so requiring floor() == goal re-pathed every tick
            boolean arrived = !isUnderBot(target.pos())
                && (isOnBlock(stepAsideGoal) || nearBlockCenter(stepAsideGoal, 0.9));
            if (arrived) {
                if (BARITONE.isActive()) BARITONE.stop();
                stepAsideGoal = null;
                stepAsideTicks = 0;
                stepAsidePathTick = 0;
                return false;
            }
            // 30 ticks (1.5s) is plenty for a single step on a flat board; the old 100 tick
            // timeout is what made the bot stand in a corner for five seconds
            if (++stepAsideTicks > 30) {
                if (BARITONE.isActive()) BARITONE.stop();
                BlockPos failed = stepAsideGoal;
                stepAsideGoal = null;
                stepAsideTicks = 0;
                stepAsidePathTick = 0;
                // one more tile before the target is pushed to the end: a single blocked tile
                // (rim corner) must not leave a visible hole in the board for the whole row
                BlockPos retry = pickStepAsideTile(target, failed);
                if (retry != null) {
                    stepAsideGoal = retry;
                    stepAsidePathTick = stateTicks;
                    setForcedSneak(false);
                    info("stepping to {} instead ({} did not work)", retry, failed);
                    pathNear(retry, 0);
                    return true;
                }
                deferTarget(target, "step aside timed out");
                return true;
            }
            // one path request per second at most: path finding costs 0.5s+ on this box, and the
            // old code submitted a fresh path on every single tick
            if (!BARITONE.isActive() && stateTicks - stepAsidePathTick >= 10) {
                stepAsidePathTick = stateTicks;
                // range must stay 0: with GoalNear(goal, 1) the path is already "complete" on the
                // neighbouring tile, so the bot never walks and the arrival test never passes
                pathNear(stepAsideGoal, 0);
            }
            return true;
        }
        BlockPos best = pickStepAsideTile(target, null);
        if (best == null) {
            warn("no reachable adjacent tile to step away from {}", target.pos());
            deferTarget(target, "no reachable tile");
            waitTicks = 10;
            return true;
        }
        if (BARITONE.isActive()) BARITONE.stop();
        stepAsideGoal = best;
        stepAsideTicks = 0;
        stepAsidePathTick = stateTicks;
        setForcedSneak(false);
        info("stepping to {} before placing {}", best, target.pos());
        pathNear(best, 0);
        return true;
    }

    /**
     * Best neighbouring tile to vacate the target cell, or null when none works. Tiles have to be
     * walkable AND reachable on the flat board (the one block high rim makes some of them look
     * fine but be unreachable), and tiles in the direction of travel are preferred.
     */
    private BlockPos pickStepAsideTile(Target target, BlockPos exclude) {
        int bx = (int) Math.floor(BOT.getX()), bz = (int) Math.floor(BOT.getZ());
        BlockPos nextTarget = remaining.size() > 1 ? remaining.get(1).pos() : null;
        BlockPos best = null;
        double score = Double.MAX_VALUE;
        for (int r = 1; r <= 2; r++) {
            for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) {
                if (Math.abs(dx) + Math.abs(dz) != r) continue;
                BlockPos p = new BlockPos(bx + dx, originY, bz + dz);
                if (p.x() < originX || p.x() >= originX + REGION || p.z() < originZ || p.z() >= originZ + REGION
                    || blockedWaypoints.contains(p) || (exclude != null && p.equals(exclude))
                    || Math.abs(p.x() - target.pos().x()) + Math.abs(p.z() - target.pos().z()) < 1) continue;
                if (!walkableTile(p)) continue;
                if (!reachableTile(p)) continue;
                double candidate = dx * dx + dz * dz + (isCarpet(blockAt(p)) ? 0 : 10);
                if (nextTarget != null) {
                    candidate += 0.3 * (Math.abs(p.x() - nextTarget.x()) + Math.abs(p.z() - nextTarget.z()));
                }
                if (candidate < score) { best = p; score = candidate; }
            }
            if (best != null && isCarpet(blockAt(best))) break;
        }
        return best;
    }

    /** true when the bot stands on exactly this block (feet level) */
    private boolean isOnBlock(BlockPos p) {
        return (int) Math.floor(BOT.getX()) == p.x() && (int) Math.floor(BOT.getZ()) == p.z()
            && (int) Math.floor(BOT.getY()) == p.y();
    }

    private boolean nearBlockCenter(BlockPos p, double tolerance) {
        double dx = BOT.getX() - (p.x() + 0.5);
        double dz = BOT.getZ() - (p.z() + 0.5);
        return dx * dx + dz * dz <= tolerance * tolerance;
    }

    /** a flat board tile the bot can stand on: solid floor, air or carpet at feet, air above */
    private boolean walkableTile(BlockPos p) {
        Block floor = blockAt(p.addY(-1));
        Block feet = blockAt(p);
        Block head = blockAt(p.addY(1));
        if (floor == null || feet == null || head == null) {
            return false;
        }
        return floor.solidBlock() && (feet.isAir() || isCarpet(feet)) && head.isAir();
    }

    /**
     * Can the bot walk to this tile without leaving the board? The step-aside candidate list used
     * to be built from the three block checks above only, which happily picked a tile behind the
     * one block high rim that surrounds the board - the bot then re-pathed at it forever.
     */
    private boolean reachableTile(BlockPos goal) {
        int bx = (int) Math.floor(BOT.getX()), bz = (int) Math.floor(BOT.getZ());
        BlockPos start = new BlockPos(bx, originY, bz);
        if (start.equals(goal)) {
            return true;
        }
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        java.util.Set<BlockPos> seen = new java.util.HashSet<>();
        queue.add(start);
        seen.add(start);
        int limit = 6;
        while (!queue.isEmpty()) {
            BlockPos p = queue.poll();
            int depth = Math.abs(p.x() - start.x()) + Math.abs(p.z() - start.z());
            if (depth >= limit) continue;
            for (int[] d : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                BlockPos n = new BlockPos(p.x() + d[0], originY, p.z() + d[1]);
                if (n.x() < originX || n.x() >= originX + REGION
                    || n.z() < originZ || n.z() >= originZ + REGION) continue;
                if (!seen.add(n)) continue;
                if (!walkableTile(n)) continue;
                if (n.equals(goal)) return true;
                queue.add(n);
            }
        }
        return false;
    }

    /**
     * Move a target to the end of the queue instead of blacklisting its coordinate: the board is
     * walked again for verification, so a corner tile that can not be vacated right now is simply
     * finished later - the old blockedWaypoints entry kept it out for the whole map.
     */
    private void deferTarget(Target target, String reason) {
        // 不再把目标挪到队尾（那会让队首跳到 100 多格外的散点），只在"本轮"跳过
        int attempts = deferCounts.merge(target.pos(), 1, Integer::sum);
        if (attempts >= 4) {
            deferCounts.remove(target.pos());
            deferred.remove(target.pos());
            skipTarget(target, reason + " (deferred 4 times)");
            return;
        }
        if (deferred.add(target.pos())) {
            info("skipping {} for now ({}), will retry later", target.pos(), reason);
        }
    }

    /**
     * Walk towards the target with the real pathfinder. The previous implementation tried to
     * steer with a raw "hold W" input along a BFS waypoint and could not move at all (the bot
     * just stood there and the stall watchdog fired).
     */
    private void walkOnCarpetToward(Target target) {
        carpetWaypoint = null;
        carpetRouteTarget = null;
        pathNear(target.pos(), 2);
    }

    /** Keep the same cell selected while its aim request is being applied. */
    private Target findAimTarget() {
        if (aimTargetPos == null) {
            return null;
        }
        for (Target candidate : remaining) {
            if (!candidate.pos().equals(aimTargetPos)) {
                continue;
            }
            if (com.zenith.feature.player.World.isChunkLoadedBlockPos(
                candidate.pos().x(), candidate.pos().z())) {
                Block current = blockAt(candidate.pos());
                if (current != null && current.id() == candidate.block().id()) {
                    aimTargetPos = null;
                    return null;
                }
            }
            return candidate;
        }
        aimTargetPos = null;
        return null;
    }

    /** the block reach check is measured from the eyes */
    private double eyeDistanceTo(BlockPos p) {
        double dx = BOT.getX() - (p.x() + 0.5);
        double dy = (BOT.getY() + 1.62) - (p.y() + 0.5);
        double dz = BOT.getZ() - (p.z() + 0.5);
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /**
     * Send one top-face use packet for the support block under {@code target}. A look packet goes
     * first so the server sees the bot facing the block it clicks, exactly like a vanilla client.
     */
    /**
     * 放置引擎：在需要防误交互的支撑方块（发射器/箱子等）上放置时，
     * 必须先让"潜行"真正生效（服务端已确认），否则 UseItemOn 会被当成右键方块本身——
     * 轻则这一格没放上，重则把发射器 GUI 打开、地毯塞进去。
     */
    private boolean sendPlacement(BlockPos target, BlockPos support) {
        if (isUnderBot(target)) {
            lastPlacementRejectReason = "target-under-bot";
            return false;   // cannot use a block inside the player's own cell
        }
        if (placedThisTick >= 1) {
            lastPlacementRejectReason = "per-tick-placement-limit";
            return false;   // 兜底：一 tick 最多一个 use 包
        }
        if (cfg().standToPlace) {
            // 用"速度"而不是"坐标变化"判断是否在移动：服务端的 Server teleport 会改变坐标、
            // 但不会改变速度，用坐标判据会把传送误判成"还在走"，导致一格也放不上（死锁）
            var vel = BOT.getVelocity();
            double speed = Math.hypot(vel.getX(), vel.getZ());
            if (speed > 0.05) {
                lastPlacementRejectReason = String.format("moving(speed=%.3f)", speed);
                return false;
            }
        }
        double reach = Math.min(BOT.getBlockReachDistance() - 0.35, 4.0);
        if (eyeDistanceTo(target) > reach) {
            lastPlacementRejectReason = String.format("out-of-reach(%.2f>%.2f)", eyeDistanceTo(target), reach);
            // 超距发包会被服务端静默丢弃，表现为原地发呆；这里直接拒绝，让调用方去走路
            return false;
        }
        Block supportBlock = blockAt(support);
        float[] rot = rotationToBlockTop(support);
        var client = com.zenith.Proxy.getInstance().getClient();
        if (client == null) return false;
        if (isInteractiveSupport(supportBlock) && !CACHE.getPlayerCache().isSneaking()) {
            lastPlacementRejectReason = "waiting-for-interactive-sneak";
            if (BARITONE.isActive()) BARITONE.stop();
            INPUTS.submit(InputRequest.builder().owner(this)
                .input(Input.builder().sneaking(true).build())
                .yaw(rot[0]).pitch(rot[1])
                .priority(priority()).build());
            return false;
        }
        if (isInteractiveSupport(supportBlock)) {
            interactiveSneakHoldUntil = sessionTick + 2;
        }
        {
            // 朝向必须对（服务端会校验"是否真的看着这个方块"），但不能用原始旋转包——那会和
            // 输入管理器抢朝向、触发位置纠正。改成通过输入请求转身：本 tick 只转身，下一 tick 再放。
            float dYaw = Math.abs(wrapDegrees(rot[0] - BOT.getYaw()));
            float dPitch = Math.abs(rot[1] - BOT.getPitch());
            if (cfg().sendAimRotation && (dYaw > 8.0f || dPitch > 8.0f)) {
                lastPlacementRejectReason = String.format("aiming(yaw=%.1f,pitch=%.1f)", dYaw, dPitch);
                aimTargetPos = target;
                if (BARITONE.isActive()) {
                    BARITONE.stop();
                }
                var aimRequest = INPUTS.submit(InputRequest.builder().owner(this)
                    .input(Input.builder().build())
                    .yaw(rot[0]).pitch(rot[1])
                    .priority(priority() + 1).build());
                if (aimRequest == com.zenith.feature.player.InputRequestFuture.rejected) {
                    lastPlacementRejectReason = "aim-request-rejected(" + lastPlacementRejectReason + ")";
                }
                return false;   // 先转身，下一 tick 再发包
            }
            try (var prediction = CACHE.getChunkCache().getBlockStatePredictionHandler().startPredicting()) {
                client.send(
                    new org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundUseItemOnPacket(
                        support.x(), support.y(), support.z(),
                        com.zenith.mc.block.Direction.UP.mcpl(), Hand.MAIN_HAND,
                        0.5f, 0.99f, 0.5f, false, false, prediction.currentSequence()));
            }
        }
        lastClickTick = stateTicks;
        placedThisTick++;
        if (cfg().debug) {
            debugLog("placed {} at {} via {}", supportBlock == null ? "?" : supportBlock.name(), target, rot[0]);
        }
        return true;
    }

    private static float wrapDegrees(float deg) {
        deg %= 360.0f;
        if (deg >= 180.0f) deg -= 360.0f;
        if (deg < -180.0f) deg += 360.0f;
        return deg;
    }

    /** 支撑方块是"右键会打开界面/触发"的方块时，必须先潜行 */
    private boolean isInteractiveSupport(Block block) {
        if (block == null) {
            return false;
        }
        String name = block.name();
        return name.endsWith("dispenser") || name.endsWith("dropper") || name.endsWith("hopper")
            || name.endsWith("chest") || name.endsWith("barrel") || name.endsWith("furnace")
            || name.endsWith("smoker") || name.endsWith("crafting_table") || name.endsWith("shulker_box")
            || name.endsWith("anvil") || name.endsWith("cartography_table") || name.endsWith("lectern")
            || name.endsWith("beacon") || name.endsWith("grindstone") || name.endsWith("loom")
            || name.endsWith("stonecutter") || name.endsWith("composter") || name.endsWith("jukebox")
            || name.endsWith("note_block") || name.endsWith("respawn_anchor") || name.endsWith("tnt");
    }

    /** Consume a placement once, after the expected block arrives or its deadline expires. */
    private boolean resolveInFlight() {
        if (inFlight == null) return false;
        Target target = inFlight;
        Block actual = blockAt(target.pos());
        if (actual != null && actual.id() == target.block().id()) {
            inFlight = null;
            if (remaining.remove(target)) recordConfirmed(target);
            return false;
        }
        if (sessionTick < confirmationDeadline) return true;
        inFlight = null;
        aimTargetPos = null;
        int attempts = batchAttempts.merge(target.pos(), 1, Integer::sum);
        if (attempts >= 4) {
            batchAttempts.remove(target.pos());
            skipTarget(target, "batch placement failed confirmation 4 times");
        }
        return false;
    }

    private void recordConfirmed(Target target) {
        batchAttempts.remove(target.pos());
        placedCount++;
        lastProgressTick = stateTicks;
        lastRealProgressTick = sessionTick;
        if (++progressSinceLog >= 50) {
            info("progress: {} confirmed, {} targets left this pass", placedCount, remaining.size());
            progressSinceLog = 0;
        }
    }

    private void resetSneakedPlacement() {
        sneakedPlacementPos = null;
        sneakedPlacementPhase = 0;
        sneakedPlacementTicks = 0;
    }

    /** anvil, chipped_anvil and damaged_anvil are three different blocks */
    private static boolean isAnvil(Block block) {
        return block != null && block.name() != null && block.name().contains("anvil");
    }

    private static boolean isCarpet(Block block) {
        return block != null && block.name() != null && block.name().endsWith("_carpet");
    }

    /**
     * A tile the bot can stand on while printing: solid floor below, free body space.
     * Printed carpets qualify, but so does the bare board - walking no longer has to wait
     * for an unbroken carpet path, which is what made the printer stall at the board edge.
     */
    private boolean standable(BlockPos p) {
        Block below = blockAt(p.addY(-1));
        if (below == null || below.isAir() || below.replaceable()
            || below == BlockRegistry.WATER || below == BlockRegistry.LAVA) {
            return false;
        }
        Block at = blockAt(p);
        if (at != null && !at.isAir() && !isCarpet(at)) {
            return false;
        }
        Block above = blockAt(p.addY(1));
        return above == null || above.isAir() || isCarpet(above);
    }

    private static boolean isInteractiveContainer(Block block) {
        return block == BlockRegistry.DISPENSER || block == BlockRegistry.DROPPER
            || block == BlockRegistry.HOPPER || block == BlockRegistry.CHEST
            || block == BlockRegistry.TRAPPED_CHEST || block == BlockRegistry.ENDER_CHEST
            || block == BlockRegistry.BARREL;
    }

    private void logFastFallback(Target target, String reason) {
        if (!target.pos().equals(lastFastFallbackPos)) {
            warn("direct carpet placement fallback at {}: {}", target.pos(), reason);
            lastFastFallbackPos = target.pos();
        }
    }

    private float[] rotationToBlockTop(BlockPos support) {
        var v = com.zenith.feature.player.RotationHelper.rotationTo(
            support.x() + 0.5, support.y() + 0.99, support.z() + 0.5);
        return new float[]{v.getX(), v.getY()};
    }

    private boolean holdingItem(ItemData item) {
        int held = CACHE.getPlayerCache().getHeldItemSlot();
        if (held < 0 || held > 8) {
            return false;
        }
        ItemStack stack = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory().getItemStack(36 + held);
        return stack != null && stack.getId() == item.id();
    }

    private void tickPending() {
        if (!pending.isCompleted()) {
            if (++pendingTicks > cfg().actionTimeoutTicks) {
                BARITONE.stop();
                pending = null;
                pendingTicks = 0;
                failureCount++;
                if (failureCount > 200) {
                    failRecover("too many failed placements (200), last failure at " + lastTarget);
                }
            }
            return;
        }
        boolean ok = Boolean.TRUE.equals(pending.getNow());
        pending = null;
        pendingTicks = 0;
        if (ok) {
            failureCount = 0;
        } else {
            failureCount++;
        }
    }

    private Target lastTarget;
    private int targetAttempts;
    private int placedCount;
    private final List<BlockPos> skipped = new ArrayList<>();

    /** counts attempts for the current target, returns false when the target should be abandoned */
    private boolean bumpAttempt(Target target) {
        if (lastTarget != null && lastTarget.pos().equals(target.pos())) {
            targetAttempts++;
        } else {
            lastTarget = target;
            targetAttempts = 0;
        }
        if (targetAttempts > 7) {
            skipTarget(target, "could not be placed after 8 attempts");
            return false;
        }
        return true;
    }

    private void skipTarget(Target target, String reason) {
        remaining.remove(target);
        if (target.pos().equals(aimTargetPos)) {
            aimTargetPos = null;
        }
        if (reason.contains("unreachable") || reason.contains("could not be placed")
            || reason.contains("batch placement failed") || reason.contains("chunk never loaded")) {
            deferred.add(target.pos());
        }
        if (skipped.size() < 64) {
            skipped.add(target.pos());
        }
        Block at = blockAt(target.pos());
        Block below = blockAt(target.pos().addY(-1));
        warn("skipping {} at ({},{},{}): {} [block={}, below={}, botDist={}]", target.name(),
            target.pos().x(), target.pos().y(), target.pos().z(), reason,
            at == null ? "?" : at.name(), below == null ? "?" : below.name(),
            String.format("%.1f", distanceTo(target.pos())));
        targetAttempts = 0;
        lastTarget = null;
    }

    /** strict serpentine order: always work on the head of the ordered list */
    /**
     * B: 就近选择。在剩余目标里挑"距离最近、已在手颜色、目标为空气、不重叠实体"的一格，
     * 这样 4 格范围内多行可以同时长出来，而不是死等队首那一格。
     */
    private Target nearestPlaceable(double reach) {
        Target best = null;
        double bestScore = Double.MAX_VALUE;
        String held = heldItemName();
        int scanned = 0;
        // 以"队首所在的那条 5 行带"为准，而不是以 bot 当前位置为准：
        // 否则开局 bot 站在板中心，就会先在中间长出一片，再跳去角落。
        int focusBand = remaining.isEmpty() ? -1
            : Math.floorDiv(remaining.get(0).pos().z() - originZ, 5);
        for (int i = 0; i < remaining.size() && scanned < 400; i++) {
            Target t = remaining.get(i);
            BlockPos p = t.pos();
            if (deferred.contains(p)) {
                continue;
            }
            if (sessionTick < emptyRestockUntil.getOrDefault(t.item().name(), 0L)
                && !hasItem(t.item())) {
                continue;
            }
            if (!com.zenith.feature.player.World.isChunkLoadedBlockPos(p.x(), p.z())) {
                continue;
            }
            Block cur = blockAt(p);
            if (cur != null && cur.id() == t.block().id()) {
                remaining.remove(i--);
                recordConfirmed(t);
                continue;
            }
            if (cur != null && !cur.isAir()) {
                continue;   // leftover block: handled by the head/cleanup path
            }
            double d = eyeDistanceTo(p);
            if (d > reach || isUnderBot(p)) {
                continue;
            }
            Block support = blockAt(p.addY(-1));
            if (support == null || support.isAir() || support.replaceable()) {
                continue;
            }
            scanned++;
            int za = p.z() - originZ;
            if (focusBand >= 0 && Math.floorDiv(za, 5) != focusBand) {
                continue;   // 只做队首所在这条带，做完才按队列顺序去下一条
            }
            double score = d;
            // 站在带的中间行（距带首 2 行），左右两行都在射程内，不用踩到外侧行
            score += 0.35 * Math.abs(Math.floorMod(za, 5) - 2);
            if (held != null && !held.equals(t.item().name())) {
                score += 1.5;   // switching colour costs a hotbar swap
            }
            if (score < bestScore) {
                bestScore = score;
                best = t;
            }
        }
        return best;
    }


    private Target nextTarget() {
        while (!remaining.isEmpty()) {
            Target t = remaining.get(0);
            BlockPos p = t.pos();
            if (com.zenith.feature.player.World.isChunkLoadedBlockPos(p.x(), p.z())) {
                Block current = com.zenith.feature.player.World.getBlock(p.x(), p.y(), p.z());
                if (current != null && current.id() == t.block().id()) {
                    remaining.remove(0);
                    recordConfirmed(t);
                    continue;
                }
            }
            return t;
        }
        return null;
    }


    /**
     * 5 行一条带：带内沿 x 直行（不再按列蛇形，5 行是靠射程同时铺的），
     * 相邻带方向相反，避免每条带做完都要走回同一侧。
     */
    private void sortSerpentine(java.util.List<Target> targets) {
        targets.sort((a, b) -> {
            int za = a.pos().z() - originZ;
            int zb = b.pos().z() - originZ;
            int bandA = Math.floorDiv(za, 5);
            int bandB = Math.floorDiv(zb, 5);
            if (bandA != bandB) {
                return Integer.compare(bandA, bandB);
            }
            int xa = a.pos().x() - originX;
            int xb = b.pos().x() - originX;
            if (bandA % 2 != 0) {
                xa = REGION - 1 - xa;
                xb = REGION - 1 - xb;
            }
            if (xa != xb) {
                return Integer.compare(xa, xb);
            }
            return Integer.compare(Math.floorMod(za, 5), Math.floorMod(zb, 5));
        });
    }

    /** re-adds every target whose block is missing or has the wrong colour; returns how many */
    private int refillForVerify() {
        inFlight = null;
        aimTargetPos = null;
        batchAttempts.clear();
        remaining.clear();
        skipped.clear();
        deferred.clear();
        for (Target t : allTargets) {
            BlockPos p = t.pos();
            if (!com.zenith.feature.player.World.isChunkLoadedBlockPos(p.x(), p.z())) {
                remaining.add(t);
                continue;
            }
            Block current = com.zenith.feature.player.World.getBlock(p.x(), p.y(), p.z());
            if (current == null || current.id() != t.block().id()) {
                remaining.add(t);
            }
        }
        // 重新按蛇形排序：resume / verify 走的是 allTargets 的原始行序，不排会退化成"一行一行横着走"
        sortSerpentine(remaining);
        placedCount = totalTargets - remaining.size();
        return remaining.size();
    }

    private boolean hasItem(ItemData item) {
        return InventoryUtil.searchPlayerInventory(s -> s != null && s.getId() == item.id()) != -1;
    }

    // =====================================================================
    // stage 2b: restock from the carpet supply chests
    // =====================================================================

    private void startRestock(ItemData item) {
        if (item == null) {
            return;
        }
        // a visit that is already running owns the container: starting another one would reset
        // the phase, close the chest and submit the same clicks a second time
        if (state == State.RESTOCK && restockItem != null) {
            if (cfg().debug) {
                debugLog("restock of {} already in progress, ignoring duplicate request", restockItem.name());
            }
            return;
        }
        Long emptyUntil = emptyRestockUntil.get(item.name());
        if (emptyUntil != null && sessionTick < emptyUntil) {
            return;
        }
        if (emptyUntil != null) {
            emptyRestockUntil.remove(item.name());
        }
        if (failedRestock.contains(item.name())) {
            failRecover("the supply chests ran out of " + item.name() + "; will retry later");
            failedRestock.remove(item.name());
            return;
        }
        startRestock(item, null, State.PRINT);
    }

    private void startRestock(ItemData item, BlockPos at, State returnState) {
        // a chained restock continues the same trip (chests of one supply area are a few blocks
        // apart); only a fresh request from the printing stage starts looking for a new area
        boolean newTrip = state != State.RESTOCK;
        if (item.name().endsWith("carpet")) {
            // 链式补货换颜色也要重算，否则新颜色不在需求表里 → 计划为空 → 被误判成"这箱没有"
            computeTripTargets(item, !newTrip);
        }
        if (newTrip) {
            areaSwitchesThisTrip = 0;
            attemptedSupplyBoxes.clear();
            tripArea.clear();
            tripAnchor = null;
            visitedAreaBoxes.clear();
        }
        takeOnePhase = 0;
        takeOneChestSlot = -1;
        takeOnePlayerSlot = -1;
        restockPlanned = false;
        plannedItems.clear();
        abortRestock = false;
        dropRounds = 0;
        lastRestockPhase = -1;
        lastRestockClicks = -1;
        lastRestockDrops = -1;
        lastRestockX = Double.NaN;
        clickQueue.clear();
        dropQueue.clear();
        if (at != null) {
            restockItem = item;
            activeSupplyPos = at;
            restockPhase = 0;
            restockReturnState = returnState;
            if (newTrip || tripArea.isEmpty()) {
                tripArea.clear();
                tripArea.addAll(clusterAround(at));
                tripAnchor = at;
            }

            info("restocking {} from {} (area of {} chest(s))", item.name(), at, tripArea.size());
            setState(State.RESTOCK);
            return;
        }
        Supply s = supply.get(item.name());
        if (allSupplyBoxes().isEmpty() && (s == null || s.containers().isEmpty())) {
            failRecover("no supply chest known for " + item.name()
                + "; re-scanning the platform to look for it");
            return;
        }
        BlockPos best = newTrip ? chooseBoxForTrip(item) : untriedChestInArea(item, false);
        if (best == null) {
            if (!newTrip) {
                finishVisitWithNothing();
                return;
            }
            if (item.name().endsWith("carpet")) {
                emptyRestockUntil.put(item.name(), sessionTick + EMPTY_CHEST_MEMORY_TICKS);
                warn("no unverified supply box is available for {}; retrying after the chest scan cooldown",
                    item.name());
                return;
            }
            failRecover("no untried supply chest left for " + item.name() + "; will retry later");
            return;
        }
        restockItem = item;
        activeSupplyPos = best;
        restockPhase = 0;
        stillX = Double.NaN;
        stillZ = Double.NaN;
        stillTicks = 0;
        restockReturnState = returnState;
        info("restocking {} from {} (distance {}), area={}, {} known box(es) for this colour",
            item.name(), best, String.format("%.1f", Math.sqrt(distanceSquared(best))),
            tripAnchor, s == null ? 0 : s.containers().size());
        setState(State.RESTOCK);
    }

    /**
     * The output chest, the map/glass supply chest and the water-cleanup trapped chest must never
     * be treated as a carpet supply: opening the trapped chest floods the board.
     */
    private boolean isSpecialChest(BlockPos p) {
        if (p == null) {
            return false;
        }
        return p.equals(mapSupplyPos) || p.equals(outputPos) || p.equals(waterCleanupPos);
    }

    /** every supply chest the scan knows about (frames + chests learned by opening them) */
    private List<BlockPos> allSupplyBoxes() {
        List<BlockPos> all = new ArrayList<>();
        for (BlockPos p : probeBoxes) {
            if (!isSpecialChest(p) && !all.contains(p)) {
                all.add(p);
            }
        }
        for (Supply entry : supply.values()) {
            for (BlockPos p : entry.containers()) {
                if (!isSpecialChest(p) && !all.contains(p)) {
                    all.add(p);
                }
            }
        }
        return all;
    }

    /**
     * The platform has four supply areas and every area holds one chest per colour. A whole area
     * is therefore the unit of a restock trip: walk there once, then open chest after chest in
     * that area instead of walking back and forth for every single colour.
     *
     * <p>Single-linkage clustering: boxes less than 4 blocks apart belong to the same area, which
     * keeps a row of 16 chests together while the separate areas stay apart.</p>
     */
    private List<BlockPos> clusterAround(BlockPos anchor) {
        List<BlockPos> all = allSupplyBoxes();
        List<BlockPos> cluster = new ArrayList<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        cluster.add(anchor);
        queue.add(anchor);
        while (!queue.isEmpty()) {
            BlockPos p = queue.poll();
            for (BlockPos other : all) {
                if (cluster.contains(other)) continue;
                double dx = other.x() - p.x();
                double dy = other.y() - p.y();
                double dz = other.z() - p.z();
                if (dx * dx + dy * dy + dz * dz <= 16.0) {
                    cluster.add(other);
                    queue.add(other);
                }
            }
        }
        return cluster;
    }

    private boolean hasFreshChestObservation(ItemData item, BlockPos p) {
        java.util.Set<Integer> contents = chestColours.get(p);
        Long observedAt = chestColoursAt.get(p);
        if (contents == null || observedAt == null) {
            return false;
        }
        long memoryTicks = contents.contains(item.id())
            ? CHEST_MEMORY_TICKS
            : EMPTY_CHEST_MEMORY_TICKS;
        return sessionTick - observedAt <= memoryTicks;
    }

    private boolean chestMayContain(ItemData item, BlockPos p) {
        if (hasFreshChestObservation(item, p)) {
            return chestColours.get(p).contains(item.id());
        }
        Supply itemSupply = supply.get(item.name());
        return itemSupply != null && itemSupply.containers().contains(p);
    }

    /** the next chest to open for this colour: inside the current area first, then a new area */
    private BlockPos chooseBoxForTrip(ItemData item) {
        while (areaSwitchesThisTrip <= 3) {
            BlockPos box = untriedChestInArea(item, true);
            if (box != null) {
                return box;
            }
            if (!tripArea.isEmpty()) {
                if (++areaSwitchesThisTrip > 3) {
                    return null;
                }
                tripArea.clear();
            }
            BlockPos anchor = null;
            double best = Double.MAX_VALUE;
            for (BlockPos p : allSupplyBoxes()) {
                if (visitedAreaBoxes.contains(p)) continue;
                double d = distanceSquared(p);
                if (d < best) {
                    best = d;
                    anchor = p;
                }
            }
            if (anchor == null) {
                return null;
            }
            tripArea.addAll(clusterAround(anchor));
            visitedAreaBoxes.addAll(tripArea);
            tripAnchor = anchor;
            if (!anchor.equals(lastAreaLog)) {
                lastAreaLog = anchor;
                info("supply area {}", anchor);
            }
        }
        return null;
    }

    /**
     * Remember which colours a chest actually holds, keyed by the chest position. The item frame
     * layout on a real board is not always reliable (frame on a decorative block, wrong item,
     * chunk not loaded), and a wrong supply map is exactly what sends the bot to a far chest.
     */
    private void learnSupplyContents(Container open, int top) {
        if (activeSupplyPos == null || isSpecialChest(activeSupplyPos)) {
            return;
        }
        java.util.Set<Integer> seenColours = new java.util.HashSet<>();
        for (int i = 0; i < top; i++) {
            ItemStack stack = open.getItemStack(i);
            if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0) {
                continue;
            }
            ItemData data = ItemRegistry.REGISTRY.get(stack.getId());
            if (data == null || !data.name().endsWith("carpet")) {
                continue;
            }
            seenColours.add(data.id());
        }
        for (Integer id : seenColours) {
            ItemData data = ItemRegistry.REGISTRY.get(id);
            if (data == null) continue;
            List<BlockPos> boxes = supply
                .computeIfAbsent(data.name(), k -> new Supply(data.name(), data, new ArrayList<>()))
                .containers();
            if (!boxes.contains(activeSupplyPos)) {
                boxes.add(activeSupplyPos);
            }
        }
        chestColours.put(activeSupplyPos, seenColours);
        chestColoursAt.put(activeSupplyPos, sessionTick);
    }

    private double distanceSquared(BlockPos p) {
        double dx = BOT.getX() - (p.x() + 0.5);
        double dz = BOT.getZ() - (p.z() + 0.5);
        return dx * dx + dz * dz;
    }

    private boolean tryNextSupplyBox() {
        if (restockItem == null || !restockItem.name().endsWith("carpet")) return false;
        attemptedSupplyBoxes.add(activeSupplyPos);
        BlockPos next = untriedChestInArea(restockItem, true);
        if (next == null && !hasItem(restockItem)) {
            next = chooseBoxForTrip(restockItem);
        }
        if (next == null) return false;
        info("trying next nearest supply for {} at {} (distance {})", restockItem.name(), next, String.format("%.1f", Math.sqrt(distanceSquared(next))));
        if (containerOpen()) closeContainer();
        activeSupplyPos = next;
        restockPhase = 0;
        stillX = Double.NaN;
        stillZ = Double.NaN;
        stillTicks = 0;
        retries = 0;
        return true;
    }

    /**
     * The map / XP / glass pane supply chest sits under or beside the board and gets walled in by
     * the carpet layer once printing starts, so fetch that kit BEFORE the first carpet is placed.
     */
    private boolean beginPreload() {
        preloadQueue.clear();
        preloading = false;
        info("kit check: maps={} panes={} xpBottles={} level={}",
            countItems(ItemRegistry.MAP), countItems(ItemRegistry.GLASS_PANE),
            countItems(ItemRegistry.EXPERIENCE_BOTTLE),
            CACHE.getPlayerCache().getThePlayer().getLevel());
        if (cfg().printOnly || mapSupplyPos == null || !cfg().preloadItems) {
            return true;
        }
        if (!hasItem(ItemRegistry.MAP)) {
            preloadQueue.add(ItemRegistry.MAP);
        }
        if (!hasItem(ItemRegistry.GLASS_PANE)) {
            preloadQueue.add(ItemRegistry.GLASS_PANE);
        }
        if (cfg().autoRename && CACHE.getPlayerCache().getThePlayer().getLevel() < RENAME_LEVEL
            && !hasItem(ItemRegistry.EXPERIENCE_BOTTLE)) {
            preloadQueue.add(ItemRegistry.EXPERIENCE_BOTTLE);
        }
        if (preloadQueue.isEmpty()) {
            return true;
        }
        preloading = true;
        startPreloadNext();
        return false;
    }

    private void startPreloadNext() {
        ItemData next = preloadQueue.poll();
        if (next == null) {
            preloading = false;
            setState(State.PRINT);
            return;
        }
        info("preloading {} for the post-print stages", next.name());
        startRestock(next, mapSupplyPos, State.PRINT);
    }

    /**
     * The proxy's InventoryManager can keep {@code hasActiveRequest()} true long after the action
     * has been executed, which wedged every stage. Track the future we actually submitted instead
     * and never wait longer than a few seconds.
     */
    private boolean inventoryBusy() {
        if (invCooldownTicks > 0) {
            // the previous request never reported completion: give the manager a moment before
            // a new request is submitted, otherwise the new one cancels the old one mid-flight
            invCooldownTicks--;
            return true;
        }
        if (pendingInv == null) {
            return false;
        }
        if (pendingInv.isDone()) {
            pendingInv = null;
            pendingInvTicks = 0;
            return false;
        }
        if (++pendingInvTicks > 60) {
            warn("inventory action did not finish within 60 ticks, continuing");
            pendingInv = null;
            pendingInvTicks = 0;
            invCooldownTicks = 20;
            return true;
        }
        return true;
    }

    private void trackInventory(com.zenith.util.RequestFuture future) {
        pendingInv = future;
        pendingInvTicks = 0;
    }

    /**
     * Restock watchdog: true only when the visit has been completely frozen for five minutes
     * (no phase change, no queued click, no queued drop, no movement). There is deliberately no
     * wall-clock cap - a chest visit on a slow server may take as long as it needs.
     */
    private boolean checkRestockProgress() {
        boolean moved = Double.isNaN(lastRestockX)
            || Math.abs(BOT.getX() - lastRestockX) > 0.05
            || Math.abs(BOT.getZ() - lastRestockZ) > 0.05;
        boolean changed = restockPhase != lastRestockPhase
            || clickQueue.size() != lastRestockClicks
            || dropQueue.size() != lastRestockDrops
            || moved;
        if (changed) {
            lastRestockPhase = restockPhase;
            lastRestockClicks = clickQueue.size();
            lastRestockDrops = dropQueue.size();
            lastRestockX = BOT.getX();
            lastRestockZ = BOT.getZ();
            lastRestockProgressTick = stateTicks;
            return false;
        }
        return stateTicks - lastRestockProgressTick > 20 * 60 * 5;
    }

    /**
     * 无进度自愈：跳跃（外力无关但常能对齐）→ 清脚下缓存 → 断线重连（服务端重发位置，100% 对齐）。
     * 位置 desync 时服务端会拒绝一切移动包，只有"外力/重连"能破局，所以最后一步是重连。
     */
    private void tickStuckRecovery() {
        if (state != State.PRINT || returningToPrint) {
            return;
        }
        long idle = sessionTick - lastRealProgressTick;
        if (idle < 20 * 30) {
            stuckStage = 0;          // 有进度了，重置升级链
            return;
        }
        if (stuckStage >= 1 && idle < 20 * 45) {
            return;
        }
        if (stuckStage == 0) {
            stuckStage = 1;
            INPUTS.submit(InputRequest.builder().owner(this)
                .input(Input.builder().jumping(true).build())
                .priority(priority()).build());
            warn("no progress for 30s - jumped once (stage 1/3)");
            return;
        }
        if (stuckStage == 1 && idle >= 20 * 45) {
            stuckStage = 2;
            try {
                java.lang.reflect.Method m = BOT.getClass().getDeclaredMethod("resyncTeleport");
                m.setAccessible(true);
                m.invoke(BOT);
                warn("no progress for 45s - resynced the teleport state (stage 2/3)");
            } catch (Throwable t) {
                warn("teleport resync unavailable ({}), going straight to reconnect", t.getClass().getSimpleName());
                stuckStage = 3;
            }
            return;
        }
        if (stuckStage >= 2 && idle >= 20 * 120 && sessionTick - lastReconnectTick > 20 * 180) {
            stuckStage = 3;
            lastReconnectTick = sessionTick;
            warn("no progress for 2 minutes - forcing a reconnect (stage 3/3)");
            try {
                // Proxy.disconnect() is classified as a manual disconnect by ZenithProxy and
                // explicitly cancels AutoReconnect.  Use the kick path so the normal reconnect
                // module owns the next connection attempt.
                com.zenith.Proxy.getInstance().kickDisconnect("MapArt stall recovery", null);
            } catch (Throwable t) {
                warn("could not force a reconnect: {}", t.toString());
            }
        }
    }
    /** 记录启动时背包里已有的物品，之后"新出现"的东西视为捡到的垃圾 */
    private void captureInventoryBaseline() {
        baselineItems.clear();
        Container inv = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        int occupiedSlots = 0;
        for (int slot = 9; slot <= 44; slot++) {
            ItemStack stack = inv.getItemStack(slot);
            if (stack == null || stack.getId() == 0) continue;
            occupiedSlots++;
            baselineItems.merge(stack.getId(), stack.getAmount(), Integer::sum);
        }
        if (occupiedSlots == 0) {
            if (baselineCaptureTicks == 100) {
                warn("inventory baseline is empty; junk cleanup remains disabled until inventory data arrives");
            }
            return;
        }
        baselineCaptured = true;
        info("inventory baseline captured after {} ticks: {} occupied slot(s), {} item type(s)",
            baselineCaptureTicks, occupiedSlots, baselineItems.size());
    }

    /**
     * 丢弃"启动后才捡到"的物品（怪物掉落、玩家给的、商人掉的引线等）。
     * 只动背包区 9~35，不动快捷栏；制图物资和常用生存装备永远保留。
     */
    private void tickJunkDrop() {
        if (!baselineCaptured || state != State.PRINT) {
            return;
        }
        if (stateTicks - lastJunkDropTick < 40 || containerOpen()
            || INVENTORY.hasActiveRequest() || inventoryBusy()) {
            return;
        }
        Container inv = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        for (int slot = 9; slot <= 35; slot++) {
            ItemStack stack = inv.getItemStack(slot);
            if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0) continue;
            ItemData data = ItemRegistry.REGISTRY.get(stack.getId());
            if (data == null) continue;
            if (data.name().endsWith("carpet")) continue;                 // 补给逻辑管地毯
            if (isSingleTake(data) || data == ItemRegistry.EXPERIENCE_BOTTLE
                || data == ItemRegistry.FILLED_MAP) continue;
            if (isEssentialJunkDropItem(data)) continue;                  // 食物、图腾、武器与工具
            if (baselineItems.containsKey(stack.getId())) continue;       // 启动时就有
            if (junkWarned.add(stack.getId())) {
                info("dropping picked-up item {} x{} from slot {}", data.name(), stack.getAmount(), slot);
            }
            lastJunkDropTick = stateTicks;
            INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(priority())
                .actions(List.of(new CheckedDrop(0, slot, stack.getId())))
                .build());
            return;
        }
    }

    private boolean isEssentialJunkDropItem(ItemData item) {
        String name = normalize(item.name());
        return name.equals("golden_carrot")
            || name.equals("totem_of_undying")
            || name.endsWith("_sword")
            || name.endsWith("_pickaxe")
            || name.endsWith("_axe")
            || name.endsWith("_shovel")
            || name.endsWith("_hoe")
            || name.endsWith("_helmet")
            || name.endsWith("_chestplate")
            || name.endsWith("_leggings")
            || name.endsWith("_boots")
            || name.equals("shield")
            || name.equals("bow")
            || name.equals("crossbow")
            || name.equals("trident")
            || name.equals("elytra");
    }

    private void tickRestock() {
        // 补给状态里 3 分钟没取到任何货 → 放弃本趟回打印（人可能卡在 desync 里走不到箱子）
        if (stateTicks - lastRestockTakeTick > 20 * 180 && restockPhase != 3) {
            warn("restock stalled for 3 minutes (phase {}) - aborting this trip", restockPhase);
            abortRestock = true;
            restockPhase = 3;
            waitTicks = 2;
        }
        if (freeStage != 0) {
            tickFreeSlots();
            return;
        }
        if (dropRetreatTicks > 0 && dropQueue.isEmpty()) {
            dropRetreatTicks--;
            // 朝"离开丢弃点"的方向走两步，等物品消失/被别人捡走后再回去补货
            double dx = BOT.getX() - dropRetreatX;
            double dz = BOT.getZ() - dropRetreatZ;
            if (dx * dx + dz * dz < 2.25) {
                float yaw = BOT.getYaw();
                int tx = (int) Math.floor(BOT.getX() - Math.sin(Math.toRadians(yaw)) * 3);
                int tz = (int) Math.floor(BOT.getZ() + Math.cos(Math.toRadians(yaw)) * 3);
                pathNear(new BlockPos(tx, originY, tz), 1);
            }
            waitTicks = 1;
            if (dropRetreatTicks == 0) {
                waitTicks = 10;
            }
            return;
        }
        // No wall-clock cap: a chest visit can legitimately take long on a slow server. Only a
        // visit that stops reacting at all (no phase change, no click, no movement) is retried.
        if (checkRestockProgress()) {
            failRecover("restock of " + (restockItem == null ? "?" : restockItem.name())
                + " stopped making progress");
            return;
        }
        // inventory actions are paced by the proxy with a delay between each action, so the code
        // below must never submit a second request while one is still running (that cancels it)
        int openId = CACHE.getPlayerCache().getInventoryCache().getOpenContainerId();
        if (restockPhase == 0) {
            if (openId != 0) {
                closeContainer();
                return;
            }
            if (!inRestockReach(activeSupplyPos)) {
                walkRestockFlat(activeSupplyPos, 1.2);
                return;
            }
            // The very first click used to be dropped very often: it was sent while the bot was
            // still moving, so the server judged it out of reach / wrong facing. Wait until the
            // bot really stands still and aim at the chest before clicking.
            if (!standStillBeforeClick()) {
                waitTicks = 2;
                return;
            }
            aimAt(activeSupplyPos);
            BARITONE.rightClickBlock(activeSupplyPos.x(), activeSupplyPos.y(), activeSupplyPos.z());
            restockPhase = 1;
            clickTicks = 0;
            waitTicks = 3;
            return;
        }
        if (restockPhase == 1) {
            if (openId == 0) {
                // retry fast: one attempt per ~0.5s instead of the old 1.5s+, and give up on the
                // chest after three attempts instead of wasting a long walk to another one
                if (++clickTicks > 6) {
                    clickTicks = 0;
                    retries++;
                    if (retries > 2) {
                        if (tryNextSupplyBox()) return;
                        failRecover("could not open the supply chest at " + activeSupplyPos
                            + " (dist=" + String.format("%.1f", distanceTo(activeSupplyPos)) + ")");
                        return;
                    }
                    restockPhase = 0;
                    waitTicks = 5;
                    return;
                }
                waitTicks = 2;
                return;
            }
            retries = 0;
            restockPhase = 2;
            clickTicks = 0;
            waitTicks = 2;
            return;
        }
        if (restockPhase == 2) {
            Container open = CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
            int top = open == null || openId == 0 ? 0 : containerTopSlots(open);
            // Zenith creates the window with zero slots before the server sends its inventory.
            if (top == 0) {
                if (++clickTicks > 40) {
                    warn("supply chest {} did not send its inventory", activeSupplyPos);
                    if (!tryNextSupplyBox()) finishVisitWithNothing();
                    return;
                }
                waitTicks = 2;
                return;
            }
            int openContainerId = open.getContainerId();

            // what this chest really contains is authoritative: remember it, so later visits know
            // this box holds that colour even when its item frame was missing or mislabelled
            learnSupplyContents(open, top);

            // a map or a single glass pane is all a print needs - split the stack instead of
            // emptying the chest into the inventory
            if (isSingleTake(restockItem) && handleTakeOne(open, openContainerId, top)) {
                return;
            }
            if (restockPlanned) {
                // this visit already planned (and submitted) its clicks - re-planning would
                // submit the same shift-clicks a second time
                restockPhase = 3;
                waitTicks = 2;
                return;
            }

            planVisit(open, top);
            return;
        }
        // phase 3: close and verify
        if (!clickQueue.isEmpty() || !dropQueue.isEmpty()) {
            waitTicks = 2;
            return;
        }
        if (openId != 0) {
            closeContainer();
            return;
        }
        if (abortRestock) {
            abortRestock = false;
            ItemData skippedItem = restockItem;
            restockItem = null;
            activeSupplyPos = null;
            restockPhase = 0;
            dropRounds = 0;
            chainedRestocks = 0;
            info("restock of {} skipped, resuming {}", skippedItem == null ? "-" : skippedItem.name(),
                restockReturnState);
            setState(restockReturnState);
            return;
        }
        if (!anyPlannedItemCarried()) {
            failRecover("nothing of the planned colours reached the inventory after restocking");
            return;
        }
        if (activeSupplyPos != null) {
            attemptedSupplyBoxes.add(activeSupplyPos);
        }
        boolean finishedCarpetRestock = restockItem != null && restockItem.name().endsWith("carpet");
        plannedItems.clear();
        restockItem = null;
        activeSupplyPos = null;
        dropRounds = 0;
        restockPhase = 0;
        if (preloading) {
            startPreloadNext();
            return;
        }
        // While standing in a supply area, keep opening the neighbouring chests until every
        // needed colour has at least one stack - that is exactly what saves the walk back to the
        // board and the second trip. A whole area is 16 chests a few blocks apart.
        // 触发条件：手上已经没有"马上能放的颜色"（而不是随便一种颜色见底）
        ItemData nextColor = finishedCarpetRestock ? nextTripColour() : null;
        if (restockReturnState == State.PRINT && finishedCarpetRestock
            && nextColor != null && chainedRestocks < 40
            && Math.min(deficitStacks(), freeCarpetSlots() + releasableStacks()) > 0) {
            chainedRestocks++;
            startRestock(nextColor);
            return;
        }
        chainedRestocks = 0;
        // Select the next carpet before walking back. The swap used to start only after the bot
        // had returned to its saved position, making it stand still there while the inventory
        // manager completed the request. The print tick allows this request to overlap the walk.
        if (!preloading && restockReturnState == State.PRINT && returnAfterRestock != null) {
            Target next = nextTarget();
            if (next != null && inventoryCount(next.item()) > 0 && !holdingItem(next.item())) {
                info("preselecting {} while returning to the print area", next.item().name());
                hold(next.item());
            }
        }
        setState(restockReturnState);
    }

    /**
     * Plans what to take out of the chest that is currently open.
     *
     * <p>On this platform every chest holds a single colour (four supply areas, sixteen chests
     * each), so the trip-level work is done by the supply-area logic: the bot stays in one area
     * and opens the neighbouring chests until every needed colour carries a stack. This method
     * only decides how much to take from the chest that is open - one stack for a colour that is
     * not carried yet, up to three for a colour whose lookahead window is large.</p>
     */
    private void planVisit(Container open, int top) {
        if (restockItem == null) {
            abortRestock = true;
            restockPhase = 3;
            waitTicks = 2;
            return;
        }
        if (!restockItem.name().endsWith("carpet")) {
            planSingleItem(open, top);
            return;
        }

        plannedItems.clear();
        int free = Math.min(freeCarpetSlots(), freeSlots());
        // Keep a one-stack plan possible when carrying too many colours. Once the chest
        // confirms it can fill that plan, the release step can trade a carpet slot for it.
        int need = Math.min(deficitStacks(), Math.max(1, free + releasableStacks()));
        if (need <= 0) {
            abortRestock = true;
            restockPhase = 3;
            waitTicks = 2;
            return;
        }
        Map<Integer, Integer> chestStacks = new HashMap<>();
        for (int i = 0; i < top; i++) {
            ItemStack stack = open.getItemStack(i);
            if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0) {
                continue;
            }
            ItemData data = ItemRegistry.REGISTRY.get(stack.getId());
            if (data == null || !data.name().endsWith("carpet")) {
                continue;
            }
            chestStacks.merge(stack.getId(), 1, Integer::sum);
        }
        // 只按本趟需求表（前缀顺序）挑颜色
        List<ItemData> needed = new ArrayList<>();
        for (Integer id : tripDemand.keySet()) {
            ItemData item = ItemRegistry.REGISTRY.get(id);
            if (item != null) {
                needed.add(item);
            }
        }
        needed.sort((a, b) -> Integer.compare(needFor(b), needFor(a)));

        int budget = need;
        Map<Integer, Integer> plan = new LinkedHashMap<>();

        // pass 1: any needed colour that is not carried at all gets one stack - this is what
        // stops the "it is always some other colour that is missing" ping-pong
        for (ItemData item : needed) {
            if (budget <= 0) break;
            if (inventoryCount(item) > 0) continue;
            Integer inChest = chestStacks.get(item.id());
            if (inChest == null || inChest <= 0) continue;
            plan.put(item.id(), 1);
            budget--;
        }
        // pass 2: the remaining budget goes to the colours whose lookahead window is largest
        for (ItemData item : needed) {
            if (budget <= 0) break;
            Integer inChest = chestStacks.get(item.id());
            if (inChest == null || inChest <= 0) continue;
            int already = plan.getOrDefault(item.id(), 0);
            int room = Math.min(inChest - already, stacksWantedFor(item) - already);
            if (room <= 0) continue;
            int give = Math.min(room, budget);
            plan.merge(item.id(), give, Integer::sum);
            budget -= give;
        }

        if (plan.isEmpty()) {
            if (stacksWantedFor(restockItem) == 0 && inventoryCount(restockItem) > 0) {
                info("already carrying {} for this trip; checking other needed colours in the same area",
                    restockItem.name());
                restockPhase = 3;
                return;
            }
            info("nothing to take from {} for {}; chest stacks={}, carried={}, planned demand={}",
                activeSupplyPos, restockItem.name(), describePlan(chestStacks),
                inventoryCount(restockItem), tripDemand.getOrDefault(restockItem.id(), 0));
            if (tryNextSupplyBox()) return;
            finishVisitWithNothing();
            return;
        }
        int plannedStacks = need - budget;
        if (free < plannedStacks) {
            releaseForCarpets(Math.min(3, plannedStacks - free));
            return;
        }

        int queued = 0;
        for (Map.Entry<Integer, Integer> entry : plan.entrySet()) {
            int left = entry.getValue();
            for (int i = 0; i < top && left > 0; i++) {
                ItemStack stack = open.getItemStack(i);
                if (stack == null || stack.getId() != entry.getKey() || stack.getAmount() <= 0) {
                    continue;
                }
                clickQueue.add(new Take(i, entry.getKey()));
                plannedItems.add(entry.getKey());
                tookThisTrip.add(entry.getKey());
                left--;
                queued++;
            }
        }
        if (queued == 0) {
            finishVisitWithNothing();
            return;
        }
        firstTripOfMap = false;
        lastRestockTakeTick = stateTicks;
        info("taking {} stack(s) in {} colour(s): {} (need {} stack(s), free {}, releasable {})",
            queued, plan.size(), describePlan(plan), need, free, releasableStacks());
        restockPlanned = true;
        restockPhase = 3;
    }

    private String describePlan(Map<Integer, Integer> plan) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, Integer> entry : plan.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            ItemData data = ItemRegistry.REGISTRY.get(entry.getKey());
            sb.append(data == null ? ("id" + entry.getKey()) : data.name())
                .append(" x").append(entry.getValue());
        }
        return sb.toString();
    }

    /** stacks this colour would like on top of what is carried, capped per visit */
    /** 本趟补给的目标：itemId -> 组数（按 remaining 前缀算出，正好填满 27 格） */
    private final Map<Integer, Integer> tripDemand = new LinkedHashMap<>();   // 颜色 -> 前缀需求(个数)
    /** 本趟已经拿过的颜色，腾位时不许丢 */
    private final java.util.Set<Integer> tookThisTrip = new java.util.HashSet<>();

    /** 直接朝目标方向前进（潜行状态合并进同一条请求，避免与 onTick 抢输入） */
    private int walkLogTick;
    /** 本 tick 的合并输入状态：走 / 转向 / 蹲，由 submitTickInput() 统一提交一次 */
    private boolean inputWalk;
    private float inputYaw;
    private boolean forcedSneak;

    private static final long CHEST_MEMORY_TICKS = 24000;     // 20 分钟：确认有货的箱子记忆过期
    private static final long EMPTY_CHEST_MEMORY_TICKS = 1200; // 1 分钟：缺色观察过期，等待刷毯机补入
    private static final int FAILED_RESTOCK_TICKS = 18000;    // 15 分钟：缺货颜色解禁

    private void markRestockFailed(String name) {
        failedRestock.add(name);
        failedRestockUntil.put(name, stateTicks + FAILED_RESTOCK_TICKS);
    }

    private boolean restockBlocked(String name) {
        if (!failedRestock.contains(name)) {
            return false;
        }
        Integer until = failedRestockUntil.get(name);
        if (until == null || stateTicks >= until) {
            failedRestock.remove(name);
            failedRestockUntil.remove(name);
            return false;   // 冷却到期，允许再试
        }
        return true;
    }

    /** 还需要再拿几整组 */
    static int stacksToTake(int demand, int held) {
        return demand <= held ? 0 : (demand - held + 63) / 64;
    }

    /**
     * 算可覆盖前缀：最大的 L，使 Σ_c [ceil(held_c/64) + stacksToTake(demand_c(L), held_c)] ≤ 27。
     * demand_c(L) = 前缀里该颜色要放多少块；mustHave 强制加入（触发这趟的颜色即使不在前缀里）。
     */
    private void computeTripTargets(ItemData mustHave) {
        computeTripTargets(mustHave, false);
    }

    /** keepTook=true 保留 tookThisTrip（链式补货换颜色时用） */
    private void computeTripTargets(ItemData mustHave, boolean keepTook) {
        tripDemand.clear();
        if (!keepTook) {
            tookThisTrip.clear();
        }
        if (remaining.isEmpty()) {
            return;
        }
        int hi = Math.min(remaining.size(), 4096);
        int lo = 1;
        int best = 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (slotsForPrefix(mid, mustHave) <= MAX_CARPET_SLOTS) {
                best = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        Map<Integer, Integer> demand = new LinkedHashMap<>();
        for (int i = 0; i < best && i < remaining.size(); i++) {
            demand.merge(remaining.get(i).item().id(), 1, Integer::sum);
        }
        if (mustHave != null) {
            demand.putIfAbsent(mustHave.id(), 64);
        }
        tripDemand.putAll(demand);
        if (stateTicks - lastPlanLogTick > 20 * 60) {
            lastPlanLogTick = stateTicks;
            info("restock plan: {} blocks ahead, {} colours, deficit {} stacks",
                best, tripDemand.size(), deficitStacks());
        }
    }

    /** 覆盖 len 格时，这趟会占掉多少背包格 */
    private int slotsForPrefix(int len, ItemData mustHave) {
        Map<Integer, Integer> counts = new LinkedHashMap<>();
        int limit = Math.min(len, remaining.size());
        for (int i = 0; i < limit; i++) {
            counts.merge(remaining.get(i).item().id(), 1, Integer::sum);
        }
        if (mustHave != null) {
            counts.putIfAbsent(mustHave.id(), 64);
        }
        int slots = 0;
        for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
            ItemData data = ItemRegistry.REGISTRY.get(e.getKey());
            int held = data == null ? 0 : inventoryCount(data);
            int keep = (held + 63) / 64;
            slots += keep + stacksToTake(e.getValue(), held);
        }
        return slots;
    }

    /** 可腾的槽位数（与 findSlotsToFree 同口径） */
    private int releasableStacks() {
        return surplusSlots(restockItem, Integer.MAX_VALUE).size();
    }

    /**
     * 可丢的背包格：按颜色分组，只有"丢掉这格后手里仍不少于本趟需求"才允许丢。
     * 用不上的颜色排前面，其余按个数升序。
     */
    private List<Integer> surplusSlots(ItemData wanted, int max) {
        Container inv = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        Map<Integer, List<Integer>> byColour = new LinkedHashMap<>();
        Map<Integer, ItemData> colours = new LinkedHashMap<>();
        for (int slot = 9; slot <= 44; slot++) {
            ItemData data = releasableCarpet(inv, slot, wanted);
            if (data == null || tookThisTrip.contains(data.id())) continue;
            byColour.computeIfAbsent(data.id(), k -> new ArrayList<>()).add(slot);
            colours.putIfAbsent(data.id(), data);
        }
        List<Integer> unused = new ArrayList<>();
        List<Integer> extra = new ArrayList<>();
        for (Map.Entry<Integer, List<Integer>> e : byColour.entrySet()) {
            ItemData data = colours.get(e.getKey());
            int demand = tripDemand.getOrDefault(e.getKey(), 0);
            int total = inventoryCount(data);
            // 本趟需求表里没有 = 这一趟用不上。不必等整图不再需要，它随时能再补
            boolean unneeded = demand == 0;
            List<Integer> slots = new ArrayList<>(e.getValue());
            slots.sort((a, b) -> Integer.compare(amountAt(inv, a), amountAt(inv, b)));
            for (int slot : slots) {
                int amount = amountAt(inv, slot);
                if (total - amount < demand) break;   // 丢了会低于需求，不许丢
                (unneeded ? unused : extra).add(slot);
                total -= amount;
                if (unused.size() + extra.size() >= max) break;
            }
        }
        List<Integer> result = new ArrayList<>(unused);
        for (int slot : extra) {
            if (result.size() >= max) break;
            result.add(slot);
        }
        return result;
    }

    private int amountAt(Container inv, int slot) {
        ItemStack stack = inv.getItemStack(slot);
        return stack == null ? 0 : stack.getAmount();
    }

    /** 目标缺口（按组算）：Σ stacksToTake(demand_c, held_c) */
    private int deficitStacks() {
        int deficit = 0;
        for (Map.Entry<Integer, Integer> e : tripDemand.entrySet()) {
            ItemData data = ItemRegistry.REGISTRY.get(e.getKey());
            if (data == null) continue;
            deficit += stacksToTake(e.getValue(), inventoryCount(data));
        }
        return deficit;
    }

    private boolean targetsUnmet() {
        return !tripDemand.isEmpty() && deficitStacks() > 0;
    }
    private int stacksWantedFor(ItemData item) {
        if (tripDemand.isEmpty()) {
            return 0;
        }
        return stacksToTake(tripDemand.getOrDefault(item.id(), 0), inventoryCount(item));
    }

    /** a colour the map needs that is not carried at all - only those justify another chest */
    /** 游标往后 128 格内需要、但手里为 0 的颜色 */
    /** 本趟还差、没冷却、且本区还有没开过的箱子 → 选最近的那个颜色 */
    private ItemData nextTripColour() {
        ItemData best = null;
        double bestDist = Double.MAX_VALUE;
        for (Map.Entry<Integer, Integer> e : tripDemand.entrySet()) {
            ItemData item = ItemRegistry.REGISTRY.get(e.getKey());
            if (item == null || restockBlocked(item.name())) continue;
            Long until = emptyRestockUntil.get(item.name());
            if (until != null && sessionTick < until) continue;
            if (stacksToTake(e.getValue(), inventoryCount(item)) <= 0) continue;
            BlockPos box = untriedChestInArea(item, false);
            if (box == null) continue;
            double d = distanceSquared(box);
            if (d < bestDist) {
                bestDist = d;
                best = item;
            }
        }
        return best;
    }

    /** Prefer a known source in this area. Unknown boxes are probed only for a requested colour. */
    private BlockPos untriedChestInArea(ItemData item, boolean allowProbe) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        BlockPos probe = null;
        double probeDist = Double.MAX_VALUE;
        for (BlockPos p : tripArea) {
            if (attemptedSupplyBoxes.contains(p) || isSpecialChest(p)) continue;
            double d = distanceSquared(p);
            if (chestMayContain(item, p)) {
                if (d < bestDist) {
                    bestDist = d;
                    best = p;
                }
            } else if (allowProbe && d < probeDist && !hasFreshChestObservation(item, p)) {
                probeDist = d;
                probe = p;
            }
        }
        return best != null ? best : probe;
    }

    private ItemData colourMissingNearCursor() {
        int limit = Math.min(remaining.size(), 128);
        for (int i = 0; i < limit; i++) {
            ItemData item = remaining.get(i).item();
            if (inventoryCount(item) <= 0) {
                return item;
            }
        }
        return null;
    }

    /** 4 格范围内已经没有"手上有货"的可放格 → 真的被颜色卡住了 */
    private boolean blockedByMissingColour() {
        if (remaining.isEmpty()) {
            return false;
        }
        int limit = Math.min(remaining.size(), 200);
        for (int i = 0; i < limit; i++) {
            Target t = remaining.get(i);
            if (deferred.contains(t.pos())) continue;
            if (distanceTo(t.pos()) > Math.min(BOT.getBlockReachDistance() - 0.4, 4.0)) continue;
            if (inventoryCount(t.item()) > 0) {
                return false;   // 还有能放的
            }
        }
        return true;
    }

    private ItemData missingColour() {
        ItemData best = null;
        int bestNeed = 0;
        for (Supply entry : supply.values()) {
            ItemData item = entry.item();
            if (item == null || restockBlocked(item.name())) continue;
            Long until = emptyRestockUntil.get(item.name());
            if (until != null && sessionTick < until) continue;
            int need = remainingFor(item);
            if (need <= 0 || inventoryCount(item) > 0) continue;
            int band = needFor(item);
            if (band > bestNeed) {
                bestNeed = band;
                best = item;
            }
        }
        return best;
    }

    /**
     * A needed colour that does not carry a full stack yet. Used to keep the bot inside the
     * supply area until every colour it needs is topped up, instead of walking back to the board
     * with a hole in the inventory.
     */
    private ItemData topUpColour() {
        if (freeCarpetSlots() <= 0) {
            return null;   // 27 格全满，跑过去也拿不了，只会来回空转
        }
        ItemData best = null;
        int bestDeficit = 0;
        for (Supply entry : supply.values()) {
            ItemData item = entry.item();
            if (item == null || restockBlocked(item.name())) continue;
            int need = remainingFor(item);
            if (need <= 0) continue;
            int want = Math.min(64, need);
            int have = inventoryCount(item);
            if (have >= want) continue;
            int deficit = want - have;
            if (deficit > bestDeficit) {
                bestDeficit = deficit;
                best = item;
            }
        }
        return best;
    }

    private void releaseForCarpets(int slotsNeeded) {
        if (freeSlotQueue.isEmpty() && dropRounds < 12 && restockItem != null) {
            FreeResult release = findSlotsToFree(slotsNeeded, restockItem);
            if (!release.slots().isEmpty()) {
                freeSlotQueue.addAll(release.slots());
                dropRounds++;
                freeStage = 1;
                freeStageTicks = 0;
                info("inventory is full: closing the chest, turning around, dropping {} stack(s) ({}), then reopening",
                    freeSlotQueue.size(), release.reason());
                return;
            }
        }
        if (restockItem != null && inventoryCount(restockItem) > 0) {
            warn("no carpet slot can be freed for {}; printing with what is carried", restockItem.name());
            abortRestock = true;
            restockPhase = 3;
            waitTicks = 2;
            return;
        }
        if (restockItem != null) {
            emptyRestockUntil.put(restockItem.name(), sessionTick + 2400);
        }
        warn("all 27 carpet slots are used and nothing can be released; cooling down this colour; inventory: {}",
            inventorySummary());
        abortRestock = true;
        restockPhase = 3;
    }

    /** non-carpet bulk items (experience bottles): one or two stacks are enough */
    private void planSingleItem(Container open, int top) {
        int free = freeSlots();
        int mergeableSlot = partialStackSpace(restockItem) > 0 ? 1 : 0;
        String itemName = normalize(restockItem.name());
        long carried = itemName.equals("totem_of_undying")
            ? countTotems(restockItem)
            : countItems(restockItem);
        int stackLimit = Math.min(2, free + mergeableSlot);
        if (itemName.equals("totem_of_undying")) {
            stackLimit = Math.min(stackLimit, Math.max(0, TOTEM_RESERVE - (int) carried));
        } else if (itemName.equals("golden_carrot") || restockItem == ItemRegistry.EXPERIENCE_BOTTLE) {
            stackLimit = Math.min(stackLimit, 1);
        }
        if (stackLimit <= 0 && (isSurvivalSupplyItem(restockItem) || restockItem == ItemRegistry.EXPERIENCE_BOTTLE)) {
            FreeResult release = dropRounds < 3 ? findSlotsToFree(1, restockItem) : new FreeResult(List.of(), "");
            if (!release.slots().isEmpty()) {
                freeSlotQueue.addAll(release.slots());
                dropRounds++;
                freeStage = 1;
                freeStageTicks = 0;
                info("inventory is full: closing the chest, releasing one spare carpet stack ({}), then reopening",
                    release.reason());
                return;
            }
            warn("no inventory slot can be freed for {}; skipping this reserve refill for now",
                restockItem.name());
            abortRestock = true;
            restockPhase = 3;
            waitTicks = 2;
            return;
        }
        if (stackLimit <= 0 || inventoryCount(restockItem) >= 64) {
            if (hasItem(restockItem)) {
                abortRestock = true;
                restockPhase = 3;
                waitTicks = 2;
                return;
            }
            failRecover("inventory has no room for " + restockItem.name());
            return;
        }
        plannedItems.clear();
        int queued = 0;
        int limit = stackLimit;
        for (int i = 0; i < top && queued < limit; i++) {
            ItemStack stack = open.getItemStack(i);
            if (stack == null || stack.getId() != restockItem.id() || stack.getAmount() <= 0) {
                continue;
            }
            clickQueue.add(new Take(i, restockItem.id()));
            plannedItems.add(restockItem.id());
            queued++;
        }
        if (queued == 0) {
            finishVisitWithNothing();
            return;
        }
        info("taking {} stack(s) of {}", queued, restockItem.name());
        restockPlanned = true;
        restockPhase = 3;
    }

    private boolean isSurvivalSupplyItem(ItemData item) {
        if (item == null || item.name() == null) {
            return false;
        }
        String name = normalize(item.name());
        return name.equals("golden_carrot") || name.equals("totem_of_undying");
    }

    private void finishVisitWithNothing() {
        ItemData skipped = restockItem;
        if (skipped != null && skipped.name().endsWith("carpet")) {
            emptyRestockUntil.put(skipped.name(), sessionTick + EMPTY_CHEST_MEMORY_TICKS);
        }
        restockItem = null;
        activeSupplyPos = null;
        restockPhase = 0;
        dropRounds = 0;
        if (containerOpen()) {
            closeContainer();
        }
        if (preloading) {
            startPreloadNext();
            return;
        }
        if (skipped != null) {
            info("{} had nothing for us; leaving it eligible for a later rescan", skipped.name());
        }
        info("nothing taken for {}, closing the chest", skipped == null ? "-" : skipped.name());
        setState(restockReturnState);
    }

    private boolean anyPlannedItemCarried() {
        if (plannedItems.isEmpty()) {
            return restockItem != null && hasItem(restockItem);
        }
        Container inv = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        for (int slot = 9; slot <= 44; slot++) {
            ItemStack stack = inv.getItemStack(slot);
            if (stack != null && stack.getId() != 0 && plannedItems.contains(stack.getId())) {
                return true;
            }
        }
        return false;
    }

    private String inventorySummary() {
        Container inv = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        java.util.Map<String, Integer> counts = new java.util.TreeMap<>();
        for (int slot = 9; slot <= 44; slot++) {
            ItemStack stack = inv.getItemStack(slot);
            if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0) {
                continue;
            }
            ItemData data = ItemRegistry.REGISTRY.get(stack.getId());
            String name = data == null ? ("id" + stack.getId()) : data.name();
            counts.merge(name, stack.getAmount(), Integer::sum);
        }
        StringBuilder sb = new StringBuilder();
        counts.forEach((k, v) -> {
            if (sb.length() > 0) {
                sb.append(';');
            }
            sb.append(k).append('x').append(v);
        });
        return sb.toString();
    }

    /** next colour the current band needs but which is (nearly) empty in the inventory */
    private ItemData nextLowNeededColor() {
        ItemData best = null;
        int bestCount = Integer.MAX_VALUE;
        for (Supply entry : supply.values()) {
            ItemData item = entry.item();
            if (restockBlocked(item.name()) || needFor(item) <= 0) {
                continue;
            }
            int have = inventoryCount(item);
            if (have >= 64) {
                continue;
            }
            if (have < bestCount) {
                bestCount = have;
                best = item;
            }
        }
        return best;
    }

    private int freeSlots() {
        Container inv = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        int free = 0;
        for (int slot = 9; slot <= 44; slot++) {
            ItemStack stack = inv.getItemStack(slot);
            if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0) {
                free++;
            }
        }
        return free;
    }

    /**
     * 36 slots in total (hotbar + main inventory). Carpets may occupy at most 27 of them; the
     * remaining 9 belong to food, the totem, maps, glass panes and the other supplies and are
     * never counted as carpet space and never dropped.
     */
    private static final int MAX_CARPET_SLOTS = 27;

    private int carpetSlotsUsed() {
        Container inv = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        int used = 0;
        for (int slot = 9; slot <= 44; slot++) {
            ItemStack stack = inv.getItemStack(slot);
            if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0) {
                continue;
            }
            ItemData data = ItemRegistry.REGISTRY.get(stack.getId());
            if (data != null && data.name().endsWith("carpet")) {
                used++;
            }
        }
        return used;
    }

    /** carpet slots still available; the 9 non-carpet slots are excluded on purpose */
    private int freeCarpetSlots() {
        return Math.max(0, MAX_CARPET_SLOTS - carpetSlotsUsed());
    }

    private int inventoryCount(ItemData item) {
        Container inv = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        int count = 0;
        for (int slot = 9; slot <= 44; slot++) {
            ItemStack stack = inv.getItemStack(slot);
            if (stack != null && stack.getId() == item.id()) {
                count += stack.getAmount();
            }
        }
        return count;
    }

    /** Look ahead across two 5-row bands so a dominant colour lasts longer. */
    private static final int RESTOCK_WINDOW = 10 * 128;

    /** hard ceiling of one colour per chest visit, keeps room for the other colours */
    private static final int MAX_RESTOCK_STACKS = 3;

    /** how many blocks of this colour the current map still needs anywhere on the board */
    private int remainingFor(ItemData item) {
        if (item == null) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < remaining.size(); i++) {
            Target t = remaining.get(i);
            if (t.item() != null && t.item().id() == item.id()) {
                count++;
            }
        }
        return count;
    }

    /**
     * Colours the map still needs that have no stack in the inventory yet - those need a free
     * slot kept in reserve so a single greedy restock can not lock them out.
     */
    private int coloursNotCarried(ItemData except) {
        Set<Integer> ids = new HashSet<>();
        for (int i = 0; i < remaining.size(); i++) {
            Target t = remaining.get(i);
            ItemData it = t.item();
            if (it == null || (except != null && it.id() == except.id()) || !ids.add(it.id())) {
                continue;
            }
            if (inventoryCount(it) > 0) {
                ids.remove(it.id());
            }
        }
        return ids.size();
    }

    private int needFor(ItemData item) {
        int count = 0;
        int limit = Math.min(remaining.size(), RESTOCK_WINDOW);
        for (int i = 0; i < limit; i++) {
            if (remaining.get(i).item().id() == item.id()) {
                count++;
            }
        }
        return count;
    }

    private int partialStackSpace(ItemData item) {
        Container inv = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        int space = 0;
        for (int slot = 9; slot <= 44; slot++) {
            ItemStack stack = inv.getItemStack(slot);
            if (stack != null && stack.getId() == item.id() && stack.getAmount() < 64)
                space += 64 - stack.getAmount();
        }
        return space;
    }

    private void submitNextShiftClick() {
        if (clickQueue.isEmpty()) {
            return;
        }
        Container open = CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
        int openId = CACHE.getPlayerCache().getInventoryCache().getOpenContainerId();
        if (open == null || openId == 0) {
            clickQueue.clear();
            return;
        }
        if (inventoryBusy() || INVENTORY.hasActiveRequest()) {
            waitTicks = 1;
            return;
        }
        // One request can carry many clicks; the manager itself spaces them by actionDelayTicks.
        // Submitting one request per stack with a fixed 6 tick wait made restocking crawl.
        List<com.zenith.feature.inventory.actions.InventoryAction> actions = new ArrayList<>();
        while (!clickQueue.isEmpty() && actions.size() < 8) {
            Take take = clickQueue.poll();
            if (take == null) {
                break;
            }
            ItemStack stack = open.getItemStack(take.slot());
            if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0
                || stack.getId() != take.itemId()) {
                continue;
            }
            actions.add(new ShiftClick(openId, take.slot(), ShiftClickItemAction.LEFT_CLICK));
        }
        if (actions.isEmpty()) {
            return;
        }
        trackInventory(INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(priority())
            .actions(actions).build()));
        waitTicks = 2;
    }

    /** shift-click the excess stacks from the player inventory back into the open chest */
    private void submitReturnClicks() {
        Container open = CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
        int openId = CACHE.getPlayerCache().getInventoryCache().getOpenContainerId();
        if (open == null || openId == 0) {
            returnQueue.clear();
            return;
        }
        if (inventoryBusy() || INVENTORY.hasActiveRequest()) {
            waitTicks = 1;
            return;
        }
        List<com.zenith.feature.inventory.actions.InventoryAction> actions = new ArrayList<>();
        while (!returnQueue.isEmpty() && actions.size() < 8) {
            Integer slot = returnQueue.poll();
            if (slot == null) {
                break;
            }
            ItemStack stack = open.getItemStack(slot);
            if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0) {
                continue;
            }
            actions.add(new ShiftClick(openId, slot, ShiftClickItemAction.LEFT_CLICK));
        }
        if (actions.isEmpty()) {
            return;
        }
        trackInventory(INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(priority())
            .actions(actions).build()));
        waitTicks = 3;
    }

    /**
     * 背包满时的流程：关箱 → 转身 180° → 丢地毯（箱子关着，直接丢玩家背包槽）→ 重新开箱补给。
     * 关箱再丢是为了让物品落在身后而不是箱子方向，并且丢完能立刻重开箱子继续拿。
     */
    private void tickFreeSlots() {
        freeStageTicks++;
        switch (freeStage) {
            case 1 -> {   // 关箱
                if (containerOpen()) {
                    closeContainer();
                    waitTicks = 12;
                } else {
                    freeStage = 2;
                    waitTicks = 2;
                }
            }
            case 2 -> {   // 转身 180°
                float yaw = BOT.getYaw() + 180.0f;
                INPUTS.submit(InputRequest.builder().owner(this)
                    .input(Input.builder().build()).yaw(yaw).priority(priority()).build());
                waitTicks = 4;
                freeStage = 3;
            }
            case 3 -> {   // 丢（箱子已关，containerId 用 0 直接操作玩家背包）
                if (freeSlotQueue.isEmpty() || freeStageTicks > 200) {
                    freeSlotQueue.clear();
                    freeStage = 4;
                    waitTicks = 4;
                    return;
                }
                if (inventoryBusy() || INVENTORY.hasActiveRequest()) {
                    waitTicks = 1;
                    return;
                }
                List<com.zenith.feature.inventory.actions.InventoryAction> actions = new ArrayList<>();
                while (!freeSlotQueue.isEmpty() && actions.size() < 3) {
                    Integer slot = freeSlotQueue.poll();
                    if (slot == null) break;
                    Container inventory = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
                    ItemData carpet = releasableCarpet(inventory, slot, restockItem);
                    if (carpet != null) actions.add(new CheckedDrop(0, slot, carpet.id()));
                }
                if (!actions.isEmpty()) {
                    trackInventory(INVENTORY.submit(InventoryActionRequest.builder().owner(this)
                        .priority(priority()).actions(actions).build()));
                }
                waitTicks = 4;
            }
            case 4 -> {   // 重新开箱，交给原来的补给流程继续
                if (containerOpen()) {
                    freeStage = 0;
                    freeStageTicks = 0;
                    restockPhase = 0;
                    waitTicks = 2;
                    return;
                }
                if (activeSupplyPos == null || freeStageTicks > 160) {
                    freeStage = 0;
                    freeStageTicks = 0;
                    abortRestock = true;
                    return;
                }
                BARITONE.rightClickBlock(activeSupplyPos.x(), activeSupplyPos.y(), activeSupplyPos.z());
                waitTicks = 8;
            }
            default -> { freeStage = 0; }
        }
    }

    /** The inventory manager can execute a queued action after the slot has changed. */
    private static final class CheckedDrop extends com.zenith.feature.inventory.actions.DropItem {
        private final int expectedItem;
        CheckedDrop(int containerId, int slot, int expectedItem) {
            super(containerId, slot, DropItemAction.DROP_SELECTED_STACK);
            this.expectedItem = expectedItem;
        }
        @Override
        public org.geysermc.mcprotocollib.protocol.codec.MinecraftPacket packet() {
            var cache = CACHE.getPlayerCache().getInventoryCache();
            if (cache.getOpenContainerId() != containerId()) return null;
            var open = cache.getOpenContainer();
            if (open == null || getSlotId() >= open.getSize()) return null;
            var stack = open.getItemStack(getSlotId());
            if (stack == null || stack.getId() != expectedItem) return null;
            return super.packet();
        }
    }

    private void submitNextDrop() {
        Integer slot = dropQueue.poll();
        if (slot == null) {
            return;
        }
        Container open = CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
        int openId = CACHE.getPlayerCache().getInventoryCache().getOpenContainerId();
        if (open == null || openId == 0) {
            dropQueue.clear();
            return;
        }
        ItemStack stack = open.getItemStack(slot);
        if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0) {
            return;
        }
        ItemData carpet = ItemRegistry.REGISTRY.get(stack.getId());
        if (carpet == null || !carpet.name().endsWith("_carpet")) return;
        turnAwayFromDrop();
        trackInventory(INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(priority())
            .actions(new CheckedDrop(openId, slot, stack.getId())).build()));
        // 物品是掉在"脚下方块"上的，光转向 180° 没用——必须马上离开掉落点
        dropRetreatTicks = 14;
        dropRetreatX = BOT.getX();
        dropRetreatZ = BOT.getZ();
        waitTicks = 6;
    }

    private void closeContainer() {
        INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(priority())
            .actions(new CloseContainer()).build());
        waitTicks = 12;
    }

    /** submit one shift click (official action with the real container id) */
    private boolean submitShiftClick(int slot) {
        Container open = CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
        int openId = CACHE.getPlayerCache().getInventoryCache().getOpenContainerId();
        if (open == null || openId == 0 || inventoryBusy()) {
            return false;
        }
        ItemStack stack = open.getItemStack(slot);
        if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0) {
            return false;
        }
        trackInventory(INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(priority())
            .actions(new ShiftClick(openId, slot, ShiftClickItemAction.LEFT_CLICK)).build()));
        waitTicks = 10;
        return true;
    }

    /** what a slot release did, with the tier it came from (for the log line) */
    private record FreeResult(List<Integer> slots, String reason) {
    }

    /**
     * Graded slot release for the restock stage.
     *
     * <p>Tier 1 drops colours the map does not need any more at all. Tier 2 drops colours that
     * are carried far beyond the lookahead window (keeping the window itself intact). Tier 3 is
     * the last resort and drops a single stack of the biggest carried carpet of another colour -
     * the one that is cheapest to fetch again - so a restock can never end in a hard failure.</p>
     *
     * @return player-inventory slots to shift-click away; empty when nothing may be dropped
     */
    private FreeResult findSlotsToFree(int max, ItemData wantedItem) {
        Container inv = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        List<Integer> picked = new ArrayList<>();

        // 统一口径：先按"丢完仍满足本趟需求"挑（surplusSlots），挑不到才走兜底
        List<Integer> shared = surplusSlots(wantedItem, max);
        if (!shared.isEmpty()) {
            return new FreeResult(shared, "surplus beyond this trip's demand");
        }

        // tier 1: 这张图完全不用了的颜色
        for (int slot = 9; slot <= 44 && picked.size() < max; slot++) {
            ItemData data = releasableCarpet(inv, slot, wantedItem);
            if (data == null) continue;
            if (tookThisTrip.contains(data.id())) continue;    // 本趟刚拿的不丢
            boolean wanted = tripDemand.containsKey(data.id());
            if (!wanted && remainingFor(data) == 0) {
                picked.add(slot);
            }
        }
        if (!picked.isEmpty()) {
            return new FreeResult(picked, "unused colours");
        }

        // tier 2: 超出本趟目标的部分（不再用"窗口 surplus"误判刚拿的货）
        List<int[]> over = new ArrayList<>();
        for (int slot = 9; slot <= 44; slot++) {
            ItemData data = releasableCarpet(inv, slot, wantedItem);
            if (data == null) {
                continue;
            }
            if (tookThisTrip.contains(data.id())) continue;
            int target = tripDemand.getOrDefault(data.id(), 0);
            int surplus = inventoryCount(data) - Math.max(target, needFor(data));
            if (surplus >= 64) {
                over.add(new int[]{slot, surplus});
            }
        }
        over.sort((a, b) -> Integer.compare(b[1], a[1]));
        for (int[] entry : over) {
            if (picked.size() >= max) {
                break;
            }
            picked.add(entry[0]);
        }
        if (!picked.isEmpty()) {
            return new FreeResult(picked, "colours over the lookahead window");
        }

        // tier 3: one stack of the biggest carried carpet, easiest to restock again
        ItemData head = remaining.isEmpty() ? null : remaining.get(0).item();
        int biggest = biggestCarpetSlot(inv, wantedItem, head);
        if (biggest < 0) {
            biggest = biggestCarpetSlot(inv, wantedItem, null);
        }
        if (biggest >= 0) {
            return new FreeResult(List.of(biggest), "biggest carried colour (last resort)");
        }
        return new FreeResult(List.of(), "nothing");
    }

    /** the carpet in this slot when it is a releasable colour, otherwise null (junk is untouched) */
    private ItemData releasableCarpet(Container inv, int slot, ItemData except) {
        ItemStack stack = inv.getItemStack(slot);
        if (stack == null || stack.getId() == 0 || stack.getAmount() <= 0) {
            return null;
        }
        ItemData data = ItemRegistry.REGISTRY.get(stack.getId());
        if (data == null || !data.name().endsWith("carpet")) {
            return null;
        }
        if (except != null && data.id() == except.id()) {
            return null;
        }
        return data;
    }

    private int biggestCarpetSlot(Container inv, ItemData except, ItemData alsoExcept) {
        int best = -1;
        int bestAmount = 0;
        for (int slot = 9; slot <= 44; slot++) {
            ItemData data = releasableCarpet(inv, slot, except);
            if (data == null || (alsoExcept != null && data.id() == alsoExcept.id())) {
                continue;
            }
            int amount = inventoryCount(data);
            if (amount > bestAmount) {
                bestAmount = amount;
                best = slot;
            }
        }
        return best;
    }

    /** turn the bot around so dropped items fly away instead of being picked up again */
    private void turnAwayFromDrop() {
        float yaw = BOT.getYaw() + 180.0f;
        INPUTS.submit(InputRequest.builder()
            .owner(this)
            .input(Input.builder().build())
            .yaw(yaw)
            .priority(priority())
            .build());
    }

    private boolean containerOpen() {
        return CACHE.getPlayerCache().getInventoryCache().getOpenContainerId() != 0;
    }

    /** start a path only when nothing is being pathed, otherwise long walks never finish */
    /**
     * The output chest / cartography table / anvil sit under the board. The pathfinder has
     * allowBreak enabled, so asking it to reach a position below the floor makes it mine a hole.
     * Always walk to the column above such a target instead.
     */
    /** the interaction reach check; boards hide the chests 3 blocks under the surface */
    private boolean inReach(BlockPos p) {
        boolean below = originY != 0 && p.y() < originY - 1;
        return distanceTo(p) <= (below ? 4.0 : 3.2);
    }

    /**
     * Reach test for opening a supply chest. Tighter than {@link #inReach}: 3.2/4.0 is fine for
     * walking, but the click itself needs to be well inside the server side interaction range.
     */
    private boolean inRestockReach(BlockPos p) {
        boolean below = originY != 0 && p.y() < originY - 1;
        return distanceTo(p) <= (below ? 3.6 : 2.8);
    }

    /**
     * True once the bot has held (almost) the same position for two ticks. A right click that is
     * sent while the bot is still sliding is discarded by the server, which is why the first
     * chest click so often did nothing.
     */
    private boolean standStillBeforeClick() {
        if (BARITONE.isActive()) {
            stillX = Double.NaN;
            stillZ = Double.NaN;
            stillTicks = 0;
            return false;
        }
        boolean same = !Double.isNaN(stillX)
            && Math.abs(BOT.getX() - stillX) < 0.03
            && Math.abs(BOT.getZ() - stillZ) < 0.03;
        stillTicks = same ? stillTicks + 1 : 0;
        stillX = BOT.getX();
        stillZ = BOT.getZ();
        return stillTicks >= 2;
    }

    /** face the chest before interacting, so the client packet carries a sensible rotation */
    private void aimAt(BlockPos p) {
        double dx = (p.x() + 0.5) - BOT.getX();
        double dz = (p.z() + 0.5) - BOT.getZ();
        double dy = (p.y() + 0.5) - (BOT.getY() + 1.62);
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, horizontal));
        INPUTS.submit(InputRequest.builder().owner(this)
            .input(Input.builder().build())
            .yaw(yaw).pitch(pitch).priority(priority()).build());
    }

    private void pathSafe(BlockPos p, int range) {
        if (originY != 0 && p.y() < originY - 1) {
            pathNear(new BlockPos(p.x(), originY, p.z()), range);
        } else {
            pathNear(p, range);
        }
    }

    /** A level cardinal route across the board: no jumping, climbing or stepping off its edge. */
    private void walkRestockFlat(BlockPos target, double radius) {
        if (target == null) return;
        int x = (int) Math.floor(BOT.getX()), z = (int) Math.floor(BOT.getZ());
        BlockPos here = new BlockPos(x, originY, z);
        if (restockWalkTarget == null || !restockWalkTarget.equals(target)) {
            if (BARITONE.isActive()) BARITONE.stop();
            restockWalk.clear();
            restockWalkTarget = target;
            restockWalkStuck = 0;
            restockWalkFails = 0;
            restockWalkX = Double.NaN;
        } else if (restockWalk.isEmpty() && BARITONE.isActive()) {
            // The fallback pathfinder owns this leg until its request is finished.
            return;
        }
        if (!restockWalk.isEmpty()) {
            BlockPos next = restockWalk.peekFirst();
            double dx = next.x() + 0.5 - BOT.getX(), dz = next.z() + 0.5 - BOT.getZ();
            if (dx * dx + dz * dz < 0.09) {
                restockWalk.removeFirst();
                restockWalkStuck = 0;
                restockWalkX = Double.NaN;
            } else {
                if (Double.isNaN(restockWalkX) || Math.abs(BOT.getX() - restockWalkX) + Math.abs(BOT.getZ() - restockWalkZ) > 0.04) {
                    restockWalkX = BOT.getX(); restockWalkZ = BOT.getZ(); restockWalkStuck = 0;
                } else if (++restockWalkStuck > 40) {
                    restockWalk.clear(); restockWalkStuck = 0;
                    warn("flat restock route blocked at {}; recalculating", next);
                    return;
                }
                float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                INPUTS.submit(InputRequest.builder().owner(this)
                    .input(Input.builder().pressingForward(true).jumping(false).sneaking(false).build())
                    .yaw(yaw).priority(priority()).build());
                return;
            }
        }
        var queue = new ArrayDeque<BlockPos>();
        var previous = new HashMap<BlockPos, BlockPos>();
        queue.add(here); previous.put(here, here);
        BlockPos goal = null;
        int[][] dirs = {{1,0},{-1,0},{0,1},{0,-1}};
        while (!queue.isEmpty()) {
            BlockPos p = queue.removeFirst();
            double dx = p.x() - target.x(), dz = p.z() - target.z();
            if (dx * dx + dz * dz <= radius * radius && !p.equals(here)) { goal = p; break; }
            for (int[] d : dirs) {
                BlockPos n = new BlockPos(p.x() + d[0], originY, p.z() + d[1]);
                if (n.x() < originX || n.x() >= originX + REGION || n.z() < originZ || n.z() >= originZ + REGION || previous.containsKey(n)) continue;
                Block floor = blockAt(n.addY(-1)), feet = blockAt(n), head = blockAt(n.addY(1));
                if (floor == null || !floor.solidBlock() || feet == null || !(feet.isAir() || isCarpet(feet)) || head == null || !head.isAir()) continue;
                previous.put(n, p); queue.addLast(n);
            }
        }
        if (goal == null) {
            if (++restockWalkFails >= 2) {
                // the level A* only searches inside the board rectangle; the supply chest may sit
                // outside it, so fall back to the normal pathfinder instead of waiting forever
                restockWalkFails = 0;
                warn("no level restock route to {}; using the pathfinder instead", target);
                pathNear(target, 2);
                return;
            }
            warn("no level restock route to {}; waiting for a clear loaded route", target);
            waitTicks = 40;
            return;
        }
        restockWalkFails = 0;
        while (!goal.equals(here)) { restockWalk.addFirst(goal); goal = previous.get(goal); }
    }

    private void pathNear(BlockPos p, int range) {
        if (state == State.PRINT && pending == null) setForcedSneak(false);
        if (!com.zenith.Globals.BARITONE.isActive()) {
            com.zenith.Globals.BARITONE.pathTo(new GoalNear(p, range));
        }
    }

    private double distanceTo(BlockPos p) {
        double dx = BOT.getX() - (p.x() + 0.5);
        double dy = BOT.getY() - (p.y() + 0.5);
        double dz = BOT.getZ() - (p.z() + 0.5);
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    // =====================================================================
    // stage 3: draw the map at the map centre
    // =====================================================================

    private void tickDraw() {
        if (cfg().printOnly) {
            info("print-only mode, stopping after printing");
            setState(State.NEXT);
            return;
        }
        if (!hasItem(ItemRegistry.MAP)) {
            warn("no empty map in the inventory, going to the supply chest");
            startRestock(ItemRegistry.MAP, mapSupplyPos, State.DRAW);
            return;
        }
        if (distanceTo(center) > 2.0) {
            pathNear(center, 1);
            waitTicks = 10;
            return;
        }
        if (!hold(ItemRegistry.MAP)) {
            waitTicks = 3;
            return;
        }
        mapIdsBeforeDraw = mapIdsInPlayerSlots();
        drawnMapId = null;
        lockedMapId = null;
        mapIdsBeforeLockTake = null;
        INPUTS.submit(InputRequest.builder().owner(this)
            .input(Input.builder().rightClick(true)
                .clickTarget(com.zenith.feature.player.ClickTarget.None.INSTANCE)
                .hand(Hand.MAIN_HAND)
                .clickRequiresRotation(false)
                .build())
            .priority(priority())
            .build());
        info("drawing map at the platform centre, waiting {} ticks", cfg().pauseTicks);
        waitTicks = Math.max(20, cfg().pauseTicks);
        setState(State.LOCK);
    }

    private Set<Integer> mapIdsBeforeDraw = Set.of();
    private Set<Integer> mapIdsBeforeLockTake;
    private Integer drawnMapId;
    private Integer lockedMapId;
    private long lockTakeDeadline;

    private Set<Integer> mapIdsInPlayerSlots() {
        Set<Integer> ids = new HashSet<>();
        Container inv = CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
        for (int slot = 9; slot <= 44; slot++) {
            int offset = inv.getContainerId() == 0 ? slot : toContainerSlot(slot, inv.getSize());
            if (offset < 0) break;
            Integer id = mapId(inv.getItemStack(offset));
            if (id != null) ids.add(id);
        }
        return ids;
    }

    private Integer newMapId(Set<Integer> previousIds) {
        Set<Integer> ids = mapIdsInPlayerSlots();
        ids.removeAll(previousIds);
        return ids.size() == 1 ? ids.iterator().next() : null;
    }

    private Integer mapId(ItemStack stack) {
        return stack != null && stack.getId() == ItemRegistry.FILLED_MAP.id() && stack.getAmount() > 0
            ? stack.getDataComponentsOrEmpty().get(DataComponentTypes.MAP_ID)
            : null;
    }

    private int findMapInSlots(Container inv, int start, int end, Integer id, boolean requireName) {
        if (id == null) return -1;
        for (int slot = start; slot < end; slot++) {
            ItemStack stack = inv.getItemStack(slot);
            if (id.equals(mapId(stack)) && (!requireName || mapHasCurrentName(stack))) {
                return slot;
            }
        }
        return -1;
    }

    private boolean mapHasCurrentName(ItemStack stack) {
        Component name = stack.getDataComponentsOrEmpty().get(DataComponentTypes.CUSTOM_NAME);
        return name != null && currentName.equals(plain(name));
    }
    private int renameAttempts;
    private int drawAttempts;
    private enum CleanupPhase { APPROACH, OPEN, CLOSE }

    private CleanupPhase waterCleanupPhase;
    private int waterCleanupAttempts;
    private int waterCleanupCloseAttempts;
    private long waterCleanupDeadline;
    private long waterCleanupNextPathTick;
    private InputRequestFuture waterCleanupClickFuture;
    private BlockPos waterCleanupStand;
    private final Set<BlockPos> waterCleanupTriedStands = new HashSet<>();
    private BlockPos lastFastFallbackPos;

    private static final int MAX_WATER_CLEANUP_ATTEMPTS = 3;
    private static final int WATER_CLEANUP_OPEN_TIMEOUT_TICKS = 60;
    private static final int WATER_CLEANUP_PATH_TIMEOUT_TICKS = 20 * 30;
    private static final int WATER_CLEANUP_CLOSE_TIMEOUT_TICKS = 40;

    // =====================================================================
    // stage 4: lock the map in the cartography table
    // =====================================================================

    private boolean isSingleTake(ItemData item) {
        return item == ItemRegistry.MAP || item == ItemRegistry.GLASS_PANE || item == ItemRegistry.ANVIL;
    }

    /**
     * Takes exactly one item out of a chest. The clicks MUST be separate requests: the proxy caches
     * the carried ("mouse") stack from server packets, so a batch of clicks is executed before the
     * cache catches up and the follow up clicks get skipped.
     */
    private boolean handleTakeOne(Container open, int openId, int top) {
        ItemStack mouse = CACHE.getPlayerCache().getInventoryCache().getMouseStack();
        boolean carrying = mouse != null && mouse.getId() != 0 && mouse.getAmount() > 0;

        if (takeOnePhase == 0) {
            takeOneChestSlot = -1;
            for (int i = 0; i < top; i++) {
                ItemStack st = open.getItemStack(i);
                if (st != null && st.getId() == restockItem.id() && st.getAmount() > 0) {
                    takeOneChestSlot = i;
                    break;
                }
            }
            if (takeOneChestSlot < 0) {
                return false;
            }
            takeOnePlayerSlot = -1;
            for (int i = top; i < open.getSize(); i++) {
                ItemStack st = open.getItemStack(i);
                if (st == null || st.getId() == 0 || st.getAmount() <= 0) {
                    takeOnePlayerSlot = i;
                    break;
                }
            }
            if (takeOnePlayerSlot < 0) {
                warn("no free inventory slot to split {} into", restockItem.name());
                return false;
            }
            if (carrying) {
                // Something is already on the cursor. Clicking the chest slot again and again
                // only swapped the stacks forever and re-submitted the same click every 4 ticks,
                // so put the carried stack into the free slot instead - once, bounded.
                if (++takeOneWaited > 12) {
                    warn("split {}: the cursor still holds {} item(s), skipping this visit",
                        restockItem.name(), mouse.getAmount());
                    takeOneWaited = 0;
                    takeOnePhase = 0;
                    return false;
                }
                info("split {}: cursor holds {}, placing it into slot {}",
                    restockItem.name(), mouse.getAmount(), takeOnePlayerSlot);
                if (submitClick(openId, takeOnePlayerSlot)) {
                    waitTicks = 4;
                }
                return true;
            }
            info("split {}: picking up chest slot {}", restockItem.name(), takeOneChestSlot);
            if (submitClick(openId, takeOneChestSlot)) {
                takeOnePhase = 1;
                takeOneWaited = 0;
                waitTicks = 4;
            }
            return true;
        }

        if (takeOnePhase == 1) {
            if (!carrying) {
                if (++takeOneWaited > 25) {
                    warn("split {}: the chest slot was never picked up", restockItem.name());
                    takeOnePhase = 0;
                    return false;
                }
                waitTicks = 2;
                return true;
            }
            takeOneCursorBefore = mouse.getAmount();
            if (INVENTORY.hasActiveRequest()) {
                waitTicks = 2;
                return true;
            }
            info("split {}: placing one into slot {}", restockItem.name(), takeOnePlayerSlot);
            trackInventory(INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(priority())
                .actions(new ClickItem(openId, takeOnePlayerSlot, ClickItemAction.RIGHT_CLICK)).build()));
            takeOnePhase = 2;
            takeOneWaited = 0;
            waitTicks = 4;
            return true;
        }

        if (takeOnePhase == 2) {
            if (carrying && mouse.getAmount() >= takeOneCursorBefore) {
                if (++takeOneWaited > 25) {
                    warn("split {}: could not place a single item, giving up", restockItem.name());
                    if (submitClick(openId, takeOneChestSlot)) {
                        takeOnePhase = 3;
                        takeOneWaited = 0;
                        waitTicks = 4;
                    }
                    return true;
                }
                waitTicks = 2;
                return true;
            }
            info("split {}: returning the rest to the chest", restockItem.name());
            if (submitClick(openId, takeOneChestSlot)) {
                takeOnePhase = 3;
                takeOneWaited = 0;
                waitTicks = 4;
            }
            return true;
        }

        // phase 3: wait until the cursor is empty, then verify
        if (carrying) {
            if (++takeOneWaited > 25) {
                takeOnePhase = 0;
                warn("split {}: cursor is still holding items", restockItem.name());
                return false;
            }
            waitTicks = 2;
            return true;
        }
        takeOnePhase = 0;
        ItemStack placed = open.getItemStack(takeOnePlayerSlot);
        int have = (int) countItems(restockItem);
        info("split {}: done, slot {} holds {}, inventory holds {}",
            restockItem.name(), takeOnePlayerSlot,
            placed == null ? "-" : placed.getId() + "x" + placed.getAmount(), have);
        if (placed != null && placed.getId() == restockItem.id() && placed.getAmount() > 0) {
            have = Math.max(have, 1);
        }
        if (have <= 0) {
            warn("splitting one {} out of the chest failed, taking a full stack instead", restockItem.name());
            return false;
        }
        restockPhase = 3;
        waitTicks = 4;
        return true;
    }

    /** @return true when the click was submitted, false when something is still in flight */
    private boolean submitClick(int openId, int slot) {
        if (inventoryBusy() || INVENTORY.hasActiveRequest()) {
            waitTicks = 2;
            return false;
        }
        trackInventory(INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(priority())
            .actions(new ClickItem(openId, slot, ClickItemAction.LEFT_CLICK)).build()));
        return true;
    }

    private void tickLock() {
        if (inventoryBusy()) {
            return;
        }
        if (cfg().printOnly) {
            setState(State.NEXT);
            return;
        }
        if (mapIdsBeforeLockTake != null) {
            lockedMapId = newMapId(mapIdsBeforeLockTake);
            if (lockedMapId != null) {
                mapIdsBeforeLockTake = null;
                info("locked map taken (map ID {})", lockedMapId);
                pendingCloseTicks = 1;
                setState(cfg().autoRename ? State.RENAME : State.DEPOSIT);
            } else if (sessionTick >= lockTakeDeadline) {
                mapIdsBeforeLockTake = null;
                failRecover("locked map did not reach the inventory");
            }
            return;
        }
        if (drawnMapId == null) {
            drawnMapId = newMapId(mapIdsBeforeDraw);
            if (drawnMapId == null) {
                if (++drawAttempts > 3) {
                    failRecover("no drawn map after drawing 3 times");
                    return;
                }
                warn("no map found to lock, drawing one more time");
                setState(State.DRAW);
                return;
            }
        }
        if (!containerOpen()) {
            if (!inReach(cartographyPos)) {
                pathSafe(cartographyPos, 2);
                waitTicks = 5;
                return;
            }
            BARITONE.rightClickBlock(cartographyPos.x(), cartographyPos.y(), cartographyPos.z());
            waitTicks = 8;
            return;
        }
        Container open = CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
        if (open == null || open.getSize() < 39) {
            waitTicks = 2;
            return;
        }
        if (open.getType() != ContainerType.CARTOGRAPHY) {
            closeContainer();
            return;
        }
        ItemStack slot0 = open.getItemStack(0);
        ItemStack slot1 = open.getItemStack(1);
        ItemStack slot2 = open.getItemStack(2);

        if (drawnMapId.equals(mapId(slot0)) && mapId(slot2) != null) {
            Set<Integer> beforeTake = mapIdsInPlayerSlots();
            if (submitShiftClick(2)) {
                mapIdsBeforeLockTake = beforeTake;
                lockTakeDeadline = sessionTick + 120;
            }
            return;
        }
        if (slot0 == null || slot0.getId() == 0 || slot0.getAmount() <= 0) {
            int fillBox = findMapInSlots(open, containerTopSlots(open), open.getSize(), drawnMapId, false);
            if (fillBox < 0) {
                failRecover("the map drawn for " + currentName + " is missing");
                return;
            }
            if (!submitShiftClick(fillBox)) {
                waitTicks = 2;
                return;
            }
            waitTicks = 4;
            return;
        }
        if (!drawnMapId.equals(mapId(slot0))) {
            failRecover("another item is in the cartography table");
            return;
        }
        if (slot1 == null || slot1.getId() == 0 || slot1.getAmount() <= 0) {
            int slot = InventoryUtil.searchPlayerInventory(s -> s != null && s.getId() == ItemRegistry.GLASS_PANE.id());
            int paneBox = slot < 0 ? -1 : toContainerSlot(slot, open.getSize());
            if (paneBox < 0) {
                warn("no glass pane, going to the supply chest");
                startRestock(ItemRegistry.GLASS_PANE, mapSupplyPos, State.LOCK);
                return;
            }
            if (!submitShiftClick(paneBox)) {
                waitTicks = 2;
                return;
            }
            waitTicks = 4;
            return;
        }
        waitTicks = 4;
    }

    /**
     * player-menu slot (9..35 main inventory, 36..44 hotbar) -> slot id of the open container.
     * Returns -1 for slots the container protocol cannot address (armour, offhand, crafting).
     */
    private static int toContainerSlot(int menuSlot, int containerSize) {
        if (menuSlot < 9 || menuSlot > 44) {
            return -1;
        }
        // ZenithProxy opens a container with (containerSlots + 36 player slots), the click
        // packet however addresses the container's own slot space only
        int top = containerSize - 36;
        if (top < 0) {
            return -1;
        }
        return top + (menuSlot - 9);
    }

    /** number of container slots that belong to the container itself (not the player inventory) */
    private static int containerTopSlots(Container container) {
        return Math.max(0, container.getSize() - 36);
    }

    // =====================================================================
    // stage 5: rename the map with the anvil
    // =====================================================================

    private static final int RENAME_LEVEL = 2;
    private static final int EXPERIENCE_RETRY_TICKS = 20 * 15;
    private long nextExperienceRestockTick;
    private int experienceThrowAttempts;
    private long bottlesBeforeThrow;
    private float experienceBeforeThrow;

    private boolean prepareRenameExperience() {
        var player = CACHE.getPlayerCache().getThePlayer();
        if (player.getLevel() >= RENAME_LEVEL) {
            if (experienceThrowAttempts > 0) {
                info("experience level {} confirmed; opening the anvil to name {}", player.getLevel(), currentName);
                experienceThrowAttempts = 0;
            }
            return true;
        }
        if (containerOpen()) {
            closeContainer();
            return false;
        }

        ItemData bottle = ItemRegistry.EXPERIENCE_BOTTLE;
        long carried = countItems(bottle);
        if (carried == 0) {
            if (sessionTick < nextExperienceRestockTick) {
                waitTicks = 20;
            } else if (mapSupplyPos == null) {
                failRecover("no empty-map supply chest available for experience bottles");
            } else {
                nextExperienceRestockTick = sessionTick + EXPERIENCE_RETRY_TICKS;
                startRestock(bottle, mapSupplyPos, State.RENAME);
            }
            return false;
        }

        if (experienceThrowAttempts > 0
            && (carried < bottlesBeforeThrow || player.getExperience() != experienceBeforeThrow)) {
            experienceThrowAttempts = 0;
        }
        if (!hold(bottle)) {
            waitTicks = 4;
            return false;
        }
        if (experienceThrowAttempts >= 3) {
            warn("experience bottles did not register while naming {}; waiting before retrying", currentName);
            experienceThrowAttempts = 0;
            waitTicks = EXPERIENCE_RETRY_TICKS;
            return false;
        }
        bottlesBeforeThrow = carried;
        experienceBeforeThrow = player.getExperience();
        experienceThrowAttempts++;
        INPUTS.submit(InputRequest.builder().owner(this)
            .input(Input.builder().rightClick(true)
                .clickTarget(com.zenith.feature.player.ClickTarget.None.INSTANCE)
                .hand(Hand.MAIN_HAND)
                .clickRequiresRotation(true)
                .build())
            .pitch(85.0f)
            .priority(priority())
            .build());
        waitTicks = 20;
        return false;
    }

    private void tickRename() {
        if (inventoryBusy()) {
            return;
        }
        if (pending != null) {
            tickPending();
            return;
        }
        if (!containerOpen()) {
            Container inventory = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
            if (findMapInSlots(inventory, 9, 45, lockedMapId, true) >= 0) {
                info("renamed map confirmed in the inventory (map ID {})", lockedMapId);
                setState(State.DEPOSIT);
                return;
            }
        }
        if (!prepareRenameExperience()) {
            return;
        }
        // an anvil breaks after ~25 uses, the supply chest holds spares
        if (!containerOpen() && anvilPos != null) {
            Block anvil = blockAt(anvilPos);
            if (anvil != null && !isAnvil(anvil)) {
                if (!hasItem(ItemRegistry.ANVIL)) {
                    if (mapSupplyPos != null) {
                        warn("the anvil is gone, taking a spare one from the supply chest");
                        startRestock(ItemRegistry.ANVIL, mapSupplyPos, State.RENAME);
                    } else {
                        failRecover("the anvil is gone and there is no supply chest to take a spare from");
                    }
                    return;
                }
                info("placing a new anvil at {}", anvilPos);
                pending = BARITONE.placeBlock(anvilPos.x(), anvilPos.y(), anvilPos.z(), ItemRegistry.ANVIL);
                pendingTicks = 0;
                waitTicks = 4;
                return;
            }
        }
        if (!containerOpen()) {
            if (!inReach(anvilPos)) {
                pathSafe(anvilPos, 2);
                waitTicks = 5;
                return;
            }
            BARITONE.rightClickBlock(anvilPos.x(), anvilPos.y(), anvilPos.z());
            waitTicks = 8;
            return;
        }
        Container open = CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
        if (open == null || open.getSize() < 39) {
            waitTicks = 2;
            return;
        }
        if (open.getType() != ContainerType.ANVIL) {
            closeContainer();
            return;
        }
        ItemStack slot0 = open.getItemStack(0);
        ItemStack slot2 = open.getItemStack(2);
        if (slot0 == null || slot0.getId() == 0 || slot0.getAmount() <= 0) {
            int mapBox = findMapInSlots(open, containerTopSlots(open), open.getSize(), lockedMapId, false);
            if (mapBox < 0) {
                failRecover("no filled map in the inventory to rename");
                return;
            }
            if (!submitShiftClick(mapBox)) {
                waitTicks = 2;
                return;
            }
            waitTicks = 4;
            return;
        }
        if (lockedMapId == null || !lockedMapId.equals(mapId(slot0))) {
            failRecover("another item is in the anvil");
            return;
        }
        if (!lockedMapId.equals(mapId(slot2)) || !mapHasCurrentName(slot2)) {
            // the renamed item only ever appears in the output slot - slot 0 keeps the original name
            if (++renameAttempts > 20) {
                failRecover("the anvil did not accept the name \"" + this.currentName + "\" (level="
                    + CACHE.getPlayerCache().getThePlayer().getLevel()
                    + ", input=" + (slot0 == null ? "-" : String.valueOf(slot0.getId()))
                    + ", result map ID=" + mapId(slot2) + ")");
                return;
            }
            INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(priority())
                .actions(new RenameItem(open.getContainerId(), this.currentName)).build());
            if (renameAttempts == 1) {
                info("renaming map to {}", this.currentName);
            }
            waitTicks = 6;
            return;
        }
        renameAttempts = 0;
        if (!submitShiftClick(2)) {
            waitTicks = 2;
            return;
        }
        pendingCloseTicks = 1;
    }

    private static String plain(Component component) {
        return com.zenith.util.ComponentSerializer.serializePlain(component);
    }

    // =====================================================================
    // stage 6: store the finished map
    // =====================================================================

    private boolean depositPending;
    private int depositWaitTicks;
    /** consecutive ticks the transfer has been observed, to filter single lagged packets */
    private int depositConfirmTicks;
    /** 在交互方块上方放置后，保持潜行的截止 tick */
    private long interactiveSneakHoldUntil = -1;
    /** placement packets sent in this tick, limited to one */
    private int placedThisTick;
    /** 停滞看门狗跟踪的队首位置与次数 */
    private BlockPos lastWalkGoal;
    private BlockPos aimTargetPos;
    /** 还需要"直线走"的 tick 数（超距时用输入前进，不交给寻路） */
    private int walkTicksLeft;
    /** 走位卡住的 tick 计数：超过阈值就改成直接朝目标走 */
    private long lastWalkMotionTick;
    private long nextWalkRequestTick;
    /** 位置完全不变的连续 tick 计数（用于发现服务端位置纠正风暴） */
    private int frozenTicks;
    /** 放置失败日志节流 */
    private int lastJumpTick;
    /** 无进度自愈的升级阶段（0=正常，1=已跳，2=已重同步，3=已重连） */
    private int stuckStage;
    private int lastPlanLogTick;
    private BlockPos lastAreaLog;
    /** Inventory snapshot used to identify newly picked up, nonessential items. */
    private final Map<Integer, Integer> baselineItems = new HashMap<>();
    private int baselineCaptureTicks;
    private boolean baselineCaptured;
    /** start once automatically after the plugin is loaded and the bot has a live inventory */
    private boolean autoStartPending;
    private final java.util.Set<Integer> junkWarned = new java.util.HashSet<>();
    private int lastJunkDropTick;
    private long lastReconnectTick;
    private String anchorLogKey;
    private boolean anvilDegradedWarned;
    private String lastPlacementRejectReason = "none";
    /** 最近一次成功取货的 tick（RESTOCK 看门狗用） */
    private int lastRestockTakeTick;
    /** 新图第一趟：把目标外的存货一次清掉 */
    private boolean firstTripOfMap = true;
    /** 走位锚点：用于判断"这 40 tick 到底有没有挪动" */
    private double walkAnchorX, walkAnchorZ;
    /** 最近一次发生位移的 tick，与上一次采样坐标 */
    private int lastMoveTick;
    private double lastTickX, lastTickZ;
    private BlockPos stallHeadPos;
    private int stallHeadCount;
    /** 空手而归的颜色：冷却到这个 tick 之前不再为它专门跑一趟 */
    private final Map<String, Long> emptyRestockUntil = new HashMap<>();
    /** 本轮暂时跳过（不移动顺序）的目标 */
    private final java.util.Set<BlockPos> deferred = new java.util.HashSet<>();
    /** 当前手持的地毯 */
    private ItemData heldColour;
    /** failed confirmation counts for targets queued for a retry */
    private final Map<BlockPos, Integer> batchAttempts = new HashMap<>();
    /** 开过的箱子里实际见过哪些地毯（item id 集合），用于避免反复去不含目标颜色的箱子 */
    private final Map<BlockPos, java.util.Set<Integer>> chestColours = new HashMap<>();
    /** 每个箱子的观察时间；超过 CHEST_MEMORY_TICKS 就当作未知，重新开箱确认（箱子可能被补过货） */
    private final Map<BlockPos, Long> chestColoursAt = new HashMap<>();

    private void tickDeposit() {
        if (inventoryBusy()) {
            return;
        }
        Container depot = CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
        int depotTop = depot == null ? 0 : containerTopSlots(depot);
        boolean requireName = cfg().autoRename;
        boolean inChest = containerOpen() && depot != null
            && findMapInSlots(depot, 0, depotTop, lockedMapId, requireName) >= 0;

        if (depositPending) {
            if (INVENTORY.hasActiveRequest()) {
                waitTicks = 2;
                return;
            }
            if (!containerOpen()) {
                depositPending = false;
                depositConfirmTicks = 0;
                return;
            }
            if (inChest) {
                // three consecutive ticks, so a single lagged packet can not fake the transfer
                if (++depositConfirmTicks < 3) {
                    waitTicks = 1;
                    return;
                }
                depositConfirmTicks = 0;
                depositPending = false;
                info("finished map transfer confirmed in the output chest (map ID {})", lockedMapId);
                beginDepositedMapCleanup();
                return;
            }
            depositConfirmTicks = 0;
            if (--depositWaitTicks <= 0) {
                depositPending = false;
                failRecover("finished map was not transferred to output chest");
                return;
            }
            waitTicks = 5;
            return;
        }
        if (!containerOpen()) {
            if (!inReach(outputPos)) {
                pathSafe(outputPos, 2);
                waitTicks = 5;
                return;
            }
            BARITONE.rightClickBlock(outputPos.x(), outputPos.y(), outputPos.z());
            waitTicks = 8;
            return;
        }
        if (depotTop == 0) {
            waitTicks = 2;
            return;
        }
        int mapBox = findMapInSlots(depot, depotTop, depot.getSize(), lockedMapId, requireName);
        if (mapBox < 0) {
            // already in the chest (for example after an interrupted previous attempt): done
            if (inChest) {
                info("finished map is already in the output chest, nothing left to deposit");
                beginDepositedMapCleanup();
                return;
            }
            failRecover("no finished map found for deposit");
            return;
        }
        if (!submitShiftClick(mapBox)) {
            waitTicks = 2;
            return;
        }
        info("submitted finished map to output chest; verifying transfer");
        depositWaitTicks = 60;
        depositConfirmTicks = 0;
        depositPending = true;
    }

    private void beginDepositedMapCleanup() {
        mapDeposited = true;
        saveProgress(currentSchematicPath);
        setState(State.WATER_CLEANUP);
    }

    private void tickWaterCleanup() {
        if (waterCleanupPos == null) {
            failWaterCleanup("redstone-marked trapped chest was not found");
            return;
        }
        switch (waterCleanupPhase) {
            case APPROACH -> approachWaterCleanupChest();
            case OPEN -> confirmWaterCleanupOpen();
            case CLOSE -> confirmWaterCleanupClose();
        }
    }

    private void approachWaterCleanupChest() {
        if (sessionTick >= waterCleanupDeadline) {
            failWaterCleanup(containerOpen() ? "previous container did not close" : "could not reach the trapped chest");
            return;
        }
        if (containerOpen()) {
            closeContainer();
            waitTicks = WATER_CLEANUP_CLOSE_TIMEOUT_TICKS;
            return;
        }
        BlockPos here = cleanupFeetPosition();
        boolean atStand = waterCleanupStand == null || waterCleanupStand.equals(here);
        var player = CACHE.getPlayerCache();
        double x = waterCleanupPos.x() + 0.5;
        double y = waterCleanupPos.y() + CHEST_TOP_HEIGHT;
        double z = waterCleanupPos.z() + 0.5;
        double reach = BOT.getBlockReachDistance() - 0.2;
        boolean inRange = player.getEyeY() > y
            && Math.hypot(Math.hypot(BOT.getX() - x, BOT.getZ() - z), player.getEyeY() - y) <= reach;
        if (!atStand || !inRange) {
            if (sessionTick >= waterCleanupNextPathTick && !BARITONE.isActive()) {
                if (waterCleanupStand != null) {
                    BARITONE.pathTo(new GoalBlock(waterCleanupStand));
                } else {
                    pathSafe(waterCleanupPos, 1);
                }
                waterCleanupNextPathTick = sessionTick + 20;
            }
            return;
        }
        if (BARITONE.isActive()) {
            BARITONE.stop();
            return;
        }
        if (!standStillBeforeClick() || BOT.isSneaking()) return;
        if (blockAt(waterCleanupPos) != BlockRegistry.TRAPPED_CHEST) {
            failWaterCleanup("trigger block is no longer a trapped chest");
            return;
        }
        waterCleanupTriedStands.add(here);
        var rotation = RotationHelper.rotationTo(x, y, z);
        waterCleanupClickFuture = INPUTS.submit(InputRequest.builder().owner(this)
            .input(Input.builder().rightClick(true).hand(Hand.MAIN_HAND).clickRequiresRotation(true)
                .clickTarget(new TopFaceClickTarget(waterCleanupPos)).build())
            .yaw(rotation.getX()).pitch(rotation.getY()).priority(priority()).build());
        waterCleanupAttempts++;
        info("water-cleanup clicking the top of trapped chest {} from {} (attempt {}/{})",
            waterCleanupPos, here, waterCleanupAttempts, MAX_WATER_CLEANUP_ATTEMPTS);
        waterCleanupPhase = CleanupPhase.OPEN;
        waterCleanupDeadline = sessionTick + WATER_CLEANUP_OPEN_TIMEOUT_TICKS;
    }

    private void confirmWaterCleanupOpen() {
        Container open = CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
        boolean chestOpen = containerOpen() && open != null
            && (open.getType() == ContainerType.GENERIC_9X3 || open.getType() == ContainerType.GENERIC_9X6);
        boolean clickedChest = waterCleanupClickFuture.getClickResult() instanceof RightClickResult click
            && click.getType() == RightClickResult.RightClickType.USE_ITEM_ON_BLOCK
            && click.getBlockX() == waterCleanupPos.x()
            && click.getBlockY() == waterCleanupPos.y()
            && click.getBlockZ() == waterCleanupPos.z();
        if (clickedChest && chestOpen) {
            info("water-cleanup trapped chest opened (container {}), closing it to pulse the dispenser",
                open.getContainerId());
            waterCleanupPhase = CleanupPhase.CLOSE;
            waterCleanupCloseAttempts = 1;
            closeContainer();
            waterCleanupDeadline = sessionTick + WATER_CLEANUP_CLOSE_TIMEOUT_TICKS;
            return;
        }
        if (sessionTick < waterCleanupDeadline) return;
        if (waterCleanupAttempts >= MAX_WATER_CLEANUP_ATTEMPTS) {
            failWaterCleanup("trapped chest did not open after " + waterCleanupAttempts + " attempts");
            return;
        }
        waterCleanupStand = findWaterCleanupStand();
        warn("water-cleanup chest {} did not open (block interaction sent: {}); retrying from {}",
            waterCleanupPos, clickedChest, waterCleanupStand == null ? cleanupFeetPosition() : waterCleanupStand);
        waterCleanupPhase = CleanupPhase.APPROACH;
        waterCleanupDeadline = sessionTick + WATER_CLEANUP_PATH_TIMEOUT_TICKS;
        stillX = Double.NaN;
        stillTicks = 0;
        waitTicks = 20;
    }

    private void confirmWaterCleanupClose() {
        if (!containerOpen()) {
            info("water-cleanup trigger pulsed; waiting {} ticks for the board to clear", cfg().waterCleanupTicks);
            waitTicks = Math.max(0, cfg().waterCleanupTicks);
            setState(State.NEXT);
            return;
        }
        if (sessionTick < waterCleanupDeadline) return;
        if (waterCleanupCloseAttempts >= MAX_WATER_CLEANUP_ATTEMPTS) {
            failWaterCleanup("trapped chest remained open after " + waterCleanupCloseAttempts + " close requests");
            return;
        }
        waterCleanupCloseAttempts++;
        closeContainer();
        waterCleanupDeadline = sessionTick + WATER_CLEANUP_CLOSE_TIMEOUT_TICKS;
    }

    private BlockPos cleanupFeetPosition() {
        return new BlockPos((int) Math.floor(BOT.getX()), (int) Math.floor(BOT.getY()),
            (int) Math.floor(BOT.getZ()));
    }

    private BlockPos findWaterCleanupStand() {
        BlockPos best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        double reach = BOT.getBlockReachDistance() - 0.2;
        double eyeAboveChest = originY + 1.62 - (waterCleanupPos.y() + CHEST_TOP_HEIGHT);
        if (eyeAboveChest <= 0) return null;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (Math.sqrt(dx * dx + dz * dz + eyeAboveChest * eyeAboveChest) > reach) continue;
                BlockPos pos = new BlockPos(waterCleanupPos.x() + dx, originY, waterCleanupPos.z() + dz);
                if (waterCleanupTriedStands.contains(pos) || !standable(pos)) continue;
                double distance = distanceTo(pos);
                if (distance < bestDistance) {
                    best = pos;
                    bestDistance = distance;
                }
            }
        }
        return best;
    }

    private void failWaterCleanup(String reason) {
        BARITONE.stop();
        failFatal("water-cleanup failed at " + waterCleanupPos + ": " + reason);
    }

    // =====================================================================
    // next
    // =====================================================================

    private void tickNext() {
        if (initialCleanup) {
            initialCleanup = false;
        } else if (mapDeposited) {
            if (!recordCompletedSchematic()) return;
            clearProgress();
            mapDeposited = false;
        }
        remaining.clear();
        allTargets.clear();
        if (schematicQueue.isEmpty()) {
            info("all schematics finished");
            lastMessage = "all schematics finished";
            setState(State.IDLE);
            stop();
            return;
        }
        waitTicks = Math.max(0, cfg().pauseTicks);
        setState(State.SCAN);
    }

    /** remembers which map is on the board, so a proxy restart continues it instead of redoing it */
    private void saveProgress(String schematic) {
        try {
            Files.createDirectories(PROGRESS_FILE.getParent());
            String progress = schematic + "\n" + totalTargets + "\n" + java.time.LocalDateTime.now();
            if (mapDeposited) progress += "\ndeposited " + progressFingerprint(schematic);
            Path temporary = Files.createTempFile(PROGRESS_FILE.getParent(), "mapart-progress-", ".tmp");
            try {
                Files.writeString(temporary, progress);
                Files.move(temporary, PROGRESS_FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (Exception e) {
            warn("could not write the progress file: {}", e.toString());
        }
    }

    private boolean hasDepositCheckpoint(String schematic) {
        try {
            List<String> progress = Files.readAllLines(PROGRESS_FILE);
            return progress.size() >= 4 && progress.getFirst().equals(schematic)
                && progress.get(3).equals("deposited " + progressFingerprint(schematic));
        } catch (Exception e) {
            warn("could not verify the deposit checkpoint for {}: {}", schematic, e.toString());
            return false;
        }
    }

    private String progressFingerprint(String schematic) throws Exception {
        return schematicFingerprint(Paths.get(cfg().schematicDir).resolve(schematic + ".litematic"));
    }

    private String readProgressSchematic() {
        try {
            if (!Files.isRegularFile(PROGRESS_FILE)) return null;
            String first = Files.readAllLines(PROGRESS_FILE).stream().findFirst().orElse("");
            first = first.trim();
            return first.isEmpty() ? null : first;
        } catch (Exception e) {
            warn("could not read the progress file: {}", e.toString());
            return null;
        }
    }

    private void clearProgress() {
        try {
            Files.deleteIfExists(PROGRESS_FILE);
        } catch (Exception e) {
            warn("could not delete the progress file: {}", e.toString());
        }
    }

    private Path completionMarker(String name) {
        Path relative = Paths.get(name);
        if (relative.getNameCount() != 2) return null;
        return Paths.get(cfg().schematicDir).resolve(relative.getName(0)).resolve(".mapart-completed")
            .resolve(relative.getFileName().toString() + ".done");
    }

    private boolean isCompletedSchematic(String name) {
        Path marker = completionMarker(name);
        if (marker == null || !Files.isRegularFile(marker)) return false;
        try {
            Path file = Paths.get(cfg().schematicDir).resolve(name + ".litematic");
            return Files.readString(marker).equals(schematicFingerprint(file));
        } catch (Exception e) { return false; }
    }

    private String schematicFingerprint(Path file) throws Exception {
        byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
        return java.util.HexFormat.of().formatHex(hash);
    }

    private boolean recordCompletedSchematic() {
        Path marker = completionMarker(currentSchematicPath);
        if (marker == null) return true;
        try {
            Path root = Paths.get(cfg().schematicDir);
            Path relative = Paths.get(currentSchematicPath);
            Path folder = root.resolve(relative.getName(0));
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, schematicFingerprint(root.resolve(currentSchematicPath + ".litematic")));
            String prefix = relative.getName(0).toString() + "/";
            List<String> packageFiles = SchematicFinder.list(cfg().schematicDir).stream()
                .filter(n -> n.startsWith(prefix)).toList();
            if (!packageFiles.isEmpty() && packageFiles.stream().allMatch(this::isCompletedSchematic)) {
                Path finished = folder.resolveSibling(folder.getFileName() + "-over");
                if (Files.exists(finished)) {
                    fail("completed package cannot be renamed: destination exists " + finished);
                    return false;
                }
                Files.move(folder, finished);
                info("finished package renamed to {}", finished);
            }
            return true;
        } catch (Exception e) {
            fail("cannot record completed schematic " + currentSchematicPath + ": " + e.getMessage());
            return false;
        }
    }

    // =====================================================================
    // helpers
    // =====================================================================

    /** items of this type in the player inventory (menu slots 9..44, like the rest of the module) */
    private long countItems(ItemData item) {
        Container inv = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        long count = 0;
        for (int slot = 9; slot <= 44; slot++) {
            ItemStack stack = inv.getItemStack(slot);
            if (stack != null && stack.getId() == item.id()) {
                count += stack.getAmount();
            }
        }
        return count;
    }

    private long countTotems(ItemData totem) {
        Container inventory = CACHE.getPlayerCache().getInventoryCache().getPlayerInventory();
        ItemStack offhand = inventory.getSize() > 45 ? inventory.getItemStack(45) : null;
        return countItems(totem)
            + (offhand != null && offhand.getId() == totem.id() ? offhand.getAmount() : 0);
    }

    /** makes sure the given item is in the main hand, returns false while the swap is in flight */
    private boolean hold(ItemData item) {
        int slot = InventoryUtil.searchPlayerInventory(s -> s != null && s.getId() == item.id());
        if (slot < 0) {
            return false;
        }
        if (slot >= 36 && slot <= 44) {
            if (CACHE.getPlayerCache().getHeldItemSlot() == slot - 36) {
                heldColour = item;
        return true;
            }
            // The inventory manager silently rejects anything submitted while another request is
            // running (InventoryManager#submit returns RequestFuture.rejected). Resubmitting every
            // few ticks used to starve the swap forever and wedge the print stage with no log.
            if (inventoryBusy() || INVENTORY.hasActiveRequest()) {
                return false;
            }
            trackInventory(INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(priority())
                .actions(new SetHeldItem(slot - 36)).build()));
            return false;
        }
        if (slot >= 9 && slot <= 35) {
            if (inventoryBusy() || INVENTORY.hasActiveRequest()) {
                return false;
            }
            trackInventory(INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(priority())
                .actions(new MoveToHotbarSlot(slot, MoveToHotbarAction.SLOT_9), new SetHeldItem(8)).build()));
            return false;
        }
        return false;
    }

    private int priority() {
        return com.zenith.feature.pathfinder.Baritone.getPriority() + 1;
    }
}
