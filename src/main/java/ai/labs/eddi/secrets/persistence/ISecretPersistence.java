/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.persistence;

import ai.labs.eddi.secrets.crypto.VaultGrantBinding;
import ai.labs.eddi.secrets.model.EncryptedDek;
import ai.labs.eddi.secrets.model.EncryptedSecret;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Low-level persistence interface for secrets vault storage. Implementations
 * handle CRUD operations on encrypted secrets and DEKs in the database.
 * <p>
 * This interface is separate from {@link ai.labs.eddi.secrets.ISecretProvider}
 * which handles the higher-level encrypt/decrypt/resolve logic. The persistence
 * layer only deals with storing and retrieving already-encrypted data.
 * <p>
 * Implementations:
 * <ul>
 * <li>{@code MongoSecretPersistence} — MongoDB (default)</li>
 * <li>{@code PostgresSecretPersistence} — PostgreSQL (activated when
 * {@code eddi.datastore.type=postgres})</li>
 * </ul>
 *
 * @author ginccc
 * @since 6.0.0
 */
public interface ISecretPersistence {

    // ─── Secrets ───

    /**
     * Insert or update an encrypted secret. The composite key is
     * {@code (tenantId, keyName)}.
     * <p>
     * A {@code null} {@code allowedAgents}, {@code allowedHosts} or
     * {@code description} means "not supplied": an update leaves the stored value
     * alone, and an insert writes the wildcard grant, no host restriction (any
     * destination) and no description. A value write that did not mention the grant
     * used to reset a narrowed grant to {@code ["*"]} and wipe the description —
     * and, being a whole-row write, to revert any grant edit that landed between
     * the caller's read and this write.
     *
     * @throws PersistenceException
     *             if the write fails
     */
    void upsertSecret(EncryptedSecret secret);

    /**
     * Insert an encrypted secret only if no row exists for
     * {@code (tenantId, keyName)}. Atomic: the check and the insert are one
     * statement against the store's unique {@code (tenantId, keyName)} constraint,
     * so of any number of concurrent callers exactly one gets {@code true}, and an
     * existing row is never touched.
     *
     * @return {@code true} if this call inserted the row, {@code false} if one
     *         already existed
     * @throws PersistenceException
     *             if the write fails for any reason other than the row existing
     */
    boolean insertSecretIfAbsent(EncryptedSecret secret);

    /**
     * Find an encrypted secret by tenant and key name.
     *
     * @throws PersistenceException
     *             if the read fails
     */
    Optional<EncryptedSecret> findSecret(String tenantId, String keyName);

    /**
     * Delete an encrypted secret.
     *
     * @return true if a secret was actually deleted
     * @throws PersistenceException
     *             if the delete fails
     */
    boolean deleteSecret(String tenantId, String keyName);

    /**
     * List all encrypted secrets for a given tenant.
     *
     * @throws PersistenceException
     *             if the read fails
     */
    List<EncryptedSecret> listSecretsByTenant(String tenantId);

    /**
     * Rewrites one secret's ciphertext, IV, dekId, lastRotatedAt and checksum, but
     * only while the row still names {@code expectedDekId}. The checksum is written
     * because a rotation is what moves a legacy bare SHA-256 checksum onto the
     * keyed form; it is the row's own checksum (or that upgrade), never another
     * value's.
     *
     * @param expectedDekId
     *            the dekId read from the row, exactly as stored — a missing value
     *            matches a missing value, so a pre-generation row is guarded on
     *            being pre-generation
     * @return false if another writer changed the row's sealing first, in which
     *         case nothing was written
     * @throws PersistenceException
     *             if the write fails
     */
    boolean updateSecretSealing(EncryptedSecret secret, String expectedDekId);

