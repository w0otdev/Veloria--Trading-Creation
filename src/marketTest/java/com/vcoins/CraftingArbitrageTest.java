package com.vcoins;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.ToLongFunction;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;

/**
 * Anti coin-farm audit over every vanilla data-driven recipe (crafting, cooking,
 * stonecutting, smithing, brewing, tipped arrows) plus free in-world conversions
 * (filling buckets/bottles, stripping logs, dripstone clay, bone-meal flowers, block
 * drops, wither summoning ...).
 *
 * <p>A conversion is an exploit when the coins paid for its result are much larger
 * than the coins paid for what went into it: players then farm the cheap renewable
 * input (apples + gold, wheat, clay, water ...) and convert it into millions. The
 * invariant is {@code sell(output) <= MAX_AMPLIFICATION * sell(inputs)}. Because the
 * shop pays 75% of the buy price, a cap below 4/3 also rules out "buy inputs -> craft
 * -> sell output" loops at reference prices.</p>
 *
 * <ul>
 *   <li>default: fail the build on any violation (part of {@code check})</li>
 *   <li>{@code report}: print every violation of the live catalogue</li>
 *   <li>{@code generate <file>}: relax the hand-authored catalogue to a fixpoint and
 *   write the ceilings that {@link VCoinsPricing} loads at start-up</li>
 * </ul>
 */
public final class CraftingArbitrageTest {
    /** Selling a product may pay at most this much more than selling its ingredients. */
    static final double MAX_AMPLIFICATION = 1.25;
    /** Generator trigger (buy space) and the ratio a violating product is lowered to. */
    private static final double GENERATE_TRIGGER = 1.22;
    private static final double GENERATE_TARGET = 1.20;

    private static final Map<String, List<String>> TAGS = new HashMap<>();
    private static final Map<String, ItemStack> NODES = new LinkedHashMap<>();

    /** One way of producing {@code count} x {@code output}; each input lists interchangeable nodes. */
    record Conversion(String name, String output, int count, List<List<String>> inputs) {}
    record Finding(String recipe, String output, long outputSell, long inputSell, long inputBuy, int inputCount) {
        double amplification() {
            return inputSell <= 0 ? Double.POSITIVE_INFINITY : (double) outputSell / inputSell;
        }
        boolean violation() {
            // Small absolute tolerance absorbs integer rounding on very cheap items.
            return outputSell > MAX_AMPLIFICATION * inputSell + inputCount + 2 || outputSell > inputBuy + inputCount + 2;
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = VanillaRegistries.createWorldLookup();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach(p -> p.apply());

        String mode = args.length > 0 ? args[0] : "test";
        if (mode.equals("generate")) {
            generate(Path.of(args[1]));
            return;
        }
        VCoinsPricing.ensureInitialized();
        List<Conversion> conversions = buildConversions();
        List<Finding> findings = new ArrayList<>();
        for (Conversion conversion : conversions) {
            Finding finding = evaluate(conversion);
            if (finding != null) findings.add(finding);
        }
        findings.sort(Comparator.comparingDouble(Finding::amplification).reversed());
        List<Finding> violations = findings.stream().filter(Finding::violation).toList();
        if (mode.equals("report")) {
            System.out.printf("%-64s %-44s %14s %14s %8s%n", "conversion", "output", "outSell", "inSell", "amp");
            for (Finding f : violations) {
                System.out.printf("%-64s %-44s %,14d %,14d %8.2f%n", f.recipe(), f.output(),
                        f.outputSell(), f.inputSell(), f.amplification());
            }
            System.out.println("Audited conversions: " + findings.size() + ", violations: " + violations.size());
            return;
        }
        if (findings.size() < 2_000) throw new AssertionError("Recipe data not found: " + findings.size());
        requireKnownExploitsClosed();
        requireVillagerAndEnchantingExploitsClosed(registries);
        if (!violations.isEmpty()) {
            StringBuilder message = new StringBuilder("Coin farming exploits found (product sells for more than ")
                    .append(MAX_AMPLIFICATION).append("x its inputs). Run gradlew generatePriceCaps:");
            for (Finding f : violations.subList(0, Math.min(40, violations.size()))) {
                message.append(String.format("%n  %s -> %s: %,d vs %,d (x%.2f)", f.recipe(), f.output(),
                        f.outputSell(), f.inputSell(), f.amplification()));
            }
            throw new AssertionError(message.toString());
        }
        System.out.println("Crafting arbitrage checks passed: " + findings.size() + " conversions");
    }

