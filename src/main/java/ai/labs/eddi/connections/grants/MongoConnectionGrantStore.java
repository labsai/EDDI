/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.grants;

import ai.labs.eddi.engine.org.OrgCollections;
import static ai.labs.eddi.utils.RuntimeUtilities.checkNotNull;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * MongoDB implementation of {@link IConnectionGrantStore}.
 * <p>
 * The conditional updates of the refresh (the claim, the keep, the bind and the
 * release) and the re-seal are the ones that matter; everything else is
 * ordinary document mapping.
 */
@ApplicationScoped
@DefaultBean
public class MongoConnectionGrantStore implements IConnectionGrantStore {

    static final String COLLECTION = "connection_grants";

    private static final String FIELD_TENANT = "tenantId";
    private static final String FIELD_CONNECTION = "connectionName";
    private static final String FIELD_PRINCIPAL = "principal";
    private static final String FIELD_ACCESS = "encryptedAccessToken";
    private static final String FIELD_ACCESS_IV = "accessTokenIv";
    private static final String FIELD_REFRESH = "encryptedRefreshToken";
    private static final String FIELD_REFRESH_IV = "refreshTokenIv";
    private static final String FIELD_DEK = "dekId";
    private static final String FIELD_EXPIRES = "expiresAt";
    private static final String FIELD_SCOPES = "scopes";
    private static final String FIELD_STATUS = "status";
    private static final String FIELD_CREATED = "createdAt";
    private static final String FIELD_UPDATED = "updatedAt";
    private static final String FIELD_LAST_REFRESH = "lastRefreshAt";
    private static final String FIELD_VERSION = "version";
    private static final String FIELD_REFRESH_IN_PROGRESS = "refreshInProgress";
    private static final String FIELD_LEASE_EXPIRES = "refreshLeaseExpiresAt";
    /**
     * Added after the collection shipped; a document without it is an unbound
     * grant, read as {@code null} (see
     * {@link ConnectionGrant#getCredentialBinding}).
     */
    private static final String FIELD_CREDENTIAL_BINDING = "credentialBinding";

    private final MongoCollection<Document> grants;

    @Inject
    public MongoConnectionGrantStore(MongoDatabase database) {
        this.grants = database.getCollection(COLLECTION);
        this.grants.createIndex(
                Indexes.compoundIndex(Indexes.ascending(FIELD_TENANT), Indexes.ascending(FIELD_CONNECTION), Indexes.ascending(FIELD_PRINCIPAL)),
                new IndexOptions().name("idx_grant_tenant_connection_principal").unique(true).background(true));
        this.grants.createIndex(Indexes.compoundIndex(Indexes.ascending(FIELD_TENANT), Indexes.ascending(FIELD_PRINCIPAL)),
                new IndexOptions().name("idx_grant_tenant_principal").background(true));
        // Principal alone, for GDPR export and erasure, which are not tenant-scoped.
        this.grants.createIndex(Indexes.ascending(FIELD_PRINCIPAL), new IndexOptions().name("idx_grant_principal").background(true));
    }

    private static Bson key(String tenantId, String connectionName, String principal) {
        return Filters.and(Filters.eq(FIELD_TENANT, tenantId), Filters.eq(FIELD_CONNECTION, connectionName),
                Filters.eq(FIELD_PRINCIPAL, principal));
    }

    /**
     * Every filter on this store's collection goes through
     * {@link OrgCollections#filter}: unchanged before the marker, limited to the
     * bound org after it (plan §8.3).
     */
    private static Bson scoped(Bson filter) {
        return OrgCollections.filter(filter);
    }

    /**
     * Every upsert this store issues sets the bound org on the document (plan
     * §8.1).
     */
    private static Bson stampedUpdate(Bson update) {
        return OrgCollections.stampUpdate(update);
    }

    @Override
    public Optional<ConnectionGrant> find(String tenantId, String connectionName, String principal) {
        Document document = grants.find(scoped(key(tenantId, connectionName, principal))).first();
        return Optional.ofNullable(document).map(MongoConnectionGrantStore::toGrant);
    }

