package io.github.mainulf.lattice.ecs;

import java.lang.foreign.Arena;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * FFM-capable off-tick computation context (§4). Provides an off-heap {@link Arena} and
 * a fenced thread pool for work that runs outside the deterministic tick contract —
 * SIMD reassociation and GPU reordering are legal in tasks submitted here.
 *
 * <p>Obtain via {@link #create(int)}. Use in a try-with-resources block; closing releases
 * the arena and shuts down the executor.
 */
public final class OffTickContext implements AutoCloseable {

    private final Arena arena;
    private final ExecutorService executor;

    private OffTickContext(Arena arena, ExecutorService executor) {
        this.arena    = arena;
        this.executor = executor;
    }

    /** Create a context with {@code threads} worker threads. */
    public static OffTickContext create(int threads) {
        return new OffTickContext(
            Arena.ofShared(),
            Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "lattice-offtick");
                t.setDaemon(true);
                return t;
            })
        );
    }

    /**
     * Off-heap arena for allocating {@code MemorySegment}s shared with native/GPU code.
     * Valid until {@link #close()} is called.
     */
    public Arena arena() { return arena; }

    /** Fenced thread pool for off-tick computation (§4 acceleration-legal zone). */
    public ExecutorService executor() { return executor; }

    @Override
    public void close() {
        executor.shutdown();
        arena.close();
    }
}
