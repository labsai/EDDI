/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * One row of the configuration change log: who changed which resource version,
 * when, how and why.
 * <p>
 * Rows are append-only and outlive the resource they describe, a permanent
 * delete included. See {@code docs/config-change-history.md}.
 *
 * @param id
 *            row id, assigned by the store
 * @param resourceType
 *            the {@code eddi://} authority, e.g. {@code ai.labs.agent}
 * @param resourceId
 *            the resource id
 * @param resourceVersion
 *            the resource version the event produced or touched (never the
 *            descriptor row's own version)
 * @param kind
 *            what happened
 * @param at
 *            server time of the event, millisecond precision
 * @param actor
 *            the principal, {@code anonymous} with authentication off, or
 *            {@code system}
 * @param origin
 *            how the change arrived, server-established
 * @param client
 *            the {@code X-EDDI-Client} value: the caller's claim, display only
 * @param via
 *            optional detail: MCP tool, sync source, migration name
 * @param note
 *            the reason the author gave, or {@code null}
 * @param changesetId
 *            groups the rows of one action; the caller's claim, used only to
 *            group rows of the same actor
 * @param basedOnVersion
 *            for an update, the version it started from
 * @param restoredFrom
 *            the version the caller says the content was copied from
 * @param compatible
 *            for an agent version, the {@code compatible} flag of the save
 */
public record ConfigChange(String id, String resourceType, String resourceId, Integer resourceVersion, ChangeKind kind, Instant at, String actor,
        ChangeOrigin origin, String client, String via, String note, String changesetId, Integer basedOnVersion, Integer restoredFrom,
        Boolean compatible) {

    /** Millisecond precision on every instance, as both stores keep it. */
    public ConfigChange {
        at = at == null ? null : at.truncatedTo(ChronoUnit.MILLIS);
    }

    public ConfigChange withId(String newId) {
        return new ConfigChange(newId, resourceType, resourceId, resourceVersion, kind, at, actor, origin, client, via, note, changesetId,
                basedOnVersion, restoredFrom, compatible);
    }
}
