/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.oauth;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.connections.AccessTokenSupplier;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.CredentialReferenceResolver;
import ai.labs.eddi.connections.MailboxGrants;
import ai.labs.eddi.connections.grants.ConnectionGrant;
import ai.labs.eddi.connections.grants.IConnectionGrantStore;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

/**
 * Produces a live access token for a connection and principal, refreshing when
 * needed.
 *
 * <h3>The refresh race, and why the ordering is the design</h3> Two
 * conversations hitting an expired grant at once both call the token endpoint.
 * With rotating refresh tokens — Google, Atlassian — the second call
 * invalidates the first, and a user who did nothing wrong is silently logged
 * out.
 * <p>
 * The fix is a claim taken <b>before</b> the network call:
 * <ol>
 * <li><b>Claim</b> — one atomic conditional update on the grant row. This is
 * the cross-replica gate.</li>
 * <li><b>Claimant refreshes.</b> Non-claimants poll the row for the new token
 * until the lease expires, then retry the claim rather than refreshing
 * blind.</li>
 * <li><b>Write</b>, guarded by a version CAS, clearing the lease.</li>
 * </ol>
 * An earlier design used the CAS alone. A CAS is checked at <em>write</em>
 * time, by which point both replicas have already called the endpoint and the
 * provider has already rotated one token away — the CAS then dutifully
 * serialises two writes, one carrying a token that is already dead.
 * <p>
 * The in-process {@code ConcurrentHashMap} of in-flight futures collapses
 * concurrent callers on one replica before they contend on the row. It is an
 * optimisation on top of the claim, never a substitute: it cannot see the other
 * four pods.
 * <p>
 * The lease TTL must exceed the token-endpoint timeout, or a slow provider
 * frees the lease while the claimant is still in flight and reintroduces the
 * double refresh. That relationship is asserted at construction rather than
 * left to a comment.
 *
 * <h3>Tokens are bound to the credential that obtained them</h3> Every stored
 * grant records the fingerprint of the client credential (secret or private
 * key) its tokens were obtained with: which vault secret the field expanded to,
 * that secret's revision and its agent grant
 * ({@link ConnectionGrant#getCredentialBinding}). A token is handed out only
 * while the field still has that fingerprint. Otherwise it is renewed under the
 * current credential, through the same claim as an expiry: a service account
 * mints again; an authorization-code grant refreshes, presenting its refresh
 * token with the current client credential. A provider that rejects that
 * refresh marks the grant {@code REFRESH_FAILED}, and the user authorizes
 * again; the grant is never deleted for a changed credential, so a user's
 * consent is not thrown away for something a refresh can carry over. A row
 * written before the binding existed has none, and is renewed once on its next
 * use (#1179); an authorization-code row of that kind without a refresh token
 * cannot be renewed, is marked {@code REFRESH_FAILED} on that first use, and
 * the account is linked again.
 * <p>
 * The fingerprint a token is stored under comes from the same resolution as the
 * credential sent to the provider
 * ({@link CredentialReferenceResolver#resolveVaultBackedWithBindingFor}), which
 * reads the value from the vault rather than from a plaintext cache, so it
 * names the revision actually used. It is read once more after the provider's
 * answer, and a credential that changed in between leaves the grant unbound.
 *
 * <h3>A refresh's answer is stored before anything else runs</h3> A provider
 * with rotating refresh tokens has retired the stored one by the time it
 * answers. So the claimant writes the new pair at once, unbound and still
 * holding the claim, with its lease renewed
 * ({@link IConnectionGrantStore#storeRefreshedHoldingClaim}); only then does it
 * re-read the credential's fingerprint (and, for a mailbox, prove the account),
 * and a second write binds the grant and releases the claim. A claimant that
 * stalls or dies in between leaves its successor the live refresh token. Every
 * write and release is fenced by the claim's own id, and taking a claim
 * advances the grant's version, so a claimant whose lease was taken over writes
 * nothing at all after its successor claimed: neither its answer, nor a
 * binding, nor a {@code REFRESH_FAILED} mark, nor a release of the successor's
 * claim, nor (for a mailbox of another account) a delete.
 * <p>
 * Fences on the writes cannot stop the request itself: by the time a write is
 * refused, the provider has seen it. So the claimant renews its lease
 * immediately before it sends a refresh token
 * ({@link IConnectionGrantStore#renewRefreshClaim}), in one conditional write
 * fenced by its claim and the version it read. A claimant that stalled, after
 * claiming, long enough for a successor to take the lease over (reading the
 * grant, opening its refresh token, resolving the client credential) sends
 * nothing; one whose renewal lands sends at once, under a fresh lease.
 */
@ApplicationScoped
public class OAuthTokenService implements AccessTokenSupplier {

    private static final Logger LOGGER = Logger.getLogger(OAuthTokenService.class);

    /**
     * Treat a token as expired this long before it really is, so a provider whose
     * clock differs from ours by a second does not produce a 401 that looks random.
     * <p>
     * The ceiling, not a constant: a token whose whole lifetime is shorter than
     * twice this would never be usable at all. See
     * {@link #effectiveMargin(ConnectionConfiguration, ConnectionGrant)}.
     */
    static final Duration EXPIRY_MARGIN = Duration.ofSeconds(30);

    /**
     * The expiry a refreshed mailbox grant is stored with until its account is
     * proved. Not "now": expiry is judged by each reader's clock, and a node of an
     * earlier version, which ignores the credential binding, would serve a token
     * that expires "now" by the writer's clock if its own clock ran behind by more
     * than the expiry margin. Nothing is that far behind the epoch.
     */
    static final Instant STAGED_EXPIRY = Instant.EPOCH;

    /** How long a claimant owns the refresh. Must exceed the endpoint timeout. */
    static final Duration REFRESH_LEASE = Duration.ofSeconds(60);

    /** How long a non-claimant waits for the claimant's result before retrying. */
    static final Duration AWAIT_TIMEOUT = REFRESH_LEASE;

    /**
     * The await deadline actually applied. {@link #AWAIT_TIMEOUT} in production;
     * shortened by a test so the lease-expired branch — a claimant that never
     * returns — can be reached without waiting out a real lease.
     */
    private volatile Duration awaitTimeout = AWAIT_TIMEOUT;

    /** See {@link #onJoinForTests}. */
    private volatile Runnable joinHook;

    /** Poll interval while awaiting another replica's refresh. */
    static final Duration AWAIT_POLL_INTERVAL = Duration.ofMillis(250);

    private final IConnectionGrantStore grantStore;
    private final OAuthTokenClient tokenClient;
    private final ISecretProvider secretProvider;
    private final CredentialReferenceResolver credentialReferenceResolver;
    private final MeterRegistry meterRegistry;
    private final IConnectionStore connectionStore;

    /** Per-JVM single-flight, keyed by grant. */
    private final ConcurrentHashMap<String, CompletableFuture<BoundAccessToken>> inFlight = new ConcurrentHashMap<>();

    /**
     * Connections already warned about a sub-margin token lifetime. The condition
     * is a property of the provider, so it would otherwise be logged on every
     * single resolve for as long as the connection exists.
     */
    private final Set<String> shortLifetimeWarned = ConcurrentHashMap.newKeySet();

    /**
     * Identifies this replica; every claim it takes is named by this and a fresh id
     * of its own (see {@link #newClaimId}), so the writes and the release of one
     * claim cannot touch another, a later one of this replica's included.
     */
    private final String claimantId = UUID.randomUUID().toString();

    /**
     * Re-proves a {@code MAILBOX} grant's account after every refresh.
     * Field-injected so the constructor the tests use stays as it is; a service
     * built without it refuses to refresh a mailbox grant rather than skipping the
     * check.
     */
    @Inject
    MailboxAccountCheck mailboxAccountCheck;

    @Inject
    public OAuthTokenService(IConnectionGrantStore grantStore, OAuthTokenClient tokenClient, ISecretProvider secretProvider,
            CredentialReferenceResolver credentialReferenceResolver, MeterRegistry meterRegistry, IConnectionStore connectionStore) {
        this.grantStore = grantStore;
        this.tokenClient = tokenClient;
        this.secretProvider = secretProvider;
        this.credentialReferenceResolver = credentialReferenceResolver;
        this.meterRegistry = meterRegistry;
        this.connectionStore = connectionStore;
        // Checked against the CEILING a connection can configure, not against the
        // default. The default is what an unconfigured connection uses; the ceiling
        // is what the slowest configurable one uses, and it is the slow one that
        // decides whether the lease can expire mid-flight.
        if (REFRESH_LEASE.compareTo(OAuthTokenClient.MAX_TIMEOUT) <= 0) {
            throw new IllegalStateException("The refresh lease must outlast the longest configurable token-endpoint timeout, or a slow "
                    + "provider frees the lease while the claimant is still in flight and two replicas refresh the same grant.");
        }
    }

    @Override
    public String accessToken(ConnectionConfiguration connection, String principal) {
        return boundAccessToken(connection, principal).value();
    }

