package io.github.mainulf.lattice.mod;

import io.github.mainulf.lattice.ecs.View;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * §2.8 decision events: cancellation and value transforms resolved by folding every subscribed
 * handler over a value in {@code (priority, modId, subscription order within the mod)} order —
 * never in load or discovery order. Handlers see a read-only {@link View} and return a value;
 * they cannot stage writes, so resolving a decision has no side effect and can run from any
 * system thread. The bus is frozen after mod init; {@link #decide} before the freeze throws.
 *
 * <p>Observation events are not here: they ride the scheduler's inbox transport as
 * once-per-tick systems (see {@link ModContext#onObservation}).
 */
public final class EventBus {

    private record Sub(String modId, int priority, int seq, DecisionHandler<?, ?> handler) {}

    private static final Comparator<Sub> ORDER = Comparator.comparingInt(Sub::priority)
        .thenComparing(Sub::modId).thenComparingInt(Sub::seq);

    private final Map<String, List<Sub>> subs = new HashMap<>();
    private final Map<String, Integer> seqByMod = new HashMap<>();
    private volatile boolean frozen;

    void subscribe(String modId, DecisionEvent<?, ?> event, int priority, DecisionHandler<?, ?> handler) {
        if (frozen) throw new IllegalStateException("Mod '" + modId + "' subscribed to " + event.id() + " after init");
        int seq = seqByMod.merge(modId, 1, Integer::sum);
        subs.computeIfAbsent(event.id(), k -> new ArrayList<>()).add(new Sub(modId, priority, seq, handler));
    }

    void freeze() {
        subs.replaceAll((k, v) -> v.stream().sorted(ORDER).toList());
        frozen = true;
    }

    /** Fold every handler of {@code event} over {@code initial}, in deterministic order. */
    @SuppressWarnings("unchecked")
    public <C, T> T decide(DecisionEvent<C, T> event, View view, C context, T initial) {
        if (!frozen) throw new IllegalStateException("EventBus.decide before mod init finished");
        T value = initial;
        for (Sub s : subs.getOrDefault(event.id(), List.of())) {
            value = ((DecisionHandler<C, T>) s.handler()).decide(view, context, value);
        }
        return value;
    }

    /** The mod ids whose handlers {@link #decide} runs for {@code event}, in order. */
    public List<String> handlerOrder(DecisionEvent<?, ?> event) {
        return subs.getOrDefault(event.id(), List.of()).stream().map(Sub::modId).toList();
    }
}
