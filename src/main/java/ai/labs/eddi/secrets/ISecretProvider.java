/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.secrets.crypto.VaultChecksum;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Service Provider Interface for secrets management. Implementations handle the
 * actual storage and retrieval of encrypted secrets.
 * <p>
 * Secrets are stored at the <b>tenant level</b>, identified by
 * {@code (tenantId, keyName)}. Which agents may use a secret is governed by
 * {@code SecretMetadata.allowedAgents}, checked when an agent is deployed (see
 * {@link VaultGrantGate}) — not by this interface, whose implementations
 * resolve any valid reference they are asked for.
 * <p>
 * All implementations MUST ensure:
 * <ul>
 * <li>Plaintext values exist only in volatile JVM memory</li>
 * <li>Namespace isolation: tenant scoping is enforced</li>
 * <li>Thread safety for concurrent access</li>
 * </ul>
 *
 * @author ginccc
 * @since 6.0.0
 */
public interface ISecretProvider {

    /**
     * Resolve a secret reference to its plaintext value. The plaintext MUST only be
     * used ephemerally — never persisted.
     *
     * @param reference
     *            the secret reference to resolve
     * @return the plaintext secret value
     * @throws SecretNotFoundException
     *             if the secret does not exist
     * @throws SecretProviderException
     *             if resolution fails
     */
    String resolve(SecretReference reference) throws SecretNotFoundException, SecretProviderException;

    /**
     * Store a new secret or update an existing one.
     *
     * @param reference
     *            the secret reference (tenantId/keyName)
     * @param plaintext
     *            the plaintext value to encrypt and store
     * @param description
     *            human-readable description (nullable)
     * @param allowedAgents
     *            list of agent IDs allowed to use this secret, or {@code ["*"]} for
     *            all agents. On an update {@code null} keeps the stored grant. On a
     *            create it is <b>required</b>: the wildcard is a decision every
     *            caller makes out loud ({@code List.of("*")}), never a default this
     *            layer supplies
     * @throws IllegalArgumentException
     *             on a create without a grant
     * @throws SecretProviderException
     *             if storage fails
     */
    default GrantWrite store(SecretReference reference, String plaintext, String description, List<String> allowedAgents)
            throws SecretProviderException {
        return store(reference, plaintext, description, allowedAgents, null);
    }

    /**
     * {@code store} for a caller that was given no {@code allowedAgents} where a
     * create may default to every agent. The wildcard goes only into a row this
     * call inserts. A row that exists — also one a concurrent create inserted first
     * — keeps its grant, as on any write that names none.
     */
    default GrantWrite storeGrantingAllOnCreate(SecretReference reference, String plaintext, String description, List<String> allowedHosts)
            throws SecretProviderException {
        throw new UnsupportedOperationException("This secret provider cannot default a grant on create");
    }

    /**
     * {@link #store(SecretReference, String, String, List)} with a destination
     * allow-list.
     *
     * @param allowedHosts
     *            exact {@code host[:port]} entries the secret may be sent to, or
     *            {@code null} to keep the stored list on an update and to store
     *            none (any destination) on a create. Enforced at resolution time by
     *            {@link VaultHostAllowlist}
     * @return what this write replaced and what it stored
     * @throws WriteOutcomeUnknownException
     *             if the write itself failed, so that it may be stored all the same
     */
    GrantWrite store(SecretReference reference, String plaintext, String description, List<String> allowedAgents, List<String> allowedHosts)
            throws SecretProviderException;

    /**
     * Store a new secret only if none exists under {@code reference}.
     * <p>
     * Unlike {@link #store}, which is an explicit upsert (rotation, the REST
     * create-or-replace), this never replaces an existing value. The check and the
     * write are one atomic operation in the persistence layer, so it is the only
     * safe way to claim a key name: a read of {@link #getMetadata} followed by a
     * {@link #store} lets two callers both see the key as absent and the later
     * write silently replace the earlier.
     *
     * @param allowedAgents
     *            <b>required</b>, as on a {@link #store} create: {@code ["*"]} is
     *            said, not implied
     * @return {@code true} if this call created the secret, {@code false} if one
     *         already existed (left exactly as it was)
     * @throws IllegalArgumentException
     *             without a grant
     * @throws SecretProviderException
     *             if storage fails
     */
    boolean storeIfAbsent(SecretReference reference, String plaintext, String description, List<String> allowedAgents)
            throws SecretProviderException;

