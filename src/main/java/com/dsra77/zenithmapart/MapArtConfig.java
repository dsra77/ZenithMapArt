package com.dsra77.zenithmapart;

/**
 * Plugin configuration (saved as JSON by ZenithProxy).
 *
 * <p>Fields must be public and mutable; static inner classes become nested JSON objects.</p>
 */
public class MapArtConfig {

    public final Cartographer cartographer = new Cartographer();

    public static final class Cartographer {
        /** master switch, toggled by the module and the `mapart on/off` command */
        public boolean enabled = false;
        /** folder containing the .litematic files, relative to the proxy working directory */
        public String schematicDir = "schematics/mapart";
        /** comma separated schematic names (without extension), printed in order */
        public String schematics = "";
        /** rename finished maps to the schematic name using the anvil */
        public boolean autoRename = true;
        /** ticks to wait after drawing a map / after each stage transition */
        public int pauseTicks = 200;
        /** how many extra items to pull from the supply chests */
        public int extraRestock = 32;
        /** ticks before a single placement/interaction is considered failed */
        public int actionTimeoutTicks = 120;
        /** ticks to wait after pulsing the board's trapped-chest water-cleanup trigger */
        public int waterCleanupTicks = 80;
        /**
         * Stop the whole proxy (not just the module) on an unrecoverable error. Recoverable
         * errors are retried by the module itself, so this is only for real hard failures.
         */
        public boolean stopOnError = false;
        /** verbose logging */
        public boolean debug = false;
        /** 在发射器/箱子等交互方块上方放置前先确认潜行（会多发输入包，实测可能导致服务端位置纠正） */
        public boolean sneakOnInteractive = false;
        /** B: 就近选择（4 格内能放的先放，多行同时推进） */
        public boolean nearestSelection = true;
        /** 放置前要求 bot 已站定 3 tick（避免边走边放导致位置纠正） */
        public boolean standToPlace = true;
        /** 放置前是否额外发旋转包（与输入管理器抢朝向，实测会触发服务端位置纠正） */
        public boolean sendAimRotation = true;
        /**
         * click carpets directly when they are already in reach and the right colour is in hand
         * (much faster than going through the pathfinder for every block)
         */
        public boolean fastPlace = true;
        /**
         * how many carpet blocks may be placed per tick when they are already in reach.
         * 1 = vanilla pace, 4-8 is usually safe on anarchy servers, raising it further
         * sends more packets and may trip anti-cheat / packet limits.
         */
        public int placementsPerTick = 4;
        /**
         * ticks without a placement or movement before the print stage tries to recover
         * (closes stuck containers, stops a wedged path, reseats the hotbar). 0 disables it.
         */
        public int stallTimeoutTicks = 200;
        /** only run the printing stage (no map drawing / locking / renaming / output) */
        public boolean printOnly = false;
        /**
         * fetch the map / glass pane / xp before printing starts. Disable it if the supply chest
         * must be reachable after the carpet layer is laid (it usually is not).
         */
        public boolean preloadItems = true;
        /**
         * Deprecated and ignored: the platform centre is always derived from the cartography
         * table that is closest to the bot, so the board can be replaced or moved freely.
         */
        public String platformCenter = "";
        /** item shown in the item frame that marks the (map / xp / glass pane) supply chest */
        public String mapSupplyItem = "minecraft:redstone";
        /** item shown in the frame that marks the finished-map output chest */
        public String outputItem = "minecraft:filled_map";
        /** radius around the map centre used to look for the output chest */
        public int outputSearchRadius = 24;
    }
}
