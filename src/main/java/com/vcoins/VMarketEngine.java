package com.vcoins;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class VMarketEngine {
    private static final Gson GSON = new Gson();
    private static final ExecutorService SAVE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "vcoins-market-io");
        t.setDaemon(true);
        return t;
    });
    private static final Object SAVE_LOCK = new Object();
    private static Future<?> pendingSave;

    public static final double MIN_MULTIPLIER = FarmMetaCycle.MIN_MULTIPLIER;
    public static final double ABUNDANT_MAX_MULTIPLIER = FarmMetaCycle.ABUNDANT_MAX_MULTIPLIER;
    public static final double STANDARD_MAX_MULTIPLIER = FarmMetaCycle.STANDARD_MAX_MULTIPLIER;
    public static final double MAX_MULTIPLIER = FarmMetaCycle.SCARCE_MAX_MULTIPLIER;
    public static final double HALF_LIFE_SECONDS = 1800.0; // 30 minutes mean-reversion half-life

    public static double maxMultiplierFor(String key) {
        return FarmMetaCycle.maxMultiplierFor(VCoinsPricing.getMarketTier(key));
    }
    private static final double DECAY_PER_SECOND = Math.log(2.0) / HALF_LIFE_SECONDS;

    private static final long KEY_ONLY_REF = -1L;
    private static final long PLAIN_STACK_REF = -2L;

    public static class MarketItemState {
        public int netVolume;
        public long lastTradedEpoch;
        transient double exactVolume;

        public MarketItemState(int netVolume, long lastTradedEpoch) {
            this(netVolume, lastTradedEpoch, netVolume);
        }

        MarketItemState(int netVolume, long lastTradedEpoch, double exactVolume) {
            this.netVolume = netVolume;
            this.lastTradedEpoch = lastTradedEpoch;
            this.exactVolume = exactVolume;
        }
    }

    public enum TrendDirection {
        SURGING(ChatFormatting.GOLD, "↑"),
        RISING(ChatFormatting.GREEN, "↑"),
        STABLE(ChatFormatting.GRAY, "→"),
        FALLING(ChatFormatting.RED, "↓"),
        CRASHING(ChatFormatting.RED, "↓");

        private final ChatFormatting color;
        private final String arrow;
        private final Component arrowComponent;

        TrendDirection(ChatFormatting color, String arrow) {
            this.color = color;
            this.arrow = arrow;
            this.arrowComponent = Component.literal(arrow).withStyle(color);
        }

        public ChatFormatting getColor() {
            return color;
        }

        public String getArrow() {
            return arrow;
        }

        public Component getArrowComponent() {
            return arrowComponent;
        }
    }

    public record MarketTrend(
            double multiplier,
            int percentChange,
            TrendDirection direction,
            String reasonKey
    ) {
        public String getArrow() {
            return direction.getArrow();
        }

        public Component getArrowComponent() {
            return direction.getArrowComponent();
        }

        public Component getBadge() {
            String prefix = percentChange > 0 ? "+" : "";
            return Component.translatable("vcoins.market.price_badge", getArrow(), prefix + percentChange)
                    .withStyle(direction.getColor());
        }
    }

    private record TrendCacheKey(String key, boolean selling, long reference, int damage) {}

    /** Lock-free per-second lookup cache with generation-guarded invalidation. */
    private static final class TrendCache {
        private volatile long epochSecond = Long.MIN_VALUE;
        private volatile long generation = 0L;
        private final ConcurrentHashMap<TrendCacheKey, MarketTrend> entries = new ConcurrentHashMap<>();

        long generation() {
            return generation;
        }

        MarketTrend get(long epoch, TrendCacheKey cacheKey) {
            if (this.epochSecond != epoch) {
                return null;
            }
            return entries.get(cacheKey);
        }

        synchronized void put(long epoch, long expectedGeneration, TrendCacheKey cacheKey, MarketTrend value) {
            if (this.generation != expectedGeneration || epoch < this.epochSecond) {
                return;
            }
            if (this.epochSecond != epoch) {
                entries.clear();
                this.epochSecond = epoch;
            }
            entries.put(cacheKey, value);
        }

        synchronized void clear() {
            generation++;
            entries.clear();
            epochSecond = Long.MIN_VALUE;
        }

        void invalidateKey(String key) {
            if (entries.isEmpty()) {
                return;
            }
            synchronized (this) {
                generation++;
                entries.keySet().removeIf(k -> k.key().equals(key));
            }
        }
    }

    // Server-side active commodity tracking
    private static final Map<String, MarketItemState> serverItemStates = new ConcurrentHashMap<>();
    private static final TrendCache serverTrendCache = new TrendCache();
    private static long lastSavedEpochSecond = 0L;
    private static long lastPruneEpochSecond = 0L;

    // Client-side synchronization cache
    private static final Map<String, MarketItemState> clientItemStates = new ConcurrentHashMap<>();
    private static final TrendCache clientTrendCache = new TrendCache();
    private static volatile Thread clientThread;

    public static void registerClientThread() { clientThread = Thread.currentThread(); }
    private static boolean isClientThread() { return Thread.currentThread() == clientThread; }
    public static void clearClientSync() {
        clientItemStates.clear();
        clientServerEpochDelta = 0;
        clientTrendCache.clear();
    }
    private static long clientServerEpochDelta = 0L;

    private static TrendCache currentTrendCache() {
        return isClientThread() ? clientTrendCache : serverTrendCache;
    }

    public static long getEffectiveEpochSecond() {
        return Instant.now().getEpochSecond() + (isClientThread() ? clientServerEpochDelta : 0);
    }

    /** Continuous multi-day waves; no random jump at midnight. */
    public static double getDailyMultiplier(String itemId, long epochSecond) {
        return MarketCycle.multiplier(itemId, VCoinsPricing.isRareMarketItem(itemId),
                VCoinsPricing.getMarketTier(itemId), epochSecond);
    }

    /** Market depth decreases smoothly as the base price increases (scaled for 10k+ bulk traders). */
    public static int calculateMarketDepth(long basePrice) {
        if (basePrice <= 0) {
            basePrice = 1;
        }
        double depth = 24_000.0 / Math.pow((double) basePrice, 0.28);
        return Math.max(240, Math.min(25_000, (int) Math.round(depth)));
    }

    private static double getDecayedExactVolume(MarketItemState state, long nowEpoch) {
        if (state == null) {
            return 0.0;
        }
        double baseVol = Math.abs(state.exactVolume - state.netVolume) <= 1.0
                ? state.exactVolume : (double) state.netVolume;
        long elapsed = Math.max(0L, nowEpoch - state.lastTradedEpoch);
        if (elapsed <= 0) {
            return baseVol;
        }
        // exp(-λt) == 0.5^(t / halfLife), without the general-purpose pow.
        return baseVol * Math.exp(-DECAY_PER_SECOND * elapsed);
    }

    public static int getDecayedVolume(MarketItemState state, long nowEpoch) {
        if (state == null) {
            return 0;
        }
        long elapsed = Math.max(0L, nowEpoch - state.lastTradedEpoch);
        if (elapsed <= 0) {
            return state.netVolume;
        }

        int decayed = (int) Math.round(getDecayedExactVolume(state, nowEpoch));
        return Math.abs(decayed) < 1 ? 0 : decayed;
    }

    public static double calculateVolumeModifier(int volume, long basePrice) {
        return calculateVolumeModifier(volume, basePrice, VCoinsPricing.MarketTier.STANDARD);
    }

    public static double calculateVolumeModifier(int volume, long basePrice, VCoinsPricing.MarketTier tier) {
        return volume == 0 ? 0.0 : volumeModifierForDepth(volume, calculateMarketDepth(basePrice), tier);
    }

    static double volumeModifierForDepth(int volume, int depth) {
        return volumeModifierForDepth(volume, depth, VCoinsPricing.MarketTier.STANDARD);
    }

    static double volumeModifierForDepth(int volume, int depth, VCoinsPricing.MarketTier tier) {
        if (volume == 0) {
            return 0.0;
        }
        double ratio = (double) volume / (double) depth;
        double absRatio = Math.abs(ratio);
        // Progressive elasticity: routine 1-2 item trades barely budge quotes while bulk stacks,
        // shulkers, and meta waves drive sharp surges and crashes across the full cycle range.
        double progressive = Math.pow(absRatio, 1.35);
        if (ratio < 0.0) {
            return Math.max(-0.80, -progressive * 0.65);
        }
        double delta = progressive * 0.65;
        return switch (tier) {
            case ABUNDANT_NATURAL -> Math.min(0.50, delta);
            case STANDARD -> Math.min(2.60, delta);
            case UNCRAFTABLE_SCARCE -> {
                // Extreme scarcity acceleration once net buy demand drains past 1x market depth.
                if (absRatio > 1.0) {
                    double excess = absRatio - 1.0;
                    delta += 1.25 * excess * excess;
                }
                yield Math.min(MAX_MULTIPLIER, delta);
            }
        };
    }

    public static double getVolumeModifier(String key, long basePrice, long nowEpoch) {
        MarketItemState state = (isClientThread() ? clientItemStates : serverItemStates).get(key);
        return state == null ? 0 : calculateVolumeModifier(
                getDecayedVolume(state, nowEpoch), basePrice, VCoinsPricing.getMarketTier(key));
    }

    /** Server-side variant for the simulator, which already knows each item's market depth and tier. */
    static double getServerVolumeModifier(String key, int depth, long nowEpoch) {
        return getServerVolumeModifier(key, depth, VCoinsPricing.getMarketTier(key), nowEpoch);
    }

    static double getServerVolumeModifier(String key, int depth, VCoinsPricing.MarketTier tier, long nowEpoch) {
        MarketItemState state = serverItemStates.get(key);
        return state == null ? 0 : volumeModifierForDepth(getDecayedVolume(state, nowEpoch), depth, tier);
    }

    public static double getMultiplier(String key) {
        return multiplierAt(key, getEffectiveEpochSecond(), false);
    }

    public static double getSellMultiplier(String key) {
        return multiplierAt(key, getEffectiveEpochSecond(), true);
    }

    public static long currentCacheGeneration() {
        return currentTrendCache().generation();
    }

    public static boolean isClientContext() {
        return isClientThread();
    }

    public static double multiplierAt(String key, long epoch, boolean selling) {
        long base = VCoinsPricing.getBasePrice(key);
        if (base <= 0) return 1;
        boolean rare = VCoinsPricing.isRareMarketItem(key);
        VCoinsPricing.MarketTier tier = VCoinsPricing.getMarketTier(key);
        double daily = MarketCycle.multiplier(key, rare, tier, epoch);
        double metaBaseline = FarmMetaCycle.apply(key, epoch, daily, tier);
        double rawVolume = getVolumeModifier(key, base, epoch);
        double effectiveVolume = selling ? Math.min(0.0, rawVolume) : rawVolume;
        if (effectiveVolume == 0.0) {
            return metaBaseline;
        }
        double inf = FarmMetaCycle.influence(key, epoch);
        double floor = inf < 0.0 ? MIN_MULTIPLIER : Math.min(metaBaseline, rare ? 0.80 : 0.25);
        double ceiling = switch (tier) {
            case ABUNDANT_NATURAL -> ABUNDANT_MAX_MULTIPLIER;
            case STANDARD -> inf > 0.0 ? STANDARD_MAX_MULTIPLIER
                    : Math.max(metaBaseline, rare ? 3.0 : STANDARD_MAX_MULTIPLIER);
            case UNCRAFTABLE_SCARCE -> MAX_MULTIPLIER;
        };
        double adjustment = effectiveVolume < 0.0
                ? (metaBaseline - floor) * Math.max(-0.80, effectiveVolume)
                : effectiveVolume;
        return Math.clamp(metaBaseline + adjustment, MIN_MULTIPLIER, ceiling);
    }

    public static MarketTrend getTrend(String key) {
        long now = getEffectiveEpochSecond();
        TrendCache cache = currentTrendCache();
        TrendCacheKey cacheKey = new TrendCacheKey(key, false, KEY_ONLY_REF, 0);
        MarketTrend cached = cache.get(now, cacheKey);
        if (cached != null) {
            return cached;
        }
        long gen = cache.generation();
        MarketTrend computed = computeTrend(key, false, null, null, now);
        cache.put(now, gen, cacheKey, computed);
        return computed;
    }

    public static MarketTrend getTrend(ItemStack stack) {
        return trendForStack(stack, false);
    }

    public static MarketTrend getSellTrend(ItemStack stack) {
        return trendForStack(stack, true);
    }

    private static MarketTrend trendForStack(ItemStack stack, boolean selling) {
        long now = getEffectiveEpochSecond();
        TrendCache cache = currentTrendCache();
        if (stack.getComponentsPatch().isEmpty()) {
            String itemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            TrendCacheKey cacheKey = new TrendCacheKey(itemId, selling, PLAIN_STACK_REF, 0);
            MarketTrend cached = cache.get(now, cacheKey);
            if (cached != null) {
                return cached;
            }
            long gen = cache.generation();
            String marketKey = selling ? VCoinsPricing.getSellMarketKey(stack) : VCoinsPricing.getMarketKey(stack);
            MarketTrend computed = computeTrend(marketKey, selling, stack, null, now);
            cache.put(now, gen, cacheKey, computed);
            return computed;
        }

        String marketKey = selling ? VCoinsPricing.getSellMarketKey(stack) : VCoinsPricing.getMarketKey(stack);
        long reference = selling ? VCoinsPricing.getReferenceSellPrice(stack) : VCoinsPricing.getReferencePrice(stack);
        int damage = selling ? stack.getDamageValue() : 0;
        TrendCacheKey cacheKey = new TrendCacheKey(marketKey, selling, reference, damage);
        MarketTrend cached = cache.get(now, cacheKey);
        if (cached != null) {
            return cached;
        }
        long gen = cache.generation();
        MarketTrend computed = computeTrend(marketKey, selling, stack, reference, now);
        cache.put(now, gen, cacheKey, computed);
        return computed;
    }

    private static MarketTrend computeTrend(String key, boolean selling, ItemStack stack,
                                            Long precomputedReference, long now) {
        double mult = multiplierAt(key, now, selling);
        int percent = (int) Math.round((mult - 1) * 100);
        if (stack != null) {
            long reference = precomputedReference != null ? precomputedReference
                    : (selling ? VCoinsPricing.getReferenceSellPrice(stack) : VCoinsPricing.getReferencePrice(stack));
            if (reference <= 0) {
                percent = 0;
            } else {
                long current = selling
                        ? VCoinsPricing.getSellPrice(stack)
                        : Math.max(1L, Math.round(reference * mult));
                percent = (int) Math.round((current / (double) reference - 1) * 100);
            }
        }
        // Icon and badge describe the same rounded deviation from the reference price.
        TrendDirection direction = directionForPercent(percent);
        double volume = getVolumeModifier(key, VCoinsPricing.getBasePrice(key), now);
        String reason = Math.abs(volume) < 0.04 ? "vcoins.market.reason.cycle"
                : volume > 0 ? "vcoins.market.reason.demand" : "vcoins.market.reason.supply";
        return new MarketTrend(mult, percent, direction, reason);
    }

    static TrendDirection directionForPercent(int percent) {
        if (percent > 300) return TrendDirection.SURGING;
        return percent > 0 ? TrendDirection.RISING
                : percent < 0 ? TrendDirection.FALLING : TrendDirection.STABLE;
    }

    public static void recordBuy(String itemId, int count) {
        if (count > 0) recordNet(itemId, count);
    }

    public static void recordSell(String itemId, int count) {
        if (count > 0) recordNet(itemId, -count);
    }

    /**
     * Buyback recovery only neutralizes prior negative oversupply up to zero; it must never
     * create positive buy demand at a locked historical receipt price.
     */
    public static void recordBuybackRecovery(String itemId, int count) {
        if (count <= 0) return;
        long now = System.currentTimeMillis() / 1000L;
        serverItemStates.computeIfPresent(itemId, (k, v) -> {
            double current = getDecayedExactVolume(v, now);
            if (current >= 0.0) {
                return v;
            }
            double nextExact = Math.min(0.0, current + count);
            int nextRounded = (int) Math.round(nextExact);
            return new MarketItemState(nextRounded, now, nextExact);
        });
        serverTrendCache.invalidateKey(itemId);
    }

    /** Applies a signed net volume and drops cached trends for this key. */
    private static void recordNet(String itemId, int delta) {
        long now = System.currentTimeMillis() / 1000L;
        serverItemStates.compute(itemId, (k, v) -> {
            if (v == null) {
                return new MarketItemState(delta, now, delta);
            }
            double nextExact = Math.clamp(getDecayedExactVolume(v, now) + delta, -500_000_000.0, 500_000_000.0);
            int nextRounded = (int) Math.round(nextExact);
            return new MarketItemState(nextRounded, now, nextExact);
        });
        serverTrendCache.invalidateKey(itemId);
    }

    public static void tick(MinecraftServer server) {
        if (server == null) return;
        long now = Instant.now().getEpochSecond();

        // Prune zeroed volumes periodically; fresh entries (<60s old) cannot decay to zero.
        if (now - lastPruneEpochSecond >= 30L) {
            lastPruneEpochSecond = now;
            serverItemStates.entrySet().removeIf(entry -> {
                MarketItemState state = entry.getValue();
                if (now - state.lastTradedEpoch < 60L) {
                    return false;
                }
                return getDecayedVolume(state, now) == 0;
            });
        }

        syncToActiveShoppers(server);
    }

    public static void syncToActiveShoppers(MinecraftServer server) {
        if (server == null) return;
        MarketSyncPayload payload = null;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.containerMenu instanceof VTradeScreenHandler
                    || player.containerMenu instanceof VBlackMarketScreenHandler
                    || player.containerMenu instanceof VPriceHistoryMenu) {
                if (payload == null) {
                    payload = createSyncPayload();
                }
                ServerPlayNetworking.send(player, payload);
            }
        }
    }

    public static void syncToPlayer(ServerPlayer player) {
        if (player == null) return;
        ServerPlayNetworking.send(player, createSyncPayload());
    }

    public static MarketSyncPayload createSyncPayload() {
        long now = Instant.now().getEpochSecond();
        Map<String, Integer> volumes = new HashMap<>();
        for (var entry : serverItemStates.entrySet()) {
            int volume = getDecayedVolume(entry.getValue(), now);
            if (volume != 0) volumes.put(entry.getKey(), volume);
        }
        return new MarketSyncPayload(now, volumes);
    }

    public static void applyClientSync(long serverEpochSecond, Map<String, Integer> volumes) {
        clientServerEpochDelta = serverEpochSecond - Instant.now().getEpochSecond();
        clientItemStates.clear();
        if (volumes != null) volumes.forEach((key, volume) ->
                clientItemStates.put(key, new MarketItemState(volume, serverEpochSecond)));
        clientTrendCache.clear();
    }

    public static void reset(MinecraftServer server) {
        serverItemStates.clear();
        serverTrendCache.clear();
        clearClientSync();
        if (server != null) {
            save(server);
            syncToActiveShoppers(server);
        }
    }

    public static int getTrackedCount() {
        return serverItemStates.size();
    }

    public static void load(MinecraftServer server) {
        if (server == null) return;
        awaitPendingSave();
        loadFromPath(server.getWorldPath(LevelResource.ROOT).resolve("vcoins_market.json"));
    }

    static void loadFromPath(Path path) {
        serverItemStates.clear();
        serverTrendCache.clear();
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            Type type = new TypeToken<MarketSaveData>(){}.getType();
            MarketSaveData data = GSON.fromJson(reader, type);
            if (data != null && data.items != null) {
                long now = Instant.now().getEpochSecond();
                lastSavedEpochSecond = data.lastSavedEpochSecond;

                for (Map.Entry<String, ItemSaveRecord> entry : data.items.entrySet()) {
                    ItemSaveRecord rec = entry.getValue();
                    if (rec == null) continue;
                    MarketItemState state = new MarketItemState(rec.netVolume, rec.lastTradedEpoch);
                    int decayed = getDecayedVolume(state, now);
                    if (decayed != 0) {
                        serverItemStates.put(entry.getKey(), new MarketItemState(decayed, now));
                    }
                }
            }
        } catch (IOException | JsonParseException e) {
            VCoinsMod.LOGGER.error("Failed to load market engine data: {}", e.getMessage());
        }
    }

    private static MarketSaveData snapshotSaveData() {
        long now = Instant.now().getEpochSecond();
        Map<String, ItemSaveRecord> itemsMap = new HashMap<>();
        for (Map.Entry<String, MarketItemState> entry : serverItemStates.entrySet()) {
            int decayed = getDecayedVolume(entry.getValue(), now);
            if (decayed != 0) {
                itemsMap.put(entry.getKey(), new ItemSaveRecord(decayed, now));
            }
        }
        return new MarketSaveData(now, itemsMap);
    }

    private static void writeSnapshot(Path target, MarketSaveData data) {
        Path temp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (var writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
                GSON.toJson(data, writer);
            }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            VCoinsMod.LOGGER.error("Failed to save market engine data: {}", e.getMessage());
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
        }
    }

    static Future<?> saveAsync(Path target) {
        MarketSaveData snapshot = snapshotSaveData();
        synchronized (SAVE_LOCK) {
            pendingSave = SAVE_EXECUTOR.submit(() -> writeSnapshot(target, snapshot));
            return pendingSave;
        }
    }

    public static void save(MinecraftServer server) {
        if (server == null) return;
        saveAsync(server.getWorldPath(LevelResource.ROOT).resolve("vcoins_market.json"));
    }

    public static void saveAndFlush(MinecraftServer server) {
        if (server == null) return;
        awaitFuture(saveAsync(server.getWorldPath(LevelResource.ROOT).resolve("vcoins_market.json")));
    }

    static void awaitPendingSave() {
        Future<?> future;
        synchronized (SAVE_LOCK) {
            future = pendingSave;
        }
        awaitFuture(future);
    }

    private static void awaitFuture(Future<?> future) {
        if (future == null) return;
        try {
            future.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            VCoinsMod.LOGGER.error("Interrupted while waiting for market save: {}", e.getMessage());
        } catch (Exception e) {
            VCoinsMod.LOGGER.error("Failed while waiting for market save: {}", e.getMessage());
        }
    }

    private record ItemSaveRecord(int netVolume, long lastTradedEpoch) {}
    private record MarketSaveData(long lastSavedEpochSecond, Map<String, ItemSaveRecord> items) {}
}
