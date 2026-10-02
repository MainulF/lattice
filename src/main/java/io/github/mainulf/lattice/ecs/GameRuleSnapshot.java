package io.github.mainulf.lattice.ecs;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * Game rules frozen for one tick (B2, §2.7). The host copies its live rules into a snapshot on the
 * global thread before the tick; systems read it through {@link View#gameRules()}. A rule changed
 * mid-tick (a command block, a mod) is seen by systems from the next tick on — never half-way
 * through a phase, and identically in every region. MC-free: booleans are 0/1 ints, keys are the
 * rules' ids from {@code GameRule.id()}: bare snake_case for vanilla ({@code "random_tick_speed"}),
 * {@code "namespace:path"} for a modded rule.
 */
public final class GameRuleSnapshot {

    public static final GameRuleSnapshot EMPTY = new GameRuleSnapshot(Map.of());

    private final Map<String, Integer> values;

    private GameRuleSnapshot(Map<String, Integer> values) {
        this.values = values;
    }

    /** Copy {@code rules} (sorted, immutable); later changes to {@code rules} are not seen. */
    public static GameRuleSnapshot of(Map<String, Integer> rules) {
        return new GameRuleSnapshot(Collections.unmodifiableMap(new TreeMap<>(rules)));
    }

    /** @throws IllegalArgumentException for a rule the host did not snapshot (typo = loud). */
    public int getInt(String rule) {
        Integer v = values.get(rule);
        if (v == null) throw new IllegalArgumentException("[Lattice] unknown game rule: " + rule);
        return v;
    }

    public boolean getBoolean(String rule) {
        return getInt(rule) != 0;
    }

    /** All rules, sorted by id; unmodifiable. */
    public Map<String, Integer> values() {
        return values;
    }
}
