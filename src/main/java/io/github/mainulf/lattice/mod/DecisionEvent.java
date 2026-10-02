package io.github.mainulf.lattice.mod;

import java.util.regex.Pattern;

/**
 * Typed key of a §2.8 decision event: {@code C} is the context the publisher passes, {@code T}
 * the value handlers transform (a {@code Boolean} for cancellation). Identity is the
 * {@code namespace:name} id, so two mods can share an event by constructing equal keys.
 */
public record DecisionEvent<C, T>(String id) {
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]*:[a-z][a-z0-9_]*");

    public DecisionEvent {
        if (id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Bad decision event id '" + id + "' (want " + ID + ")");
        }
    }

    public static <C, T> DecisionEvent<C, T> of(String id) { return new DecisionEvent<>(id); }
}