    /**
     * Replaces one secret's ciphertext and IV with a re-seal of the SAME value
     * under the SAME DEK generation, but only while the row still carries
     * {@code expectedIv}.
     * <p>
     * Exists to retire the pre-AAD form of a row the moment it is read (L10 of the
     * 2026-10-17 security review). The guard is the IV rather than the dekId,
     * because the row stays on its generation: a concurrent {@code store} that
     * replaced the value under the same generation changes the IV (every seal draws
     * a fresh one), and a dekId guard would not see it — the re-seal would then
     * write the OLD value back over the new one. Neither {@code dekId} nor
     * {@code lastRotatedAt} is touched: this is not a rotation.
     * <p>
     * The default writes nothing, so an implementation that does not support it
     * simply keeps reading the row through the legacy path.
     *
     * @return whether the row was rewritten
     * @throws PersistenceException
     *             if the write fails
     */
    default boolean resealSecretInPlace(String tenantId, String keyName, String dekId, String expectedIv, String encryptedValue, String iv) {
        return resealSecretInPlace(tenantId, keyName, dekId, expectedIv, encryptedValue, iv, null);
    }

    /**
     * {@link #resealSecretInPlace(String, String, String, String, String, String)},
     * also replacing the row's checksum when {@code checksum} is not {@code null} —
     * how a legacy bare SHA-256 checksum is retired in the same guarded write.
     *
     * @return whether the row was rewritten
     * @throws PersistenceException
     *             if the write fails
     */
    default boolean resealSecretInPlace(String tenantId, String keyName, String dekId, String expectedIv, String encryptedValue, String iv,
                                        String checksum) {
        return false;
    }

    /**
     * {@link #upsertSecret}, but only for a row that exists: it never inserts.
     * <p>
     * A value rotation passes a {@code null} grant, meaning "keep the stored one".
     * As an upsert, a rotation racing a delete re-created the row with the insert
     * defaults, the wildcard grant among them. The caller learns the row is gone
     * and treats the write as the create it has become.
     *
     * @return the row exactly as this write replaced it, from the same statement;
     *         empty when there is none, in which case nothing was written
     * @throws PersistenceException
     *             if the write fails
     */
    Optional<EncryptedSecret> updateSecretIfPresent(EncryptedSecret secret);

    /**
     * Rewrites one secret's {@code allowedAgents} and {@code description}, and
     * nothing else.
     * <p>
     * Deliberately narrow. {@link #upsertSecret} can only express "write the whole
     * row", so an operator who wants to widen a grant through it has to supply the
     * ciphertext — which means holding the plaintext, which is precisely what a
     * vault exists to make unnecessary. This method takes no ciphertext, no IV, no
     * dekId and no checksum, so a grant edit <em>cannot</em> touch the value even
     * by mistake: the guarantee is in the signature, not in a caller's discipline.
     * <p>
     * {@code createdAt} and {@code lastRotatedAt} are untouched for the same
     * reason. A grant edit is not a rotation and must not read as one afterwards.
     *
     * @param allowedAgents
     *            the replacement grant list, already canonicalised by the caller
     * @param description
     *            the replacement description; a caller that wants the existing one
     *            kept passes it back in, because "leave unchanged" is a
     *            request-level notion and not a storage one
     * @param allowedAgentsTag
     *            the keyed tag of {@code allowedAgents}
     *            ({@link VaultGrantBinding}), written in the same statement as the
     *            list so the two can never be seen apart
     * @return the row exactly as this write replaced it, from the same statement;
     *         empty if no such {@code (tenantId, keyName)} row exists, in which
     *         case nothing was written
     * @throws PersistenceException
     *             if the write fails
     */
    Optional<EncryptedSecret> updateSecretGrant(String tenantId, String keyName, List<String> allowedAgents, String description,
                                                String allowedAgentsTag);

