/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.persistence;

import ai.labs.eddi.secrets.crypto.VaultGrantBinding;
import ai.labs.eddi.secrets.model.EncryptedDek;
import ai.labs.eddi.secrets.model.EncryptedSecret;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.utils.RuntimeUtilities;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;

/**
 * MongoDB implementation of {@link ISecretPersistence}. Stores encrypted
 * secrets and DEKs in {@code secretvault_secrets} and {@code secretvault_deks},
 * and vault metadata (such as the KEK salt) in {@code secretvault_meta}.
 * <p>
 * Active unless {@code eddi.datastore.type=postgres}:
 * {@code DataStoreProducers} selects between this and
 * {@link PostgresSecretPersistence}.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@DefaultBean
public class MongoSecretPersistence implements ISecretPersistence {

    private static final Logger LOGGER = Logger.getLogger(MongoSecretPersistence.class);

    private static final String COLLECTION_SECRETS = "secretvault_secrets";
    private static final String COLLECTION_DEKS = "secretvault_deks";

    private static final String FIELD_TENANT_ID = "tenantId";
    private static final String FIELD_KEY_NAME = "keyName";
    private static final String FIELD_ENCRYPTED_VALUE = "encryptedValue";
    private static final String FIELD_IV = "iv";
    private static final String FIELD_DEK_ID = "dekId";
    private static final String FIELD_CHECKSUM = "checksum";
    private static final String FIELD_DESCRIPTION = "description";
    private static final String FIELD_ALLOWED_AGENTS = "allowedAgents";
    private static final String FIELD_ALLOWED_HOSTS = "allowedHosts";
    private static final String FIELD_ALLOWED_AGENTS_TAG = "allowedAgentsTag";
    private static final String FIELD_ALLOWED_HOSTS_TAG = "allowedHostsTag";
    private static final String FIELD_SEND_AS_DATA_TAG = "sendAsDataTag";
    private static final String FIELD_CREATED_AT = "createdAt";
    private static final String FIELD_LAST_ACCESSED_AT = "lastAccessedAt";
    private static final String FIELD_LAST_ROTATED_AT = "lastRotatedAt";
    private static final String FIELD_ENCRYPTED_DEK = "encryptedDek";
    private static final String FIELD_GENERATION = "generation";

    /**
     * The pre-generation index: unique on tenantId alone, so it blocks a second
     * generation.
     */
    private static final String LEGACY_DEK_INDEX = "idx_dek_tenant";

    /**
     * MongoDB's {@code IndexNotFound} — the only reason dropping it may fail
     * benignly.
     */
    private static final int ERROR_INDEX_NOT_FOUND = 27;

    private final MongoCollection<Document> secretsCollection;
    private final MongoCollection<Document> deksCollection;
    private final MongoCollection<Document> metaCollection;

    @Inject
    public MongoSecretPersistence(MongoDatabase database) {
        RuntimeUtilities.checkNotNull(database, "database");
        this.secretsCollection = database.getCollection(COLLECTION_SECRETS);
        this.deksCollection = database.getCollection(COLLECTION_DEKS);
        this.metaCollection = database.getCollection("secretvault_meta");
        ensureIndexes();
    }

    private void ensureIndexes() {
        // Unique compound index on (tenantId, keyName)
        secretsCollection.createIndex(Indexes.compoundIndex(Indexes.ascending(FIELD_TENANT_ID), Indexes.ascending(FIELD_KEY_NAME)),
                new IndexOptions().name("idx_secret_tenant_key").unique(true).background(true));

        migrateDeksToGenerations();

        // Unique index on key for metadata
        metaCollection.createIndex(Indexes.ascending("key"), new IndexOptions().name("idx_meta_key").unique(true).background(true));

        LOGGER.info("Secrets vault MongoDB indexes ensured");
    }

    /**
     * Brings an existing deployment onto one row per (tenant, generation).
     * <p>
     * Order matters. The backfill runs first so every pre-generation document has a
     * generation to be indexed on; then the old unique-on-tenantId index goes,
     * because while it exists a tenant cannot hold a second generation at all and
     * rotation has nowhere to write.
     */
    private void migrateDeksToGenerations() {
        // Below-1 as well as absent. The entity normalizes what it READS, so a row
        // physically holding 0 is handed out as generation 1 — and is then looked
        // up as generation 1 by an exact query that cannot match it. Normalizing
        // the row itself is what keeps the entity and the storage agreeing; doing
        // it only in the entity moves the disagreement rather than removing it.
        deksCollection.updateMany(
                Filters.or(Filters.exists(FIELD_GENERATION, false), Filters.lt(FIELD_GENERATION, EncryptedDek.FIRST_GENERATION)),
                Updates.set(FIELD_GENERATION, EncryptedDek.FIRST_GENERATION));

        try {
            deksCollection.dropIndex(LEGACY_DEK_INDEX);
        } catch (MongoCommandException e) {
            if (e.getErrorCode() != ERROR_INDEX_NOT_FOUND) {
                // Anything else — not authorized, a stepped-down primary — means the
                // index may well still be standing, and a tenant that cannot hold a
                // second generation has nowhere for rotation to write. Reported as a
                // failed boot rather than mistaken for "it was already gone".
                throw e;
            }
            // Absent on every deployment created after generations existed, and on
            // every boot after the first. Nothing to do either way.
            LOGGER.debugf("No legacy DEK index '%s' to drop", LEGACY_DEK_INDEX);
        }

        deksCollection.createIndex(Indexes.compoundIndex(Indexes.ascending(FIELD_TENANT_ID), Indexes.ascending(FIELD_GENERATION)),
                new IndexOptions().name("idx_dek_tenant_generation").unique(true).background(true));
    }

    // ─── Secrets ───

    @Override
    public void upsertSecret(EncryptedSecret secret) {
        RuntimeUtilities.checkNotNull(secret, "secret");
        try {
            var filter = and(eq(FIELD_TENANT_ID, secret.getTenantId()), eq(FIELD_KEY_NAME, secret.getKeyName()));
            secretsCollection.updateOne(filter, secretWrite(secret), new UpdateOptions().upsert(true));
        } catch (MongoException e) {
            throw new PersistenceException("Failed to upsert secret " + secret.getTenantId() + "/" + secret.getKeyName(), e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretIfPresent(EncryptedSecret secret) {
        RuntimeUtilities.checkNotNull(secret, "secret");
        try {
            var filter = and(eq(FIELD_TENANT_ID, secret.getTenantId()), eq(FIELD_KEY_NAME, secret.getKeyName()));
            // The same update, without upsert: the $setOnInsert defaults never apply.
            return replaced(filter, secretWrite(secret), secret.getTenantId(), secret.getKeyName());
        } catch (MongoException e) {
            throw new PersistenceException("Failed to update secret " + secret.getTenantId() + "/" + secret.getKeyName(), e);
        }
    }

    /**
     * One write that answers with the document exactly as it was before it (the
     * driver's default for this call); empty when the filter matched nothing.
     */
    private Optional<EncryptedSecret> replaced(Bson filter, Bson update, String tenantId, String keyName) {
        return Optional.ofNullable(secretsCollection.findOneAndUpdate(filter, update)).map(doc -> documentToSecret(doc, tenantId, keyName));
    }

    /**
     * The update document {@link #upsertSecret} and {@link #updateSecretIfPresent}
     * write.
     */
    private static Bson secretWrite(EncryptedSecret secret) {
        var updates = new ArrayList<Bson>(List.of(Updates.set(FIELD_ENCRYPTED_VALUE, secret.getEncryptedValue()),
                Updates.set(FIELD_IV, secret.getIv()), Updates.set(FIELD_DEK_ID, secret.getDekId()),
                Updates.set(FIELD_CHECKSUM, secret.getChecksum()),
                Updates.set(FIELD_LAST_ACCESSED_AT, instantToString(secret.getLastAccessedAt())),
                Updates.set(FIELD_LAST_ROTATED_AT, instantToString(secret.getLastRotatedAt())),
                Updates.setOnInsert(FIELD_TENANT_ID, secret.getTenantId()), Updates.setOnInsert(FIELD_KEY_NAME, secret.getKeyName()),
                Updates.setOnInsert(FIELD_CREATED_AT, instantToString(secret.getCreatedAt()))));
        // Null means "not supplied" — see ISecretPersistence#upsertSecret. Only an
        // insert gets the defaults; an update leaves a grant or description it was
        // not given exactly as it is.
        if (secret.getDescription() != null) {
            updates.add(Updates.set(FIELD_DESCRIPTION, secret.getDescription()));
        }
        updates.add(secret.getAllowedAgents() != null
                ? Updates.set(FIELD_ALLOWED_AGENTS, secret.getAllowedAgents())
                : Updates.setOnInsert(FIELD_ALLOWED_AGENTS, List.of(SecretMetadata.WILDCARD_AGENT)));
        // A list's tag is written exactly where the list is: with a supplied list,
        // or with the insert default. An update that keeps the stored list keeps
        // its tag, so a value rotation never puts a tag computed from one read over
        // a list written by another.
        updates.add(secret.getAllowedAgents() != null
                ? Updates.set(FIELD_ALLOWED_AGENTS_TAG, secret.getAllowedAgentsTag())
                : Updates.setOnInsert(FIELD_ALLOWED_AGENTS_TAG, secret.getAllowedAgentsTag()));
        // Same contract: null is "not supplied". An insert without a host list gets
        // none, which means any destination — the shape every pre-existing row has.
        if (secret.getAllowedHosts() != null) {
            updates.add(Updates.set(FIELD_ALLOWED_HOSTS, secret.getAllowedHosts()));
            updates.add(Updates.set(FIELD_ALLOWED_HOSTS_TAG, secret.getAllowedHostsTag()));
        } else {
            updates.add(Updates.setOnInsert(FIELD_ALLOWED_HOSTS_TAG, secret.getAllowedHostsTag()));
        }
        return Updates.combine(updates);
    }

    @Override
    public boolean insertSecretIfAbsent(EncryptedSecret secret) {
        RuntimeUtilities.checkNotNull(secret, "secret");
        try {
            secretsCollection.insertOne(new Document(FIELD_TENANT_ID, secret.getTenantId()).append(FIELD_KEY_NAME, secret.getKeyName())
                    .append(FIELD_ENCRYPTED_VALUE, secret.getEncryptedValue()).append(FIELD_IV, secret.getIv())
                    .append(FIELD_DEK_ID, secret.getDekId()).append(FIELD_CHECKSUM, secret.getChecksum())
                    .append(FIELD_DESCRIPTION, secret.getDescription()).append(FIELD_ALLOWED_AGENTS, secret.getAllowedAgents())
                    .append(FIELD_ALLOWED_HOSTS, secret.getAllowedHosts())
                    .append(FIELD_ALLOWED_AGENTS_TAG, secret.getAllowedAgentsTag())
                    .append(FIELD_ALLOWED_HOSTS_TAG, secret.getAllowedHostsTag())
                    .append(FIELD_CREATED_AT, instantToString(secret.getCreatedAt()))
                    .append(FIELD_LAST_ACCESSED_AT, instantToString(secret.getLastAccessedAt()))
                    .append(FIELD_LAST_ROTATED_AT, instantToString(secret.getLastRotatedAt())));
            return true;
        } catch (MongoWriteException e) {
            // idx_secret_tenant_key is unique on (tenantId, keyName): losing the race
            // for the key is the "already exists" answer, not a failure.
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return false;
            }
            throw new PersistenceException("Failed to insert secret " + secret.getTenantId() + "/" + secret.getKeyName(), e);
        } catch (MongoException e) {
            throw new PersistenceException("Failed to insert secret " + secret.getTenantId() + "/" + secret.getKeyName(), e);
        }
    }

    @Override
    public Optional<EncryptedSecret> findSecret(String tenantId, String keyName) {
        try {
            var doc = secretsCollection.find(and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_KEY_NAME, keyName))).first();
            return doc != null ? Optional.of(documentToSecret(doc, tenantId, keyName)) : Optional.empty();
        } catch (MongoException e) {
            throw new PersistenceException("Failed to find secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public boolean deleteSecret(String tenantId, String keyName) {
        try {
            var result = secretsCollection.deleteOne(and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_KEY_NAME, keyName)));
            return result.getDeletedCount() > 0;
        } catch (MongoException e) {
            throw new PersistenceException("Failed to delete secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public List<EncryptedSecret> listSecretsByTenant(String tenantId) {
        try {
            var secrets = new ArrayList<EncryptedSecret>();
            for (var doc : secretsCollection.find(eq(FIELD_TENANT_ID, tenantId))) {
                secrets.add(documentToSecret(doc, tenantId, null));
            }
            return secrets;
        } catch (MongoException e) {
            throw new PersistenceException("Failed to list secrets for tenant " + tenantId, e);
        }
    }

    @Override
    public boolean updateSecretSealing(EncryptedSecret secret, String expectedDekId) {
        RuntimeUtilities.checkNotNull(secret, "secret");
        try {
            // eq(field, null) matches "absent" as well as "explicitly null", which is
            // what guards a row written before dekId was ever stamped.
            var filter = and(eq(FIELD_TENANT_ID, secret.getTenantId()), eq(FIELD_KEY_NAME, secret.getKeyName()),
                    eq(FIELD_DEK_ID, expectedDekId));

            var update = Updates.combine(Updates.set(FIELD_ENCRYPTED_VALUE, secret.getEncryptedValue()), Updates.set(FIELD_IV, secret.getIv()),
                    Updates.set(FIELD_DEK_ID, secret.getDekId()),
                    Updates.set(FIELD_LAST_ROTATED_AT, instantToString(secret.getLastRotatedAt())),
                    Updates.set(FIELD_CHECKSUM, secret.getChecksum()));

            // matchedCount, not modifiedCount: winning the guard is what matters, and a
            // rewrite that happens to produce identical bytes still won it.
            return secretsCollection.updateOne(filter, update).getMatchedCount() == 1;
        } catch (MongoException e) {
            throw new PersistenceException("Failed to re-seal secret " + secret.getTenantId() + "/" + secret.getKeyName(), e);
        }
    }

    @Override
    public boolean resealSecretInPlace(String tenantId, String keyName, String dekId, String expectedIv, String encryptedValue, String iv,
                                       String checksum) {
        try {
            // Guarded on the IV the reader saw (and the generation, which the AAD
            // names): a concurrent store draws a new IV, so it is never overwritten.
            var filter = and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_KEY_NAME, keyName), eq(FIELD_DEK_ID, dekId), eq(FIELD_IV, expectedIv));
            var update = checksum == null
                    ? Updates.combine(Updates.set(FIELD_ENCRYPTED_VALUE, encryptedValue), Updates.set(FIELD_IV, iv))
                    : Updates.combine(Updates.set(FIELD_ENCRYPTED_VALUE, encryptedValue), Updates.set(FIELD_IV, iv),
                            Updates.set(FIELD_CHECKSUM, checksum));
            return secretsCollection.updateOne(filter, update).getMatchedCount() == 1;
        } catch (MongoException e) {
            throw new PersistenceException("Failed to re-seal secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretGrant(String tenantId, String keyName, List<String> allowedAgents, String description,
                                                       String allowedAgentsTag) {
        try {
            var filter = and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_KEY_NAME, keyName));

            // Exactly two fields, and no upsert. Everything the value depends on —
            // encryptedValue, iv, dekId, checksum — is absent from this $set, so a
            // grant edit cannot re-encrypt or blank the secret. Nor can it create a
            // row: a grant for a key that does not exist is an operator mistake and
            // must surface as a 404, not as an empty secret.
            // The list's tag is the third field: one statement, so no reader can see
            // the new list with the old tag.
            var update = Updates.combine(Updates.set(FIELD_ALLOWED_AGENTS, allowedAgents), Updates.set(FIELD_DESCRIPTION, description),
                    Updates.set(FIELD_ALLOWED_AGENTS_TAG, allowedAgentsTag));

            // A matched document answers also when nothing in it changes: re-applying the
            // grant a secret already has is a successful no-op, not a missing secret.
            return replaced(filter, update, tenantId, keyName);
        } catch (MongoException e) {
            throw new PersistenceException("Failed to update the grant of secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretGrantIfUnchanged(String tenantId, String keyName, List<String> expectedAllowedAgents,
                                                                  List<String> allowedAgents, String description, String allowedAgentsTag) {
        try {
            // The precondition is part of the filter, so the check and the write are one
            // atomic statement: there is no window in which a concurrent edit could land
            // between them.
            var filter = and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_KEY_NAME, keyName), grantEquals(expectedAllowedAgents));
            // A null description is left out of the update, so a description edit that
            // lands after the caller's read is not overwritten with the value it read.
            var update = description == null
                    ? Updates.combine(Updates.set(FIELD_ALLOWED_AGENTS, allowedAgents), Updates.set(FIELD_ALLOWED_AGENTS_TAG, allowedAgentsTag))
                    : Updates.combine(Updates.set(FIELD_ALLOWED_AGENTS, allowedAgents), Updates.set(FIELD_DESCRIPTION, description),
                            Updates.set(FIELD_ALLOWED_AGENTS_TAG, allowedAgentsTag));
            return replaced(filter, update, tenantId, keyName);
        } catch (MongoException e) {
            throw new PersistenceException("Failed to update the grant of secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretAllowedHosts(String tenantId, String keyName, List<String> allowedHosts, String allowedHostsTag) {
        try {
            var filter = and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_KEY_NAME, keyName));
            // The list and its tag, no upsert — see updateSecretGrant for why.
            var update = Updates.combine(Updates.set(FIELD_ALLOWED_HOSTS, allowedHosts == null ? List.of() : allowedHosts),
                    Updates.set(FIELD_ALLOWED_HOSTS_TAG, allowedHostsTag));
            return replaced(filter, update, tenantId, keyName);
        } catch (MongoException e) {
            throw new PersistenceException("Failed to update the allowed hosts of secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretSendAsData(String tenantId, String keyName, String sendAsDataTag) {
        try {
            var filter = and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_KEY_NAME, keyName));
            // One field, no upsert: see updateSecretGrant for why.
            return replaced(filter, Updates.set(FIELD_SEND_AS_DATA_TAG, sendAsDataTag), tenantId, keyName);
        } catch (MongoException e) {
            throw new PersistenceException("Failed to update the send-as-data permission of secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public boolean bindSecretGrantTag(String tenantId, String keyName, VaultGrantBinding.Field field, List<String> listAsRead, String tagAsRead,
                                      String newTag) {
        try {
            boolean agents = field == VaultGrantBinding.Field.AGENTS;
            String tagField = agents ? FIELD_ALLOWED_AGENTS_TAG : FIELD_ALLOWED_HOSTS_TAG;
            // eq(field, null) also matches an absent field: the row that has no tag yet.
            var filter = and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_KEY_NAME, keyName), agents ? grantEquals(listAsRead) : hostsEqual(listAsRead),
                    eq(tagField, tagAsRead));
            // The tag alone: the list is what the guard just matched.
            return secretsCollection.updateOne(filter, Updates.set(tagField, newTag)).getMatchedCount() == 1;
        } catch (MongoException e) {
            throw new PersistenceException("Failed to bind the grant of secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public boolean confirmSecretGrantTags(String tenantId, String keyName, List<String> agentsAsRead, String agentsTagAsRead,
                                          String newAgentsTag, List<String> hostsAsRead, String hostsTagAsRead, String newHostsTag) {
        try {
            // One statement over both lists and both tags: the pair is confirmed or
            // nothing is.
            var filter = and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_KEY_NAME, keyName), grantEquals(agentsAsRead), hostsEqual(hostsAsRead),
                    eq(FIELD_ALLOWED_AGENTS_TAG, agentsTagAsRead), eq(FIELD_ALLOWED_HOSTS_TAG, hostsTagAsRead));
            var update = Updates.combine(Updates.set(FIELD_ALLOWED_AGENTS_TAG, newAgentsTag), Updates.set(FIELD_ALLOWED_HOSTS_TAG, newHostsTag));
            return secretsCollection.updateOne(filter, update).getMatchedCount() == 1;
        } catch (MongoException e) {
            throw new PersistenceException("Failed to confirm the grant of secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretAllowedHostsIfUnchanged(String tenantId, String keyName, List<String> expectedAllowedHosts,
                                                                         List<String> allowedHosts, String allowedHostsTag) {
        try {
            var filter = and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_KEY_NAME, keyName), hostsEqual(expectedAllowedHosts));
            var update = Updates.combine(Updates.set(FIELD_ALLOWED_HOSTS, allowedHosts == null ? List.of() : allowedHosts),
                    Updates.set(FIELD_ALLOWED_HOSTS_TAG, allowedHostsTag));
            return replaced(filter, update, tenantId, keyName);
        } catch (MongoException e) {
            throw new PersistenceException("Failed to update the allowed hosts of secret " + tenantId + "/" + keyName, e);
        }
    }

    /**
     * Matches a stored host list equal to {@code expected} as a set; an absent list
     * and an empty one both mean "any destination" and match each other.
     */
    private static Bson hostsEqual(List<String> expected) {
        if (expected == null || expected.isEmpty()) {
            return Filters.or(absent(FIELD_ALLOWED_HOSTS), Filters.size(FIELD_ALLOWED_HOSTS, 0));
        }
        return sameEntries(FIELD_ALLOWED_HOSTS, expected);
    }

    /**
     * The field is missing or null. Not {@code eq(field, null)}: that also matches
     * a list that contains a null, which is a different list.
     */
    private static Bson absent(String field) {
        return Filters.expr(new Document("$eq", Arrays.asList(new Document("$ifNull", Arrays.asList("$" + field, null)), null)));
    }

    /** The field is a list with exactly these entries, in any order. */
    private static Bson sameEntries(String field, List<String> expected) {
        var distinct = new ArrayList<>(new LinkedHashSet<>(expected));
        // Anything that is not a list compares as unequal; $setEquals alone would
        // fail the whole statement.
        return Filters.expr(new Document("$cond",
                List.of(new Document("$isArray", "$" + field), new Document("$setEquals", List.of("$" + field, new Document("$literal", distinct))),
                        false)));
    }

    /**
     * Matches a stored grant equal to {@code expected} as a set. Order-insensitive
     * because the order an operator happened to type the ids in is not part of what
     * a grant means; every spelling of the wildcard matches the wildcard.
     */
    private static Bson grantEquals(List<String> expected) {
        if (SecretMetadata.grantsAllAgents(expected)) {
            // Type first: eq alone also matches a value that is not a list.
            return Filters.or(absent(FIELD_ALLOWED_AGENTS), Filters.size(FIELD_ALLOWED_AGENTS, 0),
                    and(Filters.expr(new Document("$isArray", "$" + FIELD_ALLOWED_AGENTS)),
                            eq(FIELD_ALLOWED_AGENTS, SecretMetadata.WILDCARD_AGENT)));
        }
        // $setEquals, not $all + $size: a stored list may carry a duplicate (store()
        // persists what it is given), and ["a","a","b"] is the same grant as ["a","b"].
        // Counting elements made such a row unmatchable, so every conditional edit of
        // it
        // answered 409 — even one echoing the grant back exactly.
        return sameEntries(FIELD_ALLOWED_AGENTS, expected);
    }

    @Override
    public void touchLastAccessed(String tenantId, String keyName, Instant lastAccessedAt) {
        try {
            // One field, no upsert: a resolve must never be able to write back a stale
            // grant, value or rotation stamp, and must never recreate a deleted secret.
            secretsCollection.updateOne(and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_KEY_NAME, keyName)),
                    Updates.set(FIELD_LAST_ACCESSED_AT, instantToString(lastAccessedAt)));
        } catch (MongoException e) {
            throw new PersistenceException("Failed to record access to secret " + tenantId + "/" + keyName, e);
        }
    }

    // ─── DEKs ───

    @Override
    public void upsertDek(EncryptedDek dek) {
        RuntimeUtilities.checkNotNull(dek, "dek");
        try {
            var filter = dekKey(dek.getTenantId(), dek.getGeneration());

            var update = Updates.combine(Updates.set(FIELD_ENCRYPTED_DEK, dek.getEncryptedDek()), Updates.set(FIELD_IV, dek.getIv()),
                    Updates.setOnInsert(FIELD_TENANT_ID, dek.getTenantId()), Updates.setOnInsert(FIELD_GENERATION, dek.getGeneration()),
                    Updates.setOnInsert(FIELD_CREATED_AT, instantToString(dek.getCreatedAt())));

            deksCollection.updateOne(filter, update, new UpdateOptions().upsert(true));
        } catch (MongoException e) {
            throw new PersistenceException("Failed to upsert DEK for tenant " + dek.getTenantId(), e);
        }
    }

    @Override
    public boolean insertDek(EncryptedDek dek) {
        RuntimeUtilities.checkNotNull(dek, "dek");
        var document = new Document(FIELD_TENANT_ID, dek.getTenantId()).append(FIELD_GENERATION, dek.getGeneration())
                .append(FIELD_ENCRYPTED_DEK, dek.getEncryptedDek()).append(FIELD_IV, dek.getIv())
                .append(FIELD_CREATED_AT, instantToString(dek.getCreatedAt()));
        try {
            deksCollection.insertOne(document);
            return true;
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                // Somebody else installed this generation. The unique index is the
                // arbiter, so exactly one rotation proceeds.
                return false;
            }
            throw new PersistenceException("Failed to insert DEK generation for tenant " + dek.getTenantId(), e);
        } catch (MongoException e) {
            throw new PersistenceException("Failed to insert DEK generation for tenant " + dek.getTenantId(), e);
        }
    }

    @Override
    public boolean updateDekWrapping(EncryptedDek dek, String expectedIv) {
        RuntimeUtilities.checkNotNull(dek, "dek");
        try {
            var filter = and(dekKey(dek.getTenantId(), dek.getGeneration()), eq(FIELD_IV, expectedIv));
            var update = Updates.combine(Updates.set(FIELD_ENCRYPTED_DEK, dek.getEncryptedDek()), Updates.set(FIELD_IV, dek.getIv()));
            // No upsert: re-wrapping a generation that no longer exists must not bring it
            // back.
            return deksCollection.updateOne(filter, update).getMatchedCount() == 1;
        } catch (MongoException e) {
            throw new PersistenceException("Failed to re-wrap DEK generation " + dek.getGeneration() + " for tenant " + dek.getTenantId(), e);
        }
    }

    @Override
    public boolean deleteDekIfWrappedWith(String tenantId, int generation, String expectedIv) {
        try {
            return deksCollection.deleteOne(and(dekKey(tenantId, generation), eq(FIELD_IV, expectedIv))).getDeletedCount() == 1;
        } catch (MongoException e) {
            throw new PersistenceException("Failed to delete DEK generation " + generation + " for tenant " + tenantId, e);
        }
    }

    @Override
    public Optional<EncryptedDek> findDek(String tenantId) {
        try {
            var doc = deksCollection.find(eq(FIELD_TENANT_ID, tenantId)).sort(Sorts.descending(FIELD_GENERATION)).first();
            return doc != null ? Optional.of(documentToDek(doc)) : Optional.empty();
        } catch (MongoException e) {
            throw new PersistenceException("Failed to find DEK for tenant " + tenantId, e);
        }
    }

    @Override
    public Optional<EncryptedDek> findDek(String tenantId, int generation) {
        try {
            var doc = deksCollection.find(dekKey(tenantId, generation)).first();
            return doc != null ? Optional.of(documentToDek(doc)) : Optional.empty();
        } catch (MongoException e) {
            throw new PersistenceException("Failed to find DEK generation " + generation + " for tenant " + tenantId, e);
        }
    }

    @Override
    public List<EncryptedDek> listDeks(String tenantId) {
        try {
            var deks = new ArrayList<EncryptedDek>();
            for (var doc : deksCollection.find(eq(FIELD_TENANT_ID, tenantId)).sort(Sorts.ascending(FIELD_GENERATION))) {
                deks.add(documentToDek(doc));
            }
            return deks;
        } catch (MongoException e) {
            throw new PersistenceException("Failed to list DEKs for tenant " + tenantId, e);
        }
    }

    @Override
    public void deleteDek(String tenantId) {
        try {
            deksCollection.deleteMany(eq(FIELD_TENANT_ID, tenantId));
        } catch (MongoException e) {
            throw new PersistenceException("Failed to delete DEK for tenant " + tenantId, e);
        }
    }

    /**
     * A row with no {@code generation} field is generation 1. The boot migration
     * backfills those, but a replica still running an older build writes fresh ones
     * without it, so generation 1 matches both spellings for as long as a rolling
     * upgrade lasts.
     */
    private static Bson dekKey(String tenantId, int generation) {
        return generation == EncryptedDek.FIRST_GENERATION
                ? and(eq(FIELD_TENANT_ID, tenantId), Filters.or(eq(FIELD_GENERATION, generation), Filters.exists(FIELD_GENERATION, false)))
                : and(eq(FIELD_TENANT_ID, tenantId), eq(FIELD_GENERATION, generation));
    }

    @Override
    public List<EncryptedDek> listAllDeks() {
        try {
            var deks = new ArrayList<EncryptedDek>();
            for (var doc : deksCollection.find()) {
                if (!(doc.get(FIELD_TENANT_ID) instanceof String)) {
                    // No tenant can name it, so nothing is sealed with it.
                    LOGGER.warnf("[VAULT] A data key document without a readable tenant id is ignored (_id %s)", doc.get("_id"));
                    continue;
                }
                deks.add(documentToDek(doc));
            }
            return deks;
        } catch (MongoException e) {
            throw new PersistenceException("Failed to list all DEKs", e);
        }
    }

    // ─── Metadata ───

    @Override
    public boolean keepsMetadata() {
        return true;
    }

    @Override
    public String getMetaValue(String key) {
        try {
            var doc = metaCollection.find(eq("key", key)).first();
            if (doc == null) {
                return null;
            }
            if (doc.get("value") instanceof String value) {
                return value;
            }
            throw new DamagedMetadataException(key);
        } catch (MongoException e) {
            throw new PersistenceException("Failed to read meta value: " + key, e);
        }
    }

    @Override
    public void setMetaValue(String key, String value) {
        try {
            var filter = eq("key", key);
            var update = Updates.combine(
                    Updates.set("value", value),
                    Updates.setOnInsert("key", key));
            metaCollection.updateOne(filter, update, new UpdateOptions().upsert(true));
        } catch (MongoException e) {
            throw new PersistenceException("Failed to write meta value: " + key, e);
        }
    }

    @Override
    public String setMetaValueIfAbsent(String key, String value) {
        try {
            // $setOnInsert writes only when the upsert inserts, so an existing value is
            // never touched. The unique idx_meta_key index arbitrates two concurrent
            // inserts: the loser gets a duplicate-key error and reads the winner's value.
            metaCollection.updateOne(eq("key", key), Updates.setOnInsert("value", value), new UpdateOptions().upsert(true));
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                throw new PersistenceException("Failed to write meta value: " + key, e);
            }
        } catch (MongoException e) {
            throw new PersistenceException("Failed to write meta value: " + key, e);
        }
        return getMetaValue(key);
    }

    @Override
    public int deleteMetaValuesWithPrefix(String prefix) {
        try {
            return (int) metaCollection.deleteMany(Filters.regex("key", "^" + Pattern.quote(prefix))).getDeletedCount();
        } catch (MongoException e) {
            throw new PersistenceException("Failed to delete meta values with prefix: " + prefix, e);
        }
    }

    @Override
    public void deleteMetaValue(String key) {
        try {
            metaCollection.deleteOne(eq("key", key));
        } catch (MongoException e) {
            throw new PersistenceException("Failed to delete meta value: " + key, e);
        }
    }

    @Override
    public boolean deleteMetaValueIfEquals(String key, String expected) {
        try {
            return metaCollection.deleteOne(and(eq("key", key), eq("value", expected))).getDeletedCount() == 1;
        } catch (MongoException e) {
            throw new PersistenceException("Failed to delete meta value: " + key, e);
        }
    }

    // ─── Document conversion ───

    /**
     * The row as stored. A field that holds another type than text marks the row
     * ({@link EncryptedSecret#getUnreadableFields}) instead of failing the read, so
     * that one such document cannot hide every other secret.
     *
     * @param tenantId
     *            the tenant that was asked for
     * @param keyName
     *            the key that was asked for, or null in a listing
     */
    private static EncryptedSecret documentToSecret(Document doc, String tenantId, String keyName) {
        var unreadable = new ArrayList<String>();
        var secret = new EncryptedSecret();
        secret.setId(idOf(doc));
        String storedTenant = text(doc, FIELD_TENANT_ID, unreadable);
        secret.setTenantId(storedTenant != null ? storedTenant : tenantId);
        String storedName = text(doc, FIELD_KEY_NAME, unreadable);
        secret.setKeyName(storedName != null ? storedName : keyName != null ? keyName : "(unreadable name, _id " + idOf(doc) + ")");
        secret.setEncryptedValue(text(doc, FIELD_ENCRYPTED_VALUE, unreadable));
        secret.setIv(text(doc, FIELD_IV, unreadable));
        secret.setDekId(text(doc, FIELD_DEK_ID, unreadable));
        secret.setChecksum(text(doc, FIELD_CHECKSUM, unreadable));
        secret.setDescription(text(doc, FIELD_DESCRIPTION, unreadable));
        List<String> allowedAgents = StoredNames.of(doc.get(FIELD_ALLOWED_AGENTS));
        secret.setAllowedAgents(allowedAgents == null ? List.of("*") : allowedAgents);
        // An absent field reads as null ("any destination").
        secret.setAllowedHosts(StoredNames.of(doc.get(FIELD_ALLOWED_HOSTS)));
        secret.setAllowedAgentsTag(text(doc, FIELD_ALLOWED_AGENTS_TAG, unreadable));
        secret.setAllowedHostsTag(text(doc, FIELD_ALLOWED_HOSTS_TAG, unreadable));
        // Anything but text is no permission; it does not make the secret unreadable.
        secret.setSendAsDataTag(doc.get(FIELD_SEND_AS_DATA_TAG) instanceof String tag ? tag : null);
        secret.setCreatedAt(instant(doc, FIELD_CREATED_AT));
        secret.setLastAccessedAt(instant(doc, FIELD_LAST_ACCESSED_AT));
        secret.setLastRotatedAt(instant(doc, FIELD_LAST_ROTATED_AT));
        secret.setUnreadableFields(unreadable);
        return secret;
    }

    /** A data key with an unreadable field opens nothing, like a damaged one. */
    private static EncryptedDek documentToDek(Document doc) {
        var ignored = new ArrayList<String>();
        Object generation = doc.get(FIELD_GENERATION);
        return new EncryptedDek(idOf(doc), text(doc, FIELD_TENANT_ID, ignored),
                generation instanceof Number number ? number.intValue() : EncryptedDek.FIRST_GENERATION,
                text(doc, FIELD_ENCRYPTED_DEK, ignored), text(doc, FIELD_IV, ignored), instant(doc, FIELD_CREATED_AT));
    }

    /** The text in {@code field}; null when absent, or noted when not text. */
    private static String text(Document doc, String field, List<String> unreadable) {
        Object value = doc.get(field);
        if (value != null && !(value instanceof String)) {
            unreadable.add(field);
        }
        return value instanceof String text ? text : null;
    }

    private static String idOf(Document doc) {
        Object id = doc.get("_id");
        return id == null ? null : id.toString();
    }

    /** A time stamp that cannot be read counts as not recorded. */
    private static Instant instant(Document doc, String field) {
        return doc.get(field) instanceof String text ? parseInstant(text) : null;
    }

    private static String instantToString(Instant instant) {
        return instant != null ? instant.toString() : null;
    }

    private static Instant parseInstant(String str) {
        if (str == null || str.isBlank())
            return null;
        try {
            return Instant.parse(str);
        } catch (Exception e) {
            return null;
        }
    }
}
