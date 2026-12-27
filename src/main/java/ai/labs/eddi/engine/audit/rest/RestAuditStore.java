/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.rest;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.AuditHmac;
import ai.labs.eddi.engine.audit.AuditVerificationStatus;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.model.AuditVerificationReport;
import ai.labs.eddi.engine.audit.model.AuditVerificationReport.ChainStatus;
import ai.labs.eddi.engine.audit.model.AuditVerificationReport.EntryProblem;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.org.OrgBound;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.HashMap;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * REST implementation for the audit ledger — delegates to {@link IAuditStore}.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@OrgBound
public class RestAuditStore implements IRestAuditStore {

    /** Hard ceiling on one verification sweep, whatever the caller asks for. */
    static final int MAX_VERIFY_LIMIT = 10_000;

    /**
     * Page size used when the caller supplies no usable {@code limit}. Mirrors the
     * {@code @DefaultValue("1000")} on {@link IRestAuditStore}: a non-positive
     * limit falls back to the documented default, it does NOT mean "give me the
     * hard maximum" — that sentinel reading is the same footgun
     * {@code RestConversationStore.MIN_RETENTION_DAYS} was introduced to remove.
     */
    static final int DEFAULT_VERIFY_LIMIT = 1_000;

    private final IAuditStore auditStore;
    private final AuditLedgerService auditLedgerService;

    @Inject
    public RestAuditStore(IAuditStore auditStore, AuditLedgerService auditLedgerService) {
        this.auditStore = auditStore;
        this.auditLedgerService = auditLedgerService;
    }

    /**
     * Page size used when a read endpoint is given no usable {@code limit}. Small
     * on purpose: an audit entry carries full prompts and responses.
     */
    static final int DEFAULT_READ_LIMIT = 100;

    /** A record's {@code documentId}: 16 bytes, hex. */
    private static final Pattern DOCUMENT_ID = Pattern.compile("[0-9a-f]{32}");

    /** Hard ceiling on one page of audit entries, whatever the caller asks for. */
    static final int MAX_READ_LIMIT = 1_000;

    /** Conversations per question for the first signed entry. */
    static final int FIRST_SIGNED_BATCH = 100;

    @Override
    public List<AuditEntry> getAuditTrail(String conversationId, int skip, int limit) {
        return auditStore.getEntries(conversationId, clampSkip(skip), clampReadLimit(limit));
    }

    @Override
    public List<AuditEntry> getAuditTrailByAgent(String agentId, Integer agentVersion, int skip, int limit) {
        return auditStore.getEntriesByAgent(agentId, agentVersion, clampSkip(skip), clampReadLimit(limit));
    }

    /**
     * Bound a read page the way {@link #clampLimit} bounds a verification sweep.
     * <p>
     * The read endpoints used to pass the query parameter through untouched, and
     * the two backends disagree about what an out-of-range value means: MongoDB
     * treats {@code limit <= 0} as "no limit" and materialises every audit entry
     * ever written for the scope — millions of rows with full prompts — into one
     * response on the request thread, while PostgreSQL rejects a negative
     * {@code LIMIT} or {@code OFFSET} with a 500. Same request, different failure,
     * neither of them what the caller meant.
     */
    private static int clampReadLimit(int limit) {
        return limit < 1 ? DEFAULT_READ_LIMIT : Math.min(limit, MAX_READ_LIMIT);
    }

    @Override
    public List<AuditEntry> getAdminActions(String actor, int skip, int limit) {
        return auditStore.getEntriesByTask(AuditLedgerService.ADMIN_ACTION_TASK_ID, trimToNull(actor), clampSkip(skip), clampReadLimit(limit));
    }

    @Override
    public AuditVerificationReport verifyAdminActions(String actor, int skip, int limit) {
        List<AuditEntry> entries = auditStore.getEntriesByTask(AuditLedgerService.ADMIN_ACTION_TASK_ID, trimToNull(actor), clampSkip(skip),
                clampLimit(limit));
        return verify("task", AuditLedgerService.ADMIN_ACTION_TASK_ID, entries, false, false);
    }

    @Override
    public List<AuditEntry> getDocumentLibraryRecords(String actor, String document, String documentId, int skip, int limit) {
        return auditStore.getEntriesByTask(DocumentLibraryAudit.TASK_ID, trimToNull(actor), documentFilter(document, documentId),
                clampSkip(skip), clampReadLimit(limit));
    }

