package io.github.mainulf.lattice;

import java.util.UUID;

/**
 * Implemented by the patched {@code ItemEntity}: exposes its private {@code target} to
 * {@code src/}, which compiles against unpatched vanilla (where no getter exists).
 */
public interface ItemTargetAccess {
    UUID latticeTarget();

    void latticeSetAge(int age);
}
