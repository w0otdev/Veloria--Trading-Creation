package com.vcoins;

import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/** Deterministic real-time waves shared by the server and clients. */
public final class MarketCycle {
    private static final long DAY_SECONDS = 86400L;
    public static final double CRASH_PROBABILITY = 0.005; // 0.5% of wave troughs
    /** 6% of waves for scarce uncraftable items trigger an extreme scarcity squeeze (+1,000% to +4,400%). */
    public static final double SCARCITY_SPIKE_PROBABILITY = 0.06;
    public static final double ABUNDANT_WAVE_MAX = 1.45;
    public static final double SCARCE_SPIKE_MIN = 11.0;
    public static final double SCARCE_SPIKE_MAX = 45.0;

    /**
     * Wave shape (trough → peak → next trough) only changes every 6–10 days per item, but quotes
     * are read thousands of times per second. Caching it removes three {@link Random} seedings and
     * three {@code pow} calls from every quote; the output is bit-for-bit identical.
     */
    private record Wave(long index, boolean rare, VCoinsPricing.MarketTier tier,
                        double trough, double peak, double nextTrough) {}
    private static final int WAVE_CACHE_LIMIT = 16_384;
    private static final ConcurrentHashMap<String, Wave> WAVES = new ConcurrentHashMap<>();

    private MarketCycle() {}

    public static double multiplier(String itemId, boolean rare, long epochSecond) {
        return multiplier(itemId, rare, VCoinsPricing.MarketTier.STANDARD, epochSecond);
    }

    public static double multiplier(String itemId, boolean rare, VCoinsPricing.MarketTier tier, long epochSecond) {
        String waveKey = canonicalWaveKey(itemId);
        long hash = Integer.toUnsignedLong(waveKey.hashCode());
        long duration = (6 + hash % 5) * DAY_SECONDS; // 6–10 days per wave
        long shifted = epochSecond + hash % duration;
        long wave = Math.floorDiv(shifted, duration);
        double phase = Math.floorMod(shifted, duration) / (double) duration;
        Wave shape = wave(waveKey, hash, wave, rare, tier);
        if (phase < 0.35) return interpolate(shape.trough(), shape.peak(), phase / 0.35);
        if (phase < 0.50) return shape.peak();
        if (phase < 0.90) return interpolate(shape.peak(), shape.nextTrough(), (phase - 0.50) / 0.40);
        return shape.nextTrough();
    }

    /** Reversible compressed/uncompressed commodity forms share one wave so 9x9 crafting cannot arbitrage waves. */
    static String canonicalWaveKey(String itemId) {
        if (itemId == null) return "";
        int sep = itemId.indexOf('|');
        String base = sep < 0 ? itemId : itemId.substring(0, sep);
        String mapped = switch (base) {
            case "minecraft:coal_block" -> "minecraft:coal";
            case "minecraft:iron_block", "minecraft:iron_nugget",
                 "minecraft:iron_sword", "minecraft:iron_pickaxe", "minecraft:iron_axe",
                 "minecraft:iron_shovel", "minecraft:iron_hoe", "minecraft:iron_spear",
                 "minecraft:iron_helmet", "minecraft:iron_chestplate", "minecraft:iron_leggings", "minecraft:iron_boots" -> "minecraft:iron_ingot";
            case "minecraft:raw_iron_block" -> "minecraft:raw_iron";
            case "minecraft:copper_block", "minecraft:copper_nugget",
                 "minecraft:copper_sword", "minecraft:copper_pickaxe", "minecraft:copper_axe",
                 "minecraft:copper_shovel", "minecraft:copper_hoe", "minecraft:copper_spear",
                 "minecraft:copper_helmet", "minecraft:copper_chestplate", "minecraft:copper_leggings", "minecraft:copper_boots" -> "minecraft:copper_ingot";
            case "minecraft:raw_copper_block" -> "minecraft:raw_copper";
            case "minecraft:gold_block", "minecraft:gold_nugget",
                 "minecraft:golden_sword", "minecraft:golden_pickaxe", "minecraft:golden_axe",
                 "minecraft:golden_shovel", "minecraft:golden_hoe", "minecraft:golden_spear",
                 "minecraft:golden_helmet", "minecraft:golden_chestplate", "minecraft:golden_leggings", "minecraft:golden_boots" -> "minecraft:gold_ingot";
            case "minecraft:raw_gold_block" -> "minecraft:raw_gold";
            case "minecraft:redstone_block" -> "minecraft:redstone";
            case "minecraft:lapis_block" -> "minecraft:lapis_lazuli";
            case "minecraft:emerald_block" -> "minecraft:emerald";
            case "minecraft:diamond_block",
                 "minecraft:diamond_sword", "minecraft:diamond_pickaxe", "minecraft:diamond_axe",
                 "minecraft:diamond_shovel", "minecraft:diamond_hoe", "minecraft:diamond_spear",
                 "minecraft:diamond_helmet", "minecraft:diamond_chestplate", "minecraft:diamond_leggings", "minecraft:diamond_boots" -> "minecraft:diamond";
            case "minecraft:netherite_block",
                 "minecraft:netherite_sword", "minecraft:netherite_pickaxe", "minecraft:netherite_axe",
                 "minecraft:netherite_shovel", "minecraft:netherite_hoe", "minecraft:netherite_spear",
                 "minecraft:netherite_helmet", "minecraft:netherite_chestplate", "minecraft:netherite_leggings", "minecraft:netherite_boots" -> "minecraft:netherite_ingot";
            case "minecraft:slime_block" -> "minecraft:slime_ball";
            case "minecraft:hay_block" -> "minecraft:wheat";
            case "minecraft:dried_kelp_block" -> "minecraft:dried_kelp";
            case "minecraft:resin_block" -> "minecraft:resin_clump";
            case "minecraft:bone_block" -> "minecraft:bone_meal";
            default -> base;
        };
        return sep < 0 ? mapped : mapped + itemId.substring(sep);
    }