    /**
     * {@link #updateSecretGrant} guarded on the grant the caller last saw.
     * <p>
     * Two operators editing the same grant from two browser tabs each send a full
     * replacement list built from what they loaded, so the second write silently
     * reverts the first — including a narrowing that was the whole point of the
     * first. With the list the editor started from as a precondition the second
     * write matches nothing and the caller can say so.
     *
     * @param expectedAllowedAgents
     *            the grant the caller read, canonicalised — {@code ["*"]} also
     *            matches a row whose grant is absent or empty, since every layer
     *            reads those as the wildcard too
     * @param description
     *            unlike {@link #updateSecretGrant}, {@code null} here leaves the
     *            stored description untouched in the same atomic write, so a
     *            description edit that lands after the caller's read is not
     *            reverted
     * @return the row as this write replaced it; empty if the row does not exist
     *         <em>or</em> its grant is no longer {@code expectedAllowedAgents}; the
     *         caller re-reads to tell which
     * @throws PersistenceException
     *             if the write fails
     */
    Optional<EncryptedSecret> updateSecretGrantIfUnchanged(String tenantId, String keyName, List<String> expectedAllowedAgents,
                                                           List<String> allowedAgents, String description, String allowedAgentsTag);

    /**
     * Rewrites one secret's {@code allowedHosts} and nothing else — the destination
     * allow-list counterpart of {@link #updateSecretGrant}, narrow for the same
     * reason: an operator adding a host to a vaulted key no longer has its
     * plaintext, and a method whose signature cannot name the ciphertext cannot
     * touch it.
     *
     * @param allowedHosts
     *            the replacement list, already validated and lower-cased by the
     *            caller; an empty list removes the restriction
     * @param allowedHostsTag
     *            the keyed tag of {@code allowedHosts}, written in the same
     *            statement as the list
     * @return the row exactly as this write replaced it, from the same statement;
     *         empty if no such {@code (tenantId, keyName)} row exists, in which
     *         case nothing was written
     * @throws PersistenceException
     *             if the write fails
     */
    Optional<EncryptedSecret> updateSecretAllowedHosts(String tenantId, String keyName, List<String> allowedHosts, String allowedHostsTag);

    /**
     * Gives one of a secret's two grant lists its keyed tag without changing the
     * list — how a row written before tags existed is brought onto them.
     * <p>
     * Guarded on both things the caller read: the list must still <em>mean</em>
     * {@code listAsRead} (the same set; for agents every spelling of the wildcard
     * is one, for hosts absent and empty are one) and the tag must still be
     * {@code tagAsRead}. The tag was computed from that read, so writing it over a
     * list that has changed since would leave a row that no longer verifies. A
     * concurrent grant edit therefore wins, and it stores its own tag.
     *
     * @param field
     *            which list
     * @param listAsRead
     *            the list the tag was computed from
     * @param tagAsRead
     *            the tag the row carried when it was read; null for none
     * @param newTag
     *            the tag to store
     * @return whether the tag was written; false when the row is gone or either
     *         guard no longer holds
     * @throws PersistenceException
     *             if the write fails
     */
    boolean bindSecretGrantTag(String tenantId, String keyName, VaultGrantBinding.Field field, List<String> listAsRead, String tagAsRead,
                               String newTag);

    /**
     * Gives both grant lists of a secret their tags in <b>one</b> statement — an
     * administrator's confirmation of the pair of lists they were shown.
     * <p>
     * Guarded on all four things that were read: both lists must still mean what
     * they meant and both tags must still be what they were. So the confirmation is
     * one decision: either the stored pair is the pair that was looked at and both
     * tags are written, or nothing is. Two guarded writes, one per list, could
     * leave one list confirmed and the other refused.
     *
     * @return whether the two tags were written
     * @throws PersistenceException
     *             if the write fails
     */
    boolean confirmSecretGrantTags(String tenantId, String keyName, List<String> agentsAsRead, String agentsTagAsRead, String newAgentsTag,
                                   List<String> hostsAsRead, String hostsTagAsRead, String newHostsTag);

    /**
     * Writes one secret's "may be sent as data" permission and nothing else. Every
     * other write of a secret keeps it.
     *
     * @param sendAsDataTag
     *            the keyed tag that is the permission (see
     *            {@link VaultGrantBinding#sendAsDataTag}), or {@code null} to take
     *            it away
     * @return the secret exactly as it was before this write; empty when it does
     *         not exist (no row is ever created)
     */
    Optional<EncryptedSecret> updateSecretSendAsData(String tenantId, String keyName, String sendAsDataTag);

