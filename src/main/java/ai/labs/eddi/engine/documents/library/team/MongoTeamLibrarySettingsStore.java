/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOptions;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;

import java.util.Optional;

/**
 * MongoDB implementation of {@link ITeamLibrarySettingsStore}: one document per
 * team library in {@code team_library_settings}, {@code _id = ownerKey}. An
 * unset value is an absent key, so "not set" survives a round trip.
 *
 * @since 6.8.0
 */
@ApplicationScoped
@DefaultBean
public class MongoTeamLibrarySettingsStore implements ITeamLibrarySettingsStore {

    static final String COLLECTION = "team_library_settings";

    private static final String ID = "_id";
    private static final String SPACE_ID = "spaceId";
    private static final String MAX_DOCUMENTS = "maxDocuments";
    private static final String MAX_TOTAL_BYTES = "maxTotalBytes";
    private static final String RETENTION_DAYS = "retentionDays";
    private static final String ALLOW_EXTERNAL_SHARE = "allowExternalShare";
    private static final String MAX_CONCURRENT_JOBS = "maxConcurrentJobs";

    private final MongoCollection<Document> collection;

    @Inject
    public MongoTeamLibrarySettingsStore(MongoDatabase database) {
        this.collection = database.getCollection(COLLECTION);
    }

    @Override
    public Optional<TeamLibrarySettings> read(String ownerKey) {
        Document document = collection.find(Filters.eq(ID, ownerKey)).first();
        if (document == null) {
            return Optional.empty();
        }
        Number bytes = document.get(MAX_TOTAL_BYTES, Number.class);
        return Optional.of(new TeamLibrarySettings(document.getString(SPACE_ID), intOrNull(document, MAX_DOCUMENTS),
                bytes == null ? null : bytes.longValue(), intOrNull(document, RETENTION_DAYS),
                Boolean.TRUE.equals(document.getBoolean(ALLOW_EXTERNAL_SHARE)), intOrNull(document, MAX_CONCURRENT_JOBS)));
    }

    @Override
    public void write(String ownerKey, TeamLibrarySettings settings) {
        Document document = new Document(ID, ownerKey);
        putIfSet(document, SPACE_ID, settings.spaceId());
        putIfSet(document, MAX_DOCUMENTS, settings.maxDocuments());
        putIfSet(document, MAX_TOTAL_BYTES, settings.maxTotalBytes());
        putIfSet(document, RETENTION_DAYS, settings.retentionDays());
        document.put(ALLOW_EXTERNAL_SHARE, settings.allowExternalShare());
        putIfSet(document, MAX_CONCURRENT_JOBS, settings.maxConcurrentJobs());
        collection.replaceOne(Filters.eq(ID, ownerKey), document, new ReplaceOptions().upsert(true));
    }

    private static Integer intOrNull(Document document, String key) {
        Number value = document.get(key, Number.class);
        return value == null ? null : value.intValue();
    }

    private static void putIfSet(Document document, String key, Object value) {
        if (value != null) {
            document.put(key, value);
        }
    }
}
