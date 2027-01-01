package io.github.mainulf.lattice.ecs;

/**
 * What an entity is (§3 entity API). Lattice mirrors it onto every entity the live server ticks
 * when mods are loaded, so a mod system can select by kind: {@code type} is the registry id
 * (e.g. {@code "minecraft:zombie"}), {@code flags} the coarse categories below.
 */
public record EntityKind(String type, int flags) implements Component {
    public static final int ITEM    = 1;
    public static final int LIVING  = 2;
    public static final int PLAYER  = 4;
    public static final int MOB     = 8;
    public static final int MONSTER = 16;

    public boolean is(int flag) { return (flags & flag) != 0; }
}
