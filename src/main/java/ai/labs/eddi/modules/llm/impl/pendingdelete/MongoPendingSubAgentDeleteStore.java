/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import com.mongodb.MongoException;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReturnDocument;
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
import java.util.List;
import java.util.regex.Pattern;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.lte;
import static com.mongodb.client.model.Filters.size;

/**
 * MongoDB implementation of {@link IPendingSubAgentDeleteStore}: one document
 * per agent, the agent id as {@code _id}.
 * <p>
 * {@link #record} OR-s the leftover flags with {@code $max} (in BSON order
 * {@code false < true}), so a second partial delete never clears what the first
 * left; {@link #recordIntent} sets {@code unconfirmed} and adds to
 * {@code restoreRecords} with {@code $addToSet} (or sets them, superseding).
 * Each conditional write is one statement whose filter carries the condition
 * (the claim, the intent). {@link #claimDue} is one {@code findOneAndUpdate}
 * per marker: the server matches "due and not exhausted" and moves the due time
 * out under the document's lock, so two nodes never claim the same marker.
 */
@ApplicationScoped
@DefaultBean
public class MongoPendingSubAgentDeleteStore implements IPendingSubAgentDeleteStore {

    static final String COLLECTION = "subagentpendingdeletes";

    private static final String FIELD_HISTORY = "historyLeft";
    private static final String FIELD_RECORDS = "recordsLeft";
    private static final String FIELD_ATTEMPTS = "attempts";
    private static final String FIELD_NEXT = "nextAttemptAt";
    private static final String FIELD_EXHAUSTED = "exhausted";
    private static final String FIELD_CLAIM = "claimId";
    private static final String FIELD_RECORDED = "recordedAt";
    private static final String FIELD_UNCONFIRMED = "unconfirmed";
    private static final String FIELD_RESTORE = "restoreRecords";
    private static final String FIELD_INTENT = "intentId";

    private final MongoCollection<Document> markers;

    @Inject
    public MongoPendingSubAgentDeleteStore(MongoDatabase database) {
        this.markers = database.getCollection(COLLECTION);
        this.markers.createIndex(Indexes.ascending(FIELD_EXHAUSTED, FIELD_NEXT),
                new IndexOptions().name("idx_subagent_pending_due").background(true));
    }

    @Override
    public void record(String agentId, boolean historyLeft, boolean recordsLeft, Instant firstAttemptAt) {
        try {
            markers.updateOne(eq("_id", agentId),
                    Updates.combine(Updates.max(FIELD_HISTORY, historyLeft), Updates.max(FIELD_RECORDS, recordsLeft), Updates.set(FIELD_ATTEMPTS, 0),
                            Updates.set(FIELD_NEXT, firstAttemptAt.toEpochMilli()), Updates.set(FIELD_EXHAUSTED, false),
                            Updates.set(FIELD_CLAIM, null), Updates.set(FIELD_UNCONFIRMED, false), Updates.set(FIELD_RESTORE, List.of()),
                            Updates.set(FIELD_INTENT, null), Updates.setOnInsert(FIELD_RECORDED, Instant.now().toEpochMilli())),
                    new UpdateOptions().upsert(true));
        } catch (MongoException e) {
            throw new StoreException("Could not record a pending sub-agent delete", e);
        }
    }

    @Override
    public void recordIntent(String agentId, String intentId, List<String> restoreRecords, boolean supersede, Instant firstAttemptAt) {
        List<String> restore = restoreRecords == null ? List.of() : restoreRecords;
        try {
            markers.updateOne(eq("_id", agentId),
                    Updates.combine(Updates.set(FIELD_HISTORY, true), Updates.set(FIELD_RECORDS, true), Updates.set(FIELD_ATTEMPTS, 0),
                            Updates.set(FIELD_NEXT, firstAttemptAt.toEpochMilli()), Updates.set(FIELD_EXHAUSTED, false),
                            Updates.set(FIELD_CLAIM, null), Updates.set(FIELD_UNCONFIRMED, true), Updates.set(FIELD_INTENT, intentId),
                            supersede ? Updates.set(FIELD_RESTORE, restore) : Updates.addEachToSet(FIELD_RESTORE, restore),
                            Updates.setOnInsert(FIELD_RECORDED, Instant.now().toEpochMilli())),
                    new UpdateOptions().upsert(true));
        } catch (MongoException e) {
            throw new StoreException("Could not record a pending sub-agent delete", e);
        }
    }

    @Override
    public boolean clearIntent(String agentId, String intentId) {
        try {
            return markers.deleteOne(and(eq("_id", agentId), eq(FIELD_INTENT, intentId))).getDeletedCount() > 0;
        } catch (MongoException e) {
            throw new StoreException("Could not clear a pending sub-agent delete", e);
        }
    }

