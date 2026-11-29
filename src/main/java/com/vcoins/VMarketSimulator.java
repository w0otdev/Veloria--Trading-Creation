package com.vcoins;

import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * VMarketSimulator — Ghost trader + Meta event engine.
 *
 * High-volatility background order simulation replicating 10,000+ active bulk traders,
 * complemented by {@link FarmMetaCycle} in every quote:
 *
 * ① Ghost traders (150 ms tick, 800 items/tick)
 *   Directional bulk net order flow, whale/guild shulker sweeps, flash spikes/liquidations,
 *   and per-item herding momentum. Overbought / oversold thresholds trigger profit-taking
 *   dumps and dip-buyer reversals so quotes surge, crash, and whipsaw aggressively.
 *
 * ② Meta event engine (rolls every 30 seconds)
 *   Autonomously spawns named market events — shortage, surplus, mania, crash, bull runs,
 *   and super-farm dumps — targeting item groups and overriding ghost-trader direction.
 *
 * ③ Ten-day farm metas and continuous quotes
 *   FarmMetaCycle supplies deterministic short price waves and three commodity family events
 *   per ten real days on top of ordinary pressure limits.
 */
final class VMarketSimulator {

    private static final Logger LOGGER = LoggerFactory.getLogger("vcoins-sim");

    // ── Ghost-trade tunables (10k–100k bulk-trading server) ───────────────────

    private static final int    PHANTOM_PLAYER_COUNT  = 100_000;
    private static final long   TICK_INTERVAL_MS      = 150L;
    private static final int    ITEMS_PER_TICK        = 800;
    private static final int    STACK_UNITS           = 64;
    private static final int    SHULKER_UNITS         = 1_728; // 27 stacks
    private static final int    DOUBLE_CHEST_UNITS    = 3_456; // 54 stacks
    private static final double SENTIMENT_MACRO_AMP   = 0.24;
    private static final double SENTIMENT_PULSE_AMP   = 0.16;
    private static final double OVERBOUGHT_VOL_MOD    = 1.85;
    private static final double BUY_CAP_OVERBOUGHT    = 0.22;
    private static final double OVERSOLD_VOL_MOD      = -0.62;
    private static final double BUY_FLOOR_OVERSOLD    = 0.78;

    // ── Meta event tunables ───────────────────────────────────────────────────

    private static final int    META_MAX_ACTIVE    = 14;
    private static final double META_PROB_COMMON   = 0.55;
    private static final double META_PROB_UNCOMMON = 0.30;
    private static final double META_PROB_EPIC     = 0.12;

    // ── Meta event catalogue ──────────────────────────────────────────────────

    /**
     * A reusable market event archetype.
     *
     * @param name       display label (written to server log on spawn/expiry)
     * @param patterns   item key must contain at least one of these substrings
     * @param biasShift  added to buy probability: +N = scarcity / demand,
     *                   −N = abundance / oversupply
     * @param minDurMin  minimum event duration (minutes)
     * @param maxDurMin  maximum event duration (minutes)
     * @param tier       0 = common, 1 = uncommon, 2 = epic
     */
    private record MetaTemplate(
            String   name,
            String[] patterns,
            double   biasShift,
            int      minDurMin,
            int      maxDurMin,
            int      tier
    ) {}