    /**
     * {@link #storeIfAbsent(SecretReference, String, String, List)} with a
     * destination allow-list, written in the same atomic insert — so the secret is
     * never visible unrestricted, not even between two calls.
     *
     * @param allowedHosts
     *            exact {@code host[:port]} entries, or {@code null} for none (any
     *            destination). The default implementation supports only
     *            {@code null}: a provider that cannot write the list atomically
     *            refuses rather than storing the secret open
     */
    default boolean storeIfAbsent(SecretReference reference, String plaintext, String description, List<String> allowedAgents,
                                  List<String> allowedHosts)
            throws SecretProviderException {
        if (allowedHosts != null && !allowedHosts.isEmpty()) {
            throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot store allowedHosts on a create-if-absent insert");
        }
        return storeIfAbsent(reference, plaintext, description, allowedAgents);
    }

    /**
     * Replace which destinations an existing secret may be sent to, without
     * touching its value — the host counterpart of {@link #updateGrant}, separate
     * from {@link #store} for the same reason: once a key is vaulted the operator
     * no longer has the plaintext.
     *
     * @param allowedHosts
     *            the replacement list, validated by the caller; empty removes the
     *            restriction
     * @return what this write replaced and what it stored
     * @throws SecretNotFoundException
     *             if the secret does not exist
     */
    GrantWrite updateAllowedHosts(SecretReference reference, List<String> allowedHosts)
            throws SecretNotFoundException, SecretProviderException;

    /**
     * Allow or forbid an httpcall to send an existing secret as data, in a request
     * body or a URL path ({@link SecretMetadata#sendAsData}), without touching its
     * value. No secret has the permission until this call gives it, and every other
     * write keeps what is stored.
     *
     * @return what this write replaced and what it stored
     * @throws SecretNotFoundException
     *             if the secret does not exist
     */
    default GrantWrite updateSendAsData(SecretReference reference, boolean allowed) throws SecretNotFoundException, SecretProviderException {
        throw new SecretProviderException("This secret provider cannot store whether a secret may be sent as data");
    }

    /**
     * Change which agents may use an existing secret, without touching its value.
     * <p>
     * <b>Why this is separate from {@link #store}.</b> {@code store} was the only
     * write path there was, and it needs the plaintext. Once a key is in the vault
     * the operator no longer has the plaintext — that is the point of vaulting it —
     * so widening a grant through {@code store} meant recovering the value from a
     * backup or rotating the key. This method takes no plaintext parameter at all,
     * so it cannot read, re-encrypt or re-write the value even by accident; the
     * property holds by signature rather than by convention, and implementations
     * must keep it that way (see
     * {@link ai.labs.eddi.secrets.persistence.ISecretPersistence#updateSecretGrant},
     * which names only the two fields it may write).
     * <p>
     * A grant edit is <b>not</b> a rotation: {@code lastRotatedAt} and
     * {@code createdAt} keep their values, so nothing in the metadata afterwards
     * suggests the secret itself changed.
     *
     * @param reference
     *            the secret whose grant to replace
     * @param allowedAgents
     *            the replacement grant list, canonicalised through
     *            {@link SecretMetadata#canonicalGrant} on the way in so that every
     *            shape meaning "all agents" is stored as the documented
     *            {@code ["*"]}
     * @param description
     *            the new description, or {@code null} to keep the existing one.
     *            Clearing it is done by passing an empty string
     * @return the secret's metadata as it now stands
     * @throws SecretNotFoundException
     *             if the secret does not exist. A grant edit never creates one — a
     *             typo in the key name has to fail rather than produce a valueless
     *             entry
     * @throws SecretProviderException
     *             if the update fails
     */
    GrantWrite updateGrant(SecretReference reference, List<String> allowedAgents, String description)
            throws SecretNotFoundException, SecretProviderException;

