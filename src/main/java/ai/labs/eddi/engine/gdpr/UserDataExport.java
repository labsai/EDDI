/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.configs.groups.model.SharedArtifact;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Full export of all user data (GDPR Art. 15/20 — Right of Access /
 * Portability).
 *
 * @param userId
 *            the user whose data is exported
 * @param exportedAt
 *            timestamp of the export
 * @param memories
 *            all persistent memory entries
 * @param conversations
 *            conversation summaries with chat history
 * @param managedConversations
 *            all managed (intent-based) conversation mappings
 * @param auditEntries
 *            processing records from the audit ledger (capped at 10,000)
 * @param attachments
 *            attachment metadata for all of the user's conversations (including
 *            any beyond the conversation export cap), and for the exported
 *            group discussions and the member conversations those created
 * @param totalConversations
 *            how many conversations the user has — <em>not</em> necessarily
 *            {@code conversations.size()}, see {@code conversationsTruncated}
 * @param conversationsTruncated
 *            true when the per-request conversation cap bit, so this bundle is
 *            <strong>incomplete</strong>. Handing a data subject an Art. 15/20
 *            bundle that silently omits conversations is the same class of
 *            misreporting the erasure half of this API answers 207 for, so the
 *            cap is stated in the payload and not only in the server log. It is
 *            <em>one</em> of the reasons a bundle can be incomplete — see
 *            {@link #complete()} for the whole answer.
 * @param failedConversationIds
 *            conversations the exporter could not load, so they are
 *            <strong>absent</strong> from {@code conversations}. Kept separate
 *            from {@code conversationsTruncated}, which stays the per-request
 *            cap's own signal: a snapshot that failed to load used to be logged
 *            at WARN and dropped while every completeness marker in the payload
 *            still said the bundle was whole, so a DPO handed the data subject
 *            an Art. 15 answer the code knew was short. Counts against
 *            {@link #complete()}.
 * @param connectionGrants
 *            the OAuth accounts the user linked through connections — metadata
 *            only (connection, status, scopes, dates). Token material is never
 *            exported: it is a credential, not the user's data, and the
 *            ciphertext is meaningless outside this deployment.
 * @param additionalData
 *            what each {@link IGdprParticipant} holds on the user — the user
 *            directory entry, workspace notifications — keyed by the
 *            participant's name. Empty when none of them holds anything
 * @param groupConversations
 *            the group discussions the user started: the question and the
 *            transcript, capped like the conversations
 * @param groupConversationsTruncated
 *            true when that cap bit — the bundle is then incomplete
 * @param sharedArtifacts
 *            the shared artifacts of the user's discussions (I17), with their
 *            revision history, capped
 * @param sharedArtifactsTruncated
 *            true when that cap bit — the bundle is then incomplete
 * @param failedCategories
 *            sections a store error left empty or incomplete, by the name of
 *            the section; exporting again may fill them. Counts against
 *            {@link #complete()}
 * @param notices
 *            what the caller must act on although nothing failed — data a
 *            participant deliberately did not export (an unverified directory
 *            e-mail address, say) and the remedy, each prefixed with the
 *            participant's name; never an identifier. Does not affect
 *            {@link #complete()}
 * @param auditEntriesTruncated
 *            true when the user has more audit entries than the cap, so
 *            {@code auditEntries} holds only the newest — the bundle is then
 *            incomplete
 * @param evidenceSheets
 *            the evidence sheets the user's discussions created (claims and
 *            sources; other teams' usage records are left out), capped
 * @param evidenceSheetsTruncated
 *            true when that cap bit - the bundle is then incomplete
 *
 * @author ginccc
 * @since 6.0.0
 */
public record UserDataExport(
        String userId,
        Instant exportedAt,
        List<UserMemoryEntry> memories,
        List<ConversationExportEntry> conversations,
        List<UserConversation> managedConversations,
        List<AuditExportEntry> auditEntries,
        List<AttachmentExportEntry> attachments,
        int totalConversations,
        boolean conversationsTruncated,
        List<String> failedConversationIds,
        List<ConnectionGrantExportEntry> connectionGrants,
        Map<String, Object> additionalData,
        List<GroupConversationExportEntry> groupConversations,
        boolean groupConversationsTruncated,
        List<SharedArtifactExportEntry> sharedArtifacts,
        boolean sharedArtifactsTruncated,
        List<String> failedCategories,
        List<String> notices,
        boolean auditEntriesTruncated,
        List<EvidenceSheetExportEntry> evidenceSheets,
        boolean evidenceSheetsTruncated) {

    /** The shape that predates the evidence sheet section: none. */
    public UserDataExport(String userId, Instant exportedAt, List<UserMemoryEntry> memories,
            List<ConversationExportEntry> conversations, List<UserConversation> managedConversations,
            List<AuditExportEntry> auditEntries, List<AttachmentExportEntry> attachments,
            int totalConversations, boolean conversationsTruncated, List<String> failedConversationIds,
            List<ConnectionGrantExportEntry> connectionGrants, Map<String, Object> additionalData,
            List<GroupConversationExportEntry> groupConversations, boolean groupConversationsTruncated,
            List<SharedArtifactExportEntry> sharedArtifacts, boolean sharedArtifactsTruncated, List<String> failedCategories,
            List<String> notices, boolean auditEntriesTruncated) {
        this(userId, exportedAt, memories, conversations, managedConversations, auditEntries, attachments, totalConversations,
                conversationsTruncated, failedConversationIds, connectionGrants, additionalData, groupConversations,
                groupConversationsTruncated, sharedArtifacts, sharedArtifactsTruncated, failedCategories, notices, auditEntriesTruncated,
                List.of(), false);
    }

    /**
     * Backward-compatible constructor for the shape that predates
     * {@code auditEntriesTruncated} — not truncated.
     */
    public UserDataExport(String userId, Instant exportedAt, List<UserMemoryEntry> memories,
            List<ConversationExportEntry> conversations, List<UserConversation> managedConversations,
            List<AuditExportEntry> auditEntries, List<AttachmentExportEntry> attachments,
            int totalConversations, boolean conversationsTruncated, List<String> failedConversationIds,
            List<ConnectionGrantExportEntry> connectionGrants, Map<String, Object> additionalData,
            List<GroupConversationExportEntry> groupConversations, boolean groupConversationsTruncated,
            List<SharedArtifactExportEntry> sharedArtifacts, boolean sharedArtifactsTruncated, List<String> failedCategories,
            List<String> notices) {
        this(userId, exportedAt, memories, conversations, managedConversations, auditEntries, attachments, totalConversations,
                conversationsTruncated, failedConversationIds, connectionGrants, additionalData, groupConversations,
                groupConversationsTruncated, sharedArtifacts, sharedArtifactsTruncated, failedCategories, notices, false);
    }

    /**
     * Backward-compatible constructor for the shape that predates {@code notices} —
     * none.
     */
    public UserDataExport(String userId, Instant exportedAt, List<UserMemoryEntry> memories,
            List<ConversationExportEntry> conversations, List<UserConversation> managedConversations,
            List<AuditExportEntry> auditEntries, List<AttachmentExportEntry> attachments,
            int totalConversations, boolean conversationsTruncated, List<String> failedConversationIds,
            List<ConnectionGrantExportEntry> connectionGrants, Map<String, Object> additionalData,
            List<GroupConversationExportEntry> groupConversations, boolean groupConversationsTruncated,
            List<SharedArtifactExportEntry> sharedArtifacts, boolean sharedArtifactsTruncated, List<String> failedCategories) {
        this(userId, exportedAt, memories, conversations, managedConversations, auditEntries, attachments, totalConversations,
                conversationsTruncated, failedConversationIds, connectionGrants, additionalData, groupConversations,
                groupConversationsTruncated, sharedArtifacts, sharedArtifactsTruncated, failedCategories, List.of());
    }

    public UserDataExport {
        failedConversationIds = failedConversationIds == null ? List.of() : List.copyOf(failedConversationIds);
        connectionGrants = connectionGrants == null ? List.of() : List.copyOf(connectionGrants);
        additionalData = additionalData == null ? Map.of() : Map.copyOf(additionalData);
        groupConversations = groupConversations == null ? List.of() : List.copyOf(groupConversations);
        sharedArtifacts = sharedArtifacts == null ? List.of() : List.copyOf(sharedArtifacts);
        failedCategories = failedCategories == null ? List.of() : List.copyOf(failedCategories);
        notices = notices == null ? List.of() : List.copyOf(notices);
        evidenceSheets = evidenceSheets == null ? List.of() : List.copyOf(evidenceSheets);
    }

    /**
     * Backward-compatible constructor for the shape that predates the group
     * conversation and shared artifact sections — neither is present.
     */
    public UserDataExport(String userId, Instant exportedAt, List<UserMemoryEntry> memories,
            List<ConversationExportEntry> conversations, List<UserConversation> managedConversations,
            List<AuditExportEntry> auditEntries, List<AttachmentExportEntry> attachments,
            int totalConversations, boolean conversationsTruncated, List<String> failedConversationIds,
            List<ConnectionGrantExportEntry> connectionGrants, Map<String, Object> additionalData) {
        this(userId, exportedAt, memories, conversations, managedConversations, auditEntries, attachments,
                totalConversations, conversationsTruncated, failedConversationIds, connectionGrants, additionalData,
                List.of(), false, List.of(), false, List.of());
    }

    /**
     * Backward-compatible constructor for the shape that predates
     * {@link IGdprParticipant} sections.
     */
    public UserDataExport(String userId, Instant exportedAt, List<UserMemoryEntry> memories,
            List<ConversationExportEntry> conversations, List<UserConversation> managedConversations,
            List<AuditExportEntry> auditEntries, List<AttachmentExportEntry> attachments,
            int totalConversations, boolean conversationsTruncated, List<String> failedConversationIds,
            List<ConnectionGrantExportEntry> connectionGrants) {
        this(userId, exportedAt, memories, conversations, managedConversations, auditEntries, attachments,
                totalConversations, conversationsTruncated, failedConversationIds, connectionGrants, Map.of());
    }

    /**
     * Backward-compatible constructor for the shape that predates connection-grant
     * export.
     */
    public UserDataExport(String userId, Instant exportedAt, List<UserMemoryEntry> memories,
            List<ConversationExportEntry> conversations, List<UserConversation> managedConversations,
            List<AuditExportEntry> auditEntries, List<AttachmentExportEntry> attachments,
            int totalConversations, boolean conversationsTruncated, List<String> failedConversationIds) {
        this(userId, exportedAt, memories, conversations, managedConversations, auditEntries, attachments,
                totalConversations, conversationsTruncated, failedConversationIds, List.of(), Map.of());
    }

    /**
     * Backward-compatible constructor for the shape that predates the
     * failed-conversation list — every conversation the bundle carries is one that
     * loaded.
     */
    public UserDataExport(String userId, Instant exportedAt, List<UserMemoryEntry> memories,
            List<ConversationExportEntry> conversations, List<UserConversation> managedConversations,
            List<AuditExportEntry> auditEntries, List<AttachmentExportEntry> attachments,
            int totalConversations, boolean conversationsTruncated) {
        this(userId, exportedAt, memories, conversations, managedConversations, auditEntries, attachments,
                totalConversations, conversationsTruncated, List.of());
    }

    /**
     * Backward-compatible constructor without attachment metadata.
     */
    public UserDataExport(String userId, Instant exportedAt, List<UserMemoryEntry> memories,
            List<ConversationExportEntry> conversations, List<UserConversation> managedConversations,
            List<AuditExportEntry> auditEntries) {
        this(userId, exportedAt, memories, conversations, managedConversations, auditEntries, List.of());
    }

    /**
     * Backward-compatible constructor for the shape that predates the truncation
     * marker — reports the bundle as complete, carrying every conversation it
     * holds.
     */
    public UserDataExport(String userId, Instant exportedAt, List<UserMemoryEntry> memories,
            List<ConversationExportEntry> conversations, List<UserConversation> managedConversations,
            List<AuditExportEntry> auditEntries, List<AttachmentExportEntry> attachments) {
        this(userId, exportedAt, memories, conversations, managedConversations, auditEntries, attachments,
                conversations == null ? 0 : conversations.size(), false);
    }

    /**
     * The section a participant contributes when its export failed — present, so
     * the bundle says what it is missing, and counted by {@link #complete()}.
     */
    public static final Map<String, Object> EXPORT_FAILED = Map.of("exportFailed", true);

    /**
     * The key a participant's section sets to {@code true} when it holds more than
     * it exported — the section is then a capped extract, and counted by
     * {@link #complete()}.
     */
    public static final String SECTION_TRUNCATED = "truncated";

    /**
     * Personal-data categories this exporter does not reach yet, named as the
     * erasure cascade names them in {@code GdprDeletionResult}.
     * <p>
     * The two halves of the feature disagree about what the user's data is:
     * {@code deleteUserData} erases schedules and HITL tool journal entries as this
     * user's personal data, and the export omits both (closing the gap needs
     * read-by-user methods those stores do not have — see {@code IRestGdprAdmin}).
     * Group discussion transcripts and shared artifacts were on this list too and
     * are exported now. Until the rest is closed, the omission is part of the
     * answer rather than a footnote in the interface Javadoc: a data subject whose
     * data lives only in these categories would otherwise be handed an empty bundle
     * described as complete.
     * <p>
     * {@code teamDocuments}: documents the user added to a team's library belong to
     * the team, so this bundle does not list them. They are named here, for every
     * user, because an operator answering the request has to know that this copy of
     * the user's contribution exists elsewhere.
     */
    public static final List<String> OMITTED_CATEGORIES = List.of("schedules", "journalEntries", "teamDocuments");

    /**
     * The categories this bundle is known not to cover.
     * <p>
     * Annotated for the reason {@code GdprDeletionResult.complete()} is: a derived
     * method is neither a record component nor a bean getter, so Jackson would
     * leave it out of the REST entity while {@code McpGdprTools} puts it into the
     * MCP payload explicitly, and a client written against one surface would read
     * null from the other. {@code READ_ONLY} keeps it out of deserialization, where
     * the canonical constructor has no matching component.
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public List<String> omittedCategories() {
        return OMITTED_CATEGORIES;
    }

    /**
     * Whether this bundle covers everything EDDI holds on the user.
     * <p>
     * {@code conversationsTruncated} used to be the only completeness signal, so a
     * user with fewer conversations than the cap got a bundle described as complete
     * however many whole categories were missing from it — and a user whose data
     * lives <em>only</em> in {@link #OMITTED_CATEGORIES} got an empty one. A DPO
     * answering an Art. 15/20 request needs the honest answer, so the omitted
     * categories count against completeness exactly as the cap does. False until
     * the remaining stores are exportable.
     * <p>
     * {@link #failedConversationIds()} counts too, and for the same reason: a
     * conversation the exporter could not load is missing from the bundle whether
     * the cap or a failed read is why. That third term is masked today by the
     * omitted categories always being non-empty — it becomes the load-bearing one
     * the moment the remaining exporters land. So do the audit, group-conversation
     * and shared-artifact caps and {@link #failedCategories()}.
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public boolean complete() {
        return !conversationsTruncated && failedConversationIds.isEmpty() && omittedCategories().isEmpty()
                && !additionalData.containsValue(EXPORT_FAILED) && !groupConversationsTruncated && !sharedArtifactsTruncated
                && !auditEntriesTruncated && !evidenceSheetsTruncated
                && failedCategories.isEmpty() && additionalData.values().stream().noneMatch(UserDataExport::isSectionTruncated);
    }

    /**
     * Whether a participant's section is a capped extract (see
     * {@link #SECTION_TRUNCATED}).
     */
    public static boolean isSectionTruncated(Object section) {
        return section instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get(SECTION_TRUNCATED));
    }

    /**
     * Attachment metadata for export — never includes the binary payload
     * (portability is metadata; the bytes can be fetched via the download API).
     */
    public record AttachmentExportEntry(
            String conversationId,
            String storageRef,
            String fileName,
            String mimeType,
            long sizeBytes) {
    }

    /**
     * One linked OAuth account, for export. Deliberately a field list rather than
     * the {@code ConnectionGrant} entity, which carries token ciphertext.
     */
    public record ConnectionGrantExportEntry(
            String tenantId,
            String connectionName,
            String status,
            List<String> scopes,
            Instant connectedAt,
            Instant updatedAt,
            Instant lastRefreshAt,
            Instant accessTokenExpiresAt) {
    }

    /**
     * A group discussion the user started, for export: the question and the
     * transcript (every agent turn), without the orchestration internals.
     */
    public record GroupConversationExportEntry(
            String groupConversationId,
            String groupId,
            String state,
            String originalQuestion,
            List<GroupConversation.TranscriptEntry> transcript,
            Instant created,
            Instant lastModified) {
    }

    /**
     * A shared artifact of one of the user's discussions, for export, with its
     * superseded revisions.
     */
    public record SharedArtifactExportEntry(
            String artifactId,
            String groupConversationId,
            String name,
            String type,
            String status,
            long version,
            String content,
            List<SharedArtifact.ArtifactRevision> history,
            Instant createdAt,
            Instant updatedAt) {
    }

    /** An evidence sheet one of the user's discussions created. */
    public record EvidenceSheetExportEntry(
            String sheetId,
            String ownerGroupId,
            String title,
            String status,
            long version,
            List<EvidenceSheet.Claim> claims,
            Instant createdAt,
            Instant updatedAt) {
    }

    /**
     * Lightweight conversation summary for export.
     *
     * @param title
     *            the conversation's title — derived from the user's own message,
     *            written by a model from it, or set by the user — or null when it
     *            has none (or its descriptor could not be read)
     * @param pinned
     *            whether the user pinned it
     */
    public record ConversationExportEntry(
            String conversationId,
            String agentId,
            Integer agentVersion,
            ConversationState state,
            List<ConversationOutput> outputs,
            String title,
            boolean pinned) {

        /** An entry without a title. */
        public ConversationExportEntry(String conversationId, String agentId, Integer agentVersion, ConversationState state,
                List<ConversationOutput> outputs) {
            this(conversationId, agentId, agentVersion, state, outputs, null, false);
        }
    }

    /**
     * Lightweight audit entry for export — omits internal HMAC/signature fields
     * that are not user-relevant.
     */
    public record AuditExportEntry(
            String conversationId,
            String agentId,
            String taskType,
            long durationMs,
            Map<String, Object> llmDetail,
            Instant timestamp) {
    }
}