    private static final MetaTemplate[] META_CATALOG = {

        // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
        // COMMON — frequent pulses on basic commodities
        // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
        new MetaTemplate("Iron Shortage",
            new String[]{"iron_ingot","raw_iron","iron_block","iron_nugget"},       +0.28, 10, 20, 0),
        new MetaTemplate("Iron Oversupply",
            new String[]{"iron_ingot","raw_iron"},                                   -0.25,  8, 18, 0),
        new MetaTemplate("Coal Demand",
            new String[]{"coal","charcoal"},                                         +0.22,  8, 16, 0),
        new MetaTemplate("Coal Surplus",
            new String[]{"coal","charcoal"},                                         -0.25,  8, 15, 0),
        new MetaTemplate("Lumber Demand",
            new String[]{"_log","_stem","_wood","_hyphae"},                          +0.22, 10, 20, 0),
        new MetaTemplate("Plank Glut",
            new String[]{"_planks"},                                                 -0.20,  8, 15, 0),
        new MetaTemplate("Gold Rush",
            new String[]{"gold_ingot","raw_gold","gold_block","gold_nugget"},       +0.28,  8, 18, 0),
        new MetaTemplate("Gold Crash",
            new String[]{"gold_ingot","raw_gold"},                                   -0.22, 10, 18, 0),
        new MetaTemplate("Stone Bust",
            new String[]{"cobblestone","netherrack","gravel"},                       -0.20, 10, 15, 0),
        new MetaTemplate("Copper Hype",
            new String[]{"copper_ingot","raw_copper","copper_block"},                +0.22,  8, 16, 0),
        new MetaTemplate("Food Scarcity",
            new String[]{"_beef","_porkchop","_chicken","_mutton","bread"},         +0.28,  8, 16, 0),
        new MetaTemplate("Food Glut",
            new String[]{"_beef","_chicken","bread","potato"},                       -0.22,  8, 15, 0),
        new MetaTemplate("Sand Frenzy",
            new String[]{"sand","sandstone"},                                        +0.20,  8, 15, 0),
        new MetaTemplate("Building Boom",
            new String[]{"brick","terracotta","concrete"},                           +0.18, 10, 18, 0),
        new MetaTemplate("Gravel Glut",
            new String[]{"gravel","flint"},                                          -0.18,  8, 14, 0),
        new MetaTemplate("Mega-Build Concrete Rush",
            new String[]{"_concrete","_terracotta","_stained_glass"},                +0.26, 10, 22, 0),
        new MetaTemplate("AFK Mob Farm Dump",
            new String[]{"rotten_flesh","bone","string","arrow","gunpowder"},        -0.26, 10, 20, 0),
        new MetaTemplate("Industrial Crop Harvest",
            new String[]{"wheat","carrot","potato","sugar_cane","melon","pumpkin"},  -0.24,  8, 18, 0),
        new MetaTemplate("Bamboo & Kelp Fuel Boom",
            new String[]{"bamboo","kelp","dried_kelp"},                              +0.24, 10, 20, 0),

        // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
        // UNCOMMON — mid-frequency events on crafted or specialized items
        // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
        new MetaTemplate("Redstone Revolution",
            new String[]{"redstone","repeater","comparator","piston","observer"},   +0.32, 18, 35, 1),
        new MetaTemplate("Redstone Recession",
            new String[]{"redstone","comparator","repeater"},                        -0.28, 15, 30, 1),
        new MetaTemplate("Potion Mania",
            new String[]{"potion","blaze_rod","blaze_powder","nether_wart"},        +0.32, 15, 30, 1),
        new MetaTemplate("Tool Shortage",
            new String[]{"_pickaxe","_sword","_axe","_shovel"},                      +0.30, 15, 30, 1),
        new MetaTemplate("Armor Craze",
            new String[]{"_helmet","_chestplate","_leggings","_boots"},              +0.25, 18, 35, 1),
        new MetaTemplate("Enchanting Wave",
            new String[]{"enchanted_book","lapis"},                                  +0.30, 20, 40, 1),
        new MetaTemplate("Lapis Squeeze",
            new String[]{"lapis_lazuli","lapis_block"},                              +0.35, 15, 28, 1),
        new MetaTemplate("Gunpowder Panic",
            new String[]{"tnt","firework_rocket","firework_star"},                   +0.30, 12, 25, 1),
        new MetaTemplate("Glass Demand",
            new String[]{"glass"},                                                   +0.25, 15, 28, 1),
        new MetaTemplate("Slime Bubble",
            new String[]{"slime_ball","sticky_piston","slime_block"},                +0.28, 12, 22, 1),
        new MetaTemplate("Quartz Craze",
            new String[]{"quartz"},                                                  +0.30, 15, 28, 1),
        new MetaTemplate("Prismarine Trend",
            new String[]{"prismarine","sea_lantern"},                                +0.28, 15, 30, 1),
        new MetaTemplate("End Stone Surge",
            new String[]{"end_stone","purpur"},                                      +0.25, 12, 25, 1),
        new MetaTemplate("Wool Weave",
            new String[]{"_wool","_carpet"},                                         +0.22, 15, 28, 1),
        new MetaTemplate("Dye Dump",
            new String[]{"_dye"},                                                    -0.25, 12, 22, 1),
        new MetaTemplate("Storage Megaproject",
            new String[]{"chest","barrel","hopper","shulker_box"},                   +0.30, 15, 30, 1),
        new MetaTemplate("PvP War Preparation",
            new String[]{"golden_apple","totem_of_undying","ender_pearl","wind_charge","obsidian"}, +0.34, 15, 32, 1),
        new MetaTemplate("Trial Chamber Expedition",
            new String[]{"trial_key","breeze_rod","wind_charge","copper_bulb"},      +0.34, 15, 30, 1),
        new MetaTemplate("Super-Farm Mega Dump",
            new String[]{"iron","gold","copper","bone","string","gunpowder","sugar","bamboo","kelp","slime","emerald"}, -0.46, 8, 18, 1),

        // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
        // EPIC — rare, high-impact, long-duration events on endgame items
        // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
        new MetaTemplate("Diamond Standard",
            new String[]{"diamond"},                                                 +0.45, 30, 60, 2),
        new MetaTemplate("Diamond Correction",
            new String[]{"diamond"},                                                 -0.35, 20, 45, 2),
        new MetaTemplate("Netherite Mania",
            new String[]{"netherite","ancient_debris"},                              +0.50, 25, 55, 2),
        new MetaTemplate("Netherite Crash",
            new String[]{"netherite"},                                               -0.40, 20, 40, 2),
        new MetaTemplate("Elytra Frenzy",
            new String[]{"elytra"},                                                  +0.55, 30, 60, 2),
        new MetaTemplate("Beacon Bubble",
            new String[]{"beacon","nether_star"},                                    +0.45, 28, 55, 2),
        new MetaTemplate("Emerald Era",
            new String[]{"emerald"},                                                 +0.40, 25, 50, 2),
        new MetaTemplate("Shulker Squeeze",
            new String[]{"shulker_box"},                                             +0.38, 25, 50, 2),
        new MetaTemplate("End Market Crash",
            new String[]{"elytra","shulker_box"},                                    -0.38, 20, 40, 2),
        new MetaTemplate("Wither Rally",
            new String[]{"wither_skeleton_skull","nether_star"},                     +0.42, 25, 50, 2),
        new MetaTemplate("Heavy Core Panic",
            new String[]{"heavy_core","mace"},                                       +0.55, 30, 55, 2),
        new MetaTemplate("Trident Season",
            new String[]{"trident"},                                                 +0.48, 25, 50, 2),
        new MetaTemplate("Smithing Trim Mania",
            new String[]{"_armor_trim","netherite_upgrade"},                         +0.44, 25, 50, 2),
        new MetaTemplate("Server-Wide Bull Run",
            new String[]{"_ingot","_block","diamond","emerald","gold","iron","netherite","quartz","redstone"}, +0.48, 8, 18, 2),
        new MetaTemplate("Market-Wide Panic Sell-Off",
            new String[]{"_ingot","_block","_planks","cobblestone","stone","sand","wheat","potato","gunpowder","bone"}, -0.48, 8, 16, 2),
        new MetaTemplate("Guild War Bulk Buyout",
            new String[]{"totem","golden_apple","ender_pearl","obsidian","crystal","arrow","potion","wind_charge","tnt","netherite"}, +0.52, 10, 22, 2),
    };