    /**
     * {@link #updateGrant(SecretReference, List, String)}, applied only while the
     * secret's grant is still {@code expectedAllowedAgents}.
     * <p>
     * A grant edit replaces the whole list, so two operators editing from what they
     * each loaded otherwise overwrite each other without either finding out — the
     * later write quietly reinstating an agent the earlier one had just removed.
     * The list the editor started from, sent back as a precondition, turns that
     * into a {@link GrantConflictException} carrying the grant as it now stands.
     *
     * @param expectedAllowedAgents
     *            the grant the caller last read, compared as a set with every
     *            spelling of the wildcard equal; {@code null} applies the update
     *            unconditionally
     * @throws GrantConflictException
     *             if the grant is no longer {@code expectedAllowedAgents}; nothing
     *             was written
     */
    default GrantWrite updateGrant(SecretReference reference, List<String> allowedAgents, String description,
                                   List<String> expectedAllowedAgents)
            throws SecretNotFoundException, SecretProviderException {
        if (expectedAllowedAgents != null) {
            throw new SecretProviderException("This secret provider does not support conditional grant updates");
        }
        return updateGrant(reference, allowedAgents, description);
    }

    /**
     * Delete a secret from the backend.
     *
     * @param reference
     *            the secret reference to delete
     * @throws SecretNotFoundException
     *             if the secret does not exist
     * @throws SecretProviderException
     *             if deletion fails
     */
    void delete(SecretReference reference) throws SecretNotFoundException, SecretProviderException;

    /**
     * Get non-sensitive metadata about a secret (timestamps, checksum, description,
     * allowedAgents). Plaintext is NEVER returned through this method.
     *
     * @param reference
     *            the secret reference
     * @return metadata about the secret
     * @throws SecretNotFoundException
     *             if the secret does not exist
     * @throws SecretProviderException
     *             if the operation fails
     */
    SecretMetadata getMetadata(SecretReference reference) throws SecretNotFoundException, SecretProviderException;

    /**
     * Resolve a secret together with the metadata of the very stored record its
     * value was decrypted from: one read of the record, so the plaintext, its
     * checksum, its agent grant and its {@code allowedHosts} are one state of the
     * secret, whatever writes land around the call.
     * <p>
     * {@link #getMetadata} and {@link #resolve} are two reads. Between them a write
     * can replace the value, and one that replaces it and then puts the old one
     * back leaves the metadata on both sides equal while the value read in between
     * is the other one, so a caller that compares checksums around a
     * {@code resolve} can still pair a value with a revision it does not belong to
     * (#1179). A caller that stores something derived from the value under the
     * revision's fingerprint (an OAuth token minted with a client secret) needs the
     * pair this answers.
     * <p>
     * {@code beforeDecrypt} is given that record's metadata before anything is
     * decrypted, so a caller that refuses the revision (its grant does not admit
     * the asker, its {@code allowedHosts} leaves the destination out) has nothing
     * decrypted for it. Whatever it throws propagates unchanged.
     * <p>
     * The default cannot give that guarantee and refuses rather than fall back to
     * the two reads; the vault provider implements it.
     *
     * @param reference
     *            the secret reference to resolve
     * @param beforeDecrypt
     *            run on the record's metadata before it is decrypted; throws to
     *            refuse it. {@code null} checks nothing
     * @return the plaintext and the metadata of the record it came from, never
     *         {@code null}
     * @throws SecretNotFoundException
     *             if the secret does not exist
     * @throws SecretProviderException
     *             if resolution fails, or the provider cannot read the two together
     */
    default ResolvedSecret resolveWithMetadata(SecretReference reference, Consumer<SecretMetadata> beforeDecrypt)
            throws SecretNotFoundException, SecretProviderException {
        throw new SecretProviderException(getClass().getSimpleName() + " cannot read a secret's value together with its metadata");
    }

    /**
     * A plaintext and the metadata of the stored record it was decrypted from; see
     * {@link #resolveWithMetadata}. {@code toString} never shows the plaintext.
     */
    record ResolvedSecret(String plaintext, SecretMetadata metadata) {

        @Override
        public String toString() {
            return "ResolvedSecret[plaintext=<REDACTED>, metadata=" + metadata + "]";
        }
    }

    /**
     * List all secret keys for a given tenant.
     *
     * @param tenantId
     *            the tenant identifier
     * @return list of metadata for all secrets in the tenant
     * @throws SecretProviderException
     *             if the operation fails
     */
    List<SecretMetadata> listKeys(String tenantId) throws SecretProviderException;