    /**
     * The token {@link #accessToken} hands out, with the fingerprint of the client
     * credential it was obtained with: the binding of the stored grant it came
     * from, or the one a mint or refresh confirmed. Never {@code null} for a token
     * this service hands out, since it hands out bound tokens only.
     */
    @Override
    public BoundAccessToken boundAccessToken(ConnectionConfiguration connection, String principal) {
        String tenantId = tenantOf(connection);
        Optional<ConnectionGrant> existing = grantStore.find(tenantId, connection.getName(), principal);
        boolean serviceAccount = connection.getAuthType() != null && connection.getAuthType().isServiceAccount();

        if (existing.isEmpty()) {
            if (serviceAccount) {
                // A service account needs no human step: the first call mints it.
                return mintSingleFlight(connection, tenantId, principal);
            }
            throw new ConnectionException(ConnectionException.Reason.NOT_CONNECTED, "Connection '" + connection.getName()
                    + "' has no grant for this user yet. Connect the account first (POST /connections/" + connection.getName() + "/authorize).");
        }

        ConnectionGrant grant = existing.get();
        refuseRevoked(connection, grant);
        if (grant.getStatus() == ConnectionGrant.Status.REFRESH_FAILED) {
            if (serviceAccount) {
                // Re-authenticating IS the service-account renewal path — there is
                // no refresh token that could have gone stale and no human to bring
                // back. Left terminal, a single rejected mint (a rotated client secret,
                // a provider returning invalid_client for a minute) parks a row that no
                // API can clear, and the connection stays dead until somebody edits the
                // database. The upsert replaces the dead row rather than adding to it.
                return mintSingleFlight(connection, tenantId, principal);
            }
            throw new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE, "The grant for connection '" + connection.getName()
                    + "' is REFRESH_FAILED. The user must reconnect the account.");
        }
        if (servable(connection, grant)) {
            return servedFrom(tenantId, grant, connection);
        }
        return refreshSingleFlight(connection, tenantId, principal);
    }

    /**
     * REVOKED is terminal for every flow, service accounts included: somebody
     * decided this grant should stop working, and renewing or re-minting it would
     * undo that. Asked of every read a token request or a write is decided on: the
     * first, the claimant's re-read, and the one before a service token is stored.
     */
    private static void refuseRevoked(ConnectionConfiguration connection, ConnectionGrant grant) {
        if (grant.getStatus() == ConnectionGrant.Status.REVOKED) {
            boolean serviceAccount = connection.getAuthType() != null && connection.getAuthType().isServiceAccount();
            throw new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE, "The grant for connection '" + connection.getName()
                    + "' is REVOKED" + (serviceAccount ? "; no new token is requested for it." : ". The user must reconnect the account."));
        }
    }

    /**
     * Whether {@code grant}'s access token may be handed out: unexpired, and bound
     * to the credential the connection names now. Asked at all three places a
     * stored token is released — the first read, the claimant's re-read and a
     * waiter adopting another replica's refresh — so a token minted under a
     * replaced credential is never released by the path that went to renew it.
     */
    private boolean servable(ConnectionConfiguration connection, ConnectionGrant grant) {
        return grant.isAccessTokenUsable(Instant.now(), effectiveMargin(connection, grant)) && boundToCurrentCredential(connection, grant);
    }

    /**
     * Whether {@code grant} was obtained with the client credential the connection
     * names now (see {@link ConnectionGrant#getCredentialBinding}).
     * <p>
     * Compared against the cached state of the secret first: the grant check that
     * ran before this service was reached has just read it. A difference is
     * confirmed against the vault before the token is renewed, so a stale cache on
     * this node does not renew, on every request, a token another node bound to the
     * newer state. A grant without a binding was written before tokens were bound,
     * or under a credential that changed while it was obtained, and is renewed.
     */
    private boolean boundToCurrentCredential(ConnectionConfiguration connection, ConnectionGrant grant) {
        return isCurrentCredential(connection, grant.boundFingerprint());
    }

    /**
     * Whether {@code binding} is the fingerprint of the client credential
     * {@code connection} names now: the cached state first, then, on a difference,
     * the vault. {@code null} matches nothing.
     */
    private boolean isCurrentCredential(ConnectionConfiguration connection, String binding) {
        if (binding == null) {
            return false;
        }
        return binding.equals(credentialBinding(connection, false)) || binding.equals(credentialBinding(connection, true));
    }

    /**
     * The fingerprint of the client credential {@code connection} names now, read
     * from the vault: what a grant obtained with it now is bound to. {@code null}
     * when it names no existing vault secret, which binds nothing.
     */
    public String credentialBinding(ConnectionConfiguration connection) {
        return credentialBinding(connection, true);
    }

    private String credentialBinding(ConnectionConfiguration connection, boolean fresh) {
        AuthType authType = connection.getAuthType();
        return credentialReferenceResolver.credentialBinding(connection.getOauth().clientCredentialReference(authType), connection.getName(),
                connection.getOauth().clientCredentialDescription(authType), fresh);
    }

    /**
     * The client credential changed while a token was being obtained with it, so
     * the token cannot be said to belong to the credential the agent's grant was
     * checked against. Transient: the next request obtains one under the settled
     * credential.
     */
    private static ConnectionException credentialChanged(ConnectionConfiguration connection) {
        return new CredentialChanged("The client credential of connection '" + connection.getName()
                + "' changed while a token was being obtained with it, so that token is not handed out. Retry shortly.");
    }

    /**
     * See {@link #credentialChanged}. Its own type so the refresh claimant rethrows
     * it past the failure classification: the grant was just written (unbound), so
     * it is neither a provider rejection nor a transient failure that left it
     * unchanged.
     */
    static final class CredentialChanged extends ConnectionException {
        CredentialChanged(String message) {
            super(Reason.SECRET_CHANGING, message);
        }
    }

    /**
     * The credential binding could not be read after the provider answered a
     * refresh. The provider may already have rotated the refresh token away, so the
     * grant was written unbound with the new tokens rather than left as it was: the
     * next use renews it. Transient, and its own type for the same reason as
     * {@link CredentialChanged}: the grant is not unchanged, which is what the
     * failure classification would report.
     */
    static final class BindingUnconfirmed extends ConnectionException {
        BindingUnconfirmed(String message, Throwable cause) {
            super(Reason.TOKEN_ENDPOINT_UNAVAILABLE, message, cause);
        }
    }

    /**
     * Collapses concurrent callers on this replica, then defers to the
     * cross-replica claim.
     */
    private BoundAccessToken refreshSingleFlight(ConnectionConfiguration connection, String tenantId, String principal) {
        return singleFlight(connection, flightKey(tenantId, connection, principal), () -> refreshOrAwait(connection, tenantId, principal));
    }

    /**
     * Mints through the same single-flight a refresh uses.
     * <p>
     * A cold start is N conversations discovering the missing grant in the same
     * millisecond, and called directly the mint gives each of them its own token
     * request. The cross-replica claim is deliberately not involved:
     * {@code client_credentials} has no refresh token for a second request to
     * rotate away, so a duplicate across pods costs one wasted call rather than a
     * logged-out user, while the fan-out worth removing is the one inside a single
     * replica.
     */
    private BoundAccessToken mintSingleFlight(ConnectionConfiguration connection, String tenantId, String principal) {
        return singleFlight(connection, flightKey(tenantId, connection, principal), () -> mintServiceGrant(connection, tenantId, principal));
    }

    /**
     * The OAuth identity is part of the key: a caller that already sees a changed
     * client, endpoint, scope, audience or key must not join a flight still
     * acquiring a token for the previous one. So is the credential the copy is
     * pinned to ({@code clientCredentialReference}): two copies of one stored
     * connection can sign with different keys (a discovery request pinned to a
     * replacement while an acquisition still holds the old, rejected one), and a
     * request must not inherit the failure of a flight that never used its key.
     */
    private static String flightKey(String tenantId, ConnectionConfiguration connection, String principal) {
        OAuthConfig oauth = connection.getOauth();
        String credential = oauth == null ? "" : String.valueOf(oauth.clientCredentialReference(connection.getAuthType()));
        return tenantId + "|" + connection.getName() + "|" + principal + "|" + OAuthConfig.identityFingerprint(oauth) + "|" + credential;
    }

    /**
     * One token acquisition per grant per replica; everybody else joins it.
     * <p>
     * The work runs on the CALLING thread, not on a pool. {@code supplyAsync} would
     * put it on the common ForkJoinPool, where the non-claimant's polling wait — a
     * genuinely blocking operation — occupies a thread sized for CPU work and
     * shared with every parallel stream in the process.
     * <p>
     * Exceptions are unwrapped for joiners. A {@link CompletableFuture} wraps
     * whatever it was completed with in a {@link CompletionException}, and the
     * whole point of {@link ConnectionException.Reason} is that callers switch on
     * it — a wrapped exception silently turns "reconnect required" into an
     * unclassified failure.
     * <p>
     * A joined flight may have started under another client credential: the key is
     * the grant, and the connection's credential reference can change (a rotated
     * secret, a repointed {@code ${vars:…}}) while a flight is under way. Its token
     * is taken only when it is bound to the credential the joining caller's
     * connection names now, in every grant-enforcement mode; otherwise the caller
     * acquires again, under the current credential. One acquisition per grant still
     * holds: the second one starts after the first has finished.
     */
    private BoundAccessToken singleFlight(ConnectionConfiguration connection, String key, Supplier<BoundAccessToken> acquire) {
        for (int joined = 0;; joined++) {
            var flight = new CompletableFuture<BoundAccessToken>();
            CompletableFuture<BoundAccessToken> existing = inFlight.putIfAbsent(key, flight);
            if (existing == null) {
                return ownFlight(key, flight, acquire);
            }
            Runnable joining = joinHook;
            if (joining != null) {
                joining.run();
            }
            BoundAccessToken token = join(existing);
            if (token != null && isCurrentCredential(connection, token.credentialBinding())) {
                return token;
            }
            if (joined >= 1) {
                // The credential changed under two flights in a row.
                increment("eddi.connection.token.refresh.count", "outcome", "credential_changed");
                throw credentialChanged(connection);
            }
            // The joined flight has completed; taken out of the map here (its owner may
            // not have yet), so the next attempt starts a flight rather than joining it.
            inFlight.remove(key, existing);
        }
    }

    /**
     * Runs {@code acquire} as the owner of {@code flight}, registered for
     * {@code key}, and completes it for the callers that joined.
     */
    private BoundAccessToken ownFlight(String key, CompletableFuture<BoundAccessToken> flight, Supplier<BoundAccessToken> acquire) {
        try {
            BoundAccessToken token = acquire.get();
            flight.complete(token);
            return token;
        } catch (RuntimeException e) {
            // Completed exceptionally so joiners fail the same way rather than
            // waiting out the timeout on a future nobody will ever complete.
            flight.completeExceptionally(e);
            throw e;
        } finally {
            // Removed by the creator, so the next expiry starts a fresh flight.
            // Leaving a completed future in the map would serve one stale token
            // forever.
            inFlight.remove(key, flight);
        }
    }

    /** Joins a flight another caller owns, unwrapping its completion exception. */
    private static BoundAccessToken join(CompletableFuture<BoundAccessToken> flight) {
        try {
            return flight.join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException runtime
                    ? runtime
                    : new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "Token refresh failed", e.getCause());
        }
    }

    /**
     * Claims the refresh or waits for the replica that holds it. Takes no grant:
     * the claimant re-reads it inside the claim ({@link #refreshAsClaimant}) and a
     * waiter reads each poll, so the one the caller read is never acted on.
     */
    private BoundAccessToken refreshOrAwait(ConnectionConfiguration connection, String tenantId, String principal) {
        Instant deadline = Instant.now().plus(awaitTimeout);
        while (true) {
            String claimId = newClaimId();
            if (grantStore.claimRefresh(tenantId, connection.getName(), principal, claimId, REFRESH_LEASE)) {
                increment("eddi.connection.token.refresh.claim.count", "outcome", "claimed");
                return refreshAsClaimant(connection, tenantId, principal, claimId);
            }
            // Somebody else is refreshing. Poll for their result rather than making a
            // second token request: with rotating refresh tokens, the second request
            // is what kills the first one's token.
            AwaitOutcome awaited = awaitAnotherRefresh(connection, tenantId, principal, deadline);
            if (awaited.token() != null) {
                increment("eddi.connection.token.refresh.claim.count", "outcome", "awaited");
                return awaited.token();
            }
            if (awaited.grantGone() && connection.getAuthType() != null && connection.getAuthType().isServiceAccount()) {
                // Dropped because the provider refused it (discardRejected). There is no
                // account to connect again: the connection's own credentials obtain a new one.
                return mintServiceGrant(connection, tenantId, principal);
            }
            if (awaited.grantGone()) {
                // The grant was deleted mid-refresh — a disconnect, or the connection
                // itself being removed. Retrying the claim can never succeed (the
                // claim is not an upsert), so looping until the deadline would stall
                // the turn for a minute and then report the wrong reason.
                throw new ConnectionException(ConnectionException.Reason.NOT_CONNECTED, "The grant for connection '" + connection.getName()
                        + "' was removed while a token refresh was in progress. Connect the account again.");
            }
            if (awaited.leaseFree()) {
                // The claimant gave the lease back without writing a token: it failed
                // transiently, or it died. No token is coming, so polling on would burn
                // the whole await timeout — a minute of dead air for every waiter after
                // one provider hiccup. Claim instead. The poll already paced this by an
                // interval, and the deadline below still bounds a permanently contended
                // grant, so this cannot spin.
                increment("eddi.connection.token.refresh.claim.count", "outcome", "lease_released");
                continue;
            }
            if (Instant.now().isAfter(deadline)) {
                // The lease outlived its holder — a crashed replica, or one that hung.
                // Retry the claim rather than refreshing blind, so exactly one caller
                // proceeds even now.
                //
                // This JVM-clock comparison is a POLLING HINT only: a deadline this
                // replica set, measured on this replica's own clock, deciding when to
                // stop waiting and ask again. Whether the lease has really expired is
                // never decided here. The claim below decides it, as a conditional
                // update against the store's clock, and simply fails if the holder's
                // lease is still live — so skew between replicas can cost a waiter an
                // early retry or a late one, never a second refresh.
                increment("eddi.connection.token.refresh.claim.count", "outcome", "lease_expired");
                String lateClaimId = newClaimId();
                if (grantStore.claimRefresh(tenantId, connection.getName(), principal, lateClaimId, REFRESH_LEASE)) {
                    return refreshAsClaimant(connection, tenantId, principal, lateClaimId);
                }
                throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "Timed out waiting for a token refresh on "
                        + "connection '" + connection.getName() + "'. Another node holds the refresh lease.");
            }
        }
    }

    /**
     * A fresh id for one claim: this replica's id and one of the claim's own, so
     * the fenced writes of one claim never match another (see
     * {@link IConnectionGrantStore#completeRefresh}).
     */
    private String newClaimId() {
        return claimantId + "/" + UUID.randomUUID();
    }

    /**
     * The result of waiting for another replica's refresh.
     *
     * @param token
     *            the adopted access token, or null if none arrived
     * @param grantGone
     *            the grant row disappeared, which no amount of further waiting can
     *            fix — distinguished from "not ready yet" so the caller can fail
     *            fast with the right reason instead of spinning to the deadline
     * @param leaseFree
     *            the lease was given back with no token written, so the claimant
     *            failed and nothing is on its way — also distinguished from "not
     *            ready yet", because waiting for a refresh nobody is performing
     *            costs the full timeout and ends in the wrong reason
     */
    private record AwaitOutcome(BoundAccessToken token, boolean grantGone, boolean leaseFree) {
        static AwaitOutcome adopted(BoundAccessToken token) {
            return new AwaitOutcome(token, false, false);
        }

        static AwaitOutcome timedOut() {
            return new AwaitOutcome(null, false, false);
        }

        static AwaitOutcome grantRemoved() {
            return new AwaitOutcome(null, true, false);
        }

        static AwaitOutcome leaseReleased() {
            return new AwaitOutcome(null, false, true);
        }
    }

    /** Polls for a token another replica wrote. */
    private AwaitOutcome awaitAnotherRefresh(ConnectionConfiguration connection, String tenantId, String principal, Instant deadline) {
        while (Instant.now().isBefore(deadline)) {
            try {
                Thread.sleep(AWAIT_POLL_INTERVAL.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE,
                        "Interrupted while waiting for a token refresh on connection '" + connection.getName() + "'.", e);
            }
            Optional<ConnectionGrant> reread = grantStore.find(tenantId, connection.getName(), principal);
            if (reread.isEmpty()) {
                return AwaitOutcome.grantRemoved();
            }
            ConnectionGrant current = reread.get();
            refuseRevoked(connection, current);
            if (current.getStatus() == ConnectionGrant.Status.REFRESH_FAILED) {
                throw new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE, "The grant for connection '" + connection.getName()
                        + "' became unusable during a refresh. "
                        + (connection.getAuthType() != null && connection.getAuthType().isServiceAccount()
                                ? "The provider refused the connection's own credentials; the next use tries again."
                                : "The user must reconnect the account."));
            }
            if (current.getRefreshInProgress() == null) {
                if (servable(connection, current)) {
                    return AwaitOutcome
                            .adopted(servedFrom(tenantId, current, connection));
                }
                return AwaitOutcome.leaseReleased();
            }
        }
        return AwaitOutcome.timedOut();
    }

    private BoundAccessToken refreshAsClaimant(ConnectionConfiguration connection, String tenantId, String principal, String claimId) {
        // Everything after a successful claim runs inside the cleanup scope — the
        // re-read included. It used to sit in front of the try, so a grant that had
        // gone (NOT_CONNECTED) or a store that threw on the read skipped the release
        // and left this replica's lease held until it expired: a minute in which every
        // other caller of this grant waited on a refresh nobody was performing.
        //
        // Null until the re-read succeeds. Only a GRANT_UNUSABLE failure needs it to
        // mark the row, and none can happen before the row has been read.
        ConnectionGrant grant = null;
        // Set once the provider answered and its answer was offered to the store:
        // from then on the grant is no longer this refresh's unchanged one (it holds
        // the answer, or it was taken over), and no failure may be reported or marked
        // as if it were.
        KeptAnswer kept = null;
        try {
            // Re-read INSIDE the claim: between the caller's read and the claim landing,
            // another node may have completed a refresh, in which case there is nothing
            // to do and the newest refresh token is the one to use.
            ConnectionGrant reread = grantStore.find(tenantId, connection.getName(), principal).orElseThrow(() -> new ConnectionException(
                    ConnectionException.Reason.NOT_CONNECTED, "The grant for connection '" + connection.getName() + "' disappeared mid-refresh."));
            // Revoked since the first read. Before `grant` is set, so that the failure
            // handling below does not mark the row REFRESH_FAILED over the revocation.
            refuseRevoked(connection, reread);
            grant = reread;
            if (servable(connection, grant)) {
                return servedFrom(tenantId, grant, connection);
            }
            if (!claimId.equals(grant.getRefreshInProgress())) {
                // The claim is gone already: an account linked again in between (an
                // upsert clears it), or a lease that ran out before the read. No token
                // request without the claim; every write of this one would miss anyway.
                throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "The refresh claim on connection '"
                        + connection.getName() + "' was lost before the token request. The grant is unchanged; retry shortly.");
            }
            RefreshResult refreshed = requestNewToken(connection, tenantId, principal, grant, claimId);
            // Stored at once, before anything else runs: a provider that rotates refresh
            // tokens has already retired the one stored, so a claimant that stalls or
            // dies past this point must leave its successor the new one. Unbound, and for
            // a mailbox already expired, so nothing serves it before it is confirmed; the
            // claim is held and its lease renewed, so the replicas waiting for it keep
            // waiting rather than refresh again.
            kept = keepAnswer(connection, tenantId, principal, grant, refreshed, claimId);
            if (connection.getBinding() == Binding.MAILBOX) {
                recheckMailboxAccount(connection, tenantId, principal, refreshed, kept, claimId);
            }
            return confirmBinding(connection, tenantId, principal, refreshed, kept, claimId);
        } catch (MailboxAccountMismatch | CredentialChanged | BindingUnconfirmed e) {
            // A mismatch has deleted the grant (or left it, unservable, to the claimant
            // that holds it now), and a changed or unconfirmed credential has already
            // left it unbound; none is a provider rejection to mark or a failure that
            // left the grant unchanged, so handleRefreshFailure must not see them.
            throw e;
        } catch (ConnectionException e) {
            if (kept != null) {
                // The new tokens are stored (unbound) and the next use renews them, or
                // the grant was taken over and is its successor's.
                increment("eddi.connection.token.refresh.count", "outcome", "transient");
                throw e;
            }
            if (grant != null) {
                // A grant that vanished is not a refresh failure — there is nothing to
                // mark and nothing transient about it — so it is not counted as one.
                throw handleRefreshFailure(connection, grant, e, claimId);
            }
            throw e;
        } catch (RuntimeException e) {
            // A store or vault failure that is not a ConnectionException — a CAS write
            // throwing, a resolver blowing up. It used to escape the classification
            // entirely: no transient metric, no log line, and a REST caller saw a 500
            // rather than the 503 the reason mapper gives a transient failure. It IS
            // transient, and is reported as such.
            ConnectionException transientFailure = new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE,
                    "Refreshing the grant for connection '" + connection.getName() + "' failed unexpectedly (" + e.getClass().getSimpleName()
                            + "). " + (kept == null
                                    ? "The grant is unchanged; the next request will retry."
                                    : kept.stored()
                                            ? "The new tokens are stored unbound; the next request renews them."
                                            : "Another refresh took the grant over; the next request reads it again."),
                    e);
            if (kept != null) {
                increment("eddi.connection.token.refresh.count", "outcome", "transient");
            } else {
                handleRefreshFailure(connection, grant, transientFailure, claimId);
            }
            throw transientFailure;
        } finally {
            releaseQuietly(tenantId, connection.getName(), principal, claimId);
        }
    }

    /**
     * The provider's answer as {@link #keepAnswer} stored it.
     *
     * @param grant
     *            the row as written: unbound, and for a mailbox already expired
     * @param version
     *            the version it was written at, or {@code -1} when the write did
     *            not land (the claim was taken over or the account linked again,
     *            and the row is no longer this refresh's to write)
     */
    private record KeptAnswer(ConnectionGrant grant, long version) {
        boolean stored() {
            return version >= 0;
        }
    }

    /**
     * Stores the provider's answer unbound, holding the claim and renewing its
     * lease (see {@link IConnectionGrantStore#storeRefreshedHoldingClaim}). A
     * mailbox grant's access token is stored expired at {@link #STAGED_EXPIRY}: it
     * may be served only once {@link #recheckMailboxAccount} has proved the
     * account, and an unbound grant alone is no bar to a node of an earlier
     * version, which judges a token by its expiry only.
     */
    private KeptAnswer keepAnswer(ConnectionConfiguration connection, String tenantId, String principal, ConnectionGrant grant,
                                  RefreshResult refreshed, String claimId) {
        ConnectionGrant kept = buildGrant(connection, tenantId, principal, refreshed.token(), refreshed.refreshToken(), null);
        if (connection.getBinding() == Binding.MAILBOX) {
            kept.setExpiresAt(STAGED_EXPIRY);
        }
        if (grantStore.storeRefreshedHoldingClaim(kept, grant.getVersion(), claimId, REFRESH_LEASE)) {
            return new KeptAnswer(kept, grant.getVersion() + 1);
        }
        // The claim is no longer this one's: its lease ran out and a successor
        // claimed (and is refreshing the row at its own claim's version), or the
        // account was linked again. Either way the row is somebody else's to write,
        // and writing over it would move the version from under them. The caller
        // still gets the access token just obtained, which the provider issued and
        // has not rejected; the refresh token that came with it is not stored.
        LOGGER.warnf("The refresh claim on connection '%s' was taken over before the provider's answer could be stored; the answer is "
                + "served to this request only", sanitize(connection.getName()));
        return new KeptAnswer(kept, -1);
    }

    /**
     * Binds the stored answer to the client credential it was obtained with, once
     * that credential is confirmed unchanged since, and releases the claim. The
     * binding comes with the credential sent, from one resolution, and is read
     * again here, after the answer: the token is bound only when the credential did
     * not change in between, so a binding never names a state other than the
     * credential used. Kept apart from the token request, so that request is never
     * guarded by a comparison made in the same method.
     */
    private BoundAccessToken confirmBinding(ConnectionConfiguration connection, String tenantId, String principal, RefreshResult refreshed,
                                            KeptAnswer kept, String claimId) {
        String binding = refreshed.binding();
        boolean settled;
        try {
            settled = binding != null && binding.equals(credentialBinding(connection, true));
        } catch (RuntimeException e) {
            // The new pair is already stored, unbound, so its token is renewed on its
            // next use (or, when the claim was taken over first, the successor's is);
            // nothing more to write.
            increment("eddi.connection.token.refresh.count", "outcome", "transient");
            LOGGER.warnf("The client credential of connection '%s' could not be read after a refresh; %s", sanitize(connection.getName()),
                    kept.stored() ? "the new tokens are stored unbound and renewed on their next use" : "nothing was stored");
            throw new BindingUnconfirmed("The client credential of connection '" + connection.getName() + "' could not be read to "
                    + "confirm the refreshed token. " + (kept.stored()
                            ? "The new token is kept and renewed on the next request."
                            : "Retry; the grant is refreshed again."),
                    e);
        }
        if (!settled) {
            increment("eddi.connection.token.refresh.count", "outcome", "credential_changed");
            throw credentialChanged(connection);
        }
        if (kept.stored()) {
            ConnectionGrant bound = kept.grant();
            if (connection.getBinding() == Binding.MAILBOX) {
                // Stored expired until the account was proved; written now with its real
                // lifetime, sealed afresh.
                bound = buildGrant(connection, tenantId, principal, refreshed.token(), refreshed.refreshToken(), binding);
            } else {
                bound.bindTo(binding);
            }
            // Fenced by the claim, its lease, the version kept left and the token kept
            // sealed: a write that misses leaves the kept pair as it is, unbound, so it
            // is renewed on its next use and never overwrites a successor's answer or a
            // DEK re-seal.
            if (!grantStore.completeRefresh(bound, kept.version(), kept.grant().getAccessTokenIv(), claimId)) {
                LOGGER.debugf("Binding the refreshed grant of connection '%s' missed: the claim's lease ran out or the row moved on; the "
                        + "tokens stay unbound and are renewed on their next use", sanitize(connection.getName()));
            }
        }
        increment("eddi.connection.token.refresh.count", "outcome", "success");
        return new BoundAccessToken(refreshed.token().accessToken(), binding);
    }

    /**
     * Releases our own lease, and never at the cost of the refresh that just
     * succeeded.
     * <p>
     * Best-effort in the true sense: {@code completeRefresh} has already cleared
     * the lease on the success path, and the release is scoped to this claim's own
     * id so it cannot clear a successor's. What it must not do is throw. This runs
     * in a {@code finally} after the new token is persisted, so a store blip here
     * used to replace a successful return with an exception - the caller saw a
     * failed resolve for a grant that had in fact just been refreshed. The two
     * stores did not even agree on it: Postgres logs and carries on, Mongo
     * propagates. The lease has an expiry, so the worst case of failing to clear it
     * is a short wait, not a stuck grant.
     */
    private void releaseQuietly(String tenantId, String connectionName, String principal, String claimId) {
        try {
            grantStore.releaseRefresh(tenantId, connectionName, principal, claimId);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not release the refresh lease for connection '%s'; it will expire on its own", sanitize(connectionName));
        }
    }

    /**
     * A refreshed {@code MAILBOX} grant whose provider account turned out not to be
     * the mailbox. {@code NOT_CONNECTED} when this refresh deleted the grant;
     * {@code TOKEN_ENDPOINT_UNAVAILABLE} when it could not, because its claim was
     * gone or the store failed, and the grant stays unservable for the claimant
     * that checks it next.
     */
    static final class MailboxAccountMismatch extends ConnectionException {
        MailboxAccountMismatch(Reason reason, String message) {
            super(reason, message);
        }
    }

    /**
     * Proves, before a refreshed mailbox token is used, that it still belongs to
     * the mailbox the grant is filed under (see {@link MailboxAccountCheck}).
     * <p>
     * Three outcomes, three different treatments:
     * <ul>
     * <li><b>Match</b> — nothing to do; the caller binds the grant as for any
     * other.</li>
     * <li><b>Mismatch</b> — proof the grant is somebody else's mailbox. It is
     * deleted under this refresh's claim, logged as a security event, and the
     * caller gets {@code NOT_CONNECTED}, so the next poll fails the same way until
     * an administrator links the right account. The delete is fenced by the claim,
     * the version this refresh's keep left and the access token it kept
     * ({@link IConnectionGrantStore#deleteIfClaimed}): once a successor claimed, or
     * the mailbox was linked again, the row is not this refresh's to delete, and
     * the token is withheld while the claimant that holds the row checks the
     * account itself.</li>
     * <li><b>Could not tell</b> — never a reason to delete: a Gmail API hiccup must
     * not unlink a mailbox. But the new access token must not be served unverified
     * either, and the refresh token the provider may just have rotated must not be
     * lost. The grant is already stored that way ({@link #keepAnswer}: unbound,
     * with an access token expired at {@link #STAGED_EXPIRY} — the next request
     * refreshes and checks again), so this request just fails transiently.</li>
     * </ul>
     *
     * @param kept
     *            the refreshed row as {@link #keepAnswer} stored it
     * @param claimId
     *            this refresh's claim, which a delete must still hold
     */
    private void recheckMailboxAccount(ConnectionConfiguration connection, String tenantId, String principal, RefreshResult refreshed,
                                       KeptAnswer kept, String claimId) {
        String address = MailboxGrants.addressOf(principal).orElse(null);
        MailboxAccountCheck.Outcome outcome;
        ConnectionException unverifiable = null;
        if (address == null) {
            // A MAILBOX connection's grant under a principal that names no mailbox: no
            // flow writes one, so it is not the mailbox's.
            outcome = MailboxAccountCheck.Outcome.MISMATCH;
        } else if (mailboxAccountCheck == null) {
            outcome = MailboxAccountCheck.Outcome.UNAVAILABLE;
        } else {
            try {
                outcome = mailboxAccountCheck.check(connection, refreshed.token().accessToken(), address);
            } catch (ConnectionException e) {
                outcome = MailboxAccountCheck.Outcome.UNAVAILABLE;
                unverifiable = e;
            } catch (RuntimeException e) {
                // Could not tell, as above: escaping here would skip the write below and
                // leave a refresh token the provider may just have rotated away stored.
                outcome = MailboxAccountCheck.Outcome.UNAVAILABLE;
                LOGGER.warnf("The account check of a refreshed mailbox grant on connection '%s' failed unexpectedly (%s)",
                        sanitize(connection.getName()), e.getClass().getSimpleName());
            }
        }
        if (outcome == MailboxAccountCheck.Outcome.MATCH) {
            return;
        }
        if (outcome == MailboxAccountCheck.Outcome.MISMATCH) {
            increment("eddi.connection.token.refresh.count", "outcome", "account_mismatch");
            boolean deleted = false;
            if (kept.stored()) {
                try {
                    // Only the row this refresh wrote, and only while it is still this
                    // refresh's: its claim, the version its keep left and the access token it
                    // kept, in one conditional delete. The IV alone would let a refresh whose
                    // lease ran out delete the row under a successor that claimed and has not
                    // written yet, whose answer (a refresh token the provider may just have
                    // rotated) would then have nowhere to go. A keep that missed means the row
                    // was already somebody else's, so nothing is deleted at all.
                    deleted = grantStore.deleteIfClaimed(tenantId, connection.getName(), principal, claimId, kept.version(),
                            kept.grant().getAccessTokenIv());
                } catch (RuntimeException e) {
                    LOGGER.errorf("[SECURITY] Could not delete the mismatched mailbox grant of connection '%s' (%s); it stays unservable "
                            + "(stored expired and unbound) and is checked again on its next refresh", sanitize(connection.getName()),
                            e.getClass().getSimpleName());
                }
            }
            if (deleted) {
                LOGGER.errorf("[SECURITY] A refreshed mailbox grant of connection '%s' belongs to a different provider account than the "
                        + "mailbox it was linked for. The grant was deleted; an administrator must link the mailbox again.",
                        sanitize(connection.getName()));
                throw new MailboxAccountMismatch(ConnectionException.Reason.NOT_CONNECTED, "The mailbox grant of connection '"
                        + connection.getName() + "' no longer belongs to the mailbox and was deleted. Link the mailbox again.");
            }
            // Not deleted by this refresh: its claim was taken over, the mailbox was
            // linked again, or the store failed. The token it obtained is withheld; the
            // row is either another claimant's, which checks the account itself, or this
            // refresh's staged answer, which no replica serves (expired at the epoch and
            // unbound) and which the next refresh checks again.
            LOGGER.errorf("[SECURITY] A refreshed mailbox grant of connection '%s' belongs to a different provider account than the mailbox "
                    + "it was linked for. This refresh no longer holds the grant (or could not delete it), so the token is withheld and "
                    + "the grant is checked again by the refresh that holds it.", sanitize(connection.getName()));
            throw new MailboxAccountMismatch(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "The refreshed token of a mailbox "
                    + "grant on connection '" + connection.getName() + "' belongs to another account and was withheld; the grant is "
                    + "checked again on the next request.");
        }
        if (unverifiable != null && unverifiable.getReason() == ConnectionException.Reason.INVALID_CONFIGURATION) {
            // Not a blip: a document that predates save-time validation (no known
            // account check, or the Gmail API missing from its allowlist). Every poll
            // would refresh and fail the same way, so say it loudly.
            LOGGER.errorf("The mailbox grant of connection '%s' cannot be verified because the connection is misconfigured: %s",
                    sanitize(connection.getName()), unverifiable.getMessage());
        }
        // Already stored expired at the epoch AND unbound (keepAnswer): a node of an
        // earlier version, which judges by expiry alone, refuses it whatever its clock
        // says, and this version renews, and checks again, an unbound grant on its
        // next use.
        throw new ConnectionException(unverifiable != null ? unverifiable.getReason() : ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE,
                "The refreshed token of a mailbox grant on connection '" + connection.getName() + "' could not be checked against the "
                        + "mailbox's account"
                        + (unverifiable != null ? ": " + unverifiable.getMessage() : "; the grant is kept and the next request checks again."),
                unverifiable);
    }

    /**
     * A token endpoint's answer together with the refresh token that belongs with
     * it — the rotated one, or the one we sent when the provider chose not to
     * rotate. They travel as a pair so the second value is never recovered by
     * unsealing the stored ciphertext again; see {@link #carryForward}.
     */
    private record RefreshResult(TokenResponse token, String refreshToken, String binding) {
    }

    /**
     * A token and the fingerprint of the client credential it was obtained with,
     * taken in the same resolution as the credential.
     */
    private record MintedToken(TokenResponse token, String binding) {
    }

    /**
     * Obtains new tokens for {@code grant}, as the holder of {@code claimId}.
     * <p>
     * A refresh token is sent only after the claim's lease was renewed
     * ({@link #holdClaimForTheRequest}), immediately before the request: the work
     * in front of it (opening the refresh token, resolving the client credential
     * from the vault) can stall past the lease, and a successor that took it over
     * meanwhile presents the same refresh token.
     */
    private RefreshResult requestNewToken(ConnectionConfiguration connection, String tenantId, String principal, ConnectionGrant grant,
                                          String claimId) {
        String stored = storedRefreshToken(connection, tenantId, grant);
        if (connection.getAuthType().isServiceAccount()) {
            // A service account has no refresh token by design — it re-authenticates.
            // Not held to the lease: client_credentials and the JWT bearer grant have no
            // refresh token a second request could rotate away (see mintSingleFlight).
            MintedToken minted = mintServiceToken(connection);
            return carryForward(minted.token(), stored, minted.binding());
        }
        SecretResolver.BoundValue clientCredential = resolveClientCredential(connection);
        if (stored == null) {
            throw noRefreshToken(connection, grant);
        }
        holdClaimForTheRequest(connection, tenantId, principal, grant, claimId);
        return carryForward(tokenClient.refresh(connection, clientCredential.value(), stored), stored, clientCredential.binding());
    }

    /**
     * Renews this claim's lease, in one conditional write fenced by the claim and
     * the version read after it ({@link IConnectionGrantStore#renewRefreshClaim}),
     * or refuses to send anything. Renewal and a successor's claim are both
     * conditional writes on the one row, so exactly one of them lands. A landed
     * renewal leaves a fresh lease ({@link #REFRESH_LEASE}), and the request goes
     * out at once, so the provider has it long before any successor could claim;
     * the lease also exceeds the longest per-request timeout
     * ({@link OAuthTokenClient#MAX_TIMEOUT}), as the constructor checks. A missed
     * one means a successor holds the claim, and this refresh token must not be
     * sent a second time. Not covered: a stall of a whole lease between this write
     * and the request leaving the socket, or a provider that handles a request only
     * after the lease ran out.
     */
    private void holdClaimForTheRequest(ConnectionConfiguration connection, String tenantId, String principal, ConnectionGrant grant,
                                        String claimId) {
        if (!grantStore.renewRefreshClaim(tenantId, connection.getName(), principal, claimId, grant.getVersion(), REFRESH_LEASE)) {
            LOGGER.warnf("The refresh claim on connection '%s' was taken over before the token request was sent; nothing was sent",
                    sanitize(connection.getName()));
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "The refresh claim on connection '"
                    + connection.getName() + "' was lost before the token request was sent. Nothing was sent and the grant is unchanged; "
                    + "retry shortly.");
        }
    }

    /**
     * A grant without a refresh token that is not servable: terminal, and the user
     * reconnects. Two cases with one outcome and different reasons, told apart so
     * neither the log nor the caller claims an expiry that did not happen: the
     * access token expired, or it is still valid but not bound to the client
     * credential the connection names now (a grant stored before tokens were bound,
     * or one obtained under a credential that changed since). The second cannot be
     * served, because nothing says which credential obtained it, and cannot be
     * bound to the current credential for the same reason; without a refresh token
     * it cannot be renewed under the current one either.
     */
    private ConnectionException noRefreshToken(ConnectionConfiguration connection, ConnectionGrant grant) {
        if (!grant.isAccessTokenUsable(Instant.now(), effectiveMargin(connection, grant))) {
            return new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE, "The grant for connection '" + connection.getName()
                    + "' has no refresh token, so its expired access token cannot be renewed. The user must reconnect.");
        }
        LOGGER.warnf("A grant of connection '%s' holds no refresh token and an access token that is not bound to the current client "
                + "credential (stored before tokens were bound to their credential, or obtained under a credential that changed since); "
                + "it cannot be renewed under the current credential and is marked REFRESH_FAILED: the account must be linked again",
                sanitize(connection.getName()));
        return new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE, "The grant for connection '" + connection.getName()
                + "' holds no refresh token, and its access token is not bound to the client credential the connection uses now (it "
                + "was stored before an upgrade that binds tokens to their credential, or the credential changed since). It cannot "
                + "be renewed under the current credential. The user must reconnect.");
    }

    /**
     * A provider that does not rotate returns no {@code refresh_token}; keeping the
     * previous one is required, not optional — overwriting it with null makes the
     * NEXT refresh impossible.
     * <p>
     * It is the plaintext already in hand, never a second unseal of the same
     * ciphertext. That second unseal had a null-returning failure path, so one
     * vault or DEK blip in the window between the two calls persisted a grant with
     * no refresh token at all, and the next refresh failed terminally — a reconnect
     * demanded for a transient error, with nothing left to retry with.
     */
    private static RefreshResult carryForward(TokenResponse response, String previousRefreshToken, String binding) {
        return new RefreshResult(response, response.refreshToken() != null ? response.refreshToken() : previousRefreshToken, binding);
    }

    /**
     * The refresh token the grant already holds, or null if it never had one.
     * <p>
     * Ciphertext that is present but will not open is a vault or DEK problem, not a
     * revoked grant: reporting it as terminal would mark the grant dead and demand
     * a reconnect for something that fixes itself, so it fails transiently and the
     * grant survives untouched.
     */
    private String storedRefreshToken(ConnectionConfiguration connection, String tenantId, ConnectionGrant grant) {
        if (grant.getEncryptedRefreshToken() == null) {
            return null;
        }
        String plaintext = unsealOrNull(tenantId, grant.getEncryptedRefreshToken(), grant.getRefreshTokenIv(), grant.getDekId(),
                ConnectionGrant.refreshTokenContext(grant.getConnectionName(), grant.getPrincipal()));
        if (plaintext == null) {
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "The stored refresh token for connection '"
                    + connection.getName() + "' could not be decrypted. The grant is unchanged; the next request will retry.");
        }
        return plaintext;
    }

    /**
     * Marks a grant dead only for a terminal error.
     * <p>
     * The distinction is the whole reason {@link ConnectionException.Reason}
     * exists: {@code GRANT_UNUSABLE} means the provider rejected the grant and the
     * user must reconnect; {@code TOKEN_ENDPOINT_UNAVAILABLE} means the provider
     * had a bad minute and the grant is untouched. Conflating them logs every user
     * of a connection out during a provider outage, and they come back to
     * "reconnect required" for something that fixed itself.
     * <p>
     * The mark is guarded like every completion
     * ({@link IConnectionGrantStore#completeRefresh}): by the version the claimant
     * read, its live claim, and the access token it read. A mark that misses names
     * a grant this claim no longer owns — taken over by a successor, linked again,
     * or re-sealed — and is reported as transient rather than terminal: the next
     * request reads the row as it is now.
     *
     * @return the failure to throw
     */
    private ConnectionException handleRefreshFailure(ConnectionConfiguration connection, ConnectionGrant grant, ConnectionException failure,
                                                     String claimId) {
        if (failure.getReason() != ConnectionException.Reason.GRANT_UNUSABLE) {
            increment("eddi.connection.token.refresh.count", "outcome", "transient");
            LOGGER.warnf("Refresh for connection '%s' failed transiently; the grant is unchanged", sanitize(connection.getName()));
            return failure;
        }
        grant.setStatus(ConnectionGrant.Status.REFRESH_FAILED);
        try {
            if (!grantStore.completeRefresh(grant, grant.getVersion(), grant.getAccessTokenIv(), claimId)) {
                increment("eddi.connection.token.refresh.count", "outcome", "transient");
                LOGGER.warnf("Refresh for connection '%s' was rejected by the provider, but this refresh no longer owned the grant (its "
                        + "claim was taken over or the grant changed); it is not marked, and the next request reads it again",
                        sanitize(connection.getName()));
                return new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "The grant for connection '"
                        + connection.getName() + "' changed while this refresh was rejected. Retry shortly.", failure);
            }
            increment("eddi.connection.token.refresh.count", "outcome", "invalid_grant");
            LOGGER.warnf("Refresh for connection '%s' was rejected by the provider; the grant is marked REFRESH_FAILED",
                    sanitize(connection.getName()));
        } catch (RuntimeException e) {
            increment("eddi.connection.token.refresh.count", "outcome", "invalid_grant");
            // The provider's verdict stands whether or not it could be recorded. A
            // store failure here used to replace the terminal reason with a raw
            // IllegalStateException, so the caller lost the one fact that mattered —
            // reconnect required — and the next request repeats the rejected refresh,
            // which is harmless and marks the grant then.
            LOGGER.warnf(e, "Refresh for connection '%s' was rejected by the provider, but the grant could not be marked REFRESH_FAILED; "
                    + "the next request will repeat the rejection and try again", connection.getName());
        }
        return failure;
    }

    /**
     * Test seam: shortens the await deadline so the lease-expired branch is
     * reachable.
     */
    void awaitTimeoutForTests(Duration timeout) {
        this.awaitTimeout = timeout;
    }

    /**
     * Test seam: runs {@code hook} each time a caller has selected a flight another
     * caller owns, before it joins it. Null in production.
     */
    void onJoinForTests(Runnable hook) {
        this.joinHook = hook;
    }

    /**
     * Mints and stores a {@code client_credentials} grant: on first use, and again
     * when a rejected one left the row {@code REFRESH_FAILED}. The upsert is keyed
     * on the same triple, so the second case replaces the dead row rather than
     * adding a second one beside it.
     * <p>
     * Grants are keyed on the connection's NAME, so the connection is identified by
     * id before the exchange and again after the write, from the uncached store. A
     * delete landing during the exchange cleans up grants before this one is
     * written, and a re-create under the same name would then inherit a token
     * minted with the old connection's client credentials and scopes. The
     * authorization-code callback makes the same check
     * ({@code RestConnectionAuthorization.connectionStillTakesTheGrant}).
     */
    private BoundAccessToken mintServiceGrant(ConnectionConfiguration connection, String tenantId, String principal) {
        String connectionId = currentIdOf(tenantId, connection);
        if (connectionId == null) {
            throw new ConnectionException(ConnectionException.Reason.NOT_FOUND,
                    "Connection '" + connection.getName() + "' no longer exists; no token was requested for it.");
        }
        requireCurrentIdentity(tenantId, connection, "no token was requested for it");
        // The binding comes with the credential sent and is read again after the
        // mint, as a refresh does; a service token minted while the credential
        // changed is simply not kept, since minting again costs nothing a user did.
        MintedToken minted = mintServiceToken(connection);
        TokenResponse token = minted.token();
        String binding = minted.binding();
        if (binding == null || !binding.equals(credentialBinding(connection, true))) {
            increment("eddi.connection.token.refresh.count", "outcome", "credential_changed");
            throw credentialChanged(connection);
        }
        // The upsert replaces whatever holds the key, so a rejected grant revoked
        // during the exchange is read again first.
        grantStore.find(tenantId, connection.getName(), principal).ifPresent(current -> refuseRevoked(connection, current));
        ConnectionGrant stored = persistNew(connection, tenantId, principal, token, token.refreshToken(), binding);
        String afterWrite;
        boolean identityKept;
        try {
            afterWrite = currentIdOf(tenantId, connection);
            identityKept = OAuthConfig.sameIdentity(connection.getOauth(), currentOAuthOf(tenantId, connection));
        } catch (ConnectionException e) {
            afterWrite = null;
            identityKept = false;
        }
        if (!connectionId.equals(afterWrite)) {
            grantStore.deleteIfSealedWith(tenantId, connection.getName(), principal, stored.getAccessTokenIv());
            LOGGER.warnf("Connection '%s' was deleted or replaced while its service token was being minted; the grant just stored is "
                    + "discarded", sanitize(connection.getName()));
            throw new ConnectionException(ConnectionException.Reason.NOT_FOUND,
                    "Connection '" + connection.getName() + "' was deleted or replaced while its token was being requested.");
        }
        if (!identityKept) {
            // The connection's OAuth identity was edited during the exchange. Its
            // cleanup may already have run, so this token, the old identity's, would
            // otherwise survive it and be served as the new one's.
            grantStore.deleteIfSealedWith(tenantId, connection.getName(), principal, stored.getAccessTokenIv());
            LOGGER.warnf("Connection '%s' changed its OAuth identity while its service token was being minted; the grant just stored is "
                    + "discarded", sanitize(connection.getName()));
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE,
                    "Connection '" + connection.getName() + "' changed its OAuth identity while its token was being requested; retry.");
        }
        increment("eddi.connection.token.refresh.count", "outcome", "minted");
        return new BoundAccessToken(token.accessToken(), binding);
    }

    /**
     * Refuses to mint for a connection document that is no longer the stored one's
     * OAuth identity (a caller holding a copy from before an edit).
     */
    private void requireCurrentIdentity(String tenantId, ConnectionConfiguration connection, String consequence) {
        if (!OAuthConfig.sameIdentity(connection.getOauth(), currentOAuthOf(tenantId, connection))) {
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "Connection '" + connection.getName()
                    + "' has changed its OAuth identity since it was read; " + consequence + ". Retry.");
        }
    }

    /** The OAuth block the connection's name resolves to now, uncached. */
    private OAuthConfig currentOAuthOf(String tenantId, ConnectionConfiguration connection) {
        try {
            ConnectionConfiguration current = connectionStore.readByName(tenantId, connection.getName());
            if (current == null) {
                throw new ConnectionException(ConnectionException.Reason.NOT_FOUND,
                        "Connection '" + connection.getName() + "' no longer exists.");
            }
            return current.getOauth();
        } catch (IResourceStore.ResourceStoreException e) {
            throw new ConnectionException(ConnectionException.Reason.NOT_FOUND,
                    "Could not read connection '" + connection.getName() + "': " + e.getClass().getSimpleName(), e);
        }
    }

    /** The id the connection's name resolves to now, uncached; null when absent. */
    private String currentIdOf(String tenantId, ConnectionConfiguration connection) {
        try {
            return connectionStore.idOfName(tenantId, connection.getName());
        } catch (IResourceStore.ResourceStoreException e) {
            throw new ConnectionException(ConnectionException.Reason.NOT_FOUND,
                    "Could not read connection '" + connection.getName() + "': " + e.getClass().getSimpleName(), e);
        }
    }

    /**
     * Stores a brand-new grant. Used by the {@code client_credentials} path and by
     * the authorization-code callback.
     *
     * @param credentialBinding
     *            the fingerprint of the client credential the tokens were obtained
     *            with, read before the token request and confirmed after it (see
     *            {@link #credentialBinding(ConnectionConfiguration)}); {@code null}
     *            stores the grant unbound, so its token is renewed on its next use
     *
     * @return the grant as written, so a caller that must take it back can name
     *         this write and not whatever holds the key later — see
     *         {@link IConnectionGrantStore#deleteIfSealedWith}
     */
    public ConnectionGrant persistNew(ConnectionConfiguration connection, String tenantId, String principal, TokenResponse token,
                                      String refreshToken, String credentialBinding) {
        ConnectionGrant grant = buildGrant(connection, tenantId, principal, token, refreshToken, credentialBinding);
        grantStore.upsert(grant);
        return grant;
    }

    private ConnectionGrant buildGrant(ConnectionConfiguration connection, String tenantId, String principal, TokenResponse token,
                                       String refreshToken, String credentialBinding) {
        var grant = new ConnectionGrant();
        grant.setTenantId(tenantId);
        grant.setConnectionName(connection.getName());
        grant.setPrincipal(principal);
        // Both tokens in ONE call, so both are sealed under one DEK generation: the row
        // records a single dekId. Two separate seals straddling a rotation used to
        // leave the refresh token under a generation the row did not name, and that
        // grant could never refresh again. Each token is bound (AAD) to this row and
        // its field.
        List<ISecretProvider.SealedValue> sealed = sealTokens(tenantId, token.accessToken(), refreshToken, connection, principal);
        ISecretProvider.SealedValue access = sealed.get(0);
        grant.setEncryptedAccessToken(access.ciphertext());
        grant.setAccessTokenIv(access.iv());
        ISecretProvider.SealedValue refresh = sealed.get(1);
        if (refresh != null) {
            grant.setEncryptedRefreshToken(refresh.ciphertext());
            grant.setRefreshTokenIv(refresh.iv());
        }
        // The DEK generation that actually sealed the ciphertext above, so a later
        // read opens it with that key rather than with whichever is newest by then.
        // It used to be set to the tenant id, which named nothing.
        grant.setDekId(access.dekId());
        grant.setExpiresAt(Instant.now().plus(token.expiresIn()));
        grant.setScopes(token.scopes() == null || token.scopes().isEmpty() ? connection.getOauth().getScopes() : token.scopes());
        grant.setStatus(ConnectionGrant.Status.ACTIVE);
        grant.setLastRefreshAt(Instant.now());
        // After the tokens are sealed: the binding is tied to this access token's IV.
        grant.bindTo(credentialBinding);
        return grant;
    }

    /**
     * Youngest age at which a refused service token is dropped. A new token that is
     * refused at once is not stale: the provider refuses the account, and dropping
     * it on every request would call the token endpoint on every request.
     */
    static final Duration MIN_REJECTED_AGE = Duration.ofSeconds(60);
    private static final Duration REJECTED_POLL_INTERVAL = Duration.ofMillis(50);
    /** How long {@link #awaitReplaced} waits; shortened by a test. */
    volatile Duration rejectedAwait = Duration.ofSeconds(5);

    @Override
    public boolean discardRejected(ConnectionConfiguration connection, String principal, String rejectedToken) {
        if (rejectedToken == null || connection.getAuthType() == null || !connection.getAuthType().isServiceAccount()) {
            return false;
        }
        String tenantId = tenantOf(connection);
        ConnectionGrant grant = grantStore.find(tenantId, connection.getName(), principal).orElse(null);
        if (grant == null) {
            // Dropped by another request already.
            return true;
        }
        if (grant.getStatus() != ConnectionGrant.Status.ACTIVE) {
            return false;
        }
        if (!rejectedToken.equals(unsealAccessToken(tenantId, grant, connection))) {
            // Replaced since the refused request was sent.
            return true;
        }
        Instant obtained = grant.getLastRefreshAt();
        if (obtained != null && obtained.plus(MIN_REJECTED_AGE).isAfter(Instant.now())) {
            return false;
        }
        // Under the refresh claim, as a refresh needs the row: whoever holds it is
        // replacing the token already.
        String claimId = newClaimId();
        if (!grantStore.claimRefresh(tenantId, connection.getName(), principal, claimId, REFRESH_LEASE)) {
            awaitReplaced(tenantId, connection, principal, grant.getAccessTokenIv());
            return true;
        }
        try {
            // Only this token: one stored meanwhile stays.
            ConnectionGrant claimed = grantStore.find(tenantId, connection.getName(), principal).orElse(null);
            if (claimed != null && claimed.getStatus() != ConnectionGrant.Status.ACTIVE) {
                // Revoked (or marked failed) since the read above: that row stays.
                return false;
            }
            if (claimed == null || !grantStore.deleteIfClaimed(tenantId, connection.getName(), principal, claimId, claimed.getVersion(),
                    grant.getAccessTokenIv())) {
                return true;
            }
        } finally {
            releaseQuietly(tenantId, connection.getName(), principal, claimId);
        }
        increment("eddi.connection.token.refresh.count", "outcome", "rejected_early");
        LOGGER.infof("The provider refused the stored access token of connection '%s' before it expired; a new one is requested",
                sanitize(connection.getName()));
        return true;
    }

    /**
     * Waits until the refused token is gone, a few seconds at most. The caller
     * resolves again at once and tries only once more: it must not get the same
     * token back.
     */
    private void awaitReplaced(String tenantId, ConnectionConfiguration connection, String principal, String refusedIv) {
        Instant deadline = Instant.now().plus(rejectedAwait);
        while (Instant.now().isBefore(deadline)) {
            ConnectionGrant current = grantStore.find(tenantId, connection.getName(), principal).orElse(null);
            if (current == null || !Objects.equals(refusedIv, current.getAccessTokenIv())) {
                return;
            }
            try {
                Thread.sleep(REJECTED_POLL_INTERVAL.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Override
    public String freshServiceToken(ConnectionConfiguration connection) {
        if (connection == null || connection.getAuthType() == null || !connection.getAuthType().isServiceAccount()) {
            throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                    "A fresh service token needs an OAUTH2_CLIENT_CREDENTIALS or OAUTH2_JWT_BEARER connection.");
        }
        // The same resolution as a stored mint (vault-backed, checked against the token
        // host, outside agent grants: a channel's connection is used by the adapter,
        // not by an agent) and the same binding check: a proof obtained while the
        // credential changed under it says nothing about the credential named now.
        MintedToken minted = mintServiceToken(connection);
        String binding = minted.binding();
        if (binding == null || !binding.equals(credentialBinding(connection, true))) {
            increment("eddi.connection.token.refresh.count", "outcome", "credential_changed");
            throw credentialChanged(connection);
        }
        TokenResponse token = minted.token();
        if (token == null || token.accessToken() == null || token.accessToken().isBlank()) {
            throw new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE,
                    "Connection '" + connection.getName() + "' produced an empty access token.");
        }
        return token.accessToken();
    }

    /**
     * The client credential is resolved for the connection's token endpoint, not
     * for an agent: the token it mints is shared by every caller of the connection
     * and cached in the grant store. The agent grant is therefore read where an
     * agent asks for the connection, before this service is reached, by
     * {@code ConnectionResolver#requireCredentialsGranted}, on every request,
     * whether the token is cached or not. That check reads the credential the
     * connection names now; the stored token is tied to the same one by its
     * credential binding (see the class comment), so a token obtained with a
     * credential since rotated, repointed or re-granted is renewed rather than
     * served. The credential is resolved with that binding, from the vault and not
     * from the plaintext cache, which this access would otherwise read without
     * comparing revisions: a value cached before a replacement on another node
     * would be sent while the binding named the new revision.
     */
    private static final SecretAccess TOKEN_ENDPOINT = SecretAccess.outsideAgentGrants("OAuth token endpoint of a connection");

    /**
     * A fresh token for a service account: {@code client_credentials}, or the RFC
     * 7523 JWT bearer grant signed with the connection's private key.
     */
    private MintedToken mintServiceToken(ConnectionConfiguration connection) {
        SecretResolver.BoundValue clientCredential = resolveClientCredential(connection);
        TokenResponse token = connection.getAuthType() == AuthType.OAUTH2_JWT_BEARER
                ? tokenClient.jwtBearer(connection, clientCredential.value())
                : tokenClient.clientCredentials(connection, clientCredential.value());
        return new MintedToken(token, clientCredential.binding());
    }

    /**
     * The client secret, or the private key for a connection that signs, resolved
     * from the vault. Checked against the token endpoint: a secret goes there, and
     * an assertion signed by a key goes there too.
     */
    private SecretResolver.BoundValue resolveClientCredential(ConnectionConfiguration connection) {
        AuthType authType = connection.getAuthType();
        return credentialReferenceResolver.resolveVaultBackedWithBindingFor(connection.getOauth().clientCredentialReference(authType),
                connection.getOauth().getTokenUrl(), connection.getName(), connection.getOauth().clientCredentialDescription(authType),
                TOKEN_ENDPOINT);
    }

    private List<ISecretProvider.SealedValue> sealTokens(String tenantId, String accessToken, String refreshToken,
                                                         ConnectionConfiguration connection, String principal) {
        try {
            List<ISecretProvider.SealedValue> sealed = secretProvider.sealAll(tenantId, Arrays.asList(accessToken, refreshToken),
                    List.of(ConnectionGrant.accessTokenContext(connection.getName(), principal),
                            ConnectionGrant.refreshTokenContext(connection.getName(), principal)));
            if (sealed == null || sealed.size() != 2 || sealed.get(0) == null) {
                throw new ISecretProvider.SecretProviderException("The vault returned no sealed access token");
            }
            return sealed;
        } catch (ISecretProvider.SecretProviderException e) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "Cannot store the grant for connection '"
                    + connection.getName() + "': the vault is unavailable. Tokens are never stored in plaintext.", e);
        }
    }

    /**
     * Opens a stored access token, or fails <em>transiently</em>.
     * <p>
     * Ciphertext that will not open is a vault or DEK problem — the master key
     * briefly unavailable, a generation not yet swept — and not a revoked grant.
     * This used to throw {@code GRANT_UNUSABLE}, and inside the refresh claim that
     * reached {@link #handleRefreshFailure}, which wrote {@code REFRESH_FAILED} for
     * a token the provider never rejected: the user was told to reconnect over
     * something that fixed itself. The refresh-token path already made this
     * distinction ({@link #storedRefreshToken}); the access-token path now does
     * too.
     */
    /**
     * A stored grant's access token, with the fingerprint it is bound to. Only for
     * a grant {@link #servable} admitted, which is bound.
     */
    private BoundAccessToken servedFrom(String tenantId, ConnectionGrant grant, ConnectionConfiguration connection) {
        return new BoundAccessToken(unsealAccessToken(tenantId, grant, connection), grant.boundFingerprint());
    }

    private String unsealAccessToken(String tenantId, ConnectionGrant grant, ConnectionConfiguration connection) {
        String plaintext = unsealOrNull(tenantId, grant.getEncryptedAccessToken(), grant.getAccessTokenIv(), grant.getDekId(),
                ConnectionGrant.accessTokenContext(grant.getConnectionName(), grant.getPrincipal()));
        if (plaintext == null) {
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "The stored access token for connection '"
                    + connection.getName() + "' could not be decrypted. The grant is unchanged; the next request will retry.");
        }
        return plaintext;
    }

    /**
     * @param dekId
     *            the grant's own {@code dekId}, which names the DEK generation that
     *            sealed this ciphertext. Passing it is not optional: after a
     *            rotation the tenant's newest generation is not the one a grant
     *            still waiting to be swept was sealed with, and opening it with the
     *            wrong key looks exactly like a revoked grant.
     * @param context
     *            the AAD context the token was sealed with; a grant written before
     *            binding existed still opens (see
     *            {@link ISecretProvider#unseal(String, ISecretProvider.SealedValue, String)})
     */
    private String unsealOrNull(String tenantId, String ciphertext, String iv, String dekId, String context) {
        if (ciphertext == null) {
            return null;
        }
        try {
            return secretProvider.unseal(tenantId, new ISecretProvider.SealedValue(ciphertext, iv, dekId), context);
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.warnf("Failed to unseal a stored grant token for tenant '%s'", tenantId);
            return null;
        }
    }

    /**
     * The skew margin to apply to one grant: {@link #EXPIRY_MARGIN}, but never more
     * than half of the lifetime the provider actually granted.
     * <p>
     * Applied flat, the margin makes a legal-but-short token unusable the instant
     * it is stored. A provider answering {@code expires_in=20} — RFC 6749 sets no
     * floor — yields a grant that never clears a 30-second bar, so every call
     * refreshes, no waiter can ever adopt the result, and the connection hammers
     * the token endpoint forever. Inflating the stored expiry would hide that by
     * sending a token the provider has already expired, so the margin gives way
     * instead: half of a short lifetime, full skew protection for every normal one.
     */
    private Duration effectiveMargin(ConnectionConfiguration connection, ConnectionGrant grant) {
        Instant issuedAt = grant.getLastRefreshAt();
        if (issuedAt == null || grant.getExpiresAt() == null) {
            return EXPIRY_MARGIN;
        }
        Duration lifetime = Duration.between(issuedAt, grant.getExpiresAt());
        if (lifetime.isNegative() || lifetime.isZero() || lifetime.compareTo(EXPIRY_MARGIN.multipliedBy(2)) >= 0) {
            return EXPIRY_MARGIN;
        }
        if (shortLifetimeWarned.add(tenantOf(connection) + "|" + connection.getName())) {
            LOGGER.warnf("Connection '%s' issues access tokens with a lifetime of %ds, below the %ds expiry margin; the margin is halved for "
                    + "this connection so its tokens are usable at all.", connection.getName(), lifetime.toSeconds(), EXPIRY_MARGIN.toSeconds());
        }
        return lifetime.dividedBy(2);
    }

    private static String tenantOf(ConnectionConfiguration connection) {
        return connection.getTenantId() == null || connection.getTenantId().isBlank()
                ? ConnectionReference.DEFAULT_TENANT
                : connection.getTenantId();
    }

    /**
     * Bounded categoricals only — see {@code ConnectionResolver#record}. Named
     * {@code increment} and called with a literal meter name at every site so
     * {@code MetricsDashboardCoverageTest} can see the registrations.
     */
    private void increment(String metric, String tagName, String tagValue) {
        if (meterRegistry != null) {
            meterRegistry.counter(metric, tagName, tagValue).increment();
        }
    }
}
