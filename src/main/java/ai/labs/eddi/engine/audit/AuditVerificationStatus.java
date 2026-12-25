/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

/**
 * Outcome of re-checking one stored audit entry: its HMAC, and on an entry
 * whose HMAC verified, the agent signature it carries.
 *
 * @since 6.2.0
 */
public enum AuditVerificationStatus {

    /** The stored HMAC matches a recomputation over the entry's fields. */
    VALID,

    /**
     * A pre-v4 entry that verified only after the timestamp precision its backend
     * could not store was reconstructed from the signature itself.
     * <p>
     * Integrity is proven exactly as strongly as {@link #VALID} — finding a
     * completion that reproduces the digest without the key is as hard as forging
     * it. Reported separately because it also says something operational: the row
     * predates the v4 canonical form, and only rows written before it need this.
     */
    VALID_RECOVERED,

    /**
     * The stored HMAC does not match — the entry was altered after it was written,
     * or it was signed with a different key.
     */
    INVALID,

    /**
     * The entry carries no HMAC. Written while the ledger had no signing key
     * (neither a vault master key nor {@code eddi.audit.hmac-key}), so it proves
     * nothing.
     */
    UNSIGNED,

    /**
     * The entry carries no HMAC although this deployment was already signing when
     * it was written: either its timestamp is after the moment signing is recorded
     * to have begun, or an entry earlier in the same conversation is signed. The
     * signature was removed from the row, or the entry was written by a node that
     * ran without the signing key. Counted with the invalid entries.
     */
    SIGNATURE_REMOVED,

    /**
     * This deployment has no signing key, so nothing can be verified. Distinct from
     * {@link #UNSIGNED}: the entry may well be signed, we just cannot check it
     * here.
     */
    SIGNING_DISABLED,

    /**
     * The entry names a key this deployment <em>recorded</em> as having signed
     * entries, and no longer holds — typically a retired audit key that is not
     * listed in {@code eddi.audit.hmac-previous-keys}. The entry cannot be checked
     * here, so it is not proven intact: counted with the invalid entries, and to be
     * treated as unverified until the key is supplied. A key id the deployment
     * never recorded is reported as {@link #INVALID} instead — the id is text in
     * the row, and anyone able to edit the row can write one.
     */
    UNKNOWN_KEY,

    /**
     * The HMAC verified, but the agent signature does not: it does not verify
     * against the public key the entry's agent version declares, it names a key
     * version that agent version never declared, or it is malformed. The content is
     * intact; the signature was altered or forged. Counted with the invalid
     * entries.
     */
    AGENT_SIGNATURE_INVALID,

    /**
     * The HMAC verified, but the entry carries no agent signature although its
     * agent version would have signed it: the signature was removed from the row,
     * or the vault could not sign when the entry was written (the ledger logged a
     * WARN then). The content is intact; the agent's vouching for it is not proven.
     * Counted in {@code agentSignatureUnproven}, not as tampering.
     */
    AGENT_SIGNATURE_MISSING,

    /**
     * The HMAC verified, but the key the entry's agent signs it with has been
     * revoked since, or the agent no longer declares it: a revoked key vouches for
     * nothing, whenever it signed. The content is intact. Counted in
     * {@code agentSignatureUnproven}, not as tampering.
     */
    AGENT_KEY_REVOKED,

    /**
     * The HMAC verified, and the entry carries an agent signature that cannot be
     * checked: the agent version that signed it no longer exists (the agent was
     * deleted permanently; a soft-deleted agent's entries are still checked), or
     * the signature is in the plain form 6.7.0 and earlier wrote and nothing
     * declares the legacy key that made it. The content is intact. Counted in
     * {@code agentSignatureUnproven}, not as tampering.
     */
    AGENT_KEY_UNAVAILABLE,

    /**
     * The HMAC verified and so did the agent signature, but under a <em>legacy</em>
     * key: one the agent's newest version has superseded since ({@code POST
     * /agentstore/agents/{id}/signing-keys/{keyVersion}/supersede}), or one whose
     * algorithm is weaker than the minimum signature algorithm now in force for the
     * agent ({@code security.minimumSignatureAlgorithm} of its newest version, or
     * the deployment's {@code eddi.agents.signing.minimum-algorithm}). The content
     * is intact and the agent's key did vouch for it; what the status says is that
     * the key is retired or its algorithm is no longer the one in use, so an
     * auditor can tell old evidence from new. Counted in
     * {@code agentSignatureLegacy}: not as tampering, not as unproven, and it does
     * not stop a sweep from being intact. A key that was <em>revoked</em> is
     * {@link #AGENT_KEY_REVOKED} instead, whatever else is true of it.
     */
    AGENT_KEY_LEGACY
}
