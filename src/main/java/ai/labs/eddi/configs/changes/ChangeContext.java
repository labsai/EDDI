/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

/**
 * Who is changing configuration right now, how, and why: what
 * {@link ConfigChangeRecorder} copies into each row it writes.
 * <p>
 * {@code actor}, {@code origin} and {@code via} are established by the server.
 * {@code client}, {@code note}, {@code changesetId} and {@code restoredFrom}
 * are the caller's claims.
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
 */
public record ChangeContext(String actor, ChangeOrigin origin, String client, String via, String note, String changesetId, Integer restoredFrom,
        Boolean compatible) {

    public static final String SYSTEM_ACTOR = "system";
    public static final String ANONYMOUS_ACTOR = "anonymous";

    /**
     * EDDI itself, with a name for what is writing: a migration, a startup task.
     */
    public static ChangeContext system(String via, String note) {
        return new ChangeContext(SYSTEM_ACTOR, ChangeOrigin.SYSTEM, null, via, note, null, null, null);
    }

    public ChangeContext withOrigin(ChangeOrigin newOrigin, String newVia) {
        return new ChangeContext(actor, newOrigin, client, newVia, note, changesetId, restoredFrom, compatible);
    }

    public ChangeContext withNote(String newNote) {
        return new ChangeContext(actor, origin, client, via, newNote, changesetId, restoredFrom, compatible);
    }

    public ChangeContext withChangesetId(String newChangesetId) {
        return new ChangeContext(actor, origin, client, via, note, newChangesetId, restoredFrom, compatible);
    }

    /**
     * Fields of an inner request that are not part of the forwarded context: what
     * the inner request itself says about a single write, such as the
     * {@code compatible} flag of the agent save it performs.
     */
    public ChangeContext withCompatible(Boolean newCompatible) {
        return new ChangeContext(actor, origin, client, via, note, changesetId, restoredFrom, newCompatible);
    }
}
