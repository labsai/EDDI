/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes.mongo;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ConfigChange;
import ai.labs.eddi.configs.changes.IConfigChangeStore;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.in;
import static com.mongodb.client.model.Filters.or;

/**
 * MongoDB implementation of {@link IConfigChangeStore}: one document per row in
 * {@code configchanges}.
 */
@ApplicationScoped
@DefaultBean
public class ConfigChangeStore implements IConfigChangeStore {

    static final String COLLECTION = "configchanges";

    private static final Bson NEWEST_FIRST = Sorts.orderBy(Sorts.descending("at"), Sorts.descending("_id"));

    private final MongoCollection<Document> changes;

    @Inject
    public ConfigChangeStore(MongoDatabase database) {
        this.changes = database.getCollection(COLLECTION);
        changes.createIndex(Indexes.compoundIndex(Indexes.ascending("resourceId"), Indexes.ascending("resourceVersion")),
                new IndexOptions().name("idx_configchange_resource_version"));
        changes.createIndex(Indexes.compoundIndex(Indexes.ascending("resourceId"), Indexes.descending("at")),
                new IndexOptions().name("idx_configchange_resource_at"));
        changes.createIndex(Indexes.compoundIndex(Indexes.ascending("resourceType"), Indexes.descending("at")),
                new IndexOptions().name("idx_configchange_type_at"));
        changes.createIndex(Indexes.ascending("changesetId"), new IndexOptions().name("idx_configchange_changeset"));
        changes.createIndex(Indexes.ascending("actor"), new IndexOptions().name("idx_configchange_actor"));
    }

    @Override
    public ConfigChange append(ConfigChange change) {
        // Refused here too, so both backends keep the same rows (IConfigChangeStore).
        IConfigChangeStore.requireStorableActor(change.actor());
        ObjectId id = new ObjectId();
        ConfigChange stored = change.withId(id.toHexString());
        changes.insertOne(toDocument(id, stored));
        return stored;
    }

    @Override
    public ConfigChange appendIfAbsent(String id, ConfigChange change) {
        IConfigChangeStore.requireStorableActor(change.actor());
        ConfigChange stored = change.withId(id);
        try {
            changes.insertOne(toDocument(new ObjectId(id), stored));
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return null;
            }
            throw e;
        }
        return stored;
    }

    @Override
    public List<ConfigChange> history(String resourceId, int offset, int limit) {
        List<ConfigChange> rows = new ArrayList<>();
        changes.find(eq("resourceId", resourceId)).sort(NEWEST_FIRST).skip(Math.max(0, offset)).limit(limit)
                .forEach(doc -> rows.add(fromDocument(doc)));
        return rows;
    }

    @Override
    public List<ConfigChange> forVersions(Collection<VersionRef> versions) {
        if (versions == null || versions.isEmpty()) {
            return List.of();
        }
        List<Bson> keys = versions.stream().map(v -> and(eq("resourceId", v.resourceId()), eq("resourceVersion", v.resourceVersion())))
                .toList();
        List<ConfigChange> rows = new ArrayList<>();
        changes.find(or(keys)).sort(NEWEST_FIRST).forEach(doc -> rows.add(fromDocument(doc)));
        return rows;
    }

    @Override
    public Map<String, ConfigChange> latestFor(Collection<String> resourceIds) {
        Map<String, ConfigChange> latest = new LinkedHashMap<>();
        if (resourceIds == null || resourceIds.isEmpty()) {
            return latest;
        }
        changes.aggregate(List.of(Aggregates.match(in("resourceId", resourceIds)), Aggregates.sort(NEWEST_FIRST),
                Aggregates.group("$resourceId", Accumulators.first("row", "$$ROOT")))).forEach(doc -> {
                    ConfigChange row = fromDocument(doc.get("row", Document.class));
                    latest.put(row.resourceId(), row);
                });
        return latest;
    }

    @Override
    public List<ConfigChange> byActor(String actor, int limit) {
        if (!IConfigChangeStore.isStorableActor(actor)) {
            return List.of();
        }
        List<ConfigChange> rows = new ArrayList<>();
        changes.find(eq("actor", actor)).sort(NEWEST_FIRST).limit(limit).forEach(doc -> rows.add(fromDocument(doc)));
        return rows;
    }

    @Override
    public long pseudonymizeActor(String actor, String pseudonym) {
        if (!IConfigChangeStore.isStorableActor(actor)) {
            return 0;
        }
        return changes.updateMany(eq("actor", actor), Updates.combine(Updates.set("actor", pseudonym), Updates.unset("note")))
                .getModifiedCount();
    }

    @Override
    public boolean pseudonymizeRow(String id, String actor, String pseudonym) {
        if (id == null || actor == null || !IConfigChangeStore.isStorableActor(actor) || !ObjectId.isValid(id)) {
            return false;
        }
        return changes.updateOne(and(eq("_id", new ObjectId(id)), eq("actor", actor)),
                Updates.combine(Updates.set("actor", pseudonym), Updates.unset("note"))).getModifiedCount() > 0;
    }

    static Document toDocument(ObjectId id, ConfigChange c) {
        Document doc = new Document("_id", id);
        put(doc, "resourceType", c.resourceType());
        put(doc, "resourceId", c.resourceId());
        put(doc, "resourceVersion", c.resourceVersion());
        put(doc, "kind", c.kind() == null ? null : c.kind().name());
        put(doc, "at", c.at() == null ? null : Date.from(c.at()));
        put(doc, "actor", c.actor());
        put(doc, "origin", c.origin() == null ? null : c.origin().name());
        put(doc, "client", c.client());
        put(doc, "via", c.via());
        put(doc, "note", c.note());
        put(doc, "changesetId", c.changesetId());
        put(doc, "basedOnVersion", c.basedOnVersion());
        put(doc, "restoredFrom", c.restoredFrom());
        put(doc, "compatible", c.compatible());
        return doc;
    }

    private static void put(Document doc, String key, Object value) {
        if (value != null) {
            doc.append(key, value);
        }
    }

    static ConfigChange fromDocument(Document doc) {
        Object id = doc.get("_id");
        Date at = doc.getDate("at");
        String kind = doc.getString("kind");
        String origin = doc.getString("origin");
        return new ConfigChange(id instanceof ObjectId oid ? oid.toHexString() : String.valueOf(id), doc.getString("resourceType"),
                doc.getString("resourceId"), doc.getInteger("resourceVersion"), kind == null ? null : ChangeKind.valueOf(kind),
                at == null ? null : Instant.ofEpochMilli(at.getTime()), doc.getString("actor"),
                origin == null ? null : ChangeOrigin.valueOf(origin), doc.getString("client"), doc.getString("via"), doc.getString("note"),
                doc.getString("changesetId"), doc.getInteger("basedOnVersion"), doc.getInteger("restoredFrom"), doc.getBoolean("compatible"));
    }
}
