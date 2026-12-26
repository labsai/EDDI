/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.grants;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Persistence for {@link ConnectionGrant}s, keyed
 * {@code (tenantId, connectionName, principal)}.
 * <p>
 * Six of these methods carry the concurrency design and are not ordinary CRUD:
 * {@link #claimRefresh}, {@link #renewRefreshClaim},
 * {@link #storeRefreshedHoldingClaim}, {@link #completeRefresh},
 * {@link #deleteIfClaimed} and {@link #updateSealedTokens}. Read their comments
 * before changing any of them.
 * <p>
 * <b>The version is the claim generation.</b> Every write that replaces a
 * grant's tokens or lifecycle fields advances {@code version}, and so does
 * taking the refresh claim. A claimant re-reads the row after its claim landed,
 * so the version it holds names its own claim: once a successor has claimed,
 * every version-guarded write of the former claimant misses. The writes a
 * refresh makes are fenced by the claim id as well, which also covers a node of
 * an earlier version that claims without advancing the version.
 */
public interface IConnectionGrantStore {

    /** The grant for this triple (the key is unique), or empty. */
    Optional<ConnectionGrant> find(String tenantId, String connectionName, String principal);

    /** Creates or replaces a grant. Bumps {@code version} and {@code updatedAt}. */
    void upsert(ConnectionGrant grant);

    /**
     * Atomically takes the refresh lease, and only if it is free.
     * <p>
     * A single conditional update — {@code refreshInProgress IS NULL OR
     * refreshLeaseExpiresAt < now} — because a read-then-write lets two replicas
     * both observe it free. This is the <b>cross-replica gate</b> and it happens
     * <b>before</b> any network call, which is the entire point of the design: an
     * earlier draft relied on a version CAS alone, and a CAS is checked at write
     * time — by then both replicas have already called the token endpoint and a
     * provider with rotating refresh tokens (Google, Atlassian) has already
     * invalidated one of them. The CAS would then dutifully serialise two writes,
     * one carrying a token the provider had already killed, and the user is
     * silently logged out.
     * <p>
     * <b>One clock.</b> "now" is the <em>database's</em> clock, both where the
     * expiry is written ({@code now + lease}) and where it is compared. The caller
     * passes a duration, never an instant. An expiry written from the claimant
     * JVM's clock and compared on a contender JVM's clock frees a live lease early
     * by exactly the skew between the two, and a lease freed early is a second
     * replica refreshing while the first is still in flight.
     *
     * @param lease
     *            how long the claimant owns the refresh. Must be longer than the
     *            token-endpoint timeout, or a slow provider frees the lease while
     *            the claimant is still in flight and reintroduces exactly the
     *            double refresh this prevents. Must also be non-null and positive:
     *            a missing lease is not a shorter one but a permanent one, since
     *            the predicate asks whether the lease has expired and
     *            {@code NULL < CURRENT_TIMESTAMP} is NULL rather than true.
     *            Implementations reject it instead of writing a grant whose refresh
     *            can never be claimed again
     * @param claimantId
     *            names this one claim, not only the replica taking it: the write
     *            that completes it and the release are fenced by it, so a claim
     *            taken again later, by the same replica as well, is another claim
     * @return true if this caller now owns the refresh. The claim advanced the
     *         row's version (the claim generation, see the type's comment), so the
     *         claimant reads the row again before it writes
     */
    boolean claimRefresh(String tenantId, String connectionName, String principal, String claimantId, Duration lease);

    /**
     * Renews the refresh claim's lease to {@code lease} from now (the store's
     * clock) and writes nothing else: only while the row is still at the version
     * the claimant read after its claim and the claim is still
     * {@code claimantId}'s.
     * <p>
     * For the claimant immediately before it sends the stored refresh token to the
     * provider. Between taking the claim and that request the claimant reads the
     * grant, opens its refresh token and resolves the client credential from the
     * vault, and any of those can stall. A lease that ran out meanwhile can be
     * taken over at any moment, and the successor would present the same refresh
     * token: a provider that rotates refresh tokens then rejects one of the two, or
     * revokes the grant. The write fences cannot prevent that, since they act after
     * the provider has seen both requests. One conditional write settles it
     * instead: either the claim is still this claimant's, with a fresh lease
     * (longer than the longest token-endpoint timeout) in which the request goes
     * out at once, or a successor holds it and nothing is sent.
     * <p>
     * A lease that expired with nobody claiming is still this claim, and is
     * renewed, as by {@link #storeRefreshedHoldingClaim}: no other claimant exists
     * to send anything. The version is not advanced: the row's tokens did not
     * change, and the claimant's later writes are guarded by the version it read.
     *
     * @param expectedVersion
     *            the version the claimant read after its claim landed
     * @param lease
     *            positive; validated as by {@link #claimRefresh}
     * @return true if the lease was renewed and the claim is still this one's
     */
    boolean renewRefreshClaim(String tenantId, String connectionName, String principal, String claimantId, long expectedVersion, Duration lease);

    /**
     * Writes the tokens a token request just returned, at once, and keeps the
     * claim: only while the row is still at the version the claimant read after its
     * claim and the claim is still {@code claimantId}'s, and the lease is then
     * renewed to {@code lease} from now (the store's clock).
     * <p>
     * For the claimant between the provider's answer and its final write. A
     * provider with rotating refresh tokens has retired the one stored by the time
     * it answers, so anything that runs after the answer (re-reading the client
     * credential's fingerprint, proving a mailbox's account) runs with the new
     * refresh token already stored, and a claimant that stalls or dies there leaves
     * its successor the live token rather than the retired one. Write the tokens
     * unbound, and for a grant whose tokens may not be served yet already expired:
     * a successor that finds them renews them. The claim stays, so the replicas
     * waiting for it keep waiting rather than refresh again.
     * <p>
     * A lease that expired without anybody else claiming is still this claimant's
     * claim, and the write lands (and renews it). Once a successor has claimed,
     * nothing lands: the successor read the row at its own claim's version and is
     * refreshing it, and an earlier claimant's write would move the version from
     * under the successor's, so the answer the provider gave the successor would be
     * refused in favour of an older one. A former claimant whose provider had
     * already rotated the stored refresh token loses that answer; the successor
     * then presents a retired token and the grant needs reconnecting. That is the
     * price of one writer per claim, and it takes a claimant stalled for a whole
     * lease between the provider's answer and this write.
     *
     * @return true if the write landed; the row's version is then
     *         {@code expectedVersion + 1}
     */
    boolean storeRefreshedHoldingClaim(ConnectionGrant grant, long expectedVersion, String claimantId, Duration lease);

    /**
     * Writes a refreshed (or failed) grant and releases the claim, in one
     * conditional write that lands only while all of these hold on the row:
     * <ul>
     * <li>the version is {@code expectedVersion}: nobody claimed or wrote since the
     * caller's read or its own last write;</li>
     * <li>the claim is {@code claimantId}'s and its lease has not expired, judged
     * by the store's clock: once a lease expired a successor may claim at any
     * moment, and a write landing just before it would move the version from under
     * the successor's first read;</li>
     * <li>the stored access token is still the one sealed with
     * {@code expectedAccessTokenIv}: a DEK re-seal does not advance the version
     * ({@link #updateSealedTokens}), and writing back tokens sealed before it would
     * put the grant back on the generation the sweep just moved it off.</li>
     * </ul>
     * A miss writes nothing, the lease included.
     * <p>
     * The claim is the gate; this is the final write guard. Both exist because they
     * fail differently: the claim stops a second token request from being made, and
     * this guard stops the write of a claimant that lost its claim.
     *
     * @param expectedVersion
     *            the version read after the claim was taken, or the one
     *            {@link #storeRefreshedHoldingClaim} left
     * @param expectedAccessTokenIv
     *            the IV of the access token the row holds as the caller last read
     *            or wrote it; {@code null} matches a row without one
     * @return true if the write landed
     */
    boolean completeRefresh(ConnectionGrant grant, long expectedVersion, String expectedAccessTokenIv, String claimantId);

    /**
     * Releases a lease without writing a new token — the claimant failed and the
     * next caller should be free to retry immediately rather than waiting out the
     * lease. Only {@code claimantId}'s own claim.
     */
    void releaseRefresh(String tenantId, String connectionName, String principal, String claimantId);

    /** Deletes one grant. This is what "disconnect" means. */
    boolean delete(String tenantId, String connectionName, String principal);

    /**
     * Deletes one grant, but only while the row is still the write whose access
     * token was sealed with {@code accessTokenIv}.
     * <p>
     * For a writer taking back a grant it has just stored. A delete by key alone
     * removes whatever holds the triple by the time it runs — including a later
     * link of the same account that completed in between, which is a grant the user
     * has no reason to think is gone. The IV is fresh random bytes for every seal,
     * so it names one write without {@link #upsert} having to report a version
     * back.
     * <p>
     * A DEK re-seal in the gap changes the IV too, and the delete then misses. That
     * is the safe direction: the grant stays until the user disconnects or the
     * connection is deleted, rather than a live grant being removed.
     *
     * @param accessTokenIv
     *            the IV of the grant the caller wrote; {@code null} matches nothing
     * @return true if that exact grant was removed
     */
    boolean deleteIfSealedWith(String tenantId, String connectionName, String principal, String accessTokenIv);

    /**
     * Deletes one grant, but only while the refresh claim is still
     * {@code claimantId}'s, the row is at {@code expectedVersion} and its access
     * token is the one sealed with {@code accessTokenIv}, all judged in one
     * conditional delete.
     * <p>
     * For a refresh claimant that proved the tokens it just stored belong to
     * another account (a mailbox grant's account check). The IV alone does not
     * protect a successor: a claimant that stalled in the check past its lease can
     * be replaced by one that claimed but has not written yet, so the row still
     * holds the IV the stalled claimant stored. Deleting it then would remove the
     * row the successor is refreshing, and the successor's answer (a refresh token
     * the provider may just have rotated) would have nowhere to be stored. With the
     * claim in the condition such a delete misses, and the successor checks the
     * account itself. A lease that ran out with nobody claiming is still this
     * claim, and the delete lands.
     *
     * @param expectedVersion
     *            the version the claimant's own last write left
     * @param accessTokenIv
     *            the IV of the access token the claimant stored; {@code null}
     *            matches nothing
     * @return true if that grant was removed
     */
    boolean deleteIfClaimed(String tenantId, String connectionName, String principal, String claimantId, long expectedVersion,
                            String accessTokenIv);

    /**
     * Deletes every grant belonging to a connection. Called when the connection
     * itself is deleted, so tokens do not outlive the thing that produced them.
     */
    int deleteByConnection(String tenantId, String connectionName);

    /**
     * Every grant a principal holds, for the "your linked accounts" page and for
     * GDPR erasure. Token ciphertext is included in the objects; callers must not
     * serialise them to a client.
     */
    List<ConnectionGrant> findByPrincipal(String tenantId, String principal);

    /**
     * Every grant a principal holds in <em>any</em> tenant, for the GDPR Art. 15/20
     * export. Token ciphertext is included in the objects; the exporter copies out
     * metadata only and must never serialise these.
     */
    List<ConnectionGrant> findAllByPrincipal(String principal);

    /**
     * Deletes every grant a principal holds, in every tenant, for GDPR Art. 17
     * erasure. A grant holds a live refresh token for the user's account at a third
     * party, so leaving it behind kept a working credential for an erased identity.
     *
     * @return how many grants were deleted
     */
    int deleteAllByPrincipal(String principal);

    /**
     * Every grant in a tenant, for DEK rotation and for listing a connection's
     * mailbox grants ({@code MailboxGrants.list}).
     * <p>
     * Deliberately not exposed over REST: this returns token ciphertext for the
     * whole tenant. The rotation re-seals the ciphertext and never decrypts it into
     * anything that outlives the call; the mailbox listing reads only names, status
     * and timestamps.
     */
    List<ConnectionGrant> findByTenant(String tenantId);

    /**
     * Writes re-sealed token ciphertext in place, leaving the grant's lifecycle
     * fields alone.
     * <p>
     * Separate from {@link #upsert} because rotation is not a grant update: it must
     * not bump {@code updatedAt}, must not touch a refresh lease it does not own,
     * and must not change what any concurrent refresh sees except the bytes it is
     * about to rewrite anyway. It deliberately does <b>not</b> bump {@code version}
     * either — a re-seal is invisible to anyone holding a version, and invalidating
     * their CAS would fail a refresh that has nothing wrong with it. The one write
     * that could undo a re-seal, a refresh's {@link #completeRefresh} writing back
     * tokens it read or stored before it, is guarded by the access token's IV for
     * that reason.
     *
     * @param expectedVersion
     *            the version the row was read at. A refresh that landed in between
     *            has already sealed its tokens with the current DEK, so losing this
     *            guard means the work is done, not that it must be forced through
     * @param expectedAccessTokenIv
     *            the access-token IV the row was read with (null when it held no
     *            access token). The version alone does not name one link: a
     *            disconnect followed by a new link starts the version again, and a
     *            re-seal computed from the old link must not land on the new one.
     *            The IV is random per sealing, so it differs per link
     * @return whether the write landed
     */
    boolean updateSealedTokens(ConnectionGrant grant, long expectedVersion, String expectedAccessTokenIv);

    /**
     * Counts the tenant's grants in one status. No production code calls this yet;
     * no grant-status gauge is registered.
     */
    long countByStatus(String tenantId, ConnectionGrant.Status status);

    /**
     * How many grants a connection holds, across every principal and status.
     * <p>
     * Exists so an update that changes a connection's {@code authType} or
     * {@code binding} can be refused while linked accounts still exist: their
     * refresh tokens would otherwise stay at rest under a name the resolver no
     * longer reads them for. A count rather than a listing, because the caller
     * needs a number for its refusal and must never receive token ciphertext.
     */
    long countByConnection(String tenantId, String connectionName);
}