    @Override
    public void upsert(ConnectionGrant grant) {
        Instant now = Instant.now();
        Bson update = Updates.combine(Updates.set(FIELD_ACCESS, grant.getEncryptedAccessToken()),
                Updates.set(FIELD_ACCESS_IV, grant.getAccessTokenIv()), Updates.set(FIELD_REFRESH, grant.getEncryptedRefreshToken()),
                Updates.set(FIELD_REFRESH_IV, grant.getRefreshTokenIv()), Updates.set(FIELD_DEK, grant.getDekId()),
                Updates.set(FIELD_EXPIRES, toDate(grant.getExpiresAt())), Updates.set(FIELD_SCOPES, grant.getScopes()),
                Updates.set(FIELD_STATUS, grant.statusName()), Updates.set(FIELD_CREDENTIAL_BINDING, grant.getCredentialBinding()),
                Updates.set(FIELD_UPDATED, Date.from(now)), Updates.setOnInsert(FIELD_CREATED, Date.from(now)),
                Updates.set(FIELD_LAST_REFRESH, toDate(grant.getLastRefreshAt())),
                // The lease is cleared on any upsert: a fresh grant written by the
                // authorization-code callback must not inherit a stale claim from a
                // refresh that failed before it.
                Updates.unset(FIELD_REFRESH_IN_PROGRESS), Updates.unset(FIELD_LEASE_EXPIRES), Updates.inc(FIELD_VERSION, 1L));
        grants.updateOne(scoped(key(grant.getTenantId(), grant.getConnectionName(), grant.getPrincipal())), stampedUpdate(update),
                new UpdateOptions().upsert(true));
    }

