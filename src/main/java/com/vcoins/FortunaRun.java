package com.vcoins;

/** Persistent, server-owned state. No client input supplies outcomes or rewards. */
public final class FortunaRun {
    public static final int[] CHANCES = {85, 65, 45, 25, 5};
    /** Charm ids: shard charm (passive), foresight (passive), reroll (one manual use). */
    public static final int CHARM_SHARDS = 0, CHARM_FORESIGHT = 1, CHARM_REROLL = 2;
    public boolean active;
    /** {@code anchor} is only kept so pacts saved by the old Anchor charm still pay out. */
    public int tier, charm, anchor = -1, fragments, result, revision;
    public boolean used;
    public int[] choices = new int[6];
    public transient long nextAction;

    /** Fragments paid when a gate is lost at {@code tier}; the shard charm adds 50%. */
    public static int fragmentsFor(int tier, int charm) {
        int base = 2 + tier * 2;
        return charm == CHARM_SHARDS ? base * 3 / 2 : base;
    }

    public void start(int selectedCharm, java.util.random.RandomGenerator random) {
        active = true; tier = 0; anchor = -1; used = false; charm = selectedCharm; result = 1;
        for (int i = 0; i < choices.length; i++) choices[i] = random.nextInt(3);
        revision++;
    }

    public boolean risk(int roll) {
        if (!active || tier >= 5 || roll < 0 || roll >= 100) return false;
        boolean won = roll < CHANCES[tier];
        if (won) { tier++; result = 2; }
        else { active = false; fragments = Math.min(30000, fragments + fragmentsFor(tier, charm)); result = 3; }
        revision++;
        return won;
    }

    public boolean claim() {
        if (!active) return false;
        active = false; result = 4; revision++; return true;
    }

    /** Only the reroll charm needs a button; the other charms work automatically. */
    public boolean useCharm(java.util.random.RandomGenerator random) {
        if (!active || used || tier >= 5 || charm != CHARM_REROLL) return false;
        used = true; revision++; result = 5;
        choices[tier + 1] = (choices[tier + 1] + 1 + random.nextInt(2)) % 3;
        return true;
    }

    public boolean redeem(int cost) {
        if (active || cost <= 0 || fragments < cost) return false;
        fragments -= cost; result = 6; revision++; return true;
    }
}
