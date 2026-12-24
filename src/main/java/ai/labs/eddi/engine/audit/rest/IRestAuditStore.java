/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.rest;

import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.model.AuditVerificationReport;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.List;

/**
 * Read-only REST API for the immutable audit ledger, including the integrity
 * sweep that turns the stored HMACs into something an auditor can actually
 * check.
 *
 * @since 6.0.0
 */
@Path("/auditstore")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Security / Audit Trail", description = "Immutable audit ledger queries")
@RolesAllowed("eddi-admin")
public interface IRestAuditStore {

    /**
     * Get the audit trail for a specific conversation.
     *
     * @param conversationId
     *            the conversation to query
     * @param skip
     *            number of entries to skip (default: 0)
     * @param limit
     *            maximum entries to return (default: 100, at most 1000)
     * @return list of audit entries, newest first
     */
    @GET
    @Path("/{conversationId}")
    List<AuditEntry> getAuditTrail(@PathParam("conversationId") String conversationId, @QueryParam("skip")
    @DefaultValue("0") int skip,
                                   @QueryParam("limit")
                                   @DefaultValue("100") int limit);

    /**
     * Get the audit trail for a specific agent.
     *
     * @param agentId
     *            the Agent identifier
     * @param agentVersion
     *            the Agent version (optional, null = all versions)
     * @param skip
     *            number of entries to skip (default: 0)
     * @param limit
     *            maximum entries to return (default: 100, at most 1000)
     * @return list of audit entries, newest first
     */
    @GET
    @Path("/agent/{agentId}")
    List<AuditEntry> getAuditTrailByAgent(@PathParam("agentId") String agentId, @QueryParam("agentVersion") Integer agentVersion,
                                          @QueryParam("skip")
                                          @DefaultValue("0") int skip,
                                          @QueryParam("limit")
                                          @DefaultValue("100") int limit);

    /**
     * List the administrative actions recorded by {@code AdminActionAuditFilter}:
     * every mutating REST request outside the chat APIs, with its caller, method,
     * path, endpoint and response status — newest first. The literal
     * {@code /admin-actions} segment takes precedence over the
     * {@code /{conversationId}} template in JAX-RS matching, so it is never read as
     * a conversation id.
     *
     * @param actor
     *            only the actions of this principal (optional)
     * @param skip
     *            number of entries to skip (default: 0)
     * @param limit
     *            maximum entries to return (default: 100, at most 1000)
     * @return administrative-action records, newest first
     */
    @GET
    @Path("/admin-actions")
    List<AuditEntry> getAdminActions(@QueryParam("actor") String actor, @QueryParam("skip")
    @DefaultValue("0") int skip,
                                     @QueryParam("limit")
                                     @DefaultValue("100") int limit);

    /**
     * List the team-library records: every operation on a team's document library —
     * who added, opened, searched, downloaded, shared, removed, restored or moved a
     * document, or changed a team's settings — newest first. These records have no
     * conversation and no agent, so neither of the trail lookups above reaches
     * them. The filters combine; the store applies them before it pages.
     *
     * @param actor
     *            only what this principal did (optional)
     * @param document
     *            only the records of the document with this storage reference
     *            (optional). A record never holds the reference; the server
     *            computes the {@code documentId} the record carries instead
     * @param documentId
     *            only the records that carry this {@code documentId}, as another
     *            record shows it: 32 hexadecimal digits (optional). 400 for
     *            anything else, or when {@code document} is given too and names
     *            another document
     * @param skip
     *            number of entries to skip (default: 0)
     * @param limit
     *            maximum entries to return (default: 100, at most 1000)
     * @return team-library records, newest first
     */
    @GET
    @Path("/document-library")
    List<AuditEntry> getDocumentLibraryRecords(@QueryParam("actor") String actor, @QueryParam("document") String document,
                                               @QueryParam("documentId") String documentId,
                                               @QueryParam("skip")
                                               @DefaultValue("0") int skip,
                                               @QueryParam("limit")
                                               @DefaultValue("100") int limit);

    /**
     * Get the number of audit entries for a conversation.
     *
     * @param conversationId
     *            the conversation to count
     * @return the entry count
     */
    @GET
    @Path("/{conversationId}/count")
    long getEntryCount(@PathParam("conversationId") String conversationId);