    @Override
    public boolean claimRefresh(String tenantId, String connectionName, String principal, String claimantId, Duration lease) {
        // A null lease is not a shorter lease, it is a permanent one: the claim
        // predicate asks whether the lease has expired, and in SQL
        // `NULL < CURRENT_TIMESTAMP` is NULL rather than true, so a row claimed
        // without an expiry can never be claimed by anyone again and refresh for
        // that grant is wedged until something rewrites the row. Refused here
        // rather than written, and refused the same way on both backends.
        checkNotNull(lease, "lease");
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("A refresh lease must be positive, was " + lease);
        }
        // One clock, the server's: $$NOW both where the expiry is compared and where
        // it is written, so no two replicas can disagree about when a lease ends.
        // Stamping it from this JVM and comparing it on another frees a live lease
        // early by the skew between them. $$NOW and pipeline updates need MongoDB 4.2+;
        // EDDI documents 6.0+ and docker-compose pins 7.0, and the driver the Quarkus
        // BOM manages supports both.
        //
        // A lease field that is missing compares less than $$NOW in $expr, so a row
        // somehow left with a claimant and no expiry is claimable here rather than
        // wedged.
        Bson free = Filters.or(Filters.exists(FIELD_REFRESH_IN_PROGRESS, false), Filters.eq(FIELD_REFRESH_IN_PROGRESS, null),
                Filters.expr(new Document("$lt", List.of("$" + FIELD_LEASE_EXPIRES, "$$NOW"))));
        Bson filter = Filters.and(key(tenantId, connectionName, principal), free);
        // A pipeline update, the only form in which $$NOW can be written. The
        // claimant id goes through $literal because a pipeline reads any string
        // starting with '$' as a field path. The version advances: it is the claim
        // generation (see IConnectionGrantStore), so a former claimant's writes,
        // guarded by the version it read, miss from here on.
        List<Bson> update = List.of(new Document("$set", new Document(FIELD_REFRESH_IN_PROGRESS, new Document("$literal", claimantId))
                .append(FIELD_LEASE_EXPIRES, new Document("$add", List.of("$$NOW", lease.toMillis())))
                .append(FIELD_VERSION, new Document("$add", List.of(new Document("$ifNull", List.of("$" + FIELD_VERSION, 0L)), 1L)))));
        // Deliberately NOT an upsert: claiming a refresh on a grant that does not
        // exist would create an empty row and make "not connected" look like
        // "connected but unusable".
        //
        // matchedCount, not modifiedCount: matching the filter IS winning the claim —
        // the filter is what encodes "the lease was free".
        return grants.updateOne(scoped(filter), update).getMatchedCount() == 1;
    }

    @Override
    public boolean renewRefreshClaim(String tenantId, String connectionName, String principal, String claimantId, long expectedVersion,
                                     Duration lease) {
        checkNotNull(lease, "lease");
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("A refresh lease must be positive, was " + lease);
        }
        checkNotNull(claimantId, "claimantId");
        // The claim's own holder at the version it read, or nothing (see the
        // interface). A pipeline update, the only form that can write $$NOW: the
        // lease is renewed on the clock the claim was taken with. The version is
        // left alone.
        Bson filter = Filters.and(key(tenantId, connectionName, principal), Filters.eq(FIELD_VERSION, expectedVersion),
                Filters.eq(FIELD_REFRESH_IN_PROGRESS, claimantId));
        Document set = new Document(FIELD_LEASE_EXPIRES, new Document("$add", List.of("$$NOW", lease.toMillis())));
        return writeRefreshed(filter, set);
    }

    @Override
    public boolean storeRefreshedHoldingClaim(ConnectionGrant grant, long expectedVersion, String claimantId, Duration lease) {
        checkNotNull(lease, "lease");
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("A refresh lease must be positive, was " + lease);
        }
        checkNotNull(claimantId, "claimantId");
        // Only the claim's own holder, at the version it read after claiming: a
        // claimant whose lease was taken over writes nothing (see the interface). An
        // expired lease nobody else took is still this claim, and is renewed.
        Bson filter = Filters.and(key(grant.getTenantId(), grant.getConnectionName(), grant.getPrincipal()),
                Filters.eq(FIELD_VERSION, expectedVersion), Filters.eq(FIELD_REFRESH_IN_PROGRESS, claimantId));
        Document set = refreshedTokens(grant).append(FIELD_LEASE_EXPIRES, new Document("$add", List.of("$$NOW", lease.toMillis())));
        return writeRefreshed(filter, set);
    }

    @Override
    public boolean completeRefresh(ConnectionGrant grant, long expectedVersion, String expectedAccessTokenIv, String claimantId) {
        checkNotNull(claimantId, "claimantId");
        // Every condition in the one filter, so the claim, its lease, the version and
        // the sealed token are judged on the row the write lands on. The lease is
        // compared with $$NOW, the clock the claim wrote it with. eq(field, null) also
        // matches a document without the field: a row with no access token, which is
        // what a null expected IV names.
        Bson filter = Filters.and(key(grant.getTenantId(), grant.getConnectionName(), grant.getPrincipal()),
                Filters.eq(FIELD_VERSION, expectedVersion), Filters.eq(FIELD_REFRESH_IN_PROGRESS, claimantId),
                Filters.expr(new Document("$gt", List.of("$" + FIELD_LEASE_EXPIRES, "$$NOW"))), Filters.eq(FIELD_ACCESS_IV, expectedAccessTokenIv));
        // $$REMOVE drops the field: the claim the filter proved is this one's.
        Document set = refreshedTokens(grant).append(FIELD_REFRESH_IN_PROGRESS, "$$REMOVE").append(FIELD_LEASE_EXPIRES, "$$REMOVE");
        return writeRefreshed(filter, set);
    }

    /**
     * The token and lifecycle fields a refresh write sets, and the next version.
     * Every value is wrapped in {@code $literal}: these go into a pipeline update
     * (the only form that can write {@code $$NOW} or {@code $$REMOVE}), and a
     * pipeline reads a string starting with '$' as a field path.
     */
    private static Document refreshedTokens(ConnectionGrant grant) {
        Date now = new Date();
        return new Document(FIELD_ACCESS, literal(grant.getEncryptedAccessToken())).append(FIELD_ACCESS_IV, literal(grant.getAccessTokenIv()))
                .append(FIELD_REFRESH, literal(grant.getEncryptedRefreshToken())).append(FIELD_REFRESH_IV, literal(grant.getRefreshTokenIv()))
                .append(FIELD_DEK, literal(grant.getDekId())).append(FIELD_EXPIRES, literal(toDate(grant.getExpiresAt())))
                .append(FIELD_SCOPES, literal(grant.getScopes())).append(FIELD_STATUS, literal(grant.statusName()))
                .append(FIELD_CREDENTIAL_BINDING, literal(grant.getCredentialBinding())).append(FIELD_UPDATED, literal(now))
                .append(FIELD_LAST_REFRESH, literal(now)).append(FIELD_VERSION, new Document("$add", List.of("$" + FIELD_VERSION, 1L)));
    }

    /**
     * One single-stage pipeline update. matchedCount for the same reason as the
     * claim above: a write that matched its guard won it, whatever Mongo counts as
     * modified.
     */
    private boolean writeRefreshed(Bson filter, Document set) {
        return grants.updateOne(scoped(filter), List.of(new Document("$set", set))).getMatchedCount() == 1;
    }

    private static Document literal(Object value) {
        return new Document("$literal", value);
    }

    @Override
    public void releaseRefresh(String tenantId, String connectionName, String principal, String claimantId) {
        // Scoped to THIS claimant: releasing unconditionally would let a claimant
        // whose lease already expired clear somebody else's live claim on its way
        // out, reopening the double-refresh window it was supposed to close.
        Bson filter = Filters.and(key(tenantId, connectionName, principal), Filters.eq(FIELD_REFRESH_IN_PROGRESS, claimantId));
        grants.updateOne(scoped(filter), Updates.combine(Updates.unset(FIELD_REFRESH_IN_PROGRESS), Updates.unset(FIELD_LEASE_EXPIRES)));
    }

    @Override
    public boolean delete(String tenantId, String connectionName, String principal) {
        return grants.deleteOne(scoped(key(tenantId, connectionName, principal))).getDeletedCount() > 0;
    }

    @Override
    public boolean deleteIfSealedWith(String tenantId, String connectionName, String principal, String accessTokenIv) {
        if (accessTokenIv == null) {
            // eq(field, null) also matches a document without the field: a null here
            // must name no write, not every write that lacks an IV.
            return false;
        }
        Bson filter = Filters.and(key(tenantId, connectionName, principal), Filters.eq(FIELD_ACCESS_IV, accessTokenIv));
        return grants.deleteOne(scoped(filter)).getDeletedCount() > 0;
    }

    @Override
    public boolean deleteIfClaimed(String tenantId, String connectionName, String principal, String claimantId, long expectedVersion,
                                   String accessTokenIv) {
        if (claimantId == null || accessTokenIv == null) {
            // eq(field, null) also matches a document without the field: a null here
            // must name no claim and no write, not every row that lacks one.
            return false;
        }
        // One filter, so the claim, the version and the sealed token are judged on
        // the row the delete removes (see the interface).
        Bson filter = Filters.and(key(tenantId, connectionName, principal), Filters.eq(FIELD_REFRESH_IN_PROGRESS, claimantId),
                Filters.eq(FIELD_VERSION, expectedVersion), Filters.eq(FIELD_ACCESS_IV, accessTokenIv));
        return grants.deleteOne(scoped(filter)).getDeletedCount() > 0;
    }

    @Override
    public int deleteByConnection(String tenantId, String connectionName) {
        return (int) grants.deleteMany(scoped(Filters.and(Filters.eq(FIELD_TENANT, tenantId), Filters.eq(FIELD_CONNECTION, connectionName))))
                .getDeletedCount();
    }

    @Override
    public List<ConnectionGrant> findByPrincipal(String tenantId, String principal) {
        var results = new ArrayList<ConnectionGrant>();
        for (Document document : grants.find(scoped(Filters.and(Filters.eq(FIELD_TENANT, tenantId), Filters.eq(FIELD_PRINCIPAL, principal))))) {
            results.add(toGrant(document));
        }
        return results;
    }

    @Override
    public List<ConnectionGrant> findAllByPrincipal(String principal) {
        var results = new ArrayList<ConnectionGrant>();
        for (Document document : grants.find(scoped(Filters.eq(FIELD_PRINCIPAL, principal)))) {
            results.add(toGrant(document));
        }
        return results;
    }

    @Override
    public int deleteAllByPrincipal(String principal) {
        return (int) grants.deleteMany(scoped(Filters.eq(FIELD_PRINCIPAL, principal))).getDeletedCount();
    }

    @Override
    public List<ConnectionGrant> findByTenant(String tenantId) {
        var results = new ArrayList<ConnectionGrant>();
        for (Document document : grants.find(scoped(Filters.eq(FIELD_TENANT, tenantId)))) {
            results.add(toGrant(document));
        }
        return results;
    }

    @Override
    public boolean updateSealedTokens(ConnectionGrant grant, long expectedVersion, String expectedAccessTokenIv) {
        // No version bump and no lease field in the update: a re-seal must be
        // invisible to a refresh that is mid-flight, or it turns a rotation into a
        // lost token. The credential binding is written because it is tied to the
        // access token's IV, which a re-seal changes; the credential it names does
        // not change (see ConnectionGrantResealer).
        // The IV as well as the version: a grant that was disconnected and linked
        // again is at the same version as the one this re-seal was computed from.
        // (eq null also matches a row without the field.)
        var result = grants.updateOne(
                scoped(Filters.and(key(grant.getTenantId(), grant.getConnectionName(), grant.getPrincipal()),
                        Filters.eq(FIELD_VERSION, expectedVersion), Filters.eq(FIELD_ACCESS_IV, expectedAccessTokenIv))),
                Updates.combine(Updates.set(FIELD_ACCESS, grant.getEncryptedAccessToken()), Updates.set(FIELD_ACCESS_IV, grant.getAccessTokenIv()),
                        Updates.set(FIELD_REFRESH, grant.getEncryptedRefreshToken()), Updates.set(FIELD_REFRESH_IV, grant.getRefreshTokenIv()),
                        Updates.set(FIELD_DEK, grant.getDekId()), Updates.set(FIELD_CREDENTIAL_BINDING, grant.getCredentialBinding())));
        // matchedCount for the same reason as the claim and the CAS above.
        return result.getMatchedCount() == 1;
    }

    @Override
    public long countByStatus(String tenantId, ConnectionGrant.Status status) {
        return grants.countDocuments(scoped(Filters.and(Filters.eq(FIELD_TENANT, tenantId), Filters.eq(FIELD_STATUS, status.name()))));
    }

    @Override
    public long countByConnection(String tenantId, String connectionName) {
        return grants.countDocuments(scoped(Filters.and(Filters.eq(FIELD_TENANT, tenantId), Filters.eq(FIELD_CONNECTION, connectionName))));
    }

    private static ConnectionGrant toGrant(Document document) {
        var grant = new ConnectionGrant();
        grant.setId(document.getObjectId("_id") == null ? null : document.getObjectId("_id").toHexString());
        grant.setTenantId(document.getString(FIELD_TENANT));
        grant.setConnectionName(document.getString(FIELD_CONNECTION));
        grant.setPrincipal(document.getString(FIELD_PRINCIPAL));
        grant.setEncryptedAccessToken(document.getString(FIELD_ACCESS));
        grant.setAccessTokenIv(document.getString(FIELD_ACCESS_IV));
        grant.setEncryptedRefreshToken(document.getString(FIELD_REFRESH));
        grant.setRefreshTokenIv(document.getString(FIELD_REFRESH_IV));
        grant.setDekId(document.getString(FIELD_DEK));
        grant.setExpiresAt(toInstant(document.getDate(FIELD_EXPIRES)));
        @SuppressWarnings("unchecked")
        List<String> scopes = (List<String>) document.get(FIELD_SCOPES);
        grant.setScopes(scopes);
        String status = document.getString(FIELD_STATUS);
        grant.setStatus(status == null ? ConnectionGrant.Status.ACTIVE : ConnectionGrant.Status.valueOf(status));
        grant.setCreatedAt(toInstant(document.getDate(FIELD_CREATED)));
        grant.setUpdatedAt(toInstant(document.getDate(FIELD_UPDATED)));
        grant.setLastRefreshAt(toInstant(document.getDate(FIELD_LAST_REFRESH)));
        Object version = document.get(FIELD_VERSION);
        grant.setVersion(version instanceof Number number ? number.longValue() : 0L);
        grant.setRefreshInProgress(document.getString(FIELD_REFRESH_IN_PROGRESS));
        grant.setRefreshLeaseExpiresAt(toInstant(document.getDate(FIELD_LEASE_EXPIRES)));
        grant.setCredentialBinding(document.getString(FIELD_CREDENTIAL_BINDING));
        return grant;
    }

    private static Date toDate(Instant instant) {
        return instant == null ? null : Date.from(instant);
    }

    private static Instant toInstant(Date date) {
        return date == null ? null : date.toInstant();
    }
}