    // ── Active event tracking (simulator thread only — no concurrent access) ─

    private static final List<ActiveMeta> activeMetas = new ArrayList<>();
    private static long lastMetaRollEpoch = 0L;

    private static final class ActiveMeta {
        final MetaTemplate template;
        long endEpochSecond;

        ActiveMeta(MetaTemplate template, long end) {
            this.template       = template;
            this.endEpochSecond = end;
        }

        /** True if this event exerts pressure on the given item key. */
        boolean affects(String itemKey) {
            for (String p : template.patterns()) {
                if (itemKey.contains(p)) return true;
            }
            return false;
        }
    }

    // ── Core state ────────────────────────────────────────────────────────────

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static volatile ScheduledExecutorService EXECUTOR;
    private static volatile MinecraftServer activeServer;
    private static volatile String[] itemKeys = new String[0];
    private static volatile long[] itemBasePrices = new long[0];
    private static volatile int[] itemDepths = new int[0];
    private static volatile double[] itemMomentum = new double[0];
    private static volatile int      keyCount  = 0;
    private static int nextItemIndex;
    private static long lastFarmCycle = Long.MIN_VALUE;

    private static final ThreadLocal<Random> THREAD_RNG =
            ThreadLocal.withInitial(() -> new Random(System.nanoTime()));

