/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.mongo;

import ai.labs.eddi.engine.org.OrgLayout;
import ai.labs.eddi.engine.org.OrgCollections;
import ai.labs.eddi.datastore.DatastoreType;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Joins GDPR erasure and export for the user data of EDDI 5: the
 * {@code properties} collection, and {@code properties_migrated_v6}, the backup
 * {@link PropertiesMigrationService} renames it to.
 * <p>
 * Both hold one document per user, under {@code userId}. Erasing only the
 * migrated memories left that copy behind, and a migration that has to be
 * retried would have written the erased memories again from it. The export
 * leaves out credentials, judged by the checks the migration uses, and names
 * the fields it left out. Nothing to do on PostgreSQL, which never held EDDI 5
 * data.
 * <p>
 * EDDI 5 knew no organisations, so nothing here carries one. Every request is
 * limited to the caller's organisation all the same: once a deployment tells
 * organisations apart, a document that is not assigned to one is neither
 * exported nor erased by anybody's request, and {@link #notices} says so.
 */
@ApplicationScoped
public class LegacyPropertiesGdprParticipant implements IGdprParticipant {

    private static final String USER_ID = "userId";
    private static final List<String> COLLECTIONS = List.of(PropertiesMigrationService.LEGACY_COLLECTION,
            PropertiesMigrationService.BACKUP_COLLECTION);

    private final MongoDatabase database;
    private final PropertiesMigrationService migration;
    private final boolean postgres;

    @Inject
    public LegacyPropertiesGdprParticipant(MongoDatabase database, PropertiesMigrationService migration,
            @ConfigProperty(name = "eddi.datastore.type", defaultValue = "mongodb") String datastoreType) {
        this.database = database;
        this.migration = migration;
        this.postgres = DatastoreType.isPostgres(datastoreType);
    }

    @Override
    public String name() {
        return "legacyProperties";
    }

    @Override
    public long erase(String userId) {
        long erased = 0;
        if (!postgres) {
            for (String name : COLLECTIONS) {
                erased += collection(name).deleteMany(OrgCollections.filter(Filters.eq(USER_ID, userId))).getDeletedCount();
            }
        }
        return erased;
    }

    @Override
    public Object export(String userId) {
        if (postgres) {
            return null;
        }
        List<Map<String, Object>> documents = new ArrayList<>();
        for (String name : COLLECTIONS) {
            for (Document document : collection(name).find(OrgCollections.filter(Filters.eq(USER_ID, userId)))) {
                List<String> withheld = new ArrayList<>();
                Map<String, Object> values = new LinkedHashMap<>();
                document.forEach((key, value) -> {
                    if (!"_id".equals(key) && !USER_ID.equals(key) && !OrgCollections.ORG_ID_FIELD.equals(key)) {
                        putUnlessCredential(values, key, key, value, withheld);
                    }
                });
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("collection", name);
                entry.put("properties", withTextIds(values));
                if (!withheld.isEmpty()) {
                    entry.put("withheldCredentials", withheld);
                }
                documents.add(entry);
            }
        }
        return documents.isEmpty() ? null : documents;
    }

    /**
     * Copies {@code value} without the credentials in it. An object is copied field
     * by field, so a token stored beside a name costs only the token; what is left
     * is judged once more as a whole. An {@link ObjectId} stays one until then: its
     * text alone looks like a key.
     */
    private void putUnlessCredential(Map<String, Object> target, String path, String key, Object value, List<String> withheld) {
        Object copy = value;
        if (value instanceof Map<?, ?> map && !SecretScrubber.isCredentialFieldName(key)) {
            Map<String, Object> fields = new LinkedHashMap<>();
            map.forEach((k, v) -> putUnlessCredential(fields, path + "." + k, String.valueOf(k), v, withheld));
            copy = fields;
        }
        if (value != null && migration.holdsCredential(key, copy)) {
            withheld.add(path);
            return;
        }
        target.put(key, copy);
    }

    /** {@code value} with every {@link ObjectId} in it as text. */
    private static Object withTextIds(Object value) {
        if (value instanceof ObjectId id) {
            return id.toHexString();
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            map.forEach((key, entry) -> copy.put(key, withTextIds(entry)));
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            list.forEach(entry -> copy.add(withTextIds(entry)));
            return copy;
        }
        return value;
    }

    @Override
    public List<String> notices(String userId, Operation operation) {
        if (postgres) {
            return List.of();
        }
        List<String> notices = new ArrayList<>();
        for (String name : COLLECTIONS) {
            if (OrgLayout.predicatesActive()) {
                // org-scoped: only documents that belong to no organisation
                long unassigned = collection(name).countDocuments(Filters.eq(OrgCollections.ORG_ID_FIELD, null));
                if (unassigned > 0) {
                    notices.add(unassigned + " document(s) of version 5 in the collection '" + name + "' belong to no organisation, so nobody's "
                            + "request can reach them. An administrator has to assign them to the organisation they came from, or drop the "
                            + "collection once the upgrade from version 5 is verified.");
                }
            }
            // Matches a document without the field as well as one where it is null.
            long ownerless = collection(name).countDocuments(OrgCollections.filter(Filters.eq(USER_ID, null)));
            if (ownerless > 0) {
                notices.add(ownerless + " document(s) of version 5 in the collection '" + name + "' name no user, so nobody's request can reach "
                        + "them. Check them by hand, and drop the collection once the upgrade from version 5 is verified.");
            }
        }
        return notices;
    }

    private MongoCollection<Document> collection(String name) {
        return database.getCollection(name);
    }
}
