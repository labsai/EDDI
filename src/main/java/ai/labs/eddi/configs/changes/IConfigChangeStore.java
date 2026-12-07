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
 * the personal data a row holds and keeps the rest.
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
}