    private VMarketSimulator() {}

    // ── Lifecycle (VCoinsMod only) ────────────────────────────────────────────

    static synchronized void start(MinecraftServer server) {
        if (RUNNING.get()) return;

        VCoinsPricing.ensureInitialized();
        List<String> keys = new ArrayList<>();
        VCoinsPricing.getAllPrices().forEach((id, price) -> {
            if (price != null && price > 0L) keys.add(id);
        });
        activeServer = server;
        itemKeys = keys.toArray(new String[0]);
        keyCount = itemKeys.length;
        long[] basePrices = new long[keyCount];
        int[] depths = new int[keyCount];
        for (int i = 0; i < keyCount; i++) {
            long base = VCoinsPricing.getBasePrice(itemKeys[i]);
            basePrices[i] = base;
            depths[i] = base > 0L ? VMarketEngine.calculateMarketDepth(base) : 0;
        }
        itemBasePrices = basePrices;
        itemDepths = depths;
        itemMomentum = new double[keyCount];
        nextItemIndex = 0;
        lastMetaRollEpoch = 0;
        lastFarmCycle = Long.MIN_VALUE;
        activeMetas.clear();

        if (keyCount == 0) {
            LOGGER.warn("[VMarketSim] price catalogue empty — not started");
            return;
        }

        // Seed initial market events and warm up order-book volatility if starting fresh
        Random initRng = THREAD_RNG.get();
        long now = Instant.now().getEpochSecond();
        maybeSpawn(initRng, now, 0, 1.0);
        maybeSpawn(initRng, now, 0, 1.0);
        maybeSpawn(initRng, now, 1, 0.90);
        maybeSpawn(initRng, now, 1, 0.90);
        maybeSpawn(initRng, now, 2, 0.65);
        if (VMarketEngine.getTrackedCount() == 0) {
            for (int round = 0; round < 4; round++) {
                long warmupEpoch = now - (3L - round) * 15L;
                for (int i = 0; i < keyCount; i++) {
                    ghostTrade(i, itemKeys[i], initRng, warmupEpoch);
                }
            }
        }

        EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "vcoins-market-sim");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });

        RUNNING.set(true);
        ScheduledExecutorService owner = EXECUTOR;
        EXECUTOR.scheduleWithFixedDelay(
                () -> tick(owner),
                TICK_INTERVAL_MS,
                TICK_INTERVAL_MS,
                TimeUnit.MILLISECONDS
        );

        LOGGER.info("[VMarketSim] running — {} items | {} phantom players | {}ms tick | {} meta archetypes",
                keyCount, PHANTOM_PLAYER_COUNT, TICK_INTERVAL_MS, META_CATALOG.length);
    }

    static synchronized void stop() {
        if (!RUNNING.getAndSet(false)) return;
        if (EXECUTOR != null) {
            EXECUTOR.shutdownNow();
            EXECUTOR = null;
        }
        activeMetas.clear();
        activeServer = null;
        itemKeys = new String[0];
        itemBasePrices = new long[0];
        itemDepths = new int[0];
        itemMomentum = new double[0];
        keyCount = 0;
        LOGGER.info("[VMarketSim] stopped");
    }

    /** Deterministic burst runner for regression/volatility tests. */
    static synchronized void simulateBurstForTest(String[] keys, int rounds, long startEpoch, Random rng) {
        simulateBurstForTest(keys, rounds, startEpoch, 1L, rng, null);
    }

    static synchronized void simulateBurstForTest(String[] keys, int rounds, long startEpoch, long epochStep,
                                                  Random rng, java.util.function.LongConsumer onRound) {
        if (keys == null || keys.length == 0 || rounds <= 0) return;
        activeMetas.clear();
        itemMomentum = new double[keys.length];
        maybeSpawn(rng, startEpoch, 0, 1.0);
        maybeSpawn(rng, startEpoch, 0, 1.0);
        maybeSpawn(rng, startEpoch, 1, 0.95);
        maybeSpawn(rng, startEpoch, 2, 0.85);
        try {
            for (int round = 0; round < rounds; round++) {
                long epoch = startEpoch + round * epochStep;
                if (round > 0 && round % 20 == 0) {
                    tickMetas(rng, epoch);
                }
                for (int i = 0; i < keys.length; i++) {
                    ghostTrade(i, keys[i], rng, epoch);
                }
                if (onRound != null) {
                    onRound.accept(epoch);
                }
            }
        } finally {
            activeMetas.clear();
            itemMomentum = new double[0];
        }
    }

    // ── Core tick ─────────────────────────────────────────────────────────────

    private static synchronized void tick(ScheduledExecutorService owner) {
        try {
            if (owner != EXECUTOR || !RUNNING.get() || keyCount == 0 || Thread.currentThread().isInterrupted()) return;
            MinecraftServer server = activeServer;
            if (server != null && server.getPlayerList().getPlayerCount() == 0) return;
            Random rng = THREAD_RNG.get();
            long   now = Instant.now().getEpochSecond();
            long farmCycle = Math.floorDiv(now, FarmMetaCycle.CYCLE_SECONDS);
            if (lastFarmCycle != farmCycle) {
                lastFarmCycle = farmCycle;
                LOGGER.info("[VMarketSim] 10-day farm metas: {}", FarmMetaCycle.activeMetas(now));
            }

            // Meta event management runs every 30 seconds
            if (now - lastMetaRollEpoch >= 30L) {
                lastMetaRollEpoch = now;
                tickMetas(rng, now);
            }

            int n = Math.min(ITEMS_PER_TICK, keyCount);
            for (int i = 0; i < n; i++) {
                ghostTrade(nextItemIndex, itemKeys[nextItemIndex], rng, now);
                nextItemIndex = (nextItemIndex + 1) % keyCount;
            }
        } catch (Exception e) {
            LOGGER.debug("[VMarketSim] tick suppressed: {}", e.getMessage());
        }
    }

    // ── Ghost trade (10k+ bulk-trader order flow) ─────────────────────────────

    private static void ghostTrade(int index, String key, Random rng, long epochSecond) {
        long base;
        int depth;
        if (index >= 0 && index < itemBasePrices.length && itemBasePrices[index] > 0L) {
            base = itemBasePrices[index];
            depth = itemDepths[index];
        } else {
            base = VCoinsPricing.getBasePrice(key);
            if (base <= 0L) return;
            depth = VMarketEngine.calculateMarketDepth(base);
        }

        // Layer 1: Fast multi-harmonic sentiment wave (macro swing + micro bulk pulse)
        double buyBias = itemSentiment(key, epochSecond);

        // Layer 2: Per-item herding momentum (exponentially decays across ticks)
        double momentum = (index >= 0 && index < itemMomentum.length) ? itemMomentum[index] * 0.985 : 0.0;
        buyBias += momentum * 0.32;

        // Layer 3: Active meta events — accumulate amplified shifts
        boolean hasActiveMeta = false;
        double metaShift = 0.0;
        for (ActiveMeta meta : activeMetas) {
            if (meta.affects(key)) {
                metaShift += meta.template.biasShift();
                hasActiveMeta = true;
            }
        }
        buyBias += metaShift * 1.25;

        // Layer 4: Extreme reversal — overbought blow-off dumps & oversold dip-buyer snaps
        double volMod = VMarketEngine.getVolumeModifier(key, base, epochSecond);
        int reversalDelta = 0;
        if (volMod > OVERBOUGHT_VOL_MOD) {
            buyBias = Math.min(buyBias, BUY_CAP_OVERBOUGHT);
            if (rng.nextDouble() < 0.18) {
                momentum = -0.85;
                int minDump = Math.max(8, (int) Math.round(depth * 0.35));
                int maxDump = Math.max(minDump + 1, (int) Math.round(depth * 0.85));
                reversalDelta = -(minDump + rng.nextInt(maxDump - minDump + 1));
            }
        } else if (volMod < OVERSOLD_VOL_MOD) {
            buyBias = Math.max(buyBias, BUY_FLOOR_OVERSOLD);
            if (rng.nextDouble() < 0.18) {
                momentum = 0.85;
                int minBuy = Math.max(8, (int) Math.round(depth * 0.35));
                int maxBuy = Math.max(minBuy + 1, (int) Math.round(depth * 0.85));
                reversalDelta = minBuy + rng.nextInt(maxBuy - minBuy + 1);
            }
        }

        buyBias = Math.max(0.04, Math.min(0.96, buyBias));

        // Directional net bulk order flow (stacks / shulkers / double chests)
        int baseFlow = Math.max(24, Math.min(DOUBLE_CHEST_UNITS * 2, depth / 6));
        double imbalance = (buyBias - 0.5) * 2.0 + rng.nextGaussian() * 0.42;
        int netDelta = (int) Math.round(baseFlow * imbalance * (0.65 + 0.75 * rng.nextDouble())) + reversalDelta;

        // Whale / Guild / Super-Farm shulker sweeps
        double whaleChance = hasActiveMeta ? 0.36 : 0.20;
        if (rng.nextDouble() < whaleChance) {
            int minBlock = Math.max(base <= 2_500L ? STACK_UNITS * 4 : (base <= 50_000L ? STACK_UNITS : 8),
                    (int) Math.round(depth * 0.18));
            int tierCap = base <= 2_500L ? SHULKER_UNITS * 4 : (base <= 50_000L ? STACK_UNITS * 24 : STACK_UNITS * 6);
            int maxBlock = Math.max(minBlock + 1, Math.min(tierCap, (int) Math.round(depth * 0.65)));
            int whaleUnits = minBlock + rng.nextInt(maxBlock - minBlock + 1);
            boolean whaleBuy = rng.nextDouble() < buyBias;
            netDelta += whaleBuy ? whaleUnits : -whaleUnits;
            momentum = Math.clamp(momentum + (whaleBuy ? 0.35 : -0.35), -1.0, 1.0);
        }

        // Flash spike / liquidation cascade shocks
        double flashChance = hasActiveMeta ? 0.045 : 0.018;
        if (rng.nextDouble() < flashChance) {
            int minShock = Math.max(12, (int) Math.round(depth * 0.75));
            int maxShock = Math.max(minShock + 1, (int) Math.round(depth * 1.45));
            int shockUnits = minShock + rng.nextInt(maxShock - minShock + 1);
            boolean flashBuy = rng.nextDouble() < (0.20 + 0.60 * buyBias);
            netDelta += flashBuy ? shockUnits : -shockUnits;
            momentum = Math.clamp(momentum + (flashBuy ? 0.75 : -0.75), -1.0, 1.0);
        }

        if (index >= 0 && index < itemMomentum.length) {
            itemMomentum[index] = momentum;
        }
        if (netDelta > 0) {
            VMarketEngine.recordBuy(key, netDelta);
        } else if (netDelta < 0) {
            VMarketEngine.recordSell(key, -netDelta);
        }
    }

    // ── Sentiment wave (base layer) ───────────────────────────────────────────

    /**
     * Deterministic per-item buy probability from a fast dual-harmonic wave:
     * - Macro swing wave: 2–6 min period (server-wide accumulation/distribution)
     * - Micro bulk pulse: 25–75 sec period (synchronized farm flushes & guild restocks)
     * Range: [0.10, 0.90].
     */
    private static double itemSentiment(String key, long epochSecond) {
        long hash       = Integer.toUnsignedLong(key.hashCode());
        long macroSec   = (2L + hash % 5L) * 60L;
        long pulseSec   = 25L + (hash / 17L) % 51L;
        double macroPhi = Math.floorMod(epochSecond + hash, macroSec) / (double) macroSec;
        double pulsePhi = Math.floorMod(epochSecond + (hash * 31L), pulseSec) / (double) pulseSec;
        double macro    = Math.sin(macroPhi * 2.0 * Math.PI);
        double pulse    = Math.sin(pulsePhi * 2.0 * Math.PI);
        return 0.50 + SENTIMENT_MACRO_AMP * macro + SENTIMENT_PULSE_AMP * pulse;
    }

    // ── Meta event engine ─────────────────────────────────────────────────────

    /** Called every 30 seconds; expires old events and probabilistically spawns new ones. */
    private static void tickMetas(Random rng, long now) {
        // 1. Expire finished events
        activeMetas.removeIf(m -> {
            if (m.endEpochSecond <= now) {
                LOGGER.info("[VMarketSim] [META END]   {} ({})",
                        m.template.name(),
                        m.template.biasShift() > 0 ? "demand wave faded" : "supply glut cleared");
                return true;
            }
            return false;
        });

        // 2. Try to spawn new events if below cap
        if (activeMetas.size() < META_MAX_ACTIVE) {
            maybeSpawn(rng, now, 0, META_PROB_COMMON);
            maybeSpawn(rng, now, 1, META_PROB_UNCOMMON);
            maybeSpawn(rng, now, 2, META_PROB_EPIC);
        }
    }

    /**
     * Rolls whether to spawn a new meta event of the given tier.
     * Prevents duplicate events (same template name already active).
     */
    private static void maybeSpawn(Random rng, long now, int tier, double prob) {
        if (activeMetas.size() >= META_MAX_ACTIVE) return;
        if (rng.nextDouble() >= prob) return;

        // Collect eligible templates (same tier, not already active)
        List<MetaTemplate> candidates = new ArrayList<>();
        outer:
        for (MetaTemplate t : META_CATALOG) {
            if (t.tier() != tier) continue;
            for (ActiveMeta active : activeMetas) {
                if (active.template.name().equals(t.name())) continue outer;
            }
            candidates.add(t);
        }
        if (candidates.isEmpty()) return;

        MetaTemplate chosen = candidates.get(rng.nextInt(candidates.size()));
        int durRange = Math.max(1, chosen.maxDurMin() - chosen.minDurMin() + 1);
        int durationSec = (chosen.minDurMin() + rng.nextInt(durRange)) * 60;

        activeMetas.add(new ActiveMeta(chosen, now + durationSec));

        String direction = chosen.biasShift() > 0 ? "SURGE ↑" : "CRASH ↓";
        String tierLabel = switch (tier) { case 0 -> "COMMON"; case 1 -> "UNCOMMON"; default -> "EPIC"; };
        LOGGER.info("[VMarketSim] [META {}] [{}] {} — {} min | bias {}{}",
                direction, tierLabel, chosen.name(),
                durationSec / 60,
                chosen.biasShift() > 0 ? "+" : "",
                String.format("%.2f", chosen.biasShift()));
    }
}
