/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * The append-only configuration change log, with a MongoDB and a PostgreSQL
 * implementation selected by {@code DataStoreProducers}.
 * <p>
 * There is deliberately no update and no delete: a row is written once, after
 * the descriptor write it describes succeeded, and outlives its resource. The
 * one exception is GDPR erasure ({@link #pseudonymizeActor}), which rewrites
 * the personal data a row holds and keeps the rest ({@link #pseudonymizeActor},
 * and {@link #pseudonymizeRow} for a row stored while an erasure ran).
 * <p>
 * <b>Actors.</b> An actor is matched exactly, so it must be stored exactly.
 * PostgreSQL replaces U+0000 and unpaired UTF-16 surrogates with U+FFFD in
 * every bound value, which would make {@code "a<NUL>"} and {@code "a"} followed
 * by U+FFFD one actor: an export or an erasure of one would reach the other's
 * rows. Both backends therefore refuse such an actor
 * ({@link #isStorableActor}): an append throws, and a read or a rewrite by it
 * finds nothing, as no row can be stored under it.
 */
public interface IConfigChangeStore {

    /** A resource version, as a key for {@link #forVersions}. */
    record VersionRef(String resourceId, int resourceVersion) {
    }

    /**
     * Appends a row; the store assigns its id.
     *
     * @return the stored row, with its id
     */
    ConfigChange append(ConfigChange change);

    /**
     * {@link #append} under an id the caller chose, unless a row with that id
     * exists. One atomic insert against the primary key, so of concurrent callers,
     * on any node, one stores the row.
     * <p>
     * A chosen id says nothing about when the row was stored: among rows of the
     * same millisecond such a row does not sort by insertion in {@link #history}
     * and {@link #latestFor}.
     *
     * @param id
     *            24 hexadecimal characters
     * @return the stored row, or {@code null} when the id was taken
     */
    ConfigChange appendIfAbsent(String id, ConfigChange change);

    /**
     * One resource's rows, newest first.
     *
     * @param offset
     *            rows to skip
     * @param limit
     *            at most this many rows; must be positive
     */
    List<ConfigChange> history(String resourceId, int offset, int limit);

    /** Every row recorded for any of these resource versions. */
    List<ConfigChange> forVersions(Collection<VersionRef> versions);

    /** The newest row of each resource id that has one. */
    Map<String, ConfigChange> latestFor(Collection<String> resourceIds);

    /**
     * The rows {@code actor} wrote, newest first, for a GDPR export.
     *
     * @param limit
     *            at most this many rows; must be positive
     */
    List<ConfigChange> byActor(String actor, int limit);

    /**
     * GDPR erasure: every row {@code actor} wrote names {@code pseudonym} as its
     * actor from now on and loses its note, the text that person wrote. What was
     * changed, when and how stays.
     *
     * @return the number of rows rewritten
     */
    long pseudonymizeActor(String actor, String pseudonym);

    /**
     * GDPR erasure of one row: when the row {@code id} still names {@code actor},
     * it names {@code pseudonym} from now on and loses its note. For a write that
     * stored its row while an erasure of its actor ran, after the erasure's
     * {@link #pseudonymizeActor} pass.
     *
     * @return whether the row was rewritten
     */
    boolean pseudonymizeRow(String id, String actor, String pseudonym);

    /**
     * Whether {@code actor} is stored and matched exactly on both backends: no
     * U+0000 and no unpaired UTF-16 surrogate (see the class comment). {@code null}
     * is storable.
     */
    static boolean isStorableActor(String actor) {
        if (actor == null) {
            return true;
        }
        for (int i = 0; i < actor.length(); i++) {
            char c = actor.charAt(i);
            if (c == '\u0000') {
                return false;
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= actor.length() || !Character.isLowSurrogate(actor.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Throws for an actor {@link #isStorableActor} refuses.
     *
     * @throws IllegalArgumentException
     *             for such an actor
     */
    static void requireStorableActor(String actor) {
        if (!isStorableActor(actor)) {
            throw new IllegalArgumentException("A config change actor must not contain U+0000 or an unpaired surrogate");
        }
    }
}
