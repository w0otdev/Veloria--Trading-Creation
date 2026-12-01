package com.vcoins;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Throughput benchmark for the market simulation hot paths (not part of {@code check}).
 * Run with {@code gradlew marketSimBenchmark}.
 */
public final class MarketSimBenchmark {
    private static volatile double sink;

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = VanillaRegistries.createWorldLookup();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach(pending -> pending.apply());
        VCoinsPricing.ensureInitialized();

        List<String> keyList = new ArrayList<>();
        VCoinsPricing.getAllPrices().forEach((id, price) -> {
            if (price != null && price > 0L) keyList.add(id);
        });
        keyList.sort(String::compareTo);
        String[] keys = keyList.toArray(new String[0]);
        System.out.println("Catalogue items: " + keys.length);

        var failure = new AtomicReference<Throwable>();
        Thread runner = new Thread(() -> {
            try {
                // Warm-up so the JIT has compiled every hot path before timing.
                for (int i = 0; i < 3; i++) {
                    ghostTradeThroughput(keys, 60, false);
                    historySampleCost(keys, 200, false);
                }
                trendLookupUnderLoad(keys, 1_000L, false);

                int reps = 5;
                double[] trade = new double[reps];
                double[] history = new double[reps];
                double[] trend = new double[reps];
                for (int r = 0; r < reps; r++) {
                    trade[r] = ghostTradeThroughput(keys, 200, false);
                    history[r] = historySampleCost(keys, 500, false);
                    trend[r] = trendLookupUnderLoad(keys, 1_500L, false);
                }
                java.util.Arrays.sort(trade);
                java.util.Arrays.sort(history);
                java.util.Arrays.sort(trend);
                System.out.printf("ghostTrade:        best %7.1f ns/item   median %7.1f ns/item%n", trade[0], trade[reps / 2]);
                System.out.printf("history sample:    best %7.1f ns/item   median %7.1f ns/item%n", history[0], history[reps / 2]);
                System.out.printf("getTrend (sim on): best %,12.0f /s   median %,12.0f /s%n", trend[reps - 1], trend[reps / 2]);
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                VMarketEngine.reset(null);
            }
        }, "bench-server");
        runner.start();
        runner.join();
        if (failure.get() != null) throw new AssertionError("Benchmark failed", failure.get());
    }

    /** Full-catalogue ghost trading (the 150 ms simulator tick body). Returns ns per item. */
    private static double ghostTradeThroughput(String[] keys, int rounds, boolean report) {
        VMarketEngine.reset(null);
        long start = System.nanoTime();
        VMarketSimulator.simulateBurstForTest(keys, rounds, Instant.now().getEpochSecond(), 1L,
                new Random(42L), null);
        long elapsed = System.nanoTime() - start;
        long trades = (long) keys.length * rounds;
        if (report) {
            System.out.printf("ghostTrade:        %,10.0f items/s  (%.1f ns/item, %,d items)%n",
                    trades / (elapsed / 1e9), elapsed / (double) trades, trades);
        }
        return elapsed / (double) trades;
    }

    /** One history sampling pass = multiplierAt for every catalogue item. Returns ns per item. */
    private static double historySampleCost(String[] keys, int passes, boolean report) {
        long epoch = Instant.now().getEpochSecond();
        double acc = 0.0;
        long start = System.nanoTime();
        for (int p = 0; p < passes; p++) {
            for (String key : keys) acc += VMarketEngine.multiplierAt(key, epoch + p, false);
        }
        long elapsed = System.nanoTime() - start;
        sink = acc;
        if (report) {
            System.out.printf("history sample:    %,10.3f ms/pass  (%.1f ns/item)%n",
                    elapsed / 1e6 / passes, elapsed / (double) passes / keys.length);
        }
        return elapsed / (double) passes / keys.length;
    }

    /** Server-thread getTrend lookups while the simulator thread trades the same items. Returns lookups/s. */
    private static double trendLookupUnderLoad(String[] keys, long durationMs, boolean report) throws Exception {
        VMarketEngine.reset(null);
        AtomicBoolean stop = new AtomicBoolean(false);
        String[] hot = new String[Math.min(64, keys.length)];
        System.arraycopy(keys, 0, hot, 0, hot.length);
        Thread sim = new Thread(() -> {
            Random rng = new Random(7L);
            while (!stop.get()) {
                // Real tick cadence: 800 visits / 150 ms ≈ 5.3 visits per ms.
                long t0 = System.nanoTime();
                VMarketSimulator.simulateBurstForTest(keys, 1, Instant.now().getEpochSecond(), 1L, rng, null);
                long spentMs = (System.nanoTime() - t0) / 1_000_000L;
                long targetMs = Math.max(1L, keys.length * 150L / 800L);
                if (spentMs < targetMs) {
                    try {
                        Thread.sleep(targetMs - spentMs);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "bench-sim");
        sim.start();
        long lookups = 0;
        double acc = 0.0;
        long end = System.nanoTime() + durationMs * 1_000_000L;
        while (System.nanoTime() < end) {
            for (String key : hot) acc += VMarketEngine.getTrend(key).multiplier();
            lookups += hot.length;
        }
        stop.set(true);
        sim.join();
        sink = acc;
        if (report) {
            System.out.printf("getTrend (sim on): %,10.0f lookups/s%n", lookups / (durationMs / 1000.0));
        }
        return lookups / (durationMs / 1000.0);
    }
}