    /**
     * {@link #updateSecretAllowedHosts} guarded on the host list the caller last
     * saw, compared as a set with absent and empty equal — the host-list twin of
     * {@link #updateSecretGrantIfUnchanged}. An editor that sends back the list it
     * loaded must not put back a host somebody removed meanwhile.
     *
     * @return the row as this write replaced it; empty if the row does not exist or
     *         its host list is no longer {@code expectedAllowedHosts}, and nothing
     *         was written
     * @throws PersistenceException
     *             if the write fails
     */
    Optional<EncryptedSecret> updateSecretAllowedHostsIfUnchanged(String tenantId, String keyName, List<String> expectedAllowedHosts,
                                                                  List<String> allowedHosts, String allowedHostsTag);

    /**
     * Records that a secret was just resolved, writing {@code lastAccessedAt} and
     * nothing else.
     * <p>
     * Resolution used to record this by re-upserting the whole row it had read.
     * That is a read-modify-write of every field, so a resolve that read the row
     * just before a grant edit — or a rotation — wrote it back a moment later and
     * silently undid that edit. A single-field write has nothing stale to put back.
     *
     * @throws PersistenceException
     *             if the write fails; callers treat this as best-effort
     */
    void touchLastAccessed(String tenantId, String keyName, Instant lastAccessedAt);

    // ─── DEKs ───

    /**
     * Insert or update an encrypted DEK. The key is {@code (tenantId, generation)}.
     *
     * @throws PersistenceException
     *             if the write fails
     */
    void upsertDek(EncryptedDek dek);

    /**
     * Inserts a DEK generation, and only if that generation does not exist yet.
     * <p>
     * This is the commit point of a DEK rotation, which is why it is an insert and
     * not an upsert: two replicas rotating the same tenant at once must produce one
     * winner and one clean refusal, never two keys claiming the same generation.
     *
     * @return false if {@code (tenantId, generation)} was already taken
     * @throws PersistenceException
     *             if the write fails for any other reason
     */
    boolean insertDek(EncryptedDek dek);

    /**
     * Rewrites one DEK generation's wrapping — its encrypted key and IV — but only
     * while the row still carries {@code expectedIv}.
     * <p>
     * Used by KEK rotation. An upsert here could recreate a generation a tenant
     * reset deleted a moment earlier, or overwrite a wrapping another rotation has
     * just written; the guard turns both into a clean {@code false} the caller
     * re-reads.
     *
     * @return false if the row is gone or was re-wrapped by somebody else first, in
     *         which case nothing was written
     * @throws PersistenceException
     *             if the write fails
     */
    boolean updateDekWrapping(EncryptedDek dek, String expectedIv);

    /**
     * Deletes one DEK generation, but only while it still carries
     * {@code expectedIv} — i.e. only the exact wrapping the caller inserted.
     * <p>
     * Used to take back a DEK a node wrapped under a KEK that turned out, a moment
     * later, to be retired: before anything is sealed with it, so nothing is lost.
     *
     * @return false if the row is gone or was re-wrapped meanwhile
     * @throws PersistenceException
     *             if the delete fails
     */
    boolean deleteDekIfWrappedWith(String tenantId, int generation, String expectedIv);

    /**
     * Find the tenant's <b>active</b> DEK — the highest generation it holds.
     *
     * @throws PersistenceException
     *             if the read fails
     */
    Optional<EncryptedDek> findDek(String tenantId);

    /**
     * Find one specific DEK generation, so ciphertext can be opened with the key it
     * names rather than with whatever is newest.
     *
     * @throws PersistenceException
     *             if the read fails
     */
    Optional<EncryptedDek> findDek(String tenantId, int generation);

    /**
     * Every generation a tenant holds, oldest first.
     *
     * @throws PersistenceException
     *             if the read fails
     */
    List<EncryptedDek> listDeks(String tenantId);