    private static Wave wave(String itemId, long hash, long wave, boolean rare, VCoinsPricing.MarketTier tier) {
        Wave cached = WAVES.get(itemId);
        if (cached != null && cached.index() == wave && cached.rare() == rare && cached.tier() == tier) return cached;
        Random random = random(hash, wave, 73L);
        double peak = switch (tier) {
            case ABUNDANT_NATURAL -> 1.0 + (ABUNDANT_WAVE_MAX - 1.0) * (0.05 + 0.95 * Math.pow(random.nextDouble(), 2));
            case STANDARD -> 1.0 + (rare ? 2.0 : 3.0) * (0.05 + 0.95 * Math.pow(random.nextDouble(), 2));
            case UNCRAFTABLE_SCARCE -> {
                Random scarcityRng = random(hash, wave, 137L);
                if (scarcityRng.nextDouble() < SCARCITY_SPIKE_PROBABILITY) {
                    yield SCARCE_SPIKE_MIN + (SCARCE_SPIKE_MAX - SCARCE_SPIKE_MIN) * Math.pow(random.nextDouble(), 2.0);
                }
                yield 1.0 + (rare ? 2.5 : 3.5) * (0.05 + 0.95 * Math.pow(random.nextDouble(), 2));
            }
        };
        Wave computed = new Wave(wave, rare, tier, trough(hash, wave, rare), peak, trough(hash, wave + 1, rare));
        // Enchanted variant keys are open-ended; a full reset keeps the cache bounded.
        if (WAVES.size() >= WAVE_CACHE_LIMIT) WAVES.clear();
        WAVES.put(itemId, computed);
        return computed;
    }

    private static double trough(long hash, long wave, boolean rare) {
        Random random = random(hash, wave, 19L);
        double downside = rare ? 0.20 : 0.75;
        if (random.nextDouble() < CRASH_PROBABILITY) return rare ? 0.80 : 0.25;
        // Most declines are mild; ordinary waves never approach the hard floor.
        return 1.0 - downside * (0.04 + 0.56 * Math.pow(random.nextDouble(), 3));
    }

    private static Random random(long hash, long wave, long salt) {
        return new Random(hash * 1013904223L ^ wave * 3123456789L ^ salt);
    }

    private static double interpolate(double start, double end, double progress) {
        double smooth = progress * progress * (3.0 - 2.0 * progress);
        return start + (end - start) * smooth;
    }

    public static double withPressure(double baseline, double volume, boolean rare) {
        double minimum = rare ? 0.80 : 0.25;
        double maximum = rare ? 3.0 : 4.0;
        // Oversupply consumes at most 80% of remaining headroom, so ordinary
        // trading cannot pin every item to its floor. Buying never boosts sell payouts.
        double adjustment = volume < 0
                ? (baseline - minimum) * Math.max(-0.80, volume)
                : volume;
        return Math.max(minimum, Math.min(maximum, baseline + adjustment));
    }
}
