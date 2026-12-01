package com.vcoins;

import com.google.gson.Gson;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.core.component.DataComponents;

/** Boundary, persistence and reward-value regressions for the paid minigame. */
public final class FortunaTest {
    private static int checks;
    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        Random random = new Random(17);
        for (int tier = 0; tier < 5; tier++) {
            int successes = 0;
            for (int roll = 0; roll < 100; roll++) {
                FortunaRun r = new FortunaRun(); r.start(FortunaRun.CHARM_FORESIGHT, random); r.tier = tier;
                boolean won = r.risk(roll);
                if (won) successes++;
                require(r.tier == tier + (won ? 1 : 0), "Tier advances exactly once on success");
                require(r.active == won, "Failure ends run");
                if (!won) {
                    require(r.fragments == 2 + tier * 2, "Correct consolation reward");
                    int fragments = r.fragments, revision = r.revision;
                    require(!r.risk(0) && !r.claim(), "Cannot risk or claim ended run");
                    require(r.fragments == fragments && r.revision == revision, "Replay must not mutate state");
                }
            }
            require(successes == FortunaRun.CHANCES[tier], "Exact advertised probability at every gate");
            FortunaRun shards = new FortunaRun(); shards.start(FortunaRun.CHARM_SHARDS, random); shards.tier = tier;
            shards.risk(99);
            require(shards.fragments == (2 + tier * 2) * 3 / 2, "Shard charm pays 50% more fragments");
        }
        // Shard charm and foresight are passive: no button can spend them.
        FortunaRun r = new FortunaRun(); r.start(FortunaRun.CHARM_SHARDS, random);
        int revisionBefore = r.revision;
        require(!r.useCharm(random) && !r.used && r.revision == revisionBefore, "Shard charm has nothing to press");
        r.start(FortunaRun.CHARM_FORESIGHT, random);
        require(!r.useCharm(random) && !r.used, "Foresight is automatic");
        r.start(FortunaRun.CHARM_REROLL, random);
        int before = r.choices[1]; r.useCharm(random);
        require(r.choices[1] != before && !r.useCharm(random), "Reroll changes upcoming reward exactly once");
        r.start(FortunaRun.CHARM_REROLL, random); r.useCharm(random);
        r.nextAction = 999;
        Gson gson = new Gson(); r = gson.fromJson(gson.toJson(r), FortunaRun.class);
        require(r.active && r.charm == FortunaRun.CHARM_REROLL && r.used && r.nextAction == 0, "Save preserves run but not monotonic clock");
        for (int i = 0; i < 5; i++) require(r.risk(0), "Can clear five gates");
        int revision = r.revision;
        require(!r.risk(0) && r.revision == revision && r.active, "No sixth gate or accidental settlement");
        require(r.claim() && !r.claim(), "Claim settles once");
        r.fragments = 79; require(!r.redeem(80), "Cannot redeem insufficient fragments");
        r.fragments = 80; require(r.redeem(80) && r.fragments == 0 && !r.redeem(80), "Redemption debits exactly once");
        r.fragments = 80; r.start(0, random);
        require(!r.redeem(80) && r.fragments == 80, "Cannot redeem during a run");

        SharedConstants.tryDetectVersion(); Bootstrap.bootStrap();
        var registries = VanillaRegistries.createWorldLookup();
        net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach(p -> p.apply());
        long entry = VFortuna.entryPrice(registries);
        double[] tierValue = new double[6];
        for (int tier = 0; tier <= 5; tier++) {
            long min = Long.MAX_VALUE, max = 0, sum = 0;
            for (int variant = 0; variant < 3; variant++) {
                r.choices[tier] = variant;
                var stack = VFortuna.reward(r, tier, registries);
                require(VFortuna.isReward(stack) && VFortuna.isReward(stack.copy()), "Bound marker survives copies");
                require(!VCoinsPricing.isTradeable(stack) && VCoinsPricing.getSellPrice(stack) == 0, "Rewards cannot be sold");
                require(VDuplicatePricing.getCoinCost(stack) == 0, "Rewards cannot be duplicated");
                require(stack.getCount() >= 1 && stack.getCount() <= stack.getMaxStackSize(), "Reward is one legal stack");
                if (tier >= 4) require(stack.isEnchanted() && !stack.isDamaged(), "Gear rewards are enchanted and undamaged");
                require(!stack.has(DataComponents.UNBREAKABLE), "Fortuna never grants unbreakable gear");
                long value = VFortuna.marketValue(stack);
                require(value > 0, "Every reward has a market price");
                min = Math.min(min, value); max = Math.max(max, value); sum += value;
            }
            tierValue[tier] = sum / 3.0;
            // Whichever variant is rolled, it is worth about the same at the market.
            require(max <= min * 13 / 10, "Tier " + tier + " variants stay within 30% of each other: " + min + ".." + max);
            if (tier > 0) require(tierValue[tier] > tierValue[tier - 1] * 1.2, "Each tier is clearly worth more than the last");
            System.out.printf(java.util.Locale.ROOT, "Fortuna tier %d market value: %,d .. %,d%n", tier, min, max);
        }
        // A tier-0 claim must not beat simply buying from the market, and must not feel worthless.
        require(tierValue[0] >= entry * 0.5 && tierValue[0] < entry, "Instant claim is a modest loss");
        require(tierValue[1] >= entry * 0.8, "Clearing the first gate roughly returns the fee");
        // Optimal-play return in market value: a fair gamble, never a coin-for-item profit engine.
        long redeemSum = 0;
        for (int variant = 0; variant < 3; variant++) {
            FortunaRun redemption = new FortunaRun(); redemption.choices[3] = variant;
            redeemSum += VFortuna.marketValue(VFortuna.reward(redemption, 3, registries));
        }
        double fragmentValue = redeemSum / 3.0 / VFortuna.REDEEM;
        for (int charm : new int[]{FortunaRun.CHARM_SHARDS, FortunaRun.CHARM_FORESIGHT, FortunaRun.CHARM_REROLL}) {
            double best = tierValue[5];
            for (int tier = 4; tier >= 0; tier--) {
                double chance = FortunaRun.CHANCES[tier] / 100.0;
                best = Math.max(tierValue[tier], chance * best + (1 - chance) * FortunaRun.fragmentsFor(tier, charm) * fragmentValue);
            }
            double ratio = best / entry;
            System.out.printf(java.util.Locale.ROOT, "Fortuna optimal return with charm %d: %.3f of entry%n", charm, ratio);
            require(ratio >= 0.80 && ratio <= 1.0, "Optimal return stays between 80% and 100% of the entry fee");
        }
        System.out.println("Fortuna regression checks passed: " + checks);
    }
}