    /**
     * Delete every DEK generation for a specific tenant. Used when a tenant's vault
     * is reset.
     *
     * @throws PersistenceException
     *             if the delete fails
     */
    void deleteDek(String tenantId);

    /**
     * List all encrypted DEKs across all tenants and all generations. Used during
     * KEK rotation to re-wrap every key with the new master key — every generation,
     * since ciphertext that has not been swept yet still depends on an older one.
     *
     * @throws PersistenceException
     *             if the read fails
     */
    List<EncryptedDek> listAllDeks();

    // ─── Metadata ───

    /**
     * Whether this store keeps metadata at all. A property of the implementation,
     * never concluded from what a read returned: on a store that does, a missing or
     * damaged entry is a finding, and grants are not believed without a check.
     */
    boolean keepsMetadata();

    /**
     * Read a vault infrastructure metadata value by key. Used for per-deployment
     * configuration like the KEK salt.
     *
     * @param key
     *            the metadata key
     * @return the value, or null if not found
     * @throws PersistenceException
     *             if the read fails
     * @throws DamagedMetadataException
     *             if the entry exists but holds no text; an entry that exists is
     *             never answered with null
     */
    default String getMetaValue(String key) {
        return null; // Default = no metadata store available
    }

    /**
     * Write a vault infrastructure metadata value by key. Creates or updates the
     * entry.
     *
     * @param key
     *            the metadata key
     * @param value
     *            the value to store
     * @throws PersistenceException
     *             if the write fails
     */
    default void setMetaValue(String key, String value) {
        // Default = no-op
    }

    /**
     * Store {@code value} under {@code key} only if no value is stored there yet,
     * and return the value that is stored afterwards — the caller's own on a first
     * write, the existing one otherwise. Unlike
     * {@link #setMetaValue(String, String)} this never overwrites, so concurrent
     * creators of a one-time value (the vault's checksum key) converge on a single
     * winner instead of the last writer silently replacing a value others have
     * already used.
     * <p>
     * The default is a non-atomic read-then-write, adequate only for a store
     * without concurrent writers; the database-backed implementations override it
     * with an atomic insert-if-absent.
     *
     * @param key
     *            the metadata key
     * @param value
     *            the value to store if none exists
     * @return the value stored under {@code key} after the call, or null if the
     *         store keeps no metadata
     * @throws PersistenceException
     *             if the read or write fails
     */
    default String setMetaValueIfAbsent(String key, String value) {
        String existing = getMetaValue(key);
        if (existing != null) {
            return existing;
        }
        setMetaValue(key, value);
        return getMetaValue(key);
    }

    /**
     * Removes a metadata value. Removing an absent key is not an error.
     *
     * @throws PersistenceException
     *             if the delete fails
     */
    default void deleteMetaValue(String key) {
        // Default = no-op
    }

    /**
     * Removes a metadata value only while it still equals {@code expected}, so a
     * value another writer replaced in between is kept. Used to take back a
     * one-time value written under a key that was retired meanwhile (the vault's
     * checksum key), without deleting the re-wrapped value a KEK rotation may have
     * put in its place.
     * <p>
     * The default is a non-atomic read-then-delete, adequate only for a store
     * without concurrent writers; the database-backed implementations override it
     * with an atomic conditional delete.
     *
     * @return whether a value was removed
     * @throws PersistenceException
     *             if the read or delete fails
     */
    default boolean deleteMetaValueIfEquals(String key, String expected) {
        if (!Objects.equals(getMetaValue(key), expected)) {
            return false;
        }
        deleteMetaValue(key);
        return true;
    }

    /**
     * Removes every metadata value whose key starts with {@code prefix}.
     * <p>
     * Used when an operator adopts a new master key after losing the old one: the
     * sealed system values ({@code system-value:*}) name DEKs that are about to be
     * deleted, and left in place they would fail authentication forever instead of
     * being re-created.
     *
     * @return how many values were removed
     * @throws PersistenceException
     *             if the delete fails
     */
    int deleteMetaValuesWithPrefix(String prefix);
}