    /**
     * Every tenant this provider holds secrets for — at least the default tenant.
     * <p>
     * For sweeps that must reach every grant, such as removing a permanently
     * deleted agent from them ({@link VaultGrantService#revokeDeletedAgent}). The
     * default answers the default tenant only, which is all a provider without
     * tenant bookkeeping can promise.
     *
     * @throws SecretProviderException
     *             if the tenants cannot be read
     */
    default List<String> listTenants() throws SecretProviderException {
        return List.of(SecretReference.DEFAULT_TENANT);
    }

    /**
     * Whether {@code storedChecksum} — as returned in {@link SecretMetadata} — is
     * the checksum of {@code plaintext} for the given tenant.
     * <p>
     * Callers must not compute this comparison themselves: the current (keyed)
     * checksum scheme uses an HMAC key that only the provider holds, so a caller
     * with just the plaintext cannot reproduce a keyed checksum. This method hides
     * both the keyed scheme and the legacy bare-SHA-256 scheme behind one call, so
     * dedup and value-match keep working across the upgrade.
     * <p>
     * The default implementation understands only the legacy scheme, which is
     * correct for the in-memory and test doubles that never write keyed checksums;
     * the vault provider overrides it to also verify keyed checksums.
     *
     * @param tenantId
     *            the owning tenant
     * @param storedChecksum
     *            the checksum from {@link SecretMetadata#checksum()}
     * @param plaintext
     *            the candidate value
     * @return true when the checksum matches the plaintext
     */
    default boolean matchesChecksum(String tenantId, String storedChecksum, String plaintext) {
        return storedChecksum != null && VaultChecksum.matches(null, tenantId, storedChecksum, plaintext);
    }

    /**
     * Rotate the Data Encryption Key (DEK) for a specific tenant: adds a new DEK
     * generation, then sweeps existing sealed data onto it.
     * <p>
     * The old generations are kept, not replaced, so a row that has not been swept
     * yet still names a key that exists and decrypts. The single irreversible step
     * is the insert of the new generation; everything after it is idempotent and
     * safe to re-run.
     *
     * @param tenantId
     *            the tenant whose DEK to rotate
     * @return the number of secrets moved onto the new generation
     * @throws SecretProviderException
     *             if the new generation could not be installed, or if it was
     *             installed but some rows are still on an older one — the message
     *             says which case it is
     */
    int rotateDek(String tenantId) throws SecretProviderException;

    /**
     * Reset the vault for a specific tenant. Deletes ALL secrets and the DEK,
     * allowing the vault to start fresh with the current master key.
     * <p>
     * This is a <b>destructive</b> operation — all encrypted secrets for the tenant
     * will be permanently deleted. This bypasses DEK decryption entirely, making it
     * safe to call even when the master key has changed.
     *
     * @param tenantId
     *            the tenant to reset
     * @return the number of secrets that were deleted
     * @throws SecretProviderException
     *             if the reset fails
     */
    int resetTenant(String tenantId) throws SecretProviderException;

    /**
     * Check if the secret provider is properly configured and operational.
     *
     * @return true if the provider can resolve secrets
     */
    boolean isAvailable();

    /**
     * Encrypt arbitrary runtime data with a tenant's data-encryption key, without
     * storing it as a named secret.
     * <p>
     * Exists for OAuth grants. A grant is not a secret in the vault's sense — it is
     * not author-managed, not referenced by name, not subject to
     * {@code allowedAgents}, and must never appear in an export — so it does not
     * belong in the secret collection. What it DOES need is exactly the vault's
     * envelope encryption and exactly the vault's per-tenant DEK: a second key
     * hierarchy for refresh tokens would mean a second key to rotate, a second
     * master key to lose, and a second place for the crypto to be subtly wrong.
     *
     * @param tenantId
     *            whose DEK to seal with; created on first use, as for a secret
     * @param plaintext
     *            the value to seal; {@code null} passes through as {@code null}
     *            rather than sealing an empty value, so a grant that simply has no
     *            refresh token stays distinguishable from one whose refresh token
     *            sealed to nothing
     * @return the ciphertext and the name of the key that sealed it, or
     *         {@code null} when {@code plaintext} was null
     * @throws SecretProviderException
     *             when the vault is inactive or the DEK cannot be obtained. Note
     *             the availability check comes first: a null plaintext against an
     *             inactive vault still throws, it does not return null
     */
    SealedValue seal(String tenantId, String plaintext) throws SecretProviderException;

