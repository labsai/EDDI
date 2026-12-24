/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.model;

import ai.labs.eddi.engine.audit.AuditVerificationStatus;

import java.time.Instant;
import java.util.List;

/**
 * Result of an integrity sweep over a range of the audit ledger.
 * <p>
 * Two independent things are reported, because they catch different attacks:
 * <ul>
 * <li><strong>Per-entry status</strong> — the HMAC catches a field edited in
 * place; on an entry whose HMAC verified, the agent's signature over that HMAC
 * shows which agent's key vouched for it.</li>
 * <li><strong>Chain status</strong> — catches an entry <em>removed</em> or
 * reordered, which a per-entry HMAC cannot see at all. Entries carry a signed,
 * gap-free per-conversation sequence; a missing number is a missing entry, and
 * the surviving neighbours cannot be renumbered to hide it without breaking
 * their own HMACs.</li>
 * </ul>
 * <p>
 * <strong>What the chain check does not cover.</strong> A gap is only visible
 * between two surviving entries, plus at the head when the swept page provably
 * covers the conversation in full — which is established by the page holding as
 * many entries as the store counts for that conversation, not by
 * {@code skip == 0} (the ledger pages newest-first, so skip 0 is the most
 * recent page, not the first). Removing the <em>newest</em> entries of a
 * conversation is not detectable at all without a stored high-water mark, which
 * this ledger does not keep — {@code INTACT} therefore means "no hole inside
 * the swept range", not "nothing was ever removed".
 *
 * @param scope
 *            what was swept — {@code "conversation"}, {@code "agent"} or, for
 *            records that belong to neither, {@code "task"}
 * @param scopeId
 *            the conversation, agent or task identifier that was swept
 * @param signingEnabled
 *            whether this deployment has a signing key at all; when false,
 *            every entry reports
 *            {@link AuditVerificationStatus#SIGNING_DISABLED} and the sweep
 *            proves nothing
 * @param entriesChecked
 *            number of entries examined
 * @param valid
 *            entries whose HMAC recomputed correctly, including the
 *            {@code recovered} ones, and whose agent signature verified
 *            wherever one was expected
 * @param recovered
 *            of those, entries written before the v4 canonical form that
 *            verified only after the timestamp precision their backend could
 *            not store was reconstructed from the signature. Integrity is
 *            proven just as strongly; the count is reported separately because
 *            it dates the rows
 * @param recoverySkipped
 *            pre-v4 entries that failed the direct check and were <em>not</em>
 *            searched, because the sweep's recovery budget
 *            ({@code eddi.audit.verify.recover-legacy-max-rows}) was spent.
 *            They are counted in {@code invalid}; a non-zero value here says
 *            that verdict is "not proven" rather than "disproven", and that a
 *            narrower page or a larger budget would say more
 * @param invalid
 *            entries whose HMAC did not match — tampering, or a key change —
 *            plus those whose agent signature did not verify
 *            ({@code AGENT_SIGNATURE_INVALID}), and those that name an HMAC key
 *            this deployment no longer holds ({@code UNKNOWN_KEY})
 * @param unsigned
 *            entries stored without an HMAC
 * @param agentSignatureUnproven
 *            entries whose HMAC verified (so nobody without the audit HMAC key
 *            changed them), but whose agent signature cannot vouch for them:
 *            missing where the agent version would have signed
 *            ({@code AGENT_SIGNATURE_MISSING}), made with a key revoked since
 *            ({@code AGENT_KEY_REVOKED}), or that nothing can check, the agent
 *            being deleted permanently or the signature's legacy key undeclared
 *            ({@code AGENT_KEY_UNAVAILABLE}). Not proven, not disproven: they
 *            defeat {@link #intact()} and do not by themselves raise
 *            {@link #tamperingSuspected()}
 * @param agentSignatureLegacy
 *            entries whose HMAC and agent signature both verified, the
 *            signature under a legacy key: one the agent has superseded since,
 *            or one weaker than the minimum signature algorithm now in force
 *            ({@code AGENT_KEY_LEGACY}). Proven, and old: listed in
 *            {@code problems} so an auditor can tell which entries they are,
 *            but they neither defeat {@link #intact()} nor raise
 *            {@link #tamperingSuspected()} — retiring a key or raising the
 *            minimum must not turn an honest ledger red
 * @param chainStatus
 *            outcome of the sequence-continuity check
 * @param missingSequences
 *            sequence numbers absent from an otherwise contiguous range that
 *            this deployment cannot account for — the evidence of removal
 * @param undeliveredSequences
 *            sequence numbers the ledger itself never persisted (queue overflow
 *            or a store outage that ended in the dead-letter sink). They are
 *            holes in the record, but they are <em>this deployment's own</em>
 *            holes, not proof that anything was deleted — see
 *            {@code AuditLedgerService.undeliveredSequences}
 * @param duplicateSequences
 *            sequence numbers seen more than once. Not proof of tampering: two
 *            nodes writing the same conversation concurrently can both seed the
 *            same counter
 * @param problems
 *            per-entry detail for everything that was not {@code VALID}
 * @param verifiedAt
 *            when the sweep ran
 * @since 6.2.0
 */
