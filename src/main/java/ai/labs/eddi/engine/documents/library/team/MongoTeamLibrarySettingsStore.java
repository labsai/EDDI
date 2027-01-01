/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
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
    private static final String CHECKED_AT = "checkedAt";
    private static final String ORPHANED_SINCE = "orphanedSince";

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
        // Field by field, not the whole document: the register's fields stay.
        collection.updateOne(Filters.eq(ID, ownerKey), Updates.combine(setOrUnset(SPACE_ID, settings.spaceId()),
                setOrUnset(MAX_DOCUMENTS, settings.maxDocuments()), setOrUnset(MAX_TOTAL_BYTES, settings.maxTotalBytes()),
                setOrUnset(RETENTION_DAYS, settings.retentionDays()), Updates.set(ALLOW_EXTERNAL_SHARE, settings.allowExternalShare()),
                setOrUnset(MAX_CONCURRENT_JOBS, settings.maxConcurrentJobs())), new UpdateOptions().upsert(true));
    }

    @Override
    public void note(String ownerKey, String spaceId) {
        collection.updateOne(Filters.eq(ID, ownerKey), Updates.set(SPACE_ID, spaceId), new UpdateOptions().upsert(true));
    }

    @Override
    public boolean restartOrphaned(String ownerKey, Instant since) {
        return collection.updateOne(Filters.and(Filters.eq(ID, ownerKey), Filters.ne(ORPHANED_SINCE, null)),
                Updates.set(ORPHANED_SINCE, Date.from(since))).getMatchedCount() > 0;
    }

    @Override
    public Optional<TeamLibraryRecord> record(String ownerKey) {
        return Optional.ofNullable(collection.find(Filters.eq(ID, ownerKey)).first()).map(MongoTeamLibrarySettingsStore::toRecord);
    }

    @Override
    public List<TeamLibraryRecord> leastRecentlyChecked(int limit) {
        // A missing field sorts before every date.
        return collection.find().sort(Sorts.ascending(CHECKED_AT, ID)).limit(Math.max(1, limit)).map(MongoTeamLibrarySettingsStore::toRecord)
                .into(new ArrayList<>());
    }

    @Override
    public void checked(String ownerKey, Instant when) {
        collection.updateOne(Filters.eq(ID, ownerKey), Updates.set(CHECKED_AT, Date.from(when)));
    }

    @Override
    public boolean markOrphaned(String ownerKey, Instant since) {
        return collection.updateOne(Filters.and(Filters.eq(ID, ownerKey), Filters.eq(ORPHANED_SINCE, null)),
                Updates.set(ORPHANED_SINCE, Date.from(since))).getModifiedCount() > 0;
    }

    @Override
    public boolean clearOrphaned(String ownerKey) {
        return collection.updateOne(Filters.and(Filters.eq(ID, ownerKey), Filters.ne(ORPHANED_SINCE, null)), Updates.unset(ORPHANED_SINCE))
                .getModifiedCount() > 0;
    }

    private static TeamLibraryRecord toRecord(Document document) {
        Date orphanedSince = document.getDate(ORPHANED_SINCE);
        return new TeamLibraryRecord(document.getString(ID), document.getString(SPACE_ID), orphanedSince == null ? null : orphanedSince.toInstant());
    }

    private static Integer intOrNull(Document document, String key) {
        Number value = document.get(key, Number.class);
        return value == null ? null : value.intValue();
    }

    private static Bson setOrUnset(String key, Object value) {
        return value != null ? Updates.set(key, value) : Updates.unset(key);
    }
}
