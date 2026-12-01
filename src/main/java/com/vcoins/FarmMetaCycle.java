package com.vcoins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/** Stateless wall-clock simulation: identical on clients, servers and after a restart. */
public final class FarmMetaCycle {
    public static final long CYCLE_SECONDS = 10L * 86_400L;
    public static final double MIN_MULTIPLIER = 0.05;
    /** Tight upside ceiling (+65%) for abundant natural terrain, plants, crops, and common junk. */
    public static final double ABUNDANT_MAX_MULTIPLIER = 1.65;
    /** Classic +300% ceiling retained for craftable and standard commodities. */
    public static final double STANDARD_MAX_MULTIPLIER = 4.0;
    /** Ten-day FarmMeta scarcity target (+1,300%) for scarce uncraftable items. */
    public static final double SCARCE_META_SURGE_MULTIPLIER = 14.0;
    /** Overflow-safety ceiling (+9,900%) for uncapped scarce uncraftable items. */
    public static final double SCARCE_MAX_MULTIPLIER = 100.0;
    public static final double MAX_MULTIPLIER = SCARCE_MAX_MULTIPLIER;

    public static double maxMultiplierFor(VCoinsPricing.MarketTier tier) {
        return switch (tier) {
            case ABUNDANT_NATURAL -> ABUNDANT_MAX_MULTIPLIER;
            case STANDARD -> STANDARD_MAX_MULTIPLIER;
            case UNCRAFTABLE_SCARCE -> SCARCE_MAX_MULTIPLIER;
        };
    }

    // Tokens match complete underscore-delimited words/sequences, never namespace or enchantments.
    private record Family(String name, String[] primary, String[] related) {}
    private static Family family(String name, String primary, String related) {
        return new Family(name, padTokens(primary), padTokens(related));
    }

    private static String[] padTokens(String csv) {
        String[] parts = csv.split(",");
        for (int i = 0; i < parts.length; i++) {
            parts[i] = "_" + parts[i] + "_";
        }
        return parts;
    }

    private static final List<Family> FAMILIES = List.of(
            family("iron", "iron", "anvil,chain,hopper,bucket,shears"),
            family("gold", "gold,golden", "powered_rail,clock"),
            family("copper", "copper", "lightning_rod,spyglass"),
            family("coal", "coal,charcoal", "torch,campfire"),
            family("redstone", "redstone", "repeater,comparator,piston,observer,dispenser,dropper"),
            family("lapis", "lapis", "enchanting_table,enchanted_book"),
            family("diamond", "diamond", "enchanting_table,jukebox"),
            family("netherite", "netherite,ancient_debris", "smithing_table"),
            family("emerald", "emerald", "bell"),
            family("timber", "log,wood,stem,hyphae,planks,oak,spruce,birch,jungle,acacia,mangrove,cherry,pale_oak,bamboo,crimson,warped", "stick,chest,barrel,crafting_table"),
            family("stone", "stone,cobblestone,deepslate", "furnace,stonecutter"),
            family("sand", "sand,sandstone", "glass,glass_pane"),
            family("clay", "clay,clay_ball,brick,bricks,terracotta", "flower_pot"),
            family("wool", "wool", "carpet,bed,banner"),
            family("crops", "wheat,carrot,potato,beetroot", "bread,hay_block,cookie,cake"),
            family("meat", "beef,porkchop,chicken,mutton,rabbit", "leather,feather,rabbit_hide"),
            family("sugar", "sugar,sugar_cane", "paper,book,cake"),
            family("slime", "slime,slime_ball,slime_block", "sticky_piston,magma_cream"),
            family("explosives", "gunpowder,tnt", "firework_rocket,firework_star"),
            family("brewing", "nether_wart,blaze_rod,blaze_powder", "potion,splash_potion,lingering_potion,tipped_arrow,brewing_stand"),
            family("ocean", "prismarine,sea_lantern", "sponge,heart_of_the_sea,conduit"),
            family("quartz", "quartz", "daylight_detector,comparator"),
            family("end", "ender_pearl,chorus,shulker", "end_stone,purpur,elytra,ender_eye"),
            family("wither", "wither_skeleton_skull,nether_star", "beacon,soul_sand,soul_soil")
    );

    public record Meta(String family, boolean surge) {}
    private record Schedule(long cycle, List<Integer> families, ConcurrentHashMap<String, Double> influenceCache) {}
    private static volatile Schedule cachedSchedule;

    private FarmMetaCycle() {}

