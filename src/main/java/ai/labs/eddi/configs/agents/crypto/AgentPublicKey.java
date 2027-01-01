/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.crypto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Versioned public key for an agent. Supports key rotation with overlapping
 * validity windows — both old and new keys are valid during the overlap period.
 *
 * <p>
 * Engine-owned: these entries are written only by the admin-only signing-key
 * endpoints ({@code POST /agentstore/agents/{id}/signing-keys} and its
 * {@code /{keyVersion}/supersede} and {@code /{keyVersion}/revoke}), never from
 * an agent saved through {@code PUT}.
 * </p>
 *
 * <p>
 * <strong>Three states.</strong> A key is <em>current</em>, <em>superseded</em>
 * or <em>revoked</em>. Superseding retires a key that was not compromised (a
 * move to a stronger algorithm): it signs no new group message, live group
 * traffic refuses it, and what it signed stays verifiable as old evidence. The
 * audit ledger signs with the key the deployed agent version declares, so there
 * the key goes on signing until the agent is redeployed on a newer version; a
 * verifier reads those signatures as old evidence too. Revoking is for a key
 * that may have leaked: nothing it ever signed is trusted. Revoked wins when
 * both are set.
 * </p>
 *
 * @param version
 *            monotonically increasing key version, 1 to {@link #MAX_VERSION}
 * @param publicKeyB64
 *            Base64-encoded X.509 public key (SubjectPublicKeyInfo)
 * @param validFromMs
 *            epoch milliseconds when this key becomes valid
 * @param validUntilMs
 *            epoch milliseconds when this key expires (0 = no expiry)
 * @param revoked
 *            whether an admin revoked the key. A revoked key is valid at no
 *            time, whatever its window says: it may be compromised, so a
 *            signature under it proves nothing, however old it claims to be
 * @param algorithm
 *            the key's signature algorithm as a
 *            {@link SignatureAlgorithm#id()}, for readers. Declared, not
 *            authoritative: the algorithm is read from {@code publicKeyB64}
 *            itself wherever it decides anything, and a save refuses a
 *            declaration that disagrees with the key. {@code null} on keys
 *            stored before algorithms were recorded, which are Ed25519
 * @param supersededAtMs
 *            epoch milliseconds, on the server's clock, at which an admin
 *            superseded the key; {@code null} while it is not superseded. The
 *            time is kept because live verification allows a short grace after
 *            it, measured on the verifier's clock and never against a time a
 *            signer chose
 *
 * @since 6.0.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AgentPublicKey(
        int version,
        String publicKeyB64,
        long validFromMs,
        long validUntilMs,
        boolean revoked,
        String algorithm,
        Long supersededAtMs) {

    /**
     * The highest key version the engine generates or accepts as well-formed. Far
     * above any real rotation count, and low enough that "one more" can never
     * overflow and that every consumer can spell the number in a fixed width.
     */
    public static final int MAX_VERSION = 1_000_000;

    /** A key that is not revoked. */
    public AgentPublicKey(int version, String publicKeyB64, long validFromMs, long validUntilMs) {
        this(version, publicKeyB64, validFromMs, validUntilMs, false);
    }

    /** A key that declares no algorithm and is not superseded. */
    public AgentPublicKey(int version, String publicKeyB64, long validFromMs, long validUntilMs, boolean revoked) {
        this(version, publicKeyB64, validFromMs, validUntilMs, revoked, null, null);
    }

    /**
     * Check if this key is valid at the given epoch milliseconds. A revoked key is
     * valid at no time. Supersession is not part of the window: it is decided by
     * the agent's newest version, not by a time (see {@link #superseded()}).
     *
     * @param epochMs
     *            the point in time to check
     * @return true if the key is valid at that time
     */
    public boolean isValidAt(long epochMs) {
        if (revoked || epochMs < validFromMs) {
            return false;
        }
        // validUntilMs == 0 means no expiry
        return validUntilMs == 0 || epochMs <= validUntilMs;
    }

    /** Whether an admin superseded this key. Not a getter: no stored field. */
    public boolean superseded() {
        return supersededAtMs != null;
    }

    /**
     * Create a key that is valid indefinitely from now, declaring no algorithm.
     */
    public static AgentPublicKey createCurrent(int version, String publicKeyB64) {
        return createCurrent(version, publicKeyB64, null);
    }

    /**
     * Create a key of {@code algorithm} that is valid indefinitely from now.
     */
    public static AgentPublicKey createCurrent(int version, String publicKeyB64, SignatureAlgorithm algorithm) {
        return new AgentPublicKey(version, publicKeyB64, System.currentTimeMillis(), 0, false, algorithm != null ? algorithm.id() : null, null);
    }

    /**
     * Create a copy of this key with an expiry set.
     *
     * @param validUntilMs
     *            when the key expires
     * @return a new key record with the expiry
     */
    public AgentPublicKey withExpiry(long validUntilMs) {
        return new AgentPublicKey(version, publicKeyB64, validFromMs, validUntilMs, revoked, algorithm, supersededAtMs);
    }

    /** A copy of this key, revoked. */
    public AgentPublicKey revoke() {
        return new AgentPublicKey(version, publicKeyB64, validFromMs, validUntilMs, true, algorithm, supersededAtMs);
    }

    /**
     * A copy of this key, superseded at {@code atMs}. A key that is already
     * superseded keeps the time it was first superseded at: a repeat must not
     * restart the grace live verification allows.
     */
    public AgentPublicKey supersede(long atMs) {
        return superseded() ? this : new AgentPublicKey(version, publicKeyB64, validFromMs, validUntilMs, revoked, algorithm, atMs);
    }
}