    /**
     * Reverse of {@link #seal}.
     *
     * @param tenantId
     *            whose DEK the value was sealed with
     * @param sealed
     *            the ciphertext to open, as {@link #seal} returned it
     * @return the plaintext, or {@code null} when {@code sealed} is null or carries
     *         no ciphertext — the mirror of {@code seal}, so a value that was never
     *         sealed round-trips as absent rather than as an error
     * @throws SecretProviderException
     *             when the vault is inactive, the DEK cannot be obtained, or the
     *             ciphertext fails its authentication tag. As with {@code seal},
     *             the availability check precedes the null check
     */
    String unseal(String tenantId, SealedValue sealed) throws SecretProviderException;

    /**
     * {@link #seal(String, String)}, with the ciphertext bound to {@code context}
     * as GCM additional authenticated data (AAD).
     * <p>
     * The two-argument form binds nothing, so a sealed value copied from one row
     * into another — one user's refresh token into another user's grant, an access
     * token into the refresh-token field — opened there without complaint. Bound to
     * a context that names the row and the field, the copy fails authentication
     * instead. The tenant and the DEK generation are bound as well, so the caller
     * only names what is specific to its own row.
     *
     * @param context
     *            a stable description of where the value lives (e.g. the
     *            connection, principal and token kind of a grant). It must be
     *            reconstructable from the row at read time and must not change
     *            without a re-seal
     */
    default SealedValue seal(String tenantId, String plaintext, String context) throws SecretProviderException {
        throw new SecretProviderException("This secret provider cannot seal values bound to a context");
    }

    /**
     * Reverse of {@link #seal(String, String, String)}. A value sealed by the
     * two-argument {@link #seal(String, String)} (every value written before
     * context binding existed) still opens: the bound form is tried first and the
     * unbound one only if that fails, the same coexistence rule named secrets use.
     * A DEK rotation re-seals every such value in its bound form.
     */
    default String unseal(String tenantId, SealedValue sealed, String context) throws SecretProviderException {
        throw new SecretProviderException("This secret provider cannot open values bound to a context");
    }

    /**
     * Seals several values of ONE row under one and the same DEK generation.
     * <p>
     * A row records a single {@code dekId} for all its sealed fields. Sealing them
     * one call at a time picks the active generation once per call, so a rotation
     * committing between the calls sealed the fields under two generations while
     * the row named only the first — the second field then never opened again (an
     * OAuth grant whose refresh token was lost that way had to be reconnected).
     *
     * @param plaintexts
     *            the values; a {@code null} element yields a {@code null} result at
     *            that position
     * @param contexts
     *            one AAD context per value, as for
     *            {@link #seal(String, String, String)}
     * @return the sealed values, in order, all naming the same {@code dekId}
     */
    default List<SealedValue> sealAll(String tenantId, List<String> plaintexts, List<String> contexts) throws SecretProviderException {
        throw new SecretProviderException("This secret provider cannot seal values bound to a context");
    }

    /**
     * Stores a deployment-level value, sealed, unless one is already stored under
     * {@code name}, and returns whichever value is stored afterwards.
     * <p>
     * For key material other subsystems must keep stable across a KEK rotation —
     * the audit ledger's HMAC key is the one that exists. Held outside every
     * tenant's secrets: it cannot be listed, resolved through a {@code ${vault:…}}
     * reference or deleted over the secrets API. The insert-if-absent is what makes
     * every replica adopt the same value.
     *
     * @return the value stored under {@code name} once the call returns
     * @throws SecretProviderException
     *             if the vault is unavailable or the value cannot be stored or read
     */
    default String pinSystemValue(String name, String candidate) throws SecretProviderException {
        throw new SecretProviderException("This secret provider cannot hold system values");
    }

    /**
     * The system value pinned under {@code name}, or empty when none is. The value
     * is authenticated by its sealing, so a row written straight into the database
     * without the vault's keys is not returned.
     *
     * @throws SecretProviderException
     *             if the vault is unavailable or the value cannot be read or opened
     */
    default Optional<String> readSystemValue(String name) throws SecretProviderException {
        return Optional.empty();
    }

