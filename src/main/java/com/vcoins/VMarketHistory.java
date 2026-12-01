package com.vcoins;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-side price history for the hover chart.
 *
 * <p>Performance model:
 * <ul>
 *   <li>Every series shares one ring-buffer head, so a sampling pass is a tight loop over primitive
 *       {@code char[]} arrays (16-bit fixed-point multipliers, 2 bytes per point).</li>
 *   <li>Sampling runs once per second on the low-priority market simulator thread, never on the
 *       server tick thread.</li>
 *   <li>Nothing is broadcast. Clients request one item while hovering it, at most once per second,
 *       and requests are rate-limited per player.</li>
 * </ul>
 */
public final class VMarketHistory {
    /** Fine tier: 4 minutes at 1 second resolution. */
    public static final int LIVE_CAPACITY = 240;
    public static final int LIVE_INTERVAL_SECONDS = 1;
    /** Coarse tier: 2 hours of 30-second candles (close, low, high). */
    public static final int LONG_CAPACITY = 240;
    public static final int LONG_INTERVAL_SECONDS = 30;

    /**
     * Log-scale 16-bit quantization covering 0.04x to 128.0x (+12,700%) with uniform ~0.006%
     * relative precision everywhere while staying strictly monotonic for raw-char min/max candles.
     */
    public static final double QUANT_MIN = 0.04;
    public static final double QUANT_MAX = 128.0;
    private static final double LOG_MIN = Math.log(QUANT_MIN);
    private static final double LOG_SPAN = Math.log(QUANT_MAX / QUANT_MIN);
    private static final double INV_LOG_SPAN = 65_534.0 / LOG_SPAN;
    private static final double STEP_LOG = LOG_SPAN / 65_534.0;
    public static final double MAX_RELATIVE_ERROR = (Math.exp(STEP_LOG) - 1.0) * 0.5;
    public static final int MAX_KEY_LENGTH = 256;

    private static final int MAX_DYNAMIC_SERIES = 256;
    private static final long DYNAMIC_IDLE_SECONDS = 15L * 60L;
    private static final long REQUEST_COOLDOWN_MS = 100L;

    private static final class Series {
        final String key;
        final boolean dynamic;
        final char[] live = new char[LIVE_CAPACITY];
        final char[] close = new char[LONG_CAPACITY];
        final char[] low = new char[LONG_CAPACITY];
        final char[] high = new char[LONG_CAPACITY];
        /** Global sample numbers from which this series holds valid data. */
        long liveFirst;
        long longFirst;
        char bucketLow = Character.MAX_VALUE;
        char bucketHigh;
        char bucketClose;
        boolean bucketHasData;
        long lastRequestedEpoch;

        Series(String key, boolean dynamic) {
            this.key = key;
            this.dynamic = dynamic;
        }
    }

    // Guarded by the class monitor. Writers run on the simulator thread; the lock is uncontended.
    private static final Map<String, Series> seriesByKey = new HashMap<>();
    private static final List<Series> seriesList = new ArrayList<>();
    private static int dynamicCount;
    private static char[] scratch = new char[0];

    private static long liveSamples;
    private static long liveLatestEpoch = Long.MIN_VALUE;
    private static long longSamples;
    private static long openBucket = Long.MIN_VALUE;

    private static final Map<UUID, Long> lastRequestMs = new ConcurrentHashMap<>();

    private VMarketHistory() {}

    // ── Quantisation ─────────────────────────────────────────────────────────

    public static char quantize(double multiplier) {
        if (!Double.isFinite(multiplier) || multiplier <= QUANT_MIN) return 1;
        if (multiplier >= QUANT_MAX) return 65_535;
        long q = 1L + Math.round((Math.log(multiplier) - LOG_MIN) * INV_LOG_SPAN);
        return (char) Math.clamp(q, 1L, 65_535L);
    }

