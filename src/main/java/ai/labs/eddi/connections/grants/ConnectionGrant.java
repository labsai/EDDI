/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.grants;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * One stored OAuth grant: the tokens a connection obtained for one principal.
 * <p>
 * Kept in its own collection rather than on the connection document, because a
 * grant is runtime state with a different lifecycle, different access control,
 * and one absolute rule the config does not have: <b>it must never appear in an
 * export.</b> Ciphertext travels in {@code encryptedAccessToken} /
 * {@code encryptedRefreshToken}; the plaintext exists only inside
 * {@code OAuthTokenService} and only for the length of one call.
 */
public class ConnectionGrant {

    /** Whether a grant can still produce a token. */
    public enum Status {
        /** Usable, possibly after a refresh. */
        ACTIVE,
        /** The access token is past {@code expiresAt}; a refresh is due. */
        EXPIRED,
        /** Deliberately revoked. Resolution refuses. */
        REVOKED,
        /**
         * The refresh token was rejected as {@code invalid_grant} — the user revoked
         * consent, or the provider rotated it out from under us. Terminal: the user
         * must reconnect. A transport failure is deliberately NOT this, because
         * treating a provider blip as a revocation logs everybody out.
         */
        REFRESH_FAILED
    }

    private String id;
    private String tenantId;

    /**
     * The connection's {@code name}, not its document id — names are the reference.
     */
    private String connectionName;

    /** A user id, or {@code __service__}. */
    private String principal;

    private String encryptedAccessToken;
    private String accessTokenIv;
    private String encryptedRefreshToken;
    private String refreshTokenIv;

    /** Which DEK the ciphertext above was sealed with. */
    private String dekId;

    private Instant expiresAt;
    private List<String> scopes;
    private Status status = Status.ACTIVE;

    private Instant createdAt;
    private Instant updatedAt;
    private Instant lastRefreshAt;

    /**
     * Optimistic lock and refresh claim generation: advanced by every write that
     * replaces the tokens and by taking the refresh claim (see
     * {@link IConnectionGrantStore}). The final write guard for a refresh — see
     * {@code OAuthTokenService} for why it is the guard and not the gate.
     */
    private long version;

    /**
     * Who is currently refreshing, or null. Set by an atomic conditional update
     * BEFORE the token endpoint is called, which is the whole point: a version CAS
     * is checked at write time, by which point both replicas have already called
     * the endpoint and the provider has already rotated one of the refresh tokens
     * out from under them.
     */
    private String refreshInProgress;

    /** When the claim above expires and may be taken by somebody else. */
    private Instant refreshLeaseExpiresAt;

    /**
     * The fingerprint of the client credential the tokens on this row were obtained
     * with, or {@code null} for a row written before tokens were bound (#1179).
     * <p>
     * An opaque hash over the vault reference the connection's client secret (or
     * private key) expanded to, that secret's revision checksum and its agent
     * grant, as {@code SecretResolver#credentialBinding} computes it. Never the
     * secret itself. Over a keyed checksum ({@code h1:}) it cannot be tested
     * against a guessed secret without the vault's checksum key; over a legacy,
     * unkeyed one it is as much an offline guessing oracle for a low-entropy secret
     * as that checksum is, until the checksum is upgraded. A token is handed out
     * only while the connection's credential still has this fingerprint; after a
     * rotation, a repointed {@code ${vars:…}} or a grant change it is minted or
     * refreshed again under the current one. A {@code null} row is unbound and is
     * renewed once on its next use.
     * <p>
     * Stored tied to the access token it was written with: the fingerprint, then
     * {@link #BINDING_TIE} and the IV that token was sealed with (see
     * {@link #bindTo}). A writer that replaces the tokens without knowing about
     * bindings — a node of an earlier version during a rolling upgrade or a
     * rollback, updating the row in place — leaves the binding but changes the IV,
     * and the row then reads as unbound ({@link #boundFingerprint}) rather than as
     * bound to a credential its new tokens may not have been obtained with.
     */
    private String credentialBinding;

    /**
     * Separates the fingerprint from the access-token IV in
     * {@link #credentialBinding}.
     */
    static final char BINDING_TIE = '@';

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getTenantId() {
        return tenantId;
    }

    public void setTenantId(String tenantId) {
        this.tenantId = tenantId;
    }

    public String getConnectionName() {
        return connectionName;
    }

    public void setConnectionName(String connectionName) {
        this.connectionName = connectionName;
    }

    public String getPrincipal() {
        return principal;
    }

    public void setPrincipal(String principal) {
        this.principal = principal;
    }

    public String getEncryptedAccessToken() {
        return encryptedAccessToken;
    }

    public void setEncryptedAccessToken(String encryptedAccessToken) {
        this.encryptedAccessToken = encryptedAccessToken;
    }

    public String getAccessTokenIv() {
        return accessTokenIv;
    }

    public void setAccessTokenIv(String accessTokenIv) {
        this.accessTokenIv = accessTokenIv;
    }

    public String getEncryptedRefreshToken() {
        return encryptedRefreshToken;
    }

