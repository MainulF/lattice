package io.github.mainulf.lattice.ecs;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-region component storage. One sorted {@link ComponentColumn} per component type,
 * created lazily on first use. Entity IDs are kept in a sorted long[] for deterministic
 * iteration.
 *
 * <p><b>Single-writer invariant (§2.3):</b> only the owning region's thread may call write
 * methods ({@link #spawn}, {@link #kill}, {@link #set}, {@link #remove}). In practice this
 * is guaranteed by the scheduler: all writes go through {@link CommitBuffer} during system
 * execution and are applied by {@link PhaseScheduler#applyCommits} only after the parallel
 * join. A dev-mode assertion ({@link #assertWritable}) catches direct writes from inside a
 * system body — reuses {@link LatticeRng#IN_SYSTEM_THREAD} as the signal.
 */
public final class ComponentStore {

    // Insertion-ordered so snapshot() preserves column order deterministically.
    private final Map<Class<?>, ComponentColumn<?>> columns = new LinkedHashMap<>();

    private long[] entityIds = new long[64];
    private int entityCount  = 0;

    // ── Single-writer enforcement (§2.3) ─────────────────────────────────────

    /**
     * Throws if called from inside a declared system body (i.e. while
     * {@link LatticeRng#IN_SYSTEM_THREAD} is set). Catches the case where a declared
     * system bypasses {@link CommitBuffer} and writes the store directly — a data race
     * under parallel execution and a determinism violation regardless of core count.
     *
     * <p><b>Scope:</b> only catches writes from declared (non-opaque) system threads.
     * Opaque systems legitimately have full serial store access; {@code IN_SYSTEM_THREAD}
     * is never set for them, so their direct writes are not flagged. Cross-region /
     * wrong-thread writes from outside system execution are also not caught — the
     * single-writer invariant is enforced structurally (one region → one scheduler →
     * one caller thread for {@code applyCommits}) rather than by this tripwire.
     */
    static void assertWritable() {
        if (Boolean.TRUE.equals(LatticeRng.IN_SYSTEM_THREAD.get())) {
            throw new IllegalStateException(
                "ComponentStore written directly from a system thread — " +
                "stage writes through CommitBuffer instead (§2.3 single-writer invariant).");
        }
    }

    // ── Entity lifecycle ──────────────────────────────────────────────────────

    public void spawn(long entity, Component... components) {
        assertWritable();
        insertEntity(entity);
        for (Component c : components) {
            setRaw(entity, c);
        }
    }

    public void kill(long entity) {
        assertWritable();
        removeEntity(entity);
        for (ComponentColumn<?> col : columns.values()) {
            col.remove(entity);
        }
    }

    // ── Component access ──────────────────────────────────────────────────────

    public <C extends Component> void set(long entity, C component) {
        assertWritable();
        setRaw(entity, component);
    }

    @SuppressWarnings("unchecked")
    public <C extends Component> C get(long entity, Class<C> type) {
        ComponentColumn<?> col = columns.get(type);
        return col == null ? null : (C) col.get(entity);
    }

    public boolean has(long entity, Class<? extends Component> type) {
        ComponentColumn<?> col = columns.get(type);
        return col != null && col.has(entity);
    }

    public <C extends Component> void remove(long entity, Class<C> type) {
        assertWritable();
        ComponentColumn<?> col = columns.get(type);
        if (col != null) col.remove(entity);
    }

    // ── Query ─────────────────────────────────────────────────────────────────

    /** Returns sorted entity IDs that have ALL of the requested component types. */
    @SafeVarargs
    public final long[] query(Class<? extends Component>... types) {
        if (types.length == 0) return Arrays.copyOf(entityIds, entityCount);
        ComponentColumn<?>[] cols = new ComponentColumn<?>[types.length];
        for (int i = 0; i < types.length; i++) {
            ComponentColumn<?> col = columns.get(types[i]);
            if (col == null || col.size() == 0) return new long[0];
            cols[i] = col;
        }
        return ComponentColumn.intersect(cols);
    }

    // ── Snapshot ──────────────────────────────────────────────────────────────

    /**
     * Returns a deep copy of all columns. The copy is independent — mutations to
     * either store after this call do not affect the other.
     */
    public ComponentStore snapshot() {
        ComponentStore snap = new ComponentStore();
        for (Map.Entry<Class<?>, ComponentColumn<?>> entry : columns.entrySet()) {
            snap.columns.put(entry.getKey(), entry.getValue().snapshot());
        }
        snap.entityIds    = Arrays.copyOf(entityIds, entityIds.length);
        snap.entityCount  = entityCount;
        return snap;
    }

    // ── Inspection ────────────────────────────────────────────────────────────

    public long[] entityIds() {
        return Arrays.copyOf(entityIds, entityCount);
    }

    /** Returns all component values stored for {@code entity}, in column-insertion order. */
    public List<Component> allComponentsOf(long entity) {
        List<Component> result = new ArrayList<>();
        for (ComponentColumn<?> col : columns.values()) {
            Object val = col.get(entity);
            if (val != null) result.add((Component) val);
        }
        return result;
    }

    public int entityCount() {
        return entityCount;
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private <C extends Component> void setRaw(long entity, C component) {
        Class<?> type = component.getClass();
        ComponentColumn<C> col = (ComponentColumn<C>) columns.computeIfAbsent(type, k -> new ComponentColumn<>());
        col.set(entity, component);
    }

    @SuppressWarnings("unchecked")
    private <C extends Component> ComponentColumn<C> column(Class<C> type) {
        return (ComponentColumn<C>) columns.computeIfAbsent(type, k -> new ComponentColumn<>());
    }

    private void insertEntity(long entity) {
        int idx = Arrays.binarySearch(entityIds, 0, entityCount, entity);
        if (idx >= 0) return;
        int ins = -(idx + 1);
        if (entityCount == entityIds.length) {
            entityIds = Arrays.copyOf(entityIds, entityIds.length * 2);
        }
        System.arraycopy(entityIds, ins, entityIds, ins + 1, entityCount - ins);
        entityIds[ins] = entity;
        entityCount++;
    }

    private void removeEntity(long entity) {
        int idx = Arrays.binarySearch(entityIds, 0, entityCount, entity);
        if (idx < 0) return;
        System.arraycopy(entityIds, idx + 1, entityIds, idx, entityCount - idx - 1);
        entityCount--;
    }
}
