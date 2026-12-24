/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * One row of a resource's change history as a caller may read it, see
 * {@link ConfigChangeHistory}. A field the caller may not see, and one the row
 * does not have, is absent; {@code redacted} tells the two apart.
 *
 * @param resourceVersion
 *            the resource version the event produced or touched, or
 *            {@code null} when the row names none
 * @param kind
 *            what happened
 * @param at
 *            server time of the event
 * @param origin
 *            how the change arrived, server-established
 * @param actorLabel
 *            who made it, for display: the name the user directory knows the
 *            person by, {@code anonymous} (authentication was off),
 *            {@code system} (EDDI itself), or {@code null} when the directory
 *            does not know the person
 * @param actor
 *            the raw principal; administrators only
 * @param note
 *            the reason the author gave: their own words, never markup
 * @param client
 *            the tool the caller said it was
 * @param via
 *            MCP tool, sync source or migration name
 * @param changesetId
 *            groups the rows of one action
 * @param basedOnVersion
 *            for an update, the version it started from
 * @param restoredFrom
 *            the version the caller said the content was copied from
 * @param compatible
 *            for an agent save, its {@code compatible} flag
 * @param redacted
 *            true when the caller may read the resource but not edit it, so the
 *            note and the other details are withheld whether or not the row has
 *            them
 * @param syntheticActor
 *            {@code system} or {@code anonymous} when the row's author is one
 *            of the server's own markers and not a person; absent for a person,
 *            whatever their display name
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ConfigChangeView(Integer resourceVersion, ChangeKind kind, Instant at, ChangeOrigin origin, String actorLabel, String actor,
        String note, String client, String via, String changesetId, Integer basedOnVersion, Integer restoredFrom, Boolean compatible,
        boolean redacted, String syntheticActor) {
}
