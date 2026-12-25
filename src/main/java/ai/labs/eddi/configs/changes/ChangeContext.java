/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Who is changing configuration right now, how, and why: what
 * {@link ConfigChangeRecorder} copies into each row it writes.
 * <p>
 * {@code actor}, {@code origin}, {@code via} and {@code admittedAt} are
 * established by the server. {@code client}, {@code note}, {@code changesetId}
 * and {@code restoredFrom} are the caller's claims.
 *
 * @param actor
 *            principal, {@code anonymous} or {@code system}
 * @param origin
 *            how the change arrived
 * @param client
 *            the {@code X-EDDI-Client} value, or {@code null}
 * @param via
 *            optional detail: MCP tool, sync source, migration, parent agent
 * @param note
 *            the author's reason, or {@code null}
 * @param changesetId
 *            groups the rows of one action
 * @param restoredFrom
 *            the version the caller says the content was copied from, or
 *            {@code null}
 * @param compatible
 *            the {@code compatible} flag of an agent save, or {@code null}
 * @param admittedAt
 *            when the work that writes was admitted: the REST request reached
 *            {@code ConfigChangeRequestFilter}, or the context was derived for
 *            an MCP tool call, a cascade or a dynamic agent. Carried,
 *            unchanged, into derived contexts and across the loopback, so it is
 *            the time of the outermost request. {@link ConfigChangeRecorder}
 *            checks erasure against it rather than against the row's own,
 *            later, time. {@code null} when unknown: the recorder then uses the
 *            row's time
 */
public record ChangeContext(String actor, ChangeOrigin origin, String client, String via, String note, String changesetId, Integer restoredFrom,
        Boolean compatible, Instant admittedAt) {

    /** A context whose admission time is not known (see {@code admittedAt}). */
    public ChangeContext(String actor, ChangeOrigin origin, String client, String via, String note, String changesetId, Integer restoredFrom,
            Boolean compatible) {
        this(actor, origin, client, via, note, changesetId, restoredFrom, compatible, null);
    }

    /** Now, at the precision the change log stores. */
    public static Instant admittedNow() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    public static final String SYSTEM_ACTOR = "system";
    public static final String ANONYMOUS_ACTOR = "anonymous";

    /**
     * Whether {@code actor} names no person. {@code system} and {@code anonymous}
     * stand for every unattributed write, so an erasure or export request for
     * either must neither rewrite nor return what they did.
     */
    public static boolean isNoPerson(String actor) {
        return actor == null || actor.isBlank() || SYSTEM_ACTOR.equals(actor) || ANONYMOUS_ACTOR.equals(actor);
    }

    /**
     * EDDI itself, with a name for what is writing: a migration, a startup task.
     */
    public static ChangeContext system(String via, String note) {
        return new ChangeContext(SYSTEM_ACTOR, ChangeOrigin.SYSTEM, null, via, note, null, null, null);
    }

    public ChangeContext withOrigin(ChangeOrigin newOrigin, String newVia) {
        return new ChangeContext(actor, newOrigin, client, newVia, note, changesetId, restoredFrom, compatible, admittedAt);
    }

    public ChangeContext withNote(String newNote) {
        return new ChangeContext(actor, origin, client, via, newNote, changesetId, restoredFrom, compatible, admittedAt);
    }

    public ChangeContext withChangesetId(String newChangesetId) {
        return new ChangeContext(actor, origin, client, via, note, newChangesetId, restoredFrom, compatible, admittedAt);
    }

    public ChangeContext withAdmittedAt(Instant newAdmittedAt) {
        return new ChangeContext(actor, origin, client, via, note, changesetId, restoredFrom, compatible, newAdmittedAt);
    }

    /**
     * Fields of an inner request that are not part of the forwarded context: what
     * the inner request itself says about a single write, such as the
     * {@code compatible} flag of the agent save it performs.
     */
    public ChangeContext withCompatible(Boolean newCompatible) {
        return new ChangeContext(actor, origin, client, via, note, changesetId, restoredFrom, newCompatible, admittedAt);
    }
}