    public void setEncryptedRefreshToken(String encryptedRefreshToken) {
        this.encryptedRefreshToken = encryptedRefreshToken;
    }

    public String getRefreshTokenIv() {
        return refreshTokenIv;
    }

    public void setRefreshTokenIv(String refreshTokenIv) {
        this.refreshTokenIv = refreshTokenIv;
    }

    public String getDekId() {
        return dekId;
    }

    public void setDekId(String dekId) {
        this.dekId = dekId;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public List<String> getScopes() {
        return scopes;
    }

    public void setScopes(List<String> scopes) {
        this.scopes = scopes;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    /**
     * The status a store writes, which is {@link Status#ACTIVE} when none is set.
     * <p>
     * Both write paths need the same answer and they did not agree: {@code upsert}
     * defaulted a null status while {@code completeRefresh} dereferenced it, so a
     * grant whose status had been explicitly nulled was stored through one path and
     * threw through the other — on the path that runs after a successful token
     * refresh, where throwing loses the freshly issued token. The rule lives here
     * so the two cannot drift apart again.
     */
    public String statusName() {
        return (status == null ? Status.ACTIVE : status).name();
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public Instant getLastRefreshAt() {
        return lastRefreshAt;
    }

    public void setLastRefreshAt(Instant lastRefreshAt) {
        this.lastRefreshAt = lastRefreshAt;
    }

    public long getVersion() {
        return version;
    }

    public void setVersion(long version) {
        this.version = version;
    }

    public String getRefreshInProgress() {
        return refreshInProgress;
    }

    public void setRefreshInProgress(String refreshInProgress) {
        this.refreshInProgress = refreshInProgress;
    }

    public Instant getRefreshLeaseExpiresAt() {
        return refreshLeaseExpiresAt;
    }

    public void setRefreshLeaseExpiresAt(Instant refreshLeaseExpiresAt) {
        this.refreshLeaseExpiresAt = refreshLeaseExpiresAt;
    }

    public String getCredentialBinding() {
        return credentialBinding;
    }

    public void setCredentialBinding(String credentialBinding) {
        this.credentialBinding = credentialBinding;
    }

    /**
     * Binds the tokens on this row to the client credential with
     * {@code fingerprint}, tied to the access token as sealed now: call it after
     * the tokens are set, and again after they are re-sealed. {@code null} leaves
     * the row unbound.
     */
    public void bindTo(String fingerprint) {
        this.credentialBinding = fingerprint == null || accessTokenIv == null ? null : fingerprint + BINDING_TIE + accessTokenIv;
    }

    /**
     * The fingerprint the tokens on this row are bound to, or {@code null} when the
     * row is unbound — including when its binding was written with other tokens
     * than the ones it holds now (see {@link #getCredentialBinding}).
     */
    public String boundFingerprint() {
        if (credentialBinding == null || accessTokenIv == null) {
            return null;
        }
        String tie = BINDING_TIE + accessTokenIv;
        if (!credentialBinding.endsWith(tie) || credentialBinding.length() == tie.length()) {
            return null;
        }
        return credentialBinding.substring(0, credentialBinding.length() - tie.length());
    }

    /**
     * Whether the access token is still good, with a safety margin.
     * <p>
     * The margin matters: a token that expires in 200ms passes a naive check and is
     * then rejected by a provider whose clock differs by a second, producing a
     * failure that looks random and is not reproducible.
     */
    public boolean isAccessTokenUsable(Instant now, Duration margin) {
        return status == Status.ACTIVE && encryptedAccessToken != null && expiresAt != null && expiresAt.isAfter(now.plus(margin));
    }

    /**
     * Never prints token material, not even its length — a length narrows a
     * brute-force meaningfully for some providers.
     */
    @Override
    public String toString() {
        return "ConnectionGrant[tenant=" + tenantId + ", connection=" + connectionName + ", principal=" + principal + ", status=" + status
                + ", expiresAt=" + expiresAt + ", version=" + version + "]";
    }

    /**
     * The AAD context the access token of the grant for {@code connectionName} and
     * {@code principal} is sealed with. Binds the ciphertext to its row and its
     * field, so a token copied into another user's grant — or into the
     * refresh-token field — fails authentication instead of opening. Both parts are
     * the row's key and never change without a re-seal. Static, not a getter: an
     * instance getter would be persisted as a field.
     */
    public static String accessTokenContext(String connectionName, String principal) {
        return tokenContext("access", connectionName, principal);
    }

    /** As {@link #accessTokenContext}, for the refresh token. */
    public static String refreshTokenContext(String connectionName, String principal) {
        return tokenContext("refresh", connectionName, principal);
    }

    private static String tokenContext(String field, String connectionName, String principal) {
        String connection = connectionName == null ? "" : connectionName;
        String who = principal == null ? "" : principal;
        // Length-prefixed: a principal may itself contain the separator.
        return "connection-grant|" + field + "|" + connection.length() + ":" + connection + "|" + who.length() + ":" + who;
    }
}