    @Override
    public void withdrawIntent(String agentId, String intentId) {
        try {
            markers.updateOne(eq("_id", agentId),
                    Updates.pullByFilter(new Document(FIELD_RESTORE, new Document("$regex", ":" + Pattern.quote(intentId) + "$"))));
            if (markers.deleteOne(and(eq("_id", agentId), eq(FIELD_INTENT, intentId), size(FIELD_RESTORE, 0))).getDeletedCount() == 0) {
                markers.updateOne(and(eq("_id", agentId), eq(FIELD_INTENT, intentId)), Updates.set(FIELD_INTENT, null));
            }
        } catch (MongoException e) {
            throw new StoreException("Could not withdraw a pending sub-agent delete", e);
        }
    }

    @Override
    public void clearRestoreRecords(String agentId) {
        try {
            markers.updateOne(eq("_id", agentId), Updates.set(FIELD_RESTORE, List.of()));
        } catch (MongoException e) {
            throw new StoreException("Could not update a pending sub-agent delete", e);
        }
    }

    @Override
    public boolean removeRestoreRecord(String agentId, String claimId, String restoreRecord) {
        try {
            return markers.updateOne(and(eq("_id", agentId), eq(FIELD_CLAIM, claimId)), Updates.pull(FIELD_RESTORE, restoreRecord))
                    .getMatchedCount() > 0;
        } catch (MongoException e) {
            throw new StoreException("Could not update a pending sub-agent delete", e);
        }
    }

    @Override
    public List<PendingSubAgentDelete> claimDue(Instant now, Instant claimUntil, String claimId, int max) {
        List<PendingSubAgentDelete> claimed = new ArrayList<>();
        try {
            for (int i = 0; i < max; i++) {
                Document marker = markers.findOneAndUpdate(and(eq(FIELD_EXHAUSTED, false), lte(FIELD_NEXT, now.toEpochMilli())),
                        Updates.combine(Updates.set(FIELD_NEXT, claimUntil.toEpochMilli()), Updates.set(FIELD_CLAIM, claimId)),
                        new FindOneAndUpdateOptions().sort(Sorts.ascending(FIELD_NEXT)).returnDocument(ReturnDocument.AFTER));
                if (marker == null) {
                    break;
                }
                claimed.add(toMarker(marker));
            }
            return claimed;
        } catch (MongoException e) {
            if (!claimed.isEmpty()) {
                // What was claimed is worked on; the rest waits for the next sweep.
                return claimed;
            }
            throw new StoreException("Could not claim pending sub-agent deletes", e);
        }
    }

    @Override
    public boolean complete(String agentId, String claimId) {
        try {
            return markers.deleteOne(and(eq("_id", agentId), eq(FIELD_CLAIM, claimId))).getDeletedCount() > 0;
        } catch (MongoException e) {
            throw new StoreException("Could not clear a pending sub-agent delete", e);
        }
    }

    @Override
    public boolean reschedule(String agentId, String claimId, boolean historyLeft, boolean recordsLeft, int attempts, Instant nextAttemptAt,
                              boolean exhausted, boolean unconfirmed) {
        try {
            List<Bson> updates = new ArrayList<>(List.of(Updates.set(FIELD_HISTORY, historyLeft), Updates.set(FIELD_RECORDS, recordsLeft),
                    Updates.set(FIELD_ATTEMPTS, attempts), Updates.set(FIELD_NEXT, nextAttemptAt.toEpochMilli()),
                    Updates.set(FIELD_EXHAUSTED, exhausted),
                    Updates.set(FIELD_CLAIM, null)));
            if (!unconfirmed) {
                updates.add(Updates.set(FIELD_UNCONFIRMED, false));
                updates.add(Updates.set(FIELD_RESTORE, List.of()));
                updates.add(Updates.set(FIELD_INTENT, null));
            }
            return markers.updateOne(and(eq("_id", agentId), eq(FIELD_CLAIM, claimId)), Updates.combine(updates)).getModifiedCount() > 0;
        } catch (MongoException e) {
            throw new StoreException("Could not reschedule a pending sub-agent delete", e);
        }
    }

    @Override
    public PendingSubAgentDelete find(String agentId) {
        try {
            // From the primary: the sweep re-reads its claim and restore records here
            // under the agent's guard, and a lagging secondary could still show what a
            // teardown superseded.
            Document marker = markers.withReadPreference(ReadPreference.primary()).find(eq("_id", agentId)).first();
            return marker == null ? null : toMarker(marker);
        } catch (MongoException e) {
            throw new StoreException("Could not read a pending sub-agent delete", e);
        }
    }

    private static PendingSubAgentDelete toMarker(Document marker) {
        Number next = marker.get(FIELD_NEXT, Number.class);
        return new PendingSubAgentDelete(marker.getString("_id"), Boolean.TRUE.equals(marker.getBoolean(FIELD_HISTORY)),
                Boolean.TRUE.equals(marker.getBoolean(FIELD_RECORDS)), marker.getInteger(FIELD_ATTEMPTS, 0), next == null ? 0L : next.longValue(),
                Boolean.TRUE.equals(marker.getBoolean(FIELD_EXHAUSTED)), marker.getString(FIELD_CLAIM),
                Boolean.TRUE.equals(marker.getBoolean(FIELD_UNCONFIRMED)), marker.getList(FIELD_RESTORE, String.class, List.of()),
                marker.getString(FIELD_INTENT));
    }
}