public record AuditVerificationReport(String scope, String scopeId, boolean signingEnabled, int entriesChecked, int valid, int recovered,
        int recoverySkipped, int invalid, int unsigned, int agentSignatureUnproven, int agentSignatureLegacy, ChainStatus chainStatus,
        List<Long> missingSequences, List<Long> undeliveredSequences, List<Long> duplicateSequences, List<EntryProblem> problems,
        Instant verifiedAt) {

    /** A report with no agent signature under a legacy key. */
    public AuditVerificationReport(String scope, String scopeId, boolean signingEnabled, int entriesChecked, int valid, int recovered,
            int recoverySkipped, int invalid, int unsigned, int agentSignatureUnproven, ChainStatus chainStatus, List<Long> missingSequences,
            List<Long> undeliveredSequences, List<Long> duplicateSequences, List<EntryProblem> problems, Instant verifiedAt) {
        this(scope, scopeId, signingEnabled, entriesChecked, valid, recovered, recoverySkipped, invalid, unsigned, agentSignatureUnproven, 0,
                chainStatus, missingSequences, undeliveredSequences, duplicateSequences, problems, verifiedAt);
    }

    /**
     * Whether the sweep found nothing wrong. False whenever an entry failed
     * verification, an agent signature could not vouch for its entry, or the chain
     * is anything other than {@code INTACT} — note that a sweep with no signing key
     * is never {@code intact}, because it checked nothing, and that an
     * {@code INCOMPLETE} chain is still an incomplete record even though it is not
     * evidence of tampering. Duplicate sequence numbers also defeat it: the chain
     * cannot be trusted when two entries claim the same position, even where no
     * number is missing. The one status that does <em>not</em> defeat it is
     * {@code NOT_APPLICABLE} — that is an agent-scope sweep, where no single
     * sequence run is expected in the first place.
     */
    public boolean intact() {
        // NOT_APPLICABLE counts as clean: an agent-scope sweep spans many
        // conversations whose sequences interleave, so no single run is expected and
        // the chain is deliberately not evaluated. Demanding INTACT there would make
        // every clean agent sweep report intact=false and render the health bit
        // useless. UNAVAILABLE is NOT clean — there the chain could not be
        // established, so a deletion would go unseen.
        boolean chainOk = chainStatus == ChainStatus.INTACT || chainStatus == ChainStatus.NOT_APPLICABLE;
        return signingEnabled && invalid == 0 && unsigned == 0 && agentSignatureUnproven == 0 && chainOk
                && (duplicateSequences == null || duplicateSequences.isEmpty());
    }

    /**
     * Whether anything in the swept range points at <em>tampering</em>: an entry
     * whose HMAC no longer recomputes, or a gap this deployment cannot account for.
     * An {@code INCOMPLETE} chain (the ledger dropped those entries itself), a
     * missing signing key and an agent signature that cannot vouch
     * ({@link #agentSignatureUnproven}) are explicitly not tampering.
     * <p>
     * Nor is {@link #recoverySkipped}. Those rows failed their direct check and
     * were then <em>not searched</em>, because the sweep's recovery budget was
     * spent — so nothing about them was established either way, and a pre-v4 row
     * failing its direct check is the expected outcome rather than evidence.
     * Counting them would make a large enough page raise a tampering alarm purely
     * by exhausting a budget, which is the same "reports something as proven when
     * it is not" failure this release exists to remove. They still defeat
     * {@link #intact()}: a sweep that could not finish checking is not a clean bill
     * of health.
     */
    public boolean tamperingSuspected() {
        return (invalid - Math.min(recoverySkipped, invalid)) > 0 || chainStatus == ChainStatus.BROKEN;
    }

    /**
     * Entries whose HMAC was actually shown not to recompute — {@link #invalid}
     * minus the rows that went unsearched. This is the number an alert should key
     * on.
     */
    public int disproven() {
        return invalid - Math.min(recoverySkipped, invalid);
    }

    /** Continuity of the per-conversation sequence chain. */
    public enum ChainStatus {
        /** Sequences form a gap-free ascending run. */
        INTACT,
        /**
         * At least one sequence number is missing and cannot be attributed to this
         * ledger's own drops — an entry was removed.
         */
        BROKEN,
        /**
         * Every gap in the range is one this deployment recorded as never persisted
         * (audit queue overflow, or a store outage that ended in the dead-letter sink).
         * The record is incomplete, but not evidence of deletion.
         */
        INCOMPLETE,
        /**
         * The entries carry no sequence, so deletion cannot be detected. Applies to
         * rows written before sequencing existed and to stores that do not persist it
         * ({@code IAuditStore.supportsSequence()}).
         */
        UNAVAILABLE,
        /**
         * Not applicable to this sweep — an agent-scoped range spans many
         * conversations, so a single ascending run is not expected.
         */
        NOT_APPLICABLE
    }

    /**
     * One entry the sweep could not mark VALID.
     *
     * @param entryId
     *            the audit entry id
     * @param conversationId
     *            the conversation the entry belongs to
     * @param sequence
     *            its position in the conversation chain
     * @param timestamp
     *            when the entry was written
     * @param status
     *            why it is listed here
     * @param hmacVersion
     *            which canonical form the stored HMAC names ({@code v1}–{@code v4},
     *            or {@code null} for UNSIGNED). This is the triage field: an
     *            INVALID on {@code v4} means something touched a row this release
     *            wrote — an alarm — while an INVALID on a pre-v4 version is usually
     *            a legacy row whose payload held live Java objects when it was
     *            signed, a form nothing can reconstruct and no recovery search will
     *            ever clear. The two deserve opposite reactions, and without this
     *            field they are indistinguishable in the report.
     */
    public record EntryProblem(String entryId, String conversationId, long sequence, Instant timestamp, AuditVerificationStatus status,
            String hmacVersion) {
    }
}
