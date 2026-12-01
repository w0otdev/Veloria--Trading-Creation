package com.vcoins;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

public final class MarketEngineOptimizationTest {
    private static int checks;

    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = VanillaRegistries.createWorldLookup();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach(pending -> pending.apply());
        VCoinsPricing.ensureInitialized();

        testServerTrendCacheAndInvalidation();
        testClientTrendCacheIsolation();
        testAsyncCompactSaveAndLoad();
        testHighVolatilityBulkSimulation();

        System.out.println("Market engine optimization checks passed: " + checks);
    }

    private static void testServerTrendCacheAndInvalidation() throws Exception {
        VMarketEngine.reset(null);
        ItemStack diamond = new ItemStack(Items.DIAMOND);
        String diamondKey = VCoinsPricing.getMarketKey(diamond);

        var failure = new AtomicReference<Throwable>();
        Thread serverThread = new Thread(() -> {
            try {
                VMarketEngine.MarketTrend first;
                VMarketEngine.MarketTrend second;
                VMarketEngine.MarketTrend keyFirst;
                VMarketEngine.MarketTrend keySecond;
                VMarketEngine.MarketTrend sellFirst;
                VMarketEngine.MarketTrend sellSecond;
                while (true) {
                    long t0 = VMarketEngine.getEffectiveEpochSecond();
                    first = VMarketEngine.getTrend(diamond);
                    second = VMarketEngine.getTrend(diamond);
                    keyFirst = VMarketEngine.getTrend(diamondKey);
                    keySecond = VMarketEngine.getTrend(diamondKey);
                    sellFirst = VMarketEngine.getSellTrend(diamond);
                    sellSecond = VMarketEngine.getSellTrend(diamond);
                    if (t0 == VMarketEngine.getEffectiveEpochSecond()) {
                        break;
                    }
                }
                require(first == second, "Repeated getTrend(ItemStack) in same second hits server cache");
                require(keyFirst == keySecond, "Repeated getTrend(String) in same second hits server cache");
                require(sellFirst == sellSecond, "Repeated getSellTrend(ItemStack) in same second hits server cache");
                require(first.getArrowComponent() != null, "Arrow component cached on trend");

                VMarketEngine.recordBuy(diamondKey, 5_000);
                VMarketEngine.MarketTrend afterBuy = VMarketEngine.getTrend(diamond);
                require(afterBuy != second && afterBuy.multiplier() > second.multiplier(),
                        "recordBuy immediately invalidates server trend cache");

                VMarketEngine.recordSell(diamondKey, 10_000);
                VMarketEngine.MarketTrend afterSell = VMarketEngine.getTrend(diamond);
                require(afterSell != afterBuy && afterSell.multiplier() < afterBuy.multiplier(),
                        "recordSell immediately invalidates server trend cache");
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "test-server-trend-cache");
        serverThread.start();
        serverThread.join();
        if (failure.get() != null) {
            throw new AssertionError("Server trend cache verification failed", failure.get());
        }
    }

    private static void testClientTrendCacheIsolation() throws Exception {
        VMarketEngine.reset(null);
        ItemStack diamond = new ItemStack(Items.DIAMOND);
        String diamondKey = VCoinsPricing.getMarketKey(diamond);

        // Seed server state with strong demand so server vs client values differ clearly.
        VMarketEngine.recordBuy(diamondKey, 15_000);

        VMarketEngine.registerClientThread();
        try {
            long syncEpoch = VMarketEngine.getEffectiveEpochSecond();
            VMarketEngine.applyClientSync(syncEpoch, Map.of(diamondKey, -10_000));

            VMarketEngine.MarketTrend c1;
            VMarketEngine.MarketTrend c2;
            while (true) {
                long t0 = VMarketEngine.getEffectiveEpochSecond();
                c1 = VMarketEngine.getTrend(diamond);
                c2 = VMarketEngine.getTrend(diamond);
                if (t0 == VMarketEngine.getEffectiveEpochSecond()) {
                    break;
                }
            }
            require(c1 == c2, "Client getTrend(ItemStack) hits client cache within same second");

            // Server thread must still see server cache (+15_000) rather than client cache (-10_000).
            var serverTrendRef = new AtomicReference<VMarketEngine.MarketTrend>();
            Thread serverThread = new Thread(() -> serverTrendRef.set(VMarketEngine.getTrend(diamond)), "test-server-iso");
            serverThread.start();
            serverThread.join();
            require(serverTrendRef.get() != null && serverTrendRef.get().multiplier() > c1.multiplier(),
                    "Server trend cache stays isolated from client cache");

            VMarketEngine.applyClientSync(VMarketEngine.getEffectiveEpochSecond(), Map.of(diamondKey, 10_000));
            VMarketEngine.MarketTrend c3 = VMarketEngine.getTrend(diamond);
            require(c3 != c1 && c3.multiplier() > c1.multiplier(),
                    "applyClientSync immediately invalidates client trend cache");

            VMarketEngine.clearClientSync();
            VMarketEngine.MarketTrend cleared = VMarketEngine.getTrend(diamond);
            require(cleared != c3 && cleared.multiplier() < c3.multiplier(),
                    "clearClientSync immediately invalidates client trend cache");
        } finally {
            VMarketEngine.clearClientSync();
            VMarketEngine.reset(null);
        }
    }

    private static void testAsyncCompactSaveAndLoad() throws Exception {
        VMarketEngine.reset(null);
        String diamondKey = VCoinsPricing.getMarketKey(new ItemStack(Items.DIAMOND));
        VMarketEngine.recordBuy(diamondKey, 2_500);

        Path tempDir = Files.createTempDirectory("vcoins-market-opt-test");
        Path marketFile = tempDir.resolve("vcoins_market.json");
        Path tempFile = tempDir.resolve("vcoins_market.json.tmp");
        try {
            VMarketEngine.saveAsync(marketFile);
            VMarketEngine.awaitPendingSave();

            require(Files.exists(marketFile), "Async save created market JSON");
            require(!Files.exists(tempFile), "Atomic move left no .tmp file behind");

            String json = Files.readString(marketFile, StandardCharsets.UTF_8);
            require(!json.contains("\n") && !json.contains("\r"),
                    "Market JSON is compact without pretty-printing");
            require(json.contains(diamondKey), "Market JSON persisted tracked item");

            VMarketEngine.reset(null);
            require(VMarketEngine.getTrackedCount() == 0, "Reset cleared server state");

            VMarketEngine.loadFromPath(marketFile);
            require(VMarketEngine.getTrackedCount() == 1, "loadFromPath restored persisted item state");
        } finally {
            VMarketEngine.reset(null);
            Files.deleteIfExists(marketFile);
            Files.deleteIfExists(tempFile);
            Files.deleteIfExists(tempDir);
        }
    }

    private static void testHighVolatilityBulkSimulation() throws Exception {
        VMarketEngine.reset(null);
        String[] basket = {
                "minecraft:cobblestone", "minecraft:iron_ingot", "minecraft:gold_ingot",
                "minecraft:redstone", "minecraft:diamond", "minecraft:emerald",
                "minecraft:obsidian", "minecraft:gunpowder", "minecraft:netherite_ingot",
                "minecraft:totem_of_undying", "minecraft:elytra", "minecraft:beacon",
                "minecraft:wheat", "minecraft:oak_log", "minecraft:sand",
                "minecraft:coal", "minecraft:lapis_lazuli", "minecraft:quartz",
                "minecraft:slime_ball", "minecraft:ender_pearl"
        };
        double[] minVolMod = new double[basket.length];
        double[] maxVolMod = new double[basket.length];
        for (int i = 0; i < basket.length; i++) {
            minVolMod[i] = Double.POSITIVE_INFINITY;
            maxVolMod[i] = Double.NEGATIVE_INFINITY;
        }

        var failure = new AtomicReference<Throwable>();
        Thread serverThread = new Thread(() -> {
            long startEpoch = Instant.now().getEpochSecond();
            try {
                VMarketSimulator.simulateBurstForTest(basket, 100, startEpoch, 3L, new Random(20261129L), epoch -> {
                    for (int i = 0; i < basket.length; i++) {
                        String key = basket[i];
                        long base = VCoinsPricing.getBasePrice(key);
                        double volMod = VMarketEngine.getVolumeModifier(key, base, epoch);
                        double mult = VMarketEngine.multiplierAt(key, epoch, false);
                        double keyMax = VMarketEngine.maxMultiplierFor(key);
                        require(Double.isFinite(mult)
                                        && mult >= VMarketEngine.MIN_MULTIPLIER
                                        && mult <= keyMax,
                                "Multiplier stays finite and within tier bounds for " + key + ": " + mult + " (max " + keyMax + ")");
                        if (volMod < minVolMod[i]) minVolMod[i] = volMod;
                        if (volMod > maxVolMod[i]) maxVolMod[i] = volMod;
                    }
                });

                int surgeItems = 0;
                int crashItems = 0;
                int whipsawItems = 0;
                for (int i = 0; i < basket.length; i++) {
                    if (maxVolMod[i] >= 0.55) surgeItems++;
                    if (minVolMod[i] <= -0.45) crashItems++;
                    if (maxVolMod[i] - minVolMod[i] >= 0.85) whipsawItems++;
                }
                require(surgeItems >= 5, "Expected multiple items to surge >= +0.55, got " + surgeItems);
                require(crashItems >= 5, "Expected multiple items to crash <= -0.45, got " + crashItems);
                require(whipsawItems >= 5, "Expected multiple items to whipsaw >= 0.85, got " + whipsawItems);
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                VMarketEngine.reset(null);
            }
        }, "test-server-volatility");
        serverThread.start();
        serverThread.join();
        if (failure.get() != null) {
            throw new AssertionError("High volatility bulk simulation failed", failure.get());
        }
    }
}