    public static double dequantize(char value) {
        if (value <= 1) return QUANT_MIN;
        if (value >= 65_535) return QUANT_MAX;
        return QUANT_MIN * Math.exp((value - 1) * STEP_LOG);
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    static synchronized void reset() {
        seriesByKey.clear();
        seriesList.clear();
        dynamicCount = 0;
        scratch = new char[0];
        liveSamples = 0L;
        liveLatestEpoch = Long.MIN_VALUE;
        longSamples = 0L;
        openBucket = Long.MIN_VALUE;
        lastRequestMs.clear();
    }

    /** Registers catalogue keys. Their history starts now: ghost trading makes any backfill fictional. */
    static synchronized void registerCatalogue(String[] keys) {
        for (String key : keys) {
            if (key == null || seriesByKey.containsKey(key)) continue;
            Series series = new Series(key, false);
            series.liveFirst = liveSamples;
            series.longFirst = longSamples;
            seriesByKey.put(key, series);
            seriesList.add(series);
        }
    }

    static synchronized int seriesCount() {
        return seriesList.size();
    }

    static void forgetPlayer(UUID uuid) {
        if (uuid != null) lastRequestMs.remove(uuid);
    }

    // ── Sampling (simulator thread) ───────────────────────────────────────────

    /**
     * Records one quote per series. Multipliers are computed outside the lock; only the cheap
     * array writes are synchronized. Missed seconds (GC pauses, sleep) are forward-filled so the
     * time axis stays uniform.
     */
    static void sample(long epochSecond) {
        Series[] snapshot;
        synchronized (VMarketHistory.class) {
            if (epochSecond <= liveLatestEpoch || seriesList.isEmpty()) return;
            snapshot = seriesList.toArray(new Series[0]);
        }
        // Series are only added/removed on this same thread, so the snapshot stays aligned.
        char[] values = scratchFor(snapshot.length);
        for (int i = 0; i < snapshot.length; i++) {
            values[i] = quantize(VMarketEngine.multiplierAt(snapshot[i].key, epochSecond, false));
        }
        synchronized (VMarketHistory.class) {
            if (epochSecond <= liveLatestEpoch) return;
            int n = snapshot.length;
            long steps = liveLatestEpoch == Long.MIN_VALUE ? 1L
                    : Math.min(LIVE_CAPACITY, Math.max(1L, (epochSecond - liveLatestEpoch) / LIVE_INTERVAL_SECONDS));
            for (long step = 0; step < steps; step++) {
                int slot = (int) (liveSamples % LIVE_CAPACITY);
                for (int i = 0; i < n; i++) snapshot[i].live[slot] = values[i];
                liveSamples++;
            }
            liveLatestEpoch = epochSecond;

            long bucket = Math.floorDiv(epochSecond, LONG_INTERVAL_SECONDS);
            if (openBucket != Long.MIN_VALUE && bucket != openBucket) {
                closeBuckets(Math.min(LONG_CAPACITY, Math.max(1L, bucket - openBucket)));
            }
            openBucket = bucket;
            for (int i = 0; i < n; i++) {
                Series s = snapshot[i];
                char v = values[i];
                if (!s.bucketHasData || v < s.bucketLow) s.bucketLow = v;
                if (!s.bucketHasData || v > s.bucketHigh) s.bucketHigh = v;
                s.bucketClose = v;
                s.bucketHasData = true;
            }
        }
    }

    private static char[] scratchFor(int size) {
        char[] local = scratch;
        if (local.length < size) {
            local = new char[size + 64];
            scratch = local;
        }
        return local;
    }

    /** Closes the open candle, forward-filling skipped buckets. Caller holds the lock. */
    private static void closeBuckets(long count) {
        for (long b = 0; b < count; b++) {
            int slot = (int) (longSamples % LONG_CAPACITY);
            for (Series s : seriesList) {
                if (!s.bucketHasData) continue;
                s.close[slot] = s.bucketClose;
                s.low[slot] = b == 0 ? s.bucketLow : s.bucketClose;
                s.high[slot] = b == 0 ? s.bucketHigh : s.bucketClose;
            }
            longSamples++;
        }
        for (Series s : seriesList) {
            if (!s.bucketHasData) {
                // A series added mid-bucket has no complete candle yet.
                s.longFirst = Math.max(s.longFirst, longSamples);
                continue;
            }
            s.bucketLow = s.bucketClose;
            s.bucketHigh = s.bucketClose;
            s.bucketHasData = false;
        }
        pruneIdleDynamic();
    }

    private static void pruneIdleDynamic() {
        if (dynamicCount == 0 || liveLatestEpoch == Long.MIN_VALUE) return;
        Iterator<Series> it = seriesList.iterator();
        while (it.hasNext()) {
            Series s = it.next();
            if (s.dynamic && liveLatestEpoch - s.lastRequestedEpoch > DYNAMIC_IDLE_SECONDS) {
                it.remove();
                seriesByKey.remove(s.key);
                dynamicCount--;
            }
        }
    }

    // ── Snapshots ────────────────────────────────────────────────────────────

    /**
     * Returns the series for {@code key}, creating a dynamic one (e.g. an enchanted variant) on demand.
     * Dynamic keys are not traded by ghost players, so their past quotes follow the deterministic
     * waves plus the stored volume decay and can be reconstructed exactly unless a real player traded.
     */
    static synchronized PriceHistoryPayload snapshot(String key) {
        if (liveSamples == 0L || key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) return null;
        Series s = seriesByKey.get(key);
        if (s == null) {
            if (!isValidDynamicMarketKey(key)) return null;
            s = createDynamic(key);
        }
        s.lastRequestedEpoch = liveLatestEpoch;

        int liveCount = (int) Math.min(LIVE_CAPACITY, liveSamples - s.liveFirst);
        char[] live = new char[Math.max(0, liveCount)];
        for (int i = 0; i < live.length; i++) {
            long sample = liveSamples - live.length + i;
            live[i] = s.live[(int) (sample % LIVE_CAPACITY)];
        }

        int closed = (int) Math.max(0L, Math.min(LONG_CAPACITY - 1L, longSamples - s.longFirst));
        int longCount = closed + (s.bucketHasData ? 1 : 0);
        char[] close = new char[longCount];
        char[] low = new char[longCount];
        char[] high = new char[longCount];
        for (int i = 0; i < closed; i++) {
            int slot = (int) ((longSamples - closed + i) % LONG_CAPACITY);
            close[i] = s.close[slot];
            low[i] = s.low[slot];
            high[i] = s.high[slot];
        }
        if (s.bucketHasData) {
            close[closed] = s.bucketClose;
            low[closed] = s.bucketLow;
            high[closed] = s.bucketHigh;
        }
        return new PriceHistoryPayload(key, LIVE_INTERVAL_SECONDS, liveLatestEpoch, live,
                LONG_INTERVAL_SECONDS, liveLatestEpoch, close, low, high);
    }

    /** Caller holds the lock. */
    private static Series createDynamic(String key) {
        if (dynamicCount >= MAX_DYNAMIC_SERIES) {
            Series oldest = null;
            for (Series candidate : seriesList) {
                if (candidate.dynamic && (oldest == null || candidate.lastRequestedEpoch < oldest.lastRequestedEpoch)) {
                    oldest = candidate;
                }
            }
            if (oldest != null) {
                seriesList.remove(oldest);
                seriesByKey.remove(oldest.key);
                dynamicCount--;
            }
        }
        Series s = new Series(key, true);
        int liveFill = (int) Math.min(LIVE_CAPACITY, liveSamples);
        for (int i = 0; i < liveFill; i++) {
            long sample = liveSamples - 1 - i;
            long epoch = liveLatestEpoch - (long) i * LIVE_INTERVAL_SECONDS;
            s.live[(int) (sample % LIVE_CAPACITY)] = quantize(VMarketEngine.multiplierAt(key, epoch, false));
        }
        s.liveFirst = liveSamples - liveFill;

        int longFill = (int) Math.min(LONG_CAPACITY - 1L, longSamples);
        long openStart = openBucket == Long.MIN_VALUE ? liveLatestEpoch : openBucket * LONG_INTERVAL_SECONDS;
        for (int i = 0; i < longFill; i++) {
            long sample = longSamples - 1 - i;
            long bucketEnd = openStart - 1L - (long) i * LONG_INTERVAL_SECONDS;
            char closeValue = quantize(VMarketEngine.multiplierAt(key, bucketEnd, false));
            char midValue = quantize(VMarketEngine.multiplierAt(key, bucketEnd - LONG_INTERVAL_SECONDS / 2, false));
            int slot = (int) (sample % LONG_CAPACITY);
            s.close[slot] = closeValue;
            s.low[slot] = (char) Math.min(closeValue, midValue);
            s.high[slot] = (char) Math.max(closeValue, midValue);
        }
        s.longFirst = longSamples - longFill;
        char now = quantize(VMarketEngine.multiplierAt(key, liveLatestEpoch, false));
        s.bucketClose = now;
        s.bucketLow = now;
        s.bucketHigh = now;
        s.bucketHasData = true;

        seriesByKey.put(key, s);
        seriesList.add(s);
        dynamicCount++;
        return s;
    }

    /**
     * Rejects synthetic/spoofed dynamic keys so untrusted clients cannot evict legitimate
     * enchanted-item history series by appending arbitrary suffixes after '|'.
     */
    private static boolean isValidDynamicMarketKey(String key) {
        if (VCoinsPricing.getBasePrice(key) <= 0L) return false;
        int sep = key.indexOf('|');
        if (sep < 0) {
            net.minecraft.resources.Identifier itemLoc = net.minecraft.resources.Identifier.tryParse(key);
            return itemLoc != null && net.minecraft.core.registries.BuiltInRegistries.ITEM.containsKey(itemLoc);
        }
        String base = key.substring(0, sep);
        net.minecraft.resources.Identifier itemLoc = net.minecraft.resources.Identifier.tryParse(base);
        if (itemLoc == null || !net.minecraft.core.registries.BuiltInRegistries.ITEM.containsKey(itemLoc)) {
            return false;
        }
        String enchantPart = key.substring(sep + 1);
        if (enchantPart.isEmpty()) return false;
        String[] enchants = enchantPart.split(",", -1);
        if (enchants.length > 16) return false;
        String prev = null;
        var enchantLookupOpt = VBlackMarket.getRegistryLookup().lookup(net.minecraft.core.registries.Registries.ENCHANTMENT);
        for (String ench : enchants) {
            if (ench.isEmpty() || (prev != null && prev.compareTo(ench) >= 0)) return false;
            net.minecraft.resources.Identifier enchLoc = net.minecraft.resources.Identifier.tryParse(ench);
            if (enchLoc == null) return false;
            if (enchantLookupOpt.isPresent()) {
                var rk = net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.ENCHANTMENT, enchLoc);
                if (enchantLookupOpt.get().get(rk).isEmpty()) return false;
            }
            prev = ench;
        }
        return true;
    }

    // ── Networking (server thread entry point) ───────────────────────────────

    static void handleRequest(MinecraftServer server, ServerPlayer player, String key) {
        if (server == null || player == null || key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) return;
        long nowMs = System.currentTimeMillis();
        Long last = lastRequestMs.get(player.getUUID());
        if (last != null && nowMs - last < REQUEST_COOLDOWN_MS) return;
        lastRequestMs.put(player.getUUID(), nowMs);

        // Snapshot (and any dynamic backfill) runs on the simulator thread, off the tick loop.
        VMarketSimulator.submit(() -> {
            PriceHistoryPayload payload = snapshot(key);
            if (payload == null) return;
            server.execute(() -> {
                if (!player.hasDisconnected()) {
                    ServerPlayNetworking.send(player, payload);
                }
            });
        });
    }
}
