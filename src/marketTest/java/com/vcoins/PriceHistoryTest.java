package com.vcoins;

import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.Bootstrap;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Price history ring buffers, wire format, 120k-player crowd model, and their performance budget. */
public final class PriceHistoryTest {
    private static int checks;

    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = VanillaRegistries.createWorldLookup();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach(pending -> pending.apply());
        VCoinsPricing.ensureInitialized();

        testQuantization();
        testRingBuffersAndCandles();
        testDynamicKeyBackfill();
        testPayloadRoundTrip();
        testCrowdModel();
        benchmark();

        VMarketHistory.reset();
        VMarketEngine.reset(null);
        System.out.println("Price history checks passed: " + checks);
    }

    private static void testQuantization() {
        double prevQ = 0;
        for (double m = VMarketEngine.MIN_MULTIPLIER; m <= VMarketEngine.MAX_MULTIPLIER; m *= 1.0317) {
            char q = VMarketHistory.quantize(m);
            require(q >= prevQ, "Log quantization must stay monotonic at " + m);
            prevQ = q;
            double back = VMarketHistory.dequantize(q);
            double relErr = Math.abs(back - m) / m;
            require(relErr <= VMarketHistory.MAX_RELATIVE_ERROR + 1e-9,
                    "Quantization relative error too large at " + m + ": " + relErr);
        }
        require(VMarketHistory.quantize(Double.NaN) == 1, "NaN quantizes to the floor");
        require(VMarketHistory.quantize(500.0) == 65_535, "Overflow clamps to the ceiling");
    }

    private static void testRingBuffersAndCandles() {
        VMarketEngine.reset(null);
        VMarketHistory.reset();
        String[] keys = {"minecraft:diamond", "minecraft:iron_ingot", "minecraft:cobblestone"};
        VMarketHistory.registerCatalogue(keys);
        require(VMarketHistory.snapshot("minecraft:diamond") == null, "No snapshot before the first sample");

        long start = Math.floorDiv(Instant.now().getEpochSecond(), 30L) * 30L;
        for (int s = 0; s < 300; s++) {
            if (s % 7 == 0) VMarketEngine.recordBuy("minecraft:diamond", 400);
            if (s % 11 == 0) VMarketEngine.recordSell("minecraft:diamond", 900);
            VMarketHistory.sample(start + s);
        }
        PriceHistoryPayload p = VMarketHistory.snapshot("minecraft:diamond");
        require(p != null, "Snapshot available after sampling");
        require(p.live().length == VMarketHistory.LIVE_CAPACITY, "Live tier holds exactly its capacity, got " + p.live().length);
        require(p.liveLatestEpoch() == start + 299, "Latest epoch tracked");
        char expectedLast = VMarketHistory.quantize(VMarketEngine.multiplierAt("minecraft:diamond", start + 299, false));
        require(p.live()[p.live().length - 1] == expectedLast, "Newest live point is the latest quote");
        require(p.close().length == 10, "Nine closed 30s candles plus the open one, got " + p.close().length);
        for (int i = 0; i < p.close().length; i++) {
            require(p.low()[i] <= p.close()[i] && p.close()[i] <= p.high()[i], "Candle low <= close <= high at " + i);
        }
        boolean moved = false;
        for (int i = 1; i < p.live().length; i++) moved |= p.live()[i] != p.live()[0];
        require(moved, "Live tier records price movement");

        // A 10 s stall is forward-filled so the time axis stays uniform.
        VMarketHistory.sample(start + 310);
        PriceHistoryPayload afterGap = VMarketHistory.snapshot("minecraft:diamond");
        require(afterGap.liveLatestEpoch() == start + 310, "Gap sample advances latest epoch");
        char fill = afterGap.live()[afterGap.live().length - 1];
        for (int i = 1; i <= 10; i++) {
            require(afterGap.live()[afterGap.live().length - i] == fill, "Gap slot " + i + " forward-filled");
        }
        VMarketHistory.sample(start + 310);
        require(VMarketHistory.snapshot("minecraft:diamond").live()[VMarketHistory.LIVE_CAPACITY - 1] == fill,
                "Duplicate epochs are ignored");
        require(VMarketHistory.snapshot("minecraft:not_a_real_item") == null, "Unpriced keys are rejected");
        require(VMarketHistory.snapshot("x".repeat(VMarketHistory.MAX_KEY_LENGTH + 1)) == null, "Oversized keys are rejected");
    }

    private static void testDynamicKeyBackfill() {
        String dynamicKey = "minecraft:diamond_sword|minecraft:sharpness";
        int before = VMarketHistory.seriesCount();
        PriceHistoryPayload p = VMarketHistory.snapshot(dynamicKey);
        require(p != null, "Enchanted variants get an on-demand series");
        require(VMarketHistory.seriesCount() == before + 1, "Dynamic series registered once");
        require(p.live().length == VMarketHistory.LIVE_CAPACITY, "Dynamic series is backfilled for the live tier");
        require(p.close().length >= 2, "Dynamic series is backfilled for the long tier");
        VMarketHistory.snapshot(dynamicKey);
        require(VMarketHistory.seriesCount() == before + 1, "Repeated requests reuse the dynamic series");
        require(VMarketHistory.snapshot("minecraft:diamond_sword|minecraft:not_a_real_enchant") == null,
                "Unknown enchantment dynamic keys are rejected");
        require(VMarketHistory.snapshot("minecraft:diamond_sword|minecraft:unbreaking,minecraft:mending") == null,
                "Unsorted enchantment dynamic keys are rejected");
        require(VMarketHistory.snapshot("minecraft:diamond_sword|") == null,
                "Empty dynamic suffix keys are rejected");
        require(VMarketHistory.seriesCount() == before + 1, "Invalid dynamic keys never allocate ring buffers");
    }

    private static void testPayloadRoundTrip() {
        PriceHistoryPayload p = VMarketHistory.snapshot("minecraft:diamond");
        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        PriceHistoryPayload.CODEC.encode(buf, p);
        int bytes = buf.readableBytes();
        PriceHistoryPayload decoded = PriceHistoryPayload.CODEC.decode(buf);
        require(buf.readableBytes() == 0, "Codec consumes the whole payload");
        require(decoded.key().equals(p.key()), "Key round-trips");
        require(java.util.Arrays.equals(decoded.live(), p.live()), "Live series round-trips");
        require(java.util.Arrays.equals(decoded.close(), p.close()), "Close series round-trips");
        require(java.util.Arrays.equals(decoded.low(), p.low()), "Low series round-trips");
        require(java.util.Arrays.equals(decoded.high(), p.high()), "High series round-trips");
        int raw = (p.live().length + p.close().length * 3) * 2;
        System.out.printf("[PriceHistoryTest] payload: %d bytes on the wire (%d raw)%n", bytes, raw);
        require(bytes < 2_048, "Full history payload stays under 2 KB, was " + bytes);
    }

    private static void testCrowdModel() {
        Random rng = new Random(42L);
        double sum = 0.0;
        for (int i = 0; i < 20_000; i++) sum += VMarketSimulator.samplePoisson(rng, 3.7);
        require(Math.abs(sum / 20_000 - 3.7) < 0.08, "Poisson mean matches lambda (small)");
        sum = 0.0;
        for (int i = 0; i < 20_000; i++) sum += VMarketSimulator.samplePoisson(rng, 450.0);
        require(Math.abs(sum / 20_000 - 450.0) < 2.0, "Poisson mean matches lambda (large)");
        sum = 0.0;
        for (int i = 0; i < 20_000; i++) sum += VMarketSimulator.sampleBinomial(rng, 200, 0.7);
        require(Math.abs(sum / 20_000 - 140.0) < 1.0, "Binomial mean matches n*p");
        sum = 0.0;
        for (int i = 0; i < 20_000; i++) sum += VMarketSimulator.sampleLotUnits(rng, 5, 100.0);
        require(Math.abs(sum / 20_000 - 500.0) < 10.0, "Lot units mean matches orders*meanLot");

        // Whole catalogue, 60 simulated seconds: order flow must match 120k players × 1 order / 6 s.
        VMarketEngine.reset(null);
        String[] catalogue = catalogue();
        long ordersBefore = VMarketSimulator.totalCrowdOrders();
        long t0 = System.nanoTime();
        VMarketSimulator.simulateBurstForTest(catalogue, 60, Instant.now().getEpochSecond(), 1L, new Random(7L), null);
        double ms = (System.nanoTime() - t0) / 1e6;
        long orders = VMarketSimulator.totalCrowdOrders() - ordersBefore;
        double perSecond = orders / 60.0;
        double expected = VMarketSimulator.PHANTOM_PLAYER_COUNT * VMarketSimulator.ORDERS_PER_PLAYER_PER_SECOND;
        System.out.printf("[PriceHistoryTest] crowd: %,d players -> %,.0f orders/s (expected %,.0f) over %d items; "
                        + "%.3f ms per full-catalogue pass%n",
                VMarketSimulator.PHANTOM_PLAYER_COUNT, perSecond, expected, catalogue.length, ms / 60.0);
        require(Math.abs(perSecond / expected - 1.0) < 0.03, "Crowd order rate matches player count");
        int moved = 0;
        long now = Instant.now().getEpochSecond() + 59;
        for (String key : catalogue) {
            if (Math.abs(VMarketEngine.getVolumeModifier(key, VCoinsPricing.getBasePrice(key), now)) > 0.05) moved++;
        }
        require(moved > catalogue.length * 0.8, "Crowd trades move (nearly) every item, moved " + moved + "/" + catalogue.length);
        VMarketEngine.reset(null);
    }

    private static void benchmark() {
        VMarketHistory.reset();
        String[] catalogue = catalogue();
        VMarketHistory.registerCatalogue(catalogue);
        long epoch = Instant.now().getEpochSecond();
        for (int i = 0; i < 50; i++) VMarketHistory.sample(epoch + i); // JIT warm-up
        int passes = 300;
        long t0 = System.nanoTime();
        for (int i = 0; i < passes; i++) VMarketHistory.sample(epoch + 50 + i);
        double perPassMs = (System.nanoTime() - t0) / 1e6 / passes;
        t0 = System.nanoTime();
        int snaps = 2_000;
        for (int i = 0; i < snaps; i++) VMarketHistory.snapshot(catalogue[i % catalogue.length]);
        double perSnapshotUs = (System.nanoTime() - t0) / 1e3 / snaps;
        double memoryMb = catalogue.length * (VMarketHistory.LIVE_CAPACITY + 3.0 * VMarketHistory.LONG_CAPACITY) * 2 / 1_048_576.0;
        System.out.printf("[PriceHistoryTest] sampler: %d series, %.3f ms per 1 s pass (%.2f%% of one core), "
                        + "%.1f us per snapshot, ~%.2f MB history%n",
                catalogue.length, perPassMs, perPassMs / 10.0, perSnapshotUs, memoryMb);
        require(perPassMs < 50.0, "Sampling pass stays well under its 1 s budget, was " + perPassMs + " ms");
    }

    private static String[] catalogue() {
        List<String> keys = new ArrayList<>();
        VCoinsPricing.getAllPrices().forEach((id, price) -> {
            if (price != null && price > 0L) keys.add(id);
        });
        return keys.toArray(new String[0]);
    }
}