    /** Regression anchors for the exploits reported by players. */
    private static void requireKnownExploitsClosed() {
        long gold = VCoinsPricing.getReferenceSellPrice(new ItemStack(Items.GOLD_INGOT));
        long apple = VCoinsPricing.getReferenceSellPrice(new ItemStack(Items.APPLE));
        long goldenApple = VCoinsPricing.getReferenceSellPrice(new ItemStack(Items.GOLDEN_APPLE));
        if (goldenApple > MAX_AMPLIFICATION * (8 * gold + apple))
            throw new AssertionError("Golden apple farm still profitable: " + goldenApple);
        long bucket = VCoinsPricing.getReferencePrice(new ItemStack(Items.BUCKET));
        for (Item filled : new Item[]{Items.WATER_BUCKET, Items.LAVA_BUCKET, Items.MILK_BUCKET}) {
            if (VCoinsPricing.getReferenceSellPrice(new ItemStack(filled)) >= bucket)
                throw new AssertionError("Buy bucket -> fill -> sell loop: " + filled);
        }
        long bottle = VCoinsPricing.getReferencePrice(new ItemStack(Items.GLASS_BOTTLE));
        if (VCoinsPricing.getReferenceSellPrice(PotionContents.createItemStack(Items.POTION, Potions.WATER)) >= bottle)
            throw new AssertionError("Buy bottle -> fill water -> sell loop");
        var swiftness = VCoinsPricing.getReferencePrice(PotionContents.createItemStack(Items.POTION, Potions.SWIFTNESS));
        var strongSwiftness = VCoinsPricing.getReferencePrice(PotionContents.createItemStack(Items.POTION, Potions.STRONG_SWIFTNESS));
        var water = VCoinsPricing.getReferencePrice(PotionContents.createItemStack(Items.POTION, Potions.WATER));
        if (!(water < swiftness && swiftness < strongSwiftness))
            throw new AssertionError("Brewed potions keep their upgrade ordering");
    }