    /**
     * Ciphertext, its initialization vector, and the name of the key that sealed
     * it.
     * <p>
     * The {@code dekId} is what makes rotation survivable: a value carries the DEK
     * generation it was sealed under, so it stays readable after the tenant moves
     * to a newer generation and until a sweep has re-sealed it. Callers persist it
     * alongside the ciphertext and hand it back on {@link #unseal}.
     * <p>
     * {@code toString} is overridden because this travels through log statements
     * and debugger views on the token-refresh path.
     */
    record SealedValue(String ciphertext, String iv, String dekId) {

        /**
         * For ciphertext whose sealing key is not recorded — everything written before
         * generations existed. It reads as generation 1, which is what those rows are
         * actually sealed with.
         */
        public SealedValue(String ciphertext, String iv) {
            this(ciphertext, iv, null);
        }

        @Override
        public String toString() {
            return "SealedValue[<REDACTED>]";
        }
    }

    /**
     * The metadata of a secret exactly as it is stored, without the check
     * {@link #getMetadata} makes on its grant.
     * <p>
     * For showing a secret to an administrator, who has to be able to look at a
     * grant in order to repair it. <b>Never for an access decision</b>: use
     * {@link #getMetadata} or {@link #resolveWithMetadata} for those.
     */
    default SecretMetadata getStoredMetadata(SecretReference reference) throws SecretNotFoundException, SecretProviderException {
        return getMetadata(reference);
    }

    /**
     * The key names of {@code tenantId} whose grant is not believed and which are
     * therefore not handed out until an administrator confirms them — see
     * {@link GrantIntegrityException}. Empty when the provider makes no such check.
     */
    default Set<String> unverifiedGrantKeys(String tenantId) throws SecretProviderException {
        return Set.of();
    }

    /**
     * Whether this one secret is in the state {@link #unverifiedGrantKeys}
     * describes. Never throws for a secret that cannot be checked: that is
     * {@code true}.
     */
    default boolean isGrantUnverified(SecretReference reference) {
        return false;
    }

    /**
     * An administrator's confirmation that grants are right as they are stored: the
     * secrets named become usable again with exactly the stored
     * {@code allowedAgents} and {@code allowedHosts}.
     *
     * @param tenantId
     *            the tenant, or {@code null} for every tenant
     * @param keyName
     *            one key of {@code tenantId}, or {@code null} for all of its keys
     * @return the secrets whose grant was confirmed by this call, and those that
     *         needed it and could not be confirmed because a list changed while the
     *         call ran
     * @throws GrantIntegrityException
     *             when no grant can be confirmed at all right now, with the way
     *             back
     */
    default StoredGrantConfirmations acceptStoredGrants(String tenantId, String keyName) throws SecretProviderException {
        return new StoredGrantConfirmations(List.of(), List.of());
    }

    /**
     * What a confirmation of several stored grants did.
     *
     * @param confirmed
     *            the secrets whose grant was confirmed by this call, each with the
     *            two lists exactly as they were confirmed (taken at the write, not
     *            read again afterwards)
     * @param unresolved
     *            the secrets that needed confirming and were not: a list changed
     *            while the call ran, or holds an entry that is not text. They are
     *            still not handed out
     * @param interrupted
     *            whether the call stopped on a failure after it had confirmed
     *            {@code confirmed}: secrets it did not reach still need confirming
     */
    record StoredGrantConfirmations(List<SecretMetadata> confirmed, List<SecretMetadata> unresolved, boolean interrupted) {

        /** A call that went through. */
        public StoredGrantConfirmations(List<SecretMetadata> confirmed, List<SecretMetadata> unresolved) {
            this(confirmed, unresolved, false);
        }
    }

    /**
     * {@link #updateAllowedHosts(SecretReference, List)} guarded on the host list
     * the caller last saw.
     *
     * @param expectedAllowedHosts
     *            the list the caller read, compared as a set with absent and empty
     *            equal; {@code null} applies the update unconditionally
     * @throws HostsConflictException
     *             if the host list is no longer {@code expectedAllowedHosts};
     *             nothing was written
     */
    default GrantWrite updateAllowedHosts(SecretReference reference, List<String> allowedHosts, List<String> expectedAllowedHosts)
            throws SecretNotFoundException, SecretProviderException {
        return updateAllowedHosts(reference, allowedHosts);
    }

