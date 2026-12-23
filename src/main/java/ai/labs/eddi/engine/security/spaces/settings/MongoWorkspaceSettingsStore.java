/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces.settings;

import ai.labs.eddi.engine.org.OrgCollections;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOptions;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.Date;
import java.util.Optional;

/**
 * MongoDB implementation of {@link IWorkspaceSettingsStore}: one document per
 * tenant in {@code workspace_settings}, keyed by {@code _id = tenantId}. An
 * unset field is an absent key, so "not set" survives a round trip.
 */
@ApplicationScoped
@DefaultBean
public class MongoWorkspaceSettingsStore implements IWorkspaceSettingsStore {

    static final String COLLECTION = "workspace_settings";

    private static final String ID = "_id";
    private static final String DEFAULT_SPACE = "defaultSpace";
    private static final String LEGACY_VISIBILITY = "legacyVisibility";
    private static final String UPDATED_AT = "updatedAt";
    private static final String UPDATED_BY = "updatedBy";

    private final MongoCollection<Document> collection;

    @Inject
    public MongoWorkspaceSettingsStore(MongoDatabase database) {
        this.collection = database.getCollection(COLLECTION);
    }

    /**
     * Every filter on this store's collection goes through
     * {@link OrgCollections#filter}: unchanged before the marker, limited to the
     * bound org after it (plan §8.3).
     */
    private static Bson scoped(Bson filter) {
        return OrgCollections.filter(filter);
    }

    /** Every document this store writes carries the bound org (plan §8.1). */
    private static Document stamped(Document document) {
        return OrgCollections.stamp(document);
    }

    @Override
    public Optional<StoredWorkspaceSettings> read(String tenantId) {
        Document document = collection.find(scoped(Filters.eq(ID, tenantId))).first();
        if (document == null) {
            return Optional.empty();
        }
        Date updatedAt = document.getDate(UPDATED_AT);
        return Optional.of(new StoredWorkspaceSettings(document.getString(DEFAULT_SPACE), document.getString(LEGACY_VISIBILITY),
                updatedAt == null ? null : updatedAt.toInstant(), document.getString(UPDATED_BY)));
    }

    @Override
    public void write(String tenantId, StoredWorkspaceSettings settings) {
        Document document = new Document(ID, tenantId);
        putIfSet(document, DEFAULT_SPACE, settings.defaultSpace());
        putIfSet(document, LEGACY_VISIBILITY, settings.legacyVisibility());
        putIfSet(document, UPDATED_AT, settings.updatedAt() == null ? null : Date.from(settings.updatedAt()));
        putIfSet(document, UPDATED_BY, settings.updatedBy());
        collection.replaceOne(scoped(Filters.eq(ID, tenantId)), stamped(document), new ReplaceOptions().upsert(true));
    }

    private static void putIfSet(Document document, String key, Object value) {
        if (value != null) {
            document.put(key, value);
        }
    }
}