    // ---------------------------------------------------------- villagers / enchanting

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void requireVillagerAndEnchantingExploitsClosed(net.minecraft.core.HolderLookup.Provider registries) {
        // Merchant purchases are stamped and can never be cashed out or duplicated.
        ItemStack bread = VVillagerTrades.mark(new ItemStack(Items.BREAD, 6));
        require(VVillagerTrades.isVillagerTrade(bread), "Villager goods are stamped");
        require(!VCoinsPricing.isTradeable(bread) && VCoinsPricing.getSellPrice(bread) == 0
                && VCoinsPricing.getReferenceSellPrice(bread) == 0, "Villager goods cannot be sold");
        require(VDuplicatePricing.getCoinCost(bread) == 0, "Villager goods cannot be duplicated");
        VVillagerTrades.mark(bread);
        require(bread.getOrDefault(DataComponents.LORE, net.minecraft.world.item.component.ItemLore.EMPTY).lines().size() == 1,
                "Stamping is idempotent");
        ItemStack paid = VVillagerTrades.mark(new ItemStack(Items.EMERALD, 3));
        require(!VVillagerTrades.isVillagerTrade(paid) && VCoinsPricing.isTradeable(paid), "Emerald payouts stay currency");

        var enchantments = registries.lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT);
        ItemStack mendingBook = new ItemStack(Items.ENCHANTED_BOOK);
        mendingBook.enchant(enchantments.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.MENDING), 1);
        var inputs = new net.minecraft.world.SimpleContainer(new ItemStack(Items.DIAMOND_PICKAXE), VVillagerTrades.mark(mendingBook));
        ItemStack mendedPick = new ItemStack(Items.DIAMOND_PICKAXE);
        mendedPick.enchant(enchantments.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.MENDING), 1);
        var results = new net.minecraft.world.SimpleContainer(mendedPick);
        VVillagerTrades.propagate(inputs, results);
        require(!VCoinsPricing.isTradeable(results.getItem(0)), "Anvil cannot launder a villager Mending book");
        var clean = new net.minecraft.world.SimpleContainer(new ItemStack(Items.DIAMOND_PICKAXE), new ItemStack(Items.DIAMOND));
        var cleanResult = new net.minecraft.world.SimpleContainer(new ItemStack(Items.DIAMOND_PICKAXE));
        VVillagerTrades.propagate(clean, cleanResult);
        require(VCoinsPricing.isTradeable(cleanResult.getItem(0)), "Ordinary anvil results stay sellable");

        // Shop emeralds are too expensive to feed villagers; raid-farm emeralds pay little.
        long emeraldBuy = VCoinsPricing.getReferencePrice(new ItemStack(Items.EMERALD));
        long emeraldSell = VCoinsPricing.getReferenceSellPrice(new ItemStack(Items.EMERALD));
        require(emeraldBuy >= 5_000 && emeraldSell <= 40, "Emerald buy/sell: " + emeraldBuy + "/" + emeraldSell);
        require(VCoinsPricing.getReferenceSellPrice(new ItemStack(Items.EMERALD_BLOCK)) <= 9 * emeraldSell + 9,
                "Emerald blocks pay no more than nine emeralds");

        // AFK mob farms: drowned (tridents) and shulker farms must not out-earn everything else.
        require(VCoinsPricing.getReferenceSellPrice(new ItemStack(Items.TRIDENT)) <= 300_000, "Drowned trident farm");
        require(VCoinsPricing.getReferenceSellPrice(new ItemStack(Items.SHULKER_SHELL)) <= 15_000, "Shulker shell farm");

        // XP farm + enchanting table: books stay expensive to buy (preserving progression)
        // while paying only a small fraction on resale so enchanting cannot print millions.
        ItemStack eff5 = new ItemStack(Items.ENCHANTED_BOOK);
        eff5.enchant(enchantments.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.EFFICIENCY), 5);
        ItemStack prot4 = new ItemStack(Items.ENCHANTED_BOOK);
        prot4.enchant(enchantments.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.PROTECTION), 4);
        ItemStack mend = new ItemStack(Items.ENCHANTED_BOOK);
        mend.enchant(enchantments.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.MENDING), 1);
        require(VCoinsPricing.getReferencePrice(eff5) >= 2_000_000, "Efficiency V stays expensive to buy");
        require(VCoinsPricing.getReferencePrice(mend) >= 1_500_000, "Mending stays expensive to buy");
        require(VCoinsPricing.getReferencePrice(prot4) >= 1_000_000, "Protection IV stays expensive to buy");
        ItemStack woodSharp5 = new ItemStack(Items.WOODEN_SWORD);
        woodSharp5.enchant(enchantments.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.SHARPNESS), 5);
        require(VCoinsPricing.getReferenceSellPrice(woodSharp5) <= 25_000,
                "Enchanting cheap gear cannot print coins: " + VCoinsPricing.getReferenceSellPrice(woodSharp5));
        Set<String> treasure = Set.of("minecraft:mending", "minecraft:wind_burst", "minecraft:swift_sneak",
                "minecraft:soul_speed", "minecraft:frost_walker", "minecraft:binding_curse", "minecraft:vanishing_curse");
        for (var enchantment : enchantments.listElements().toList()) {
            if (treasure.contains(enchantment.getRegisteredName())) continue;
            ItemStack book = new ItemStack(Items.ENCHANTED_BOOK);
            book.enchant(enchantment, enchantment.value().getMaxLevel());
            long sell = VCoinsPricing.getReferenceSellPrice(book);
            require(sell <= 40_000, "Enchanting-table book farm: " + enchantment.getRegisteredName() + " sells " + sell);
        }
        require(VCoinsPricing.getReferenceSellPrice(mend) <= 25_000,
                "Fishing/librarian Mending book stays low on resale: " + VCoinsPricing.getReferenceSellPrice(mend));
        for (var enchantment : enchantments.listElements().toList()) {
            ItemStack book = new ItemStack(Items.ENCHANTED_BOOK);
            book.enchant(enchantment, enchantment.value().getMaxLevel());
            require(VCoinsPricing.getReferenceSellPrice(book) <= 120_000,
                    "Even the rarest max-level book (Wind Burst III) stays modest on resale: "
                            + enchantment.getRegisteredName() + " = " + VCoinsPricing.getReferenceSellPrice(book));
        }
    }

    // ------------------------------------------------------------------ generator

    private static void generate(Path output) throws IOException {
        VCoinsPricing.recipeCapsEnabled = false;
        VCoinsPricing.init();
        List<Conversion> conversions = buildConversions();
        Map<String, Long> initial = new HashMap<>();
        for (var node : NODES.entrySet()) initial.put(node.getKey(), VCoinsPricing.getReferencePrice(node.getValue()));
        Map<String, Long> values = new HashMap<>(initial);

        int passes = 0;
        boolean changed = true;
        while (changed) {
            if (++passes > 20_000) throw new AssertionError("Price relaxation does not converge");
            changed = false;
            for (Conversion conversion : conversions) {
                long current = values.getOrDefault(conversion.output(), 0L);
                if (current <= 0) continue;
                long cost = inputCost(conversion, values::get);
                if (cost < 0) continue;
                cost = Math.max(1L, cost);
                if (current > GENERATE_TRIGGER * cost / conversion.count()) {
                    long next = Math.max(1L, (long) Math.floor(GENERATE_TARGET * cost / conversion.count()));
                    if (next >= current) continue; // Already at the 1-coin floor.
                    values.put(conversion.output(), next);
                    changed = true;
                }
            }
        }

        Map<String, Long> items = new TreeMap<>();
        Map<String, Long> potions = new TreeMap<>();
        List<String> lowered = new ArrayList<>();
        for (var entry : values.entrySet()) {
            String key = entry.getKey();
            long before = initial.get(key);
            if (key.indexOf('|') >= 0) {
                potions.put(key, entry.getValue());
            } else if (entry.getValue() < before) {
                items.put(key, entry.getValue());
            }
            if (entry.getValue() < before) lowered.add(key);
        }
        lowered.sort(Comparator.comparingLong((String k) -> initial.get(k) - values.get(k)).reversed());

        StringBuilder json = new StringBuilder();
        json.append("{\n  \"_comment\": \"GENERATED by gradlew generatePriceCaps (CraftingArbitrageTest). Recipe-derived ")
                .append("ceilings (tiered reference buy prices) and live conversion graph that stop crafting/brewing/conversion coin farms. Do not edit by hand.\",\n");
        appendMap(json, "items", items);
        json.append(",\n");
        appendMap(json, "potions", potions);
        json.append(",\n");
        appendConversionGraph(json, conversions);
        json.append("\n}\n");
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.writeString(output, json.toString(), StandardCharsets.UTF_8);

        System.out.println("Relaxation passes: " + passes + ", conversions: " + conversions.size());
        System.out.println("Lowered prices: " + lowered.size() + " (" + items.size() + " items, " + potions.size() + " potion variants)");
        System.out.printf("%-52s %16s %16s%n", "item", "old buy", "new buy");
        for (String key : lowered) {
            System.out.printf("%-52s %,16d %,16d%n", key, initial.get(key), values.get(key));
        }
    }

    private static void appendMap(StringBuilder json, String name, Map<String, Long> map) {
        json.append("  \"").append(name).append("\": {");
        boolean first = true;
        for (var entry : map.entrySet()) {
            json.append(first ? "\n" : ",\n").append("    \"").append(entry.getKey()).append("\": ").append(entry.getValue());
            first = false;
        }
        json.append(first ? "}" : "\n  }");
    }

    /**
     * Serializes the conversion graph in compact integer-indexed form so {@link VCoinsPricing}
     * can also enforce {@code count * liveSell(output) <= 0.95 * liveBuy(inputs)} at runtime
     * under any dynamic wave, FarmMeta crash/surge, or trading volume state.
     */
    private static void appendConversionGraph(StringBuilder json, List<Conversion> conversions) {
        List<String> nodeList = new ArrayList<>(NODES.keySet());
        Collections.sort(nodeList);
        Map<String, Integer> nodeIndex = new HashMap<>(nodeList.size() * 2);
        for (int i = 0; i < nodeList.size(); i++) {
            nodeIndex.put(nodeList.get(i), i);
        }

        json.append("  \"nodes\": [\n");
        for (int i = 0; i < nodeList.size(); i++) {
            if (i > 0) json.append(",\n");
            json.append("    \"").append(nodeList.get(i)).append("\"");
        }
        json.append("\n  ],\n  \"conversions\": [");

        boolean firstConv = true;
        Set<String> dedup = new HashSet<>();
        for (Conversion conversion : conversions) {
            Integer outIdx = nodeIndex.get(conversion.output());
            if (outIdx == null || conversion.count() <= 0) continue;
            ItemStack outStack = NODES.get(conversion.output());
            if (outStack == null || !VCoinsPricing.isTradeable(outStack)) continue;

            // Simplify self-catalytic duplication recipes (e.g. 1 trim + 7 diamond + 1 block -> 2 trims)
            // down to their net marginal inputs (7 diamond + 1 block -> 1 trim).
            int selfCopies = 0;
            List<List<Integer>> encodedInputs = new ArrayList<>();
            boolean impossible = false;
            for (List<String> options : conversion.inputs()) {
                if (options.size() == 1 && options.getFirst().equals(conversion.output())
                        && selfCopies + 1 < conversion.count()) {
                    selfCopies++;
                    continue;
                }
                List<Integer> optIndices = new ArrayList<>();
                for (String opt : options) {
                    Integer idx = nodeIndex.get(opt);
                    ItemStack inStack = NODES.get(opt);
                    if (idx != null && inStack != null && VCoinsPricing.isTradeable(inStack)) {
                        optIndices.add(idx);
                    }
                }
                if (optIndices.isEmpty()) {
                    impossible = true;
                    break;
                }
                encodedInputs.add(optIndices);
            }
            int netCount = conversion.count() - selfCopies;
            if (impossible || netCount <= 0 || encodedInputs.isEmpty()) continue;

            StringBuilder entry = new StringBuilder();
            entry.append("[").append(outIdx).append(",").append(netCount).append(",[");
            for (int i = 0; i < encodedInputs.size(); i++) {
                if (i > 0) entry.append(",");
                entry.append("[");
                List<Integer> opts = encodedInputs.get(i);
                for (int j = 0; j < opts.size(); j++) {
                    if (j > 0) entry.append(",");
                    entry.append(opts.get(j));
                }
                entry.append("]");
            }
            entry.append("]]");
            String serialized = entry.toString();
            if (!dedup.add(serialized)) continue;
            json.append(firstConv ? "\n    " : ",\n    ").append(serialized);
            firstConv = false;
        }
        json.append(firstConv ? "]" : "\n  ]");
    }

    // ------------------------------------------------------------------ evaluation

    private static Finding evaluate(Conversion conversion) {
        ItemStack output = NODES.get(conversion.output());
        long outSell = safeMul(VCoinsPricing.getReferenceSellPrice(output), conversion.count());
        if (outSell <= 0) return null;
        long inSell = inputCost(conversion, key -> VCoinsPricing.getReferenceSellPrice(NODES.get(key)));
        long inBuy = inputCost(conversion, key -> VCoinsPricing.getReferencePrice(NODES.get(key)));
        if (inSell < 0 || inBuy < 0) return null;
        return new Finding(conversion.name(), conversion.output(), outSell, inSell, inBuy, conversion.inputs().size());
    }

    /** Cheapest way to supply every input, net of containers handed back; -1 if impossible. */
    private static long inputCost(Conversion conversion, ToLongFunction<String> value) {
        long total = 0;
        for (List<String> options : conversion.inputs()) {
            long best = Long.MAX_VALUE;
            for (String key : options) {
                long price = value.applyAsLong(key);
                if (price <= 0) continue; // Untradeable inputs cannot be bought or sold.
                String remainder = remainderOf(key);
                long net = remainder == null ? price : Math.max(0L, price - value.applyAsLong(remainder));
                best = Math.min(best, net);
            }
            if (best == Long.MAX_VALUE) return -1;
            total += best;
        }
        return total;
    }

    /** Containers returned to the player when the item is used as an ingredient. */
    private static String remainderOf(String key) {
        return switch (key) {
            case "minecraft:milk_bucket", "minecraft:water_bucket", "minecraft:lava_bucket",
                    "minecraft:powder_snow_bucket" -> node(new ItemStack(Items.BUCKET));
            case "minecraft:honey_bottle", "minecraft:dragon_breath" -> node(new ItemStack(Items.GLASS_BOTTLE));
            default -> null;
        };
    }

    // ------------------------------------------------------------------ graph

    static List<Conversion> buildConversions() throws IOException {
        NODES.clear();
        Path dataRoot = locateDataRoot();
        loadTags(dataRoot.resolve("minecraft/tags/item"));
        List<Conversion> conversions = new ArrayList<>();
        List<String> lingeringVariants = new ArrayList<>();
        try (Stream<Path> files = Files.walk(dataRoot.resolve("minecraft/recipe"))) {
            List<Path> sorted = files.filter(p -> p.toString().endsWith(".json")).sorted().toList();
            for (Path file : sorted) {
                JsonObject json;
                try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    json = JsonParser.parseReader(reader).getAsJsonObject();
                }
                String name = file.getFileName().toString().replace(".json", "");
                Conversion conversion = parse(name, json);
                if (conversion == null) continue;
                conversions.add(conversion);
                if (conversion.output().startsWith("minecraft:lingering_potion")) lingeringVariants.add(conversion.output());
            }
        }
        // Tipped arrows: 8 arrows + 1 lingering potion of any effect -> 8 tipped arrows of that effect.
        for (String lingering : new LinkedHashSet<>(lingeringVariants)) {
            ItemStack source = NODES.get(lingering);
            PotionContents contents = source.get(DataComponents.POTION_CONTENTS);
            ItemStack arrows = contents == null || contents.potion().isEmpty() ? new ItemStack(Items.TIPPED_ARROW)
                    : PotionContents.createItemStack(Items.TIPPED_ARROW, contents.potion().get());
            List<List<String>> inputs = new ArrayList<>();
            for (int i = 0; i < 8; i++) inputs.add(List.of(node(new ItemStack(Items.ARROW))));
            inputs.add(List.of(lingering));
            conversions.add(new Conversion("imbue:" + node(arrows), node(arrows), 8, inputs));
        }
        conversions.addAll(worldConversions());
        return conversions;
    }

    private static Conversion parse(String name, JsonObject json) {
        String type = json.get("type").getAsString();
        List<JsonElement> inputs = new ArrayList<>();
        switch (type) {
            case "minecraft:crafting_shaped" -> {
                JsonObject key = json.getAsJsonObject("key");
                for (JsonElement row : json.getAsJsonArray("pattern")) {
                    for (char c : row.getAsString().toCharArray()) {
                        if (c != ' ') inputs.add(key.get(String.valueOf(c)));
                    }
                }
            }
            case "minecraft:crafting_shapeless" -> json.getAsJsonArray("ingredients").forEach(inputs::add);
            case "minecraft:crafting_transmute" -> {
                inputs.add(json.get("input"));
                inputs.add(json.get("material"));
            }
            case "minecraft:smelting", "minecraft:blasting", "minecraft:smoking",
                    "minecraft:campfire_cooking", "minecraft:stonecutting" -> inputs.add(json.get("ingredient"));
            case "minecraft:smithing_transform" -> {
                inputs.add(json.get("template"));
                inputs.add(json.get("base"));
                inputs.add(json.get("addition"));
            }
            case "minecraft:brewing" -> {
                return parseBrewing(name, json);
            }
            default -> {
                // Special recipes (dyeing, trims, banner/map copies) only restyle an item the
                // player already owns; tipped arrows and other specials are modelled below.
                return null;
            }
        }
        JsonObject result = json.getAsJsonObject("result");
        JsonElement resultId = result == null ? null : result.has("id") ? result.get("id") : result.get("item");
        if (resultId == null && type.equals("minecraft:crafting_transmute")) return null; // Map cloning keeps the input.
        if (resultId == null) throw new AssertionError("Unknown recipe result format: " + name + " " + json);
        Item item = item(resultId.getAsString());
        if (item == null) return null;
        int count = result.has("count") ? result.get("count").getAsInt() : 1;
        List<List<String>> options = new ArrayList<>();
        for (JsonElement input : inputs) {
            List<String> keys = new ArrayList<>();
            for (String id : expand(input)) {
                Item ingredient = item(id);
                if (ingredient != null && ingredient != Items.AIR) keys.add(node(new ItemStack(ingredient)));
            }
            if (keys.isEmpty()) return null;
            options.add(keys);
        }
        return new Conversion(name, node(new ItemStack(item)), count, options);
    }

    private static Conversion parseBrewing(String name, JsonObject json) {
        ItemStack input = brewingStack(json.getAsJsonObject("input"));
        ItemStack output = brewingStack(json.getAsJsonObject("output"));
        if (input == null || output == null) return null;
        List<String> reagents = new ArrayList<>();
        for (String id : expand(json.get("reagent"))) {
            Item reagent = item(id);
            if (reagent != null) reagents.add(node(new ItemStack(reagent)));
        }
        if (reagents.isEmpty()) return null;
        // One reagent converts a full brewing stand of three bottles.
        String in = node(input);
        return new Conversion("brewing/" + name, node(output), 3,
                List.of(List.of(in), List.of(in), List.of(in), reagents));
    }

    private static ItemStack brewingStack(JsonObject json) {
        JsonElement idElement = json.has("item") ? json.get("item") : json.get("id");
        Item item = item(idElement.isJsonArray() ? idElement.getAsJsonArray().get(0).getAsString() : idElement.getAsString());
        if (item == null) return null;
        String potion = null;
        if (json.has("potion_contents")) {
            JsonElement potions = json.getAsJsonObject("potion_contents").get("potions");
            potion = potions.isJsonArray() ? potions.getAsJsonArray().get(0).getAsString() : potions.getAsString();
        } else if (json.has("components") && json.getAsJsonObject("components").has("minecraft:potion_contents")) {
            JsonElement contents = json.getAsJsonObject("components").get("minecraft:potion_contents");
            potion = contents.isJsonObject() ? contents.getAsJsonObject().get("potion").getAsString() : contents.getAsString();
        }
        if (potion == null) return new ItemStack(item);
        var holder = BuiltInRegistries.POTION.get(Identifier.parse(potion));
        return holder.map(h -> PotionContents.createItemStack(item, h)).orElse(null);
    }

    /**
     * Graph node for a stack. Brewed potions with effects are separate nodes; water,
     * awkward, mundane and thick bottles are priced as the plain item.
     */
    private static String node(ItemStack stack) {
        String id = id(stack.getItem());
        PotionContents contents = stack.get(DataComponents.POTION_CONTENTS);
        String key = id;
        if (contents != null && contents.potion().isPresent() && contents.hasEffects()) {
            key = id + "|" + contents.potion().get().unwrapKey().orElseThrow().identifier();
        }
        NODES.putIfAbsent(key, key.equals(id) ? new ItemStack(stack.getItem()) : stack.copyWithCount(1));
        return key;
    }

    // ---------------------------------------------------- free in-world conversions

    private static List<Conversion> worldConversions() {
        List<Conversion> list = new ArrayList<>();
        // Infinite water, dripstone lava cauldrons, cows, powder snow and mooshrooms.
        world(list, "fill:water_bucket", new ItemStack(Items.WATER_BUCKET), 1, Items.BUCKET);
        world(list, "fill:lava_bucket", new ItemStack(Items.LAVA_BUCKET), 1, Items.BUCKET);
        world(list, "fill:milk_bucket", new ItemStack(Items.MILK_BUCKET), 1, Items.BUCKET);
        world(list, "fill:powder_snow_bucket", new ItemStack(Items.POWDER_SNOW_BUCKET), 1, Items.BUCKET);
        world(list, "fill:water_bottle", PotionContents.createItemStack(Items.POTION, Potions.WATER), 1, Items.GLASS_BOTTLE);
        world(list, "fill:honey_bottle", new ItemStack(Items.HONEY_BOTTLE), 1, Items.GLASS_BOTTLE);
        world(list, "fill:dragon_breath", new ItemStack(Items.DRAGON_BREATH), 1, Items.GLASS_BOTTLE);
        world(list, "mooshroom:mushroom_stew", new ItemStack(Items.MUSHROOM_STEW), 1, Items.BOWL);
        world(list, "mooshroom:suspicious_stew", new ItemStack(Items.SUSPICIOUS_STEW), 1, Items.BOWL, Items.DANDELION);
        world(list, "bucket:cod", new ItemStack(Items.COD_BUCKET), 1, Items.WATER_BUCKET, Items.COD);
        world(list, "bucket:salmon", new ItemStack(Items.SALMON_BUCKET), 1, Items.WATER_BUCKET, Items.SALMON);
        world(list, "bucket:pufferfish", new ItemStack(Items.PUFFERFISH_BUCKET), 1, Items.WATER_BUCKET, Items.PUFFERFISH);
        world(list, "bucket:tropical_fish", new ItemStack(Items.TROPICAL_FISH_BUCKET), 1, Items.WATER_BUCKET, Items.TROPICAL_FISH);
        world(list, "bucket:axolotl", new ItemStack(Items.AXOLOTL_BUCKET), 1, Items.WATER_BUCKET);
        world(list, "bucket:tadpole", new ItemStack(Items.TADPOLE_BUCKET), 1, Items.WATER_BUCKET);
        world(list, "bucket:sulfur_cube", new ItemStack(Items.SULFUR_CUBE_BUCKET), 1, Items.BUCKET);
        // Water bottles turn dirt into mud, pointed dripstone dries mud into clay.
        world(list, "water:mud", new ItemStack(Items.MUD), 1, Items.DIRT);
        world(list, "dripstone:clay", new ItemStack(Items.CLAY), 1, Items.MUD);
        world(list, "dry:sponge", new ItemStack(Items.SPONGE), 1, Items.WET_SPONGE);
        world(list, "shears:carved_pumpkin", new ItemStack(Items.CARVED_PUMPKIN), 1, Items.PUMPKIN);
        // Breaking blocks (max fortune) and book copying.
        world(list, "drop:clay_ball", new ItemStack(Items.CLAY_BALL), 4, Items.CLAY);
        world(list, "drop:glowstone_dust", new ItemStack(Items.GLOWSTONE_DUST), 4, Items.GLOWSTONE);
        world(list, "drop:melon_slice", new ItemStack(Items.MELON_SLICE), 9, Items.MELON);
        world(list, "drop:snowball", new ItemStack(Items.SNOWBALL), 4, Items.SNOW_BLOCK);
        world(list, "drop:book", new ItemStack(Items.BOOK), 3, Items.BOOKSHELF);
        world(list, "drop:prismarine_crystals", new ItemStack(Items.PRISMARINE_CRYSTALS), 5, Items.SEA_LANTERN);
        world(list, "drop:flint", new ItemStack(Items.FLINT), 1, Items.GRAVEL);
        world(list, "drop:obsidian", new ItemStack(Items.OBSIDIAN), 8, Items.ENDER_CHEST);
        world(list, "drop:amethyst_shard", new ItemStack(Items.AMETHYST_SHARD), 16, Items.AMETHYST_CLUSTER);
        world(list, "copy:written_book", new ItemStack(Items.WRITTEN_BOOK), 1, Items.WRITABLE_BOOK);
        world(list, "craft:firework_star", new ItemStack(Items.FIREWORK_STAR), 1, Items.GUNPOWDER, item("minecraft:white_dye"));
        // Wither skeleton farms: three skulls and four soul sand summon a Wither.
        world(list, "wither:nether_star", new ItemStack(Items.NETHER_STAR), 1, Items.WITHER_SKELETON_SKULL,
                Items.WITHER_SKELETON_SKULL, Items.WITHER_SKELETON_SKULL, Items.SOUL_SAND, Items.SOUL_SAND,
                Items.SOUL_SAND, Items.SOUL_SAND);
        // Bone meal duplicates tall flowers, grows small flowers on grass and spreads moss.
        for (Item flower : new Item[]{Items.SUNFLOWER, Items.LILAC, Items.ROSE_BUSH, Items.PEONY,
                Items.DANDELION, Items.POPPY, Items.BLUE_ORCHID, Items.ALLIUM, Items.AZURE_BLUET,
                Items.RED_TULIP, Items.ORANGE_TULIP, Items.WHITE_TULIP, Items.PINK_TULIP, Items.OXEYE_DAISY,
                Items.CORNFLOWER, Items.LILY_OF_THE_VALLEY, Items.SHORT_GRASS, Items.FERN}) {
            world(list, "bone_meal:" + id(flower), new ItemStack(flower), 1, Items.BONE_MEAL);
        }
        world(list, "bone_meal:moss_block", new ItemStack(Items.MOSS_BLOCK), 1, Items.BONE_MEAL, Items.DIRT);
        world(list, "bone_meal:pale_moss_block", new ItemStack(Items.PALE_MOSS_BLOCK), 1, Items.BONE_MEAL, Items.DIRT);
        // Axes strip logs and scrape copper, honeycomb waxes it and copper oxidises for free.
        for (Item item : BuiltInRegistries.ITEM) {
            String path = BuiltInRegistries.ITEM.getKey(item).getPath();
            if (path.startsWith("stripped_")) {
                Item unstripped = item("minecraft:" + path.substring("stripped_".length()));
                if (unstripped != null) world(list, "axe:" + path, new ItemStack(item), 1, unstripped);
            }
            if (path.startsWith("waxed_")) {
                Item unwaxed = item("minecraft:" + path.substring("waxed_".length()));
                if (unwaxed != null) {
                    world(list, "honeycomb:" + path, new ItemStack(item), 1, unwaxed, Items.HONEYCOMB);
                    world(list, "scrape_wax:" + path, new ItemStack(unwaxed), 1, item);
                }
            }
            for (String stage : new String[]{"exposed_", "weathered_", "oxidized_"}) {
                if (path.startsWith(stage)) {
                    Item fresh = item("minecraft:" + path.substring(stage.length()));
                    if (fresh != null) {
                        world(list, "oxidize:" + path, new ItemStack(item), 1, fresh);
                        world(list, "scrape:" + path, new ItemStack(fresh), 1, item);
                    }
                }
            }
            if (path.endsWith("_concrete_powder")) {
                Item concrete = item("minecraft:" + path.replace("_powder", ""));
                if (concrete != null) world(list, "harden:" + path, new ItemStack(concrete), 1, item);
            }
        }
        return list;
    }

    private static void world(List<Conversion> list, String name, ItemStack output, int count, Item... inputs) {
        List<List<String>> options = new ArrayList<>();
        for (Item input : inputs) options.add(List.of(node(new ItemStack(input))));
        list.add(new Conversion(name, node(output), count, options));
    }

    // ------------------------------------------------------------------ data access

    private static Set<String> expand(JsonElement ingredient) {
        Set<String> ids = new LinkedHashSet<>();
        if (ingredient == null || ingredient.isJsonNull()) return ids;
        if (ingredient.isJsonArray()) {
            for (JsonElement element : ingredient.getAsJsonArray()) ids.addAll(expand(element));
        } else if (ingredient.isJsonObject()) {
            JsonObject object = ingredient.getAsJsonObject();
            if (object.has("item")) ids.addAll(expand(object.get("item")));
            if (object.has("tag")) ids.addAll(expandTag(object.get("tag").getAsString(), new HashSet<>()));
            if (object.has("id")) ids.addAll(expand(object.get("id")));
        } else {
            String value = ingredient.getAsString();
            if (value.startsWith("#")) ids.addAll(expandTag(value.substring(1), new HashSet<>()));
            else ids.add(value.contains(":") ? value : "minecraft:" + value);
        }
        return ids;
    }

    private static Set<String> expandTag(String tag, Set<String> visiting) {
        Set<String> ids = new LinkedHashSet<>();
        if (!visiting.add(tag)) return ids;
        for (String value : TAGS.getOrDefault(tag.contains(":") ? tag : "minecraft:" + tag, List.of())) {
            if (value.startsWith("#")) ids.addAll(expandTag(value.substring(1), visiting));
            else ids.add(value);
        }
        return ids;
    }

    private static void loadTags(Path root) throws IOException {
        TAGS.clear();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".json"))::iterator) {
                String rel = root.relativize(file).toString().replace('\\', '/').replace(".json", "");
                JsonObject json;
                try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    json = JsonParser.parseReader(reader).getAsJsonObject();
                }
                List<String> values = new ArrayList<>();
                for (JsonElement value : json.getAsJsonArray("values")) {
                    values.add(value.isJsonObject() ? value.getAsJsonObject().get("id").getAsString() : value.getAsString());
                }
                TAGS.put("minecraft:" + rel, values);
            }
        }
    }

    private static Path locateDataRoot() throws IOException {
        URL url = CraftingArbitrageTest.class.getClassLoader().getResource("data/minecraft/recipe/golden_apple.json");
        if (url == null) throw new AssertionError("Vanilla recipe data is not on the classpath");
        try {
            URI uri = url.toURI();
            if (uri.getScheme().equals("jar")) {
                FileSystem fs;
                try {
                    fs = FileSystems.newFileSystem(uri, Collections.emptyMap());
                } catch (java.nio.file.FileSystemAlreadyExistsException e) {
                    fs = FileSystems.getFileSystem(uri);
                }
                return fs.getPath("/data");
            }
            return Paths.get(uri).getParent().getParent().getParent();
        } catch (java.net.URISyntaxException e) {
            throw new IOException(e);
        }
    }

    private static Item item(String id) {
        var key = Identifier.tryParse(id);
        if (key == null || !BuiltInRegistries.ITEM.containsKey(key)) return null;
        Item item = BuiltInRegistries.ITEM.getValue(key);
        return item == Items.AIR ? null : item;
    }

    private static String id(Item item) {
        return BuiltInRegistries.ITEM.getKey(item).toString();
    }

    private static long safeMul(long a, long b) {
        try {
            return Math.multiplyExact(a, b);
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }
}
