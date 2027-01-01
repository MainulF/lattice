package io.github.mainulf.lattice.mod;

import java.util.List;

/** Commands and lifecycle hooks collected from every mod's init, in mod init order. */
public record ModHooks(List<ModCommand> commands, List<Hook> started, List<Hook> stopping, List<Hook> tickEnd) {

    public record Hook(String modId, LifecycleHandler handler) {}

    public static final ModHooks EMPTY = new ModHooks(List.of(), List.of(), List.of(), List.of());

    public ModHooks {
        commands = List.copyOf(commands);
        started = List.copyOf(started);
        stopping = List.copyOf(stopping);
        tickEnd = List.copyOf(tickEnd);
    }

    /** Run every hook in order; a hook that throws is reported with its mod id and rethrown. */
    public static void fire(List<Hook> hooks, ServerInfo server, String what) {
        for (Hook h : hooks) {
            try {
                h.handler().handle(server);
            } catch (RuntimeException e) {
                throw new IllegalStateException("Mod '" + h.modId() + "' " + what + " hook failed", e);
            }
        }
    }
}