    @Override
    public AuditVerificationReport verifyDocumentLibraryRecords(String actor, String document, String documentId, int skip, int limit) {
        List<AuditEntry> entries = auditStore.getEntriesByTask(DocumentLibraryAudit.TASK_ID, trimToNull(actor),
                documentFilter(document, documentId), clampSkip(skip), clampLimit(limit));
        return verify("task", DocumentLibraryAudit.TASK_ID, entries, false, false);
    }

    /**
     * The {@code documentId} to select by, or {@code null} for every document: from
     * the storage reference (hashed here, as the record's writer does), or as
     * given.
     */
    private static String documentFilter(String document, String documentId) {
        String reference = trimToNull(document);
        String given = trimToNull(documentId);
        if (given != null) {
            given = given.toLowerCase(Locale.ROOT);
            if (!DOCUMENT_ID.matcher(given).matches()) {
                throw badRequest("documentId must be the 32 hexadecimal digits a record carries; pass a storage reference as document");
            }
        }
        if (reference == null) {
            return given;
        }
        String computed = DocumentLibraryAudit.documentId(reference);
        if (given != null && !given.equals(computed)) {
            throw badRequest("document and documentId name two different documents; pass one of them");
        }
        return computed;
    }

    private static BadRequestException badRequest(String message) {
        return new BadRequestException(message,
                Response.status(Response.Status.BAD_REQUEST).type(MediaType.APPLICATION_JSON).entity(Map.of("error", message)).build());
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    @Override
    public long getEntryCount(String conversationId) {
        return auditStore.countByConversation(conversationId);
    }

    @Override
    public AuditVerificationReport verifyConversation(String conversationId, int skip, int limit) {
        List<AuditEntry> entries = auditStore.getEntriesInChainOrder(conversationId, clampSkip(skip), clampLimit(limit));
        // Anchoring the run at sequence 0 is only sound when the window provably
        // holds the WHOLE conversation. skip == 0 does NOT establish that: the chain
        // order is sequence DESCENDING (newest first), so skip == 0 is the most
        // recent page. Verifying the latest 10 entries of a 1000-entry conversation
        // would otherwise report ~990 deleted. Compare against the stored count
        // instead, which is independent of sort order and paging.
        boolean wholeConversation = entries.size() == auditStore.countByConversation(conversationId);
        return verify("conversation", conversationId, entries, true, wholeConversation);
    }

    @Override
    public AuditVerificationReport verifyAgent(String agentId, Integer agentVersion, int skip, int limit) {
        List<AuditEntry> entries = auditStore.getEntriesByAgent(agentId, agentVersion, clampSkip(skip), clampLimit(limit));
        // An agent range spans conversations, so the sequences interleave and a
        // single ascending run is not expected — HMACs only.
        return verify("agent", agentId, entries, false, false);
    }

    private static int clampLimit(int limit) {
        return limit < 1 ? DEFAULT_VERIFY_LIMIT : Math.min(limit, MAX_VERIFY_LIMIT);
    }

    /**
     * {@code skip} arrives from a query parameter, so it can be negative. The
     * backends disagree about what that means — MongoDB ignores a negative skip
     * while PostgreSQL rejects {@code OFFSET -1} outright — so an unclamped value
     * turns a bad request into a 500 on one backend and silently succeeds on the
     * other. Clamping matches how {@link #clampLimit} already treats an
     * out-of-range limit.
     */
    private static int clampSkip(int skip) {
        return Math.max(skip, 0);
    }

    private AuditVerificationReport verify(String scope, String scopeId, List<AuditEntry> entries, boolean checkChain,
                                           boolean expectRunFromOrigin) {
        boolean signingEnabled = auditLedgerService.isSigningEnabled();
        int valid = 0;
        int recovered = 0;
        int invalid = 0;
        int unsigned = 0;
        int agentSignatureUnproven = 0;
        int agentSignatureLegacy = 0;
        var problems = new ArrayList<EntryProblem>();
        // One budget for the whole sweep — see AuditRecoveryBudget. Spent only on
        // rows whose direct check already failed.
        var recoveryBudget = auditLedgerService.newRecoveryBudget();
        Instant signingSince = signingEnabled ? auditLedgerService.signingSince().orElse(null) : null;
        Map<String, Long> firstSigned = firstSignedSequences(entries);
        List<AuditVerificationStatus> statuses = new ArrayList<>(entries.size());
        Set<String> undecided = new LinkedHashSet<>();
        for (AuditEntry entry : entries) {
            AuditVerificationStatus status = auditLedgerService.verifyEntry(entry, recoveryBudget);
            statuses.add(status);
            if (status == AuditVerificationStatus.UNSIGNED && entry.conversationId() != null && entry.sequence() > 0
                    && !shouldBeSigned(entry, signingSince, firstSigned)) {
                undecided.add(entry.conversationId());
            }
        }
        // The signed entry may lie outside the entries that were asked for.
        List<String> asked = List.copyOf(undecided);
        for (int from = 0; from < asked.size(); from += FIRST_SIGNED_BATCH) {
            auditStore.firstSignedSequences(asked.subList(from, Math.min(from + FIRST_SIGNED_BATCH, asked.size())))
                    .forEach((conversationId, sequence) -> firstSigned.merge(conversationId, sequence, Math::min));
        }

        for (int i = 0; i < entries.size(); i++) {
            AuditEntry entry = entries.get(i);
            AuditVerificationStatus status = statuses.get(i);
            if (status == AuditVerificationStatus.UNSIGNED && shouldBeSigned(entry, signingSince, firstSigned)) {
                status = AuditVerificationStatus.SIGNATURE_REMOVED;
            }
            switch (status) {
                case VALID -> valid++;
                // A recovered entry is intact — it counts as valid, and is also counted
                // on its own so an operator can see how much of the ledger predates v4.
                case VALID_RECOVERED -> {
                    valid++;
                    recovered++;
                }
                // Not proven intact, so not valid — but reported by its own status in
                // the problem list, where an operator can tell a missing key from a
                // forged row, and a forged agent signature from edited content.
                case INVALID, UNKNOWN_KEY, AGENT_SIGNATURE_INVALID, SIGNATURE_REMOVED -> invalid++;
                // The HMAC proved the content; only the agent's vouching for it is
                // missing. Not tampering (an owner deleting their agent is routine),
                // but not proven either.
                case AGENT_SIGNATURE_MISSING, AGENT_KEY_REVOKED, AGENT_KEY_UNAVAILABLE -> agentSignatureUnproven++;
                // The signature verified, under a key the agent has superseded or one
                // below the minimum algorithm now in force: proven, and old. Listed with
                // the problems so an auditor can tell which entries, counted on its own so
                // retiring a key or raising the minimum does not turn the sweep red.
                case AGENT_KEY_LEGACY -> agentSignatureLegacy++;
                case UNSIGNED -> unsigned++;
                case SIGNING_DISABLED -> {
                    // counted only as a problem — nothing was actually checked
                }
            }
            if (status != AuditVerificationStatus.VALID && status != AuditVerificationStatus.VALID_RECOVERED) {
                problems.add(new EntryProblem(entry.id(), entry.conversationId(), entry.sequence(), entry.timestamp(), status,
                        AuditHmac.versionOf(entry.hmac())));
            }
        }

        var missing = new ArrayList<Long>();
        var undelivered = new ArrayList<Long>();
        var duplicates = new ArrayList<Long>();
        ChainStatus chainStatus = checkChain
                ? checkChain(entries, missing, undelivered, duplicates, expectRunFromOrigin, undeliveredFor(scopeId), signingEnabled)
                : ChainStatus.NOT_APPLICABLE;

        return new AuditVerificationReport(scope, scopeId, signingEnabled, entries.size(), valid, recovered,
                recoveryBudget.searchesSkipped(), invalid, unsigned, agentSignatureUnproven, agentSignatureLegacy, chainStatus, missing,
                undelivered, duplicates, problems, Instant.now());
    }

    /**
     * Whether an entry without a signature was written while the deployment was
     * signing: after the recorded beginning of signing, or later in its
     * conversation than a signed entry (which also holds for a changed timestamp).
     * An entry a GDPR erasure redacted is no exception: an erasure signs a verified
     * row afresh and leaves only a row unsigned that was unsigned before, whose
     * timestamp and sequence it keeps.
     */
    private static boolean shouldBeSigned(AuditEntry entry, Instant signingSince, Map<String, Long> firstSigned) {
        if (signingSince != null && entry.timestamp() != null && entry.timestamp().isAfter(signingSince)) {
            return true;
        }
        Long signed = entry.conversationId() == null ? null : firstSigned.get(entry.conversationId());
        return signed != null && entry.sequence() > signed;
    }

    /**
     * The lowest sequence number among the entries that carries a signature, per
     * conversation. Numbers start at 0; one below was never given out and says
     * nothing about the order.
     */
    private static Map<String, Long> firstSignedSequences(List<AuditEntry> entries) {
        Map<String, Long> first = new HashMap<>();
        for (AuditEntry entry : entries) {
            if (entry.conversationId() != null && entry.sequence() >= 0 && entry.hmac() != null && !entry.hmac().isBlank()) {
                first.merge(entry.conversationId(), entry.sequence(), Math::min);
            }
        }
        return first;
    }

    /**
     * Chain positions this deployment knows it never persisted. Null-tolerant so a
     * stubbed ledger service cannot turn the sweep into an NPE.
     */
    private Set<Long> undeliveredFor(String conversationId) {
        Set<Long> known = auditLedgerService.undeliveredSequences(conversationId);
        return known == null ? Set.of() : known;
    }

    private static final Logger LOGGER = Logger.getLogger(RestAuditStore.class);

    /**
     * False only for an entry SIGNED by a version whose payload leaves out the
     * {@code sequence} (v1, v2). An unsigned entry is reported as such on its own
     * and keeps its position.
     */
    private static boolean signsSequence(AuditEntry entry) {
        String version = AuditHmac.versionOf(entry.hmac());
        return !"v1".equals(version) && !"v2".equals(version);
    }

    /**
     * First sequence number a conversation is assigned. {@code AuditLedgerService}
     * seeds each conversation's counter from the stored entry count and hands out
     * {@code getAndIncrement()}, so a conversation's first entry is 0.
     */
    private static final long SEQUENCE_ORIGIN = 0L;

    /**
     * Upper bound on the holes enumerated for one report. The chain is BROKEN the
     * moment anything is missing, so the exhaustive list adds nothing beyond the
     * first few — and without a bound a single tampered sequence near
     * {@code Long.MAX_VALUE} would turn this into an unbounded loop.
     */
    private static final int MAX_REPORTED_MISSING = 1_000;

    /**
     * Check that the sequences present form a gap-free ascending run.
     * <p>
     * This is what makes a <em>deletion</em> visible. A per-entry HMAC cannot see a
     * removed row — nothing is left to fail verification — but the sequence is
     * inside the signed payload, so the surviving entries cannot be renumbered to
     * close the gap without invalidating their own HMACs.
     * <p>
     * These refinements keep the verdict honest in both directions:
     * <ul>
     * <li>When {@code expectRunFromOrigin}, the expected run is anchored at
     * {@link #SEQUENCE_ORIGIN} rather than at the lowest surviving sequence —
     * otherwise deleting the <em>first</em> entries of a conversation simply moves
     * the anchor and reads as {@code INTACT}.</li>
     * <li>A gap the ledger itself caused (queue overflow / dead-lettered batch,
     * reported by {@code AuditLedgerService.undeliveredSequences}) is listed
     * separately and downgrades the verdict to {@code INCOMPLETE} instead of
     * accusing the deployment of deletion.</li>
     * <li>With signing on, a position counts as present only when the entry
     * claiming it signs its sequence (v3 and later). v1/v2 signatures do not cover
     * the field, so such a row's sequence could be rewritten to fill a deletion's
     * hole without failing its own HMAC.</li>
     * <li>Unsequenced rows (written before sequences existed, or while the shared
     * counter was unreachable) no longer make the whole window unjudgeable: the
     * sequenced rows are still checked for holes between them — which proves a
     * deletion — and only a window without holes is reported {@code UNAVAILABLE},
     * since its prefix cannot be anchored.</li>
     * </ul>
     * Deleting the <em>newest</em> entries, or a conversation's entire trail, is
     * not detectable from the rows alone; that needs an anchored head outside the
     * trail (see the changelog's open items).
     */
    static ChainStatus checkChain(List<AuditEntry> entries, List<Long> missing, List<Long> undelivered, List<Long> duplicates,
                                  boolean expectRunFromOrigin, Set<Long> knownUndelivered, boolean signingEnabled) {
        if (entries.isEmpty()) {
            return ChainStatus.INTACT;
        }

        // A window that mixes sequenced and unsequenced rows cannot be anchored at the
        // origin (it is still checked for holes between the sequenced rows).
        // AuditLedgerService seeds a conversation's counter from countByConversation,
        // which COUNTS THE LEGACY ROWS — so after an upgrade the first sequenced entry
        // starts at N, not 0, and the N positions below it were never assigned to
        // anything. Anchoring at the origin would report them as missing and accuse
        // the deployment of deleting audit records it never had. Unsequenced rows also
        // make a genuine deletion undetectable, so the honest answer for a mixed window
        // is UNAVAILABLE unless a hole or a duplicate breaks the chain.
        boolean mixed = entries.stream().anyMatch(e -> e.sequence() < 0);
        List<Long> sequences = entries.stream().filter(e -> e.sequence() >= 0).filter(e -> !signingEnabled || signsSequence(e))
                .map(AuditEntry::sequence).sorted().toList();
        if (sequences.isEmpty()) {
            return ChainStatus.UNAVAILABLE;
        }
        if (mixed) {
            // Never anchor a mixed window at the origin (see above); holes BETWEEN the
            // sequenced rows still prove a deletion.
            expectRunFromOrigin = false;
        }

        Set<Long> seen = new HashSet<>();
        for (Long sequence : sequences) {
            if (!seen.add(sequence)) {
                duplicates.add(sequence);
            }
        }

        // Anchoring the expected run at the smallest sequence PRESENT would make a
        // deletion at the very start invisible: drop sequence 0 and 1,2,3 is still a
        // gap-free run. When the window starts at the conversation's beginning the
        // run must therefore begin at SEQUENCE_ORIGIN, so a missing prefix is
        // reported like any other hole. For a paginated window (skip > 0) the
        // preceding entries were legitimately not fetched, so only continuity
        // within the window can be judged.
        long first = expectRunFromOrigin ? SEQUENCE_ORIGIN : sequences.getFirst();
        long last = sequences.stream().max(Comparator.naturalOrder()).orElse(first);
        // A tampered or corrupt sequence can be arbitrarily large, and anchoring the
        // run at the origin means `first` is 0 — so a single bogus row near
        // Long.MAX_VALUE would make this walk effectively forever (and `expected++`
        // would overflow at the top). Cap the enumeration: the chain is already
        // known to be BROKEN once anything is missing, and listing the first N holes
        // is all a report needs. Anything beyond that is noise the caller cannot act
        // on individually.
        for (long expected = first; expected <= last && missing.size() < MAX_REPORTED_MISSING; expected++) {
            if (seen.contains(expected)) {
                continue;
            }
            // A hole the ledger itself recorded as never persisted is this
            // deployment's own gap, not evidence that a row was deleted.
            if (knownUndelivered.contains(expected)) {
                undelivered.add(expected);
            } else {
                missing.add(expected);
            }
        }
        if (missing.size() >= MAX_REPORTED_MISSING) {
            LOGGER.warnf("Chain verification stopped after %d missing sequences; the range under inspection spans %d..%d",
                    MAX_REPORTED_MISSING, first, last);
        }

        // Duplicates matter as much as gaps. Two entries claiming the same position
        // make the chain ambiguous, which defeats the very property the sequence
        // exists to provide: that a deletion or reordering is detectable. Reporting
        // INTACT here would hand an auditor a false assurance.
        if (!missing.isEmpty() || !duplicates.isEmpty()) {
            return ChainStatus.BROKEN;
        }
        if (mixed || sequences.size() < entries.stream().filter(e -> e.sequence() >= 0).count()) {
            // No hole, but part of the window could not be placed on the chain.
            return ChainStatus.UNAVAILABLE;
        }
        // Nothing unaccounted for is missing. Gaps the ledger itself caused leave the
        // record incomplete without being evidence of deletion.
        return undelivered.isEmpty() ? ChainStatus.INTACT : ChainStatus.INCOMPLETE;
    }
}