    /**
     * One committed write of a secret, told by the write itself and not by a read
     * before or after it: another editor's change is never part of it.
     *
     * @param before
     *            the secret exactly as this write replaced it; null when it created
     *            the secret
     * @param after
     *            the secret as this write stored it
     */
    record GrantWrite(SecretMetadata before, SecretMetadata after) {
    }

    /** What an administrator was shown when confirming one secret's grant. */
    record ShownGrant(List<String> allowedAgents, List<String> allowedHosts) {
    }

    /** The outcome of {@link #acceptStoredGrant}. */
    enum GrantAcceptance {
        /** The stored grant was confirmed and the secret is handed out again. */
        ACCEPTED,
        /** The grant was verified already; nothing was done. */
        NOTHING_TO_CONFIRM,
        /**
         * The stored lists are not, or no longer, the ones shown; nothing was
         * confirmed.
         */
        CHANGED,
        /**
         * A stored list holds an entry that is not text. It cannot be confirmed, only
         * replaced with a grant edit.
         */
        MALFORMED
    }

    /**
     * What {@link #acceptStoredGrant} did.
     *
     * @param confirmed
     *            for {@link GrantAcceptance#ACCEPTED}, the secret with the two
     *            lists exactly as they were confirmed; otherwise null
     */
    record GrantConfirmation(GrantAcceptance outcome, SecretMetadata confirmed) {
    }

    /**
     * An administrator's confirmation of one secret's grant.
     *
     * @param shown
     *            the lists the administrator looked at, or {@code null} to confirm
     *            whatever is stored. When given, the grant is confirmed only if the
     *            stored lists still mean the same (an absent agent list means all
     *            agents, an absent host list means any destination)
     * @throws GrantIntegrityException
     *             when no grant can be confirmed at all right now, with the way
     *             back
     */
    default GrantConfirmation acceptStoredGrant(SecretReference reference, ShownGrant shown)
            throws SecretNotFoundException, SecretProviderException {
        return new GrantConfirmation(GrantAcceptance.NOTHING_TO_CONFIRM, null);
    }

    // === Exception types ===

    class SecretNotFoundException extends Exception {
        public SecretNotFoundException(String message) {
            super(message);
        }
    }

    class SecretProviderException extends Exception {
        public SecretProviderException(String message) {
            super(message);
        }

        public SecretProviderException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The write itself failed. The database may have stored it all the same, its
     * acknowledgement lost.
     */
    class WriteOutcomeUnknownException extends SecretProviderException {
        private final boolean update;

        /**
         * @param update
         *            whether the write was one of an existing secret, not a create
         */
        public WriteOutcomeUnknownException(String message, Throwable cause, boolean update) {
            super(message, cause);
            this.update = update;
        }

        /** Whether the write, if it is stored, replaced something. */
        public boolean isUpdate() {
            return update;
        }
    }

    /**
     * A secret's grant — who may use it, or where it may be sent — is stored in a
     * state this deployment did not write, so it is not believed and the secret is
     * not handed out. The message is written for an administrator and names the
     * call that confirms the stored grant.
     */
    class GrantIntegrityException extends SecretProviderException {
        public GrantIntegrityException(String message) {
            super(message);
        }
    }

    /**
     * A conditional host-list update found the list already changed by somebody
     * else. Carries the list as it now stands.
     */
    class HostsConflictException extends SecretProviderException {
        private final List<String> currentAllowedHosts;

        public HostsConflictException(String message, List<String> currentAllowedHosts) {
            super(message);
            this.currentAllowedHosts = currentAllowedHosts == null ? List.of() : SecretMetadata.copyOf(currentAllowedHosts);
        }

        public List<String> getCurrentAllowedHosts() {
            return currentAllowedHosts;
        }
    }

    /**
     * A conditional grant update found the grant already changed by somebody else.
     * Carries the grant as it now stands, so the caller can show it rather than
     * re-read it.
     */
    class GrantConflictException extends SecretProviderException {
        private final List<String> currentAllowedAgents;

        public GrantConflictException(String message, List<String> currentAllowedAgents) {
            super(message);
            this.currentAllowedAgents = currentAllowedAgents == null ? List.of() : SecretMetadata.copyOf(currentAllowedAgents);
        }

        public List<String> getCurrentAllowedAgents() {
            return currentAllowedAgents;
        }
    }
}