    /**
     * Verify the integrity of a conversation's audit trail: recompute every entry's
     * HMAC, check its agent signature (or its absence) where the HMAC verified, and
     * check the per-conversation sequence for gaps. An agent signature that cannot
     * vouch for an entry counts in
     * {@link AuditVerificationReport#agentSignatureUnproven()}, not as tampering;
     * see audit-ledger.md#agent-signatures for the statuses.
     * <p>
     * Note the path is {@code /verify/{conversationId}} rather than
     * {@code /{conversationId}/verify} so it cannot be shadowed by, or shadow, the
     * {@code /{conversationId}} trail lookup.
     *
     * @param conversationId
     *            the conversation to verify
     * @param skip
     *            number of entries to skip (pagination). A non-zero skip makes the
     *            chain check report the range's own continuity only — the run can
     *            then not be anchored at sequence 0, so a deleted <em>first</em>
     *            entry is invisible on a paginated sweep
     * @param limit
     *            maximum entries to verify (default: 1000, hard ceiling 10 000). A
     *            non-positive value falls back to the default, it does not mean
     *            "unbounded"
     * @return per-entry HMAC and agent-signature status plus the chain verdict
     */
    @GET
    @Path("/verify/{conversationId}")
    AuditVerificationReport verifyConversation(@PathParam("conversationId") String conversationId,
                                               @QueryParam("skip")
                                               @DefaultValue("0") int skip,
                                               @QueryParam("limit")
                                               @DefaultValue("1000") int limit);

    /**
     * Verify the integrity of an agent's audit entries. Spans many conversations,
     * so each entry's HMAC and agent signature are checked, as for
     * {@link #verifyConversation}, but not the chain — the chain verdict is
     * {@code NOT_APPLICABLE}.
     *
     * @param agentId
     *            the Agent identifier
     * @param agentVersion
     *            the Agent version (optional, null = all versions)
     * @param skip
     *            number of entries to skip
     * @param limit
     *            maximum entries to verify (default: 1000, hard ceiling 10 000). A
     *            non-positive value falls back to the default
     * @return per-entry HMAC and agent-signature status
     */
    @GET
    @Path("/verify/agent/{agentId}")
    AuditVerificationReport verifyAgent(@PathParam("agentId") String agentId, @QueryParam("agentVersion") Integer agentVersion,
                                        @QueryParam("skip")
                                        @DefaultValue("0") int skip,
                                        @QueryParam("limit")
                                        @DefaultValue("1000") int limit);

    /**
     * Verify the integrity of the team-library records
     * {@link #getDocumentLibraryRecords} lists, under the same filters. They are
     * signed like every other entry but take no chain position, so the chain
     * verdict is {@code NOT_APPLICABLE}: an altered record is found, a deleted one
     * is not (a checkpoint finds it).
     *
     * @param skip
     *            number of entries to skip
     * @param limit
     *            maximum entries to verify (default: 1000, hard ceiling 10 000). A
     *            non-positive value falls back to the default
     * @return per-entry HMAC status
     */
    @GET
    @Path("/verify/document-library")
    AuditVerificationReport verifyDocumentLibraryRecords(@QueryParam("actor") String actor, @QueryParam("document") String document,
                                                         @QueryParam("documentId") String documentId,
                                                         @QueryParam("skip")
                                                         @DefaultValue("0") int skip,
                                                         @QueryParam("limit")
                                                         @DefaultValue("1000") int limit);

    /**
     * Verify the integrity of the administrative-action records
     * {@link #getAdminActions} lists, as {@link #verifyDocumentLibraryRecords} does
     * for the team library's.
     *
     * @param actor
     *            only the actions of this principal (optional)
     * @param skip
     *            number of entries to skip
     * @param limit
     *            maximum entries to verify (default: 1000, hard ceiling 10 000). A
     *            non-positive value falls back to the default
     * @return per-entry HMAC status
     */
    @GET
    @Path("/verify/admin-actions")
    AuditVerificationReport verifyAdminActions(@QueryParam("actor") String actor, @QueryParam("skip")
    @DefaultValue("0") int skip,
                                               @QueryParam("limit")
                                               @DefaultValue("1000") int limit);
}