    private static Schedule schedule(long epochSecond) {
        long cycle = Math.floorDiv(epochSecond, CYCLE_SECONDS);
        Schedule cached = cachedSchedule;
        if (cached != null && cached.cycle() == cycle) return cached;
        List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < FAMILIES.size(); i++) indices.add(i);
        Collections.shuffle(indices, new Random(cycle * 0x9E3779B97F4A7C15L ^ 0x56454C4F524941L));
        Schedule result = new Schedule(cycle, List.copyOf(indices.subList(0, 3)), new ConcurrentHashMap<>());
        cachedSchedule = result;
        return result;
    }

    /** Two demand metas and one supply crash per ten real days. */
    public static List<Meta> activeMetas(long epochSecond) {
        Schedule schedule = schedule(epochSecond);
        List<Meta> result = new ArrayList<>();
        for (int i = 0; i < schedule.families().size(); i++) {
            result.add(new Meta(FAMILIES.get(schedule.families().get(i)).name(), i != 2));
        }
        return List.copyOf(result);
    }

    private static boolean matches(String paddedPath, String[] paddedTokens) {
        for (String token : paddedTokens) if (paddedPath.contains(token)) return true;
        return false;
    }

    /** Strongest matching relationship wins, so overlapping families never exceed the limits. */
    static double influence(String key, long epochSecond) {
        int sep = key.indexOf('|');
        String id = sep < 0 ? key : key.substring(0, sep);
        Schedule schedule = schedule(epochSecond);
        Double cached = schedule.influenceCache().get(id);
        if (cached != null) return cached;
        int colon = id.indexOf(':');
        String path = colon < 0 ? id : id.substring(colon + 1);
        String padded = "_" + path + "_";
        double strongest = 0;
        for (int i = 0; i < schedule.families().size(); i++) {
            Family family = FAMILIES.get(schedule.families().get(i));
            double weight = matches(padded, family.primary()) ? 1.0
                    : matches(padded, family.related()) ? 0.60 : 0.0;
            if (weight > Math.abs(strongest)) strongest = i == 2 ? -weight : weight;
        }
        schedule.influenceCache().putIfAbsent(id, strongest);
        return strongest;
    }

    public static double apply(String key, long epochSecond, double baseline) {
        return apply(key, epochSecond, baseline, VCoinsPricing.getMarketTier(key));
    }

    public static double apply(String key, long epochSecond, double baseline, VCoinsPricing.MarketTier tier) {
        double tierMax = maxMultiplierFor(tier);
        double surgeCeiling = switch (tier) {
            case ABUNDANT_NATURAL -> 1.60;
            case STANDARD -> STANDARD_MAX_MULTIPLIER;
            case UNCRAFTABLE_SCARCE -> SCARCE_META_SURGE_MULTIPLIER;
        };
        long hash = Integer.toUnsignedLong(key.hashCode());
        // Short waves keep every quoted item moving, even on the old multi-day plateaus.
        long period = 113L + hash % 307L;
        double phase = Math.floorMod(epochSecond + hash, period) / (double) period * Math.PI * 2;
        double pulse = (1 + Math.sin(phase)) / 2;
        double bounded = Math.clamp(baseline, MIN_MULTIPLIER, tierMax);
        double ordinary = Math.clamp(bounded * (0.96 + 0.02 * pulse) + 0.02 * pulse,
                MIN_MULTIPLIER, tierMax);
        double influence = influence(key, epochSecond);
        if (influence == 0.0) return ordinary; // most items: no family meta this cycle
        double progress = Math.floorMod(epochSecond, CYCLE_SECONDS) / (double) CYCLE_SECONDS;
        // Zero slope at both boundaries avoids price jumps when the selected families change.
        double sine = Math.sin(Math.PI * progress);
        double envelope = sine * sine;
        double strength = Math.abs(influence) * envelope;
        double target;
        if (influence < 0) {
            target = MIN_MULTIPLIER + 0.01 * pulse;
        } else if (tier == VCoinsPricing.MarketTier.UNCRAFTABLE_SCARCE && ordinary > surgeCeiling) {
            // Already experiencing an extreme scarcity wave: amplify instead of pulling down.
            target = Math.min(tierMax, ordinary * 1.40 - 0.15 * pulse);
        } else {
            double wobble = switch (tier) {
                case ABUNDANT_NATURAL -> 0.03;
                case STANDARD -> 0.08;
                case UNCRAFTABLE_SCARCE -> 0.25;
            };
            target = surgeCeiling - wobble * pulse;
        }
        return Math.clamp(ordinary + (target - ordinary) * strength, MIN_MULTIPLIER, tierMax);
    }
}
