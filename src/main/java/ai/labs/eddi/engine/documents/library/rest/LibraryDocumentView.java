/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.QualifiedName;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonFormat.Shape;

import java.time.Instant;

/**
 * A library document as REST shows it — the only shape of one that leaves the
 * server. It carries no owner key, no tenant and no reference of a derived
 * view: the owner key is an identifier of the user, and a view's reference
 * would be a second way in. {@code ref} is the document's own reference, which
 * only its owner is ever shown and which every path of the library authorizes
 * against the caller's owner key.
 * <p>
 * The times are ISO-8601 strings on every surface: declared here, because the
 * MCP tools serialize with a mapper that writes an {@link Instant} as epoch
 * seconds.
 *
 * @param ref
 *            the document's reference, for the paths below
 *            {@code /documentlibrary/documents/{ref}}
 * @param name
 *            its owner-qualified name ({@code mine/<slug>}), as the library
 *            tools name it
 * @param title
 *            the title it was saved with — a user's or an agent's input, or the
 *            file name; never text from inside the document. Data, not markup:
 *            a client renders it as text
 * @param scope
 *            {@code self} (one agent sees it), {@code global} (all of the
 *            user's agents) or, with the team library, {@code team}
 * @param team
 *            {@code null} unless {@code scope} is {@code team}: then the team
 *            space ({@code team:<path>}), as the paths' {@code team} parameter
 *            takes it
 * @param agentId
 *            for {@code self}: the agent that sees it; else {@code null}
 * @param mimeType
 *            its validated MIME type
 * @param sizeBytes
 *            its size
 * @param pageCount
 *            its page count when known
 * @param processingState
 *            the state of the newest background job that reads it
 *            ({@code queued}, {@code running}, {@code ready}, {@code partial},
 *            {@code failed}, {@code cancelled}), or {@code none}
 * @param savedAt
 *            when it entered the library
 * @param lastAccessedAt
 *            when an agent last opened it; retention counts from it
 * @param removedAt
 *            when it was removed (hidden), or {@code null}
 * @param expiresAt
 *            when retention runs out, or {@code null} for never
 * @param contributedBy
 *            {@code null} for a personal document; for a team document the
 *            contributor's display name — shown to the team's members only,
 *            never a user id, {@code null} when the directory has no name
 * @since 6.8.0
 */
public record LibraryDocumentView(String ref, String name, String title, String scope, String team, String agentId, String mimeType,
        long sizeBytes, Integer pageCount, String processingState, @JsonFormat(shape = Shape.STRING) Instant savedAt,
        @JsonFormat(shape = Shape.STRING) Instant lastAccessedAt, @JsonFormat(shape = Shape.STRING) Instant removedAt,
        @JsonFormat(shape = Shape.STRING) Instant expiresAt, String contributedBy) {

    /**
     * The view of a personal library document.
     *
     * @param processingState
     *            see the record's parameter
     * @param expiresAt
     *            see the record's parameter
     */
    public static LibraryDocumentView personal(LibraryEntry entry, String processingState, Instant expiresAt) {
        DocumentLibraryService.Scope scope = DocumentLibraryService.scopeOf(entry);
        return new LibraryDocumentView(entry.storageRef(), DocumentLibraryService.nameOf(entry).format(), entry.title(), scope.wire(),
                null, scope == DocumentLibraryService.Scope.SELF ? entry.agentScope() : null, entry.mimeType(), entry.sizeBytes(),
                entry.pageCount(), processingState, entry.savedAt(), entry.lastAccessedAt(), entry.removedAt(), expiresAt, null);
    }

    /**
     * The view of a team library document.
     *
     * @param team
     *            the team whose library holds it
     * @param contributedBy
     *            the contributor's display name, or {@code null} — always
     *            {@code null} for a caller who is not a member of the team
     */
    public static LibraryDocumentView team(LibraryEntry entry, TeamSpace team, String processingState, Instant expiresAt,
                                           String contributedBy) {
        return new LibraryDocumentView(entry.storageRef(), new QualifiedName(QualifiedName.Kind.TEAM, team.path(), entry.slug()).format(),
                entry.title(), "team", team.spaceId(), null, entry.mimeType(), entry.sizeBytes(), entry.pageCount(), processingState,
                entry.savedAt(), entry.lastAccessedAt(), entry.removedAt(), expiresAt, contributedBy);
    }
}
