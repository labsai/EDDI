/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.schedule.mongo;

import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.runtime.internal.TeamCadenceService;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.ScheduleOwnerScope;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.schedule.model.ScheduleTiming;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.result.UpdateResult;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/**
 * MongoDB implementation of {@link IScheduleStore}.
 * <p>
 * Uses {@code findOneAndUpdate} for atomic CAS (compare-and-swap) claiming, so
 * exactly one instance owns a schedule per claim. That is <em>not</em>
 * exactly-once delivery — see {@link IScheduleStore} and
 * {@code SchedulePollerService}: an expired lease may be stolen while the
 * original, wedged fire can still commit, so fire targets must be idempotent.
 * This Javadoc used to claim exactly-once, which is precisely the assumption
 * that stops someone writing that idempotency.
 * <p>
 * {@code DataStoreProducers} picks this store or the PostgreSQL one by
 * {@code eddi.datastore.type}.
 * <p>
 * All {@link Instant} values are stored as epoch-millisecond {@code Long} for
 * consistent BSON comparison in filter queries.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@DefaultBean
public class MongoScheduleStore implements IScheduleStore {

    private static final Logger LOGGER = Logger.getLogger(MongoScheduleStore.class);

    private static final String COLLECTION_SCHEDULES = "eddi_schedules";
    private static final String COLLECTION_FIRE_LOGS = "eddi_schedule_fire_logs";

    private static final String ID = "_id";
    private static final String NAME = "name";
    private static final String ENABLED = "enabled";
    private static final String NEXT_FIRE = "nextFire";
    private static final String FIRE_STATUS = "fireStatus";
    private static final String CLAIMED_BY = "claimedBy";
    private static final String CLAIMED_AT = "claimedAt";
    private static final String FIRE_ID = "fireId";
    private static final String FAIL_COUNT = "failCount";
    private static final String NEXT_RETRY_AT = "nextRetryAt";
    private static final String LAST_FIRED = "lastFired";
    private static final String UPDATED_AT = "updatedAt";
    private static final String AGENT_ID = "agentId";
    private static final String TENANT_ID = "tenantId";
    private static final String USER_ID = "userId";
    private static final String CREATED_BY = "createdBy";
    private static final String SCHEDULE_ID = "scheduleId";
    private static final String STARTED_AT = "startedAt";
    private static final String STATUS = "status";
    private static final String METADATA = "metadata";
    private static final String PERSISTENT_CONVERSATION_ID = "persistentConversationId";
    private static final String DISABLED_REASON = "disabledReason";
    private static final String OCCURRENCE_RUN_ID = "occurrenceRunId";
    private static final String OCCURRENCE_CONVERSATION_ID = "occurrenceConversationId";

    private final MongoCollection<Document> scheduleCollection;
    /**
     * The same collection, read from the PRIMARY, for the two reads the erasure
     * guarantee rests on: {@link #logFire}'s post-insert existence probe and
     * {@link #deleteFireLogsOfSchedulesMatching}'s id resolution.
     * <p>
     * Everything else reads through the client default (the primary,
     * {@code PersistenceModule}); were it ever moved to a secondary, a stale
     * schedule list merely delays a fire, which the CAS claim already tolerates.
     * These two cannot tolerate it. Both reason about a delete that has just
     * committed on the primary, so a lagging secondary answers with the world as it
     * was BEFORE the erasure: the probe sees a schedule that is gone and keeps an
     * orphaned fire log carrying the erased user's conversationId, and the id
     * resolution omits a schedule the primary's {@code deleteMany} then removes,
     * leaving that schedule's logs out of both cascade passes. Reading the primary
     * is what makes the ordering argument on {@link #logFire} true; without it that
     * argument holds only on a standalone {@code mongod}, which is why nothing ever
     * failed.
     */
    private final MongoCollection<Document> schedulePrimaryReadCollection;
    private final MongoCollection<Document> fireLogCollection;
    private final IDocumentBuilder documentBuilder;
    private final IJsonSerialization jsonSerialization;

    /**
     * Max schedules claimed per poll cycle. Raise for deployments that must drain
     * large bursts of one-shot HITL timeouts quickly (they are dispatched
     * concurrently by the poller); the CAS claim still keeps a schedule owned by
     * one instance at a time.
     */
    private final int pollBatchSize;

    @Inject
    public MongoScheduleStore(MongoDatabase database, IJsonSerialization jsonSerialization, IDocumentBuilder documentBuilder,
            @ConfigProperty(name = "eddi.schedule.poll-batch-size", defaultValue = "100") int pollBatchSize) {
        this.jsonSerialization = jsonSerialization;
        this.documentBuilder = documentBuilder;
        this.pollBatchSize = pollBatchSize > 0 ? pollBatchSize : 100;
        this.scheduleCollection = database.getCollection(COLLECTION_SCHEDULES);
        this.schedulePrimaryReadCollection = this.scheduleCollection.withReadPreference(ReadPreference.primary());
        this.fireLogCollection = database.getCollection(COLLECTION_FIRE_LOGS);

        // Indexes for efficient polling
        scheduleCollection.createIndex(
                Indexes.compoundIndex(Indexes.ascending(ENABLED), Indexes.ascending(NEXT_FIRE), Indexes.ascending(FIRE_STATUS)),
                new IndexOptions().name("idx_schedules_due"));
        // The due query asks for three fireStatus values (never DEAD_LETTERED). With
        // fireStatus ahead of nextFire each of them is its own index range, so the
        // dead-lettered rows — which keep their old nextFire and sort first in the
        // index above — are never walked.
        scheduleCollection.createIndex(
                Indexes.compoundIndex(Indexes.ascending(ENABLED), Indexes.ascending(FIRE_STATUS), Indexes.ascending(NEXT_FIRE)),
                new IndexOptions().name("idx_schedules_due_by_status"));
        scheduleCollection.createIndex(Indexes.ascending(AGENT_ID), new IndexOptions().name("idx_schedules_agentId"));
        scheduleCollection.createIndex(Indexes.ascending(TENANT_ID), new IndexOptions().name("idx_schedules_tenantId"));
        // HITL timeout schedules are deleted/re-armed by name on every pause,
        // resume, cancel, and crash-recovery pass — without this index each of
        // those is a collection scan.
        scheduleCollection.createIndex(Indexes.ascending(NAME), new IndexOptions().name("idx_schedules_name"));
        // Backs the GDPR erasure bulk delete (deleteSchedulesByUserId).
        scheduleCollection.createIndex(Indexes.ascending(USER_ID), new IndexOptions().name("idx_schedules_userId"));

        // Fire log indexes
        fireLogCollection.createIndex(Indexes.compoundIndex(Indexes.ascending(SCHEDULE_ID), Indexes.descending(STARTED_AT)),
                new IndexOptions().name("idx_fire_logs_schedule"));
        // Fix #14: index on status for readFailedFireLogs()
        fireLogCollection.createIndex(Indexes.compoundIndex(Indexes.ascending(STATUS), Indexes.descending(STARTED_AT)),
                new IndexOptions().name("idx_fire_logs_status"));
        // Standalone startedAt index for the retention sweep (deleteFireLogsOlderThan).
        // Neither compound index above can serve a range on startedAt alone — MongoDB
        // cannot skip a compound index's leading field — so without this the hourly
        // prune is a full scan of exactly the collection it exists to keep bounded.
        fireLogCollection.createIndex(Indexes.ascending(STARTED_AT), new IndexOptions().name("idx_fire_logs_startedAt"));
    }

    // ========================= CRUD =========================

    @Override
    public String createSchedule(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException {
        try {
            String id = UUID.randomUUID().toString();
            schedule.setId(id);
            insert(schedule, id);
            return id;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to create schedule", e);
        }
    }

    @Override
    public boolean createScheduleIfAbsent(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException {
        String id = schedule.getId();
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("createScheduleIfAbsent needs a schedule id");
        }
        try {
            insert(schedule, id);
            return true;
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return false;
            }
            throw new IResourceStore.ResourceStoreException("Failed to create schedule " + id, e);
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to create schedule " + id, e);
        }
    }

    private void insert(ScheduleConfiguration schedule, String id) throws IResourceStore.ResourceStoreException {
        Instant now = Instant.now();
        schedule.setCreatedAt(now);
        schedule.setUpdatedAt(now);

        Document doc = toDocument(schedule);
        doc.put(ID, id);
        doc.remove("id"); // use _id instead
        // cronDescription is computed for the API response, not state. The `transient`
        // marker does not stop Jackson (PROPAGATE_TRANSIENT_MARKER is off), so a PUT
        // that echoed a GET body used to persist a stale description here.
        doc.remove("cronDescription");
        doc.remove("warnings");
        // Store every Instant field as an epoch-millis Long read straight from
        // the getters — never trusting whatever numeric format the shared mapper
        // produced (see writeScheduleInstants).
        writeScheduleInstants(doc, schedule);
        scheduleCollection.insertOne(doc);
        LOGGER.infof("Created schedule '%s' (id=%s, type=%s) for Agent %s", sanitize(schedule.getName()), sanitize(id), schedule.getTriggerType(),
                sanitize(schedule.getAgentId()));
    }

    @Override
    public ScheduleConfiguration readSchedule(String scheduleId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        // The primary: a fire resolves its run from this read and /enable and
        // /dismiss re-arm from it, and a lagging secondary's row as it stood before
        // a claim or an edit is a timing that is no longer stored.
        return readSchedule(schedulePrimaryReadCollection, scheduleId);
    }

    /**
     * Through {@link #schedulePrimaryReadCollection}: named explicitly whatever the
     * client default: a lagging secondary would answer "missing" for a row the
     * primary already holds.
     */
    @Override
    public ScheduleConfiguration readScheduleFromPrimary(String scheduleId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        return readSchedule(schedulePrimaryReadCollection, scheduleId);
    }

    private ScheduleConfiguration readSchedule(MongoCollection<Document> collection, String scheduleId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        try {
            Document doc = collection.find(eq(ID, scheduleId)).first();
            if (doc == null) {
                throw new IResourceStore.ResourceNotFoundException("Schedule with id=" + scheduleId + " not found");
            }
            return fromDocument(doc);
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to read schedule " + scheduleId, e);
        }
    }

    /**
     * Update the editable fields of a schedule.
     * <p>
     * Deliberately a {@code $set} of an explicit field list rather than a
     * {@code replaceOne} of the serialized object, mirroring
     * {@link ai.labs.eddi.datastore.postgres.PostgresScheduleStore}'s UPDATE column
     * list. A whole-document replace wrote whatever the caller's object happened to
     * hold into EVERY field — so a normal PUT that omitted the read-only fields
     * (the shape the Manager, curl and MCP all send) nulled {@code createdAt},
     * {@code createdBy} and {@code lastFired}, and wiped the claim record
     * ({@code claimedBy}/{@code claimedAt}/{@code fireId}) of a fire that was still
     * running. Postgres never had that behaviour, so the two supported backends
     * disagreed about what an update means.
     * <p>
     * Provenance ({@code createdAt}, {@code createdBy}), fire history
     * ({@code lastFired}), the claim/retry lifecycle and
     * {@code persistentConversationId} are therefore NOT written here — they are
     * owned by {@link #createSchedule}, the claim/completion methods and
     * {@link #setPersistentConversationId}.
     * <p>
     * That includes {@code fireStatus} and {@code failCount}. They used to be
     * written from the caller's object, which made an ordinary PUT a
     * read-modify-write over live lifecycle state: read PENDING, poller claims,
     * UPDATE lands and writes PENDING back over the fresh CLAIMED — the running
     * fire is un-claimed and the next poll fires it again into the same persistent
     * conversation. Carrying the values over in the REST layer only narrowed that
     * to a millisecond window and left any non-REST caller un-claiming
     * unconditionally, so the columns are simply not part of a configuration
     * update. {@code nextFire} stays, because an edited cron legitimately re-arms.
     * <p>
     * {@code enabled} is out for the same reason. It is a runtime switch owned by
     * {@link #setScheduleEnabled} (and by {@code markCompleted}, which disables a
     * finished one-shot), not configuration. Writing it from the caller's object
     * let an editor that had read the schedule before another operator's
     * {@code /disable} re-enable it by saving — and because the field defaults to
     * {@code true} on the model, a body that merely omitted it did the same.
     * Leaving it out of the {@code $set} keeps the stored value in the same atomic
     * write, with no read-then-write window.
     */
    @Override
    public void updateSchedule(String scheduleId, ScheduleConfiguration schedule)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        try {
            Instant now = Instant.now();
            schedule.setUpdatedAt(now);

            // ONE single-document update, so the configuration and the due time commit
            // together, as PostgreSQL's single UPDATE does. A pipeline update, because
            // nextFire depends on the row's status at the moment of the write: an
            // edited cron or interval re-arms the schedule, but a row on an unresolved
            // run (FireStatus.holdsUnresolvedRun) keeps the due time that names that
            // run. Moving it gave the run's retries, a takeover of its claim and the
            // reset check another run id and another idempotency key, so the input
            // could run a second time. (Two writes - the configuration, then nextFire
            // conditionally - let the poller claim the row in between and fire the new
            // message at the old time, let two concurrent PUTs each leave half of
            // their edit, and left a partial save behind a failed second write.)

            // The origin taint is sticky (email plan v3 §5.3), and the decision is the
            // write's own: a caller's copy read before a tainted write landed must not
            // write the taint away. A clean write is conditional on the stored row
            // being clean; when it matches nothing, the row is missing or tainted, and
            // the write is made again with the taint kept.
            Map<String, Object> written = schedule.getMetadata();
            String incoming = TurnOrigin.fromMetadata(written);
            if (!TurnOrigin.isEmail(incoming)) {
                if (incoming == null) {
                    UpdateResult clean = scheduleCollection.updateOne(and(eq(ID, scheduleId), not(storedTurnOriginIsTainted())),
                            editPipeline(schedule, now));
                    if (clean.getMatchedCount() > 0) {
                        return;
                    }
                    // Tainted (or missing): which taint is kept depends on the stored one.
                    schedule.setMetadata(TurnOrigin.stampMetadata(written, TurnOrigin.EMAIL));
                    UpdateResult mail = scheduleCollection.updateOne(and(eq(ID, scheduleId), storedTurnOriginIsEmail()),
                            editPipeline(schedule, now));
                    if (mail.getMatchedCount() > 0) {
                        return;
                    }
                }
                schedule.setMetadata(TurnOrigin.stampMetadata(written, TurnOrigin.FEED));
                UpdateResult feed = scheduleCollection.updateOne(and(eq(ID, scheduleId), not(storedTurnOriginIsEmail())),
                        editPipeline(schedule, now));
                if (feed.getMatchedCount() > 0) {
                    return;
                }
                schedule.setMetadata(TurnOrigin.stampMetadata(written, TurnOrigin.EMAIL));
            }
            UpdateResult result = scheduleCollection.updateOne(eq(ID, scheduleId), editPipeline(schedule, now));
            if (result.getMatchedCount() == 0) {
                throw new IResourceStore.ResourceNotFoundException("Schedule with id=" + scheduleId + " not found");
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to update schedule " + scheduleId, e);
        }
    }

    /**
     * The stored {@code metadata.turnOrigin} names {@link TurnOrigin#EMAIL} as
     * {@link TurnOrigin#normalise} reads it: case-insensitive, with what
     * {@link String#trim} strips around it.
     */
    private static Bson storedTurnOriginIsEmail() {
        return regex(METADATA + "." + TurnOrigin.CONTEXT_KEY, originPattern(TurnOrigin.EMAIL), "i");
    }

    /** As {@link #storedTurnOriginIsEmail()}, for any known taint. */
    private static Bson storedTurnOriginIsTainted() {
        return regex(METADATA + "." + TurnOrigin.CONTEXT_KEY, originPattern("(" + TurnOrigin.EMAIL + "|" + TurnOrigin.FEED + ")"), "i");
    }

    private static String originPattern(String origin) {
        return "^[\\x00-\\x20]*" + origin + "[\\x00-\\x20]*$";
    }

    /**
     * The value an update pipeline writes into {@code metadata.turnOrigin}: the
     * given taint, except that a stored {@link TurnOrigin#EMAIL} is never lowered.
     */
    private static Object raisedOrigin(String origin) {
        var literal = new Document("$literal", origin);
        if (TurnOrigin.isEmail(origin)) {
            return literal;
        }
        var stored = new Document("$convert", new Document("input", "$" + METADATA + "." + TurnOrigin.CONTEXT_KEY).append("to", "string")
                .append("onError", "").append("onNull", ""));
        var storedIsEmail = new Document("$regexMatch",
                new Document("input", stored).append("regex", originPattern(TurnOrigin.EMAIL)).append("options", "i"));
        return new Document("$cond", Arrays.asList(storedIsEmail, TurnOrigin.EMAIL, literal));
    }

    /**
     * The edit as one pipeline {@code $set}. Every value goes through
     * {@code $literal}: inside a pipeline a string that starts with '$' is a field
     * path, and an object or array is evaluated as an expression - a stored
     * metadata map would be merged into the old one instead of replacing it.
     */
    private static List<Bson> editPipeline(ScheduleConfiguration schedule, Instant now) {
        Document fields = new Document();
        fields.append(NAME, literal(schedule.getName()));
        fields.append(AGENT_ID, literal(schedule.getAgentId()));
        fields.append("agentVersion", literal(schedule.getAgentVersion()));
        fields.append("environment", literal(schedule.getEnvironment()));
        fields.append(TENANT_ID, literal(schedule.getTenantId()));
        fields.append(USER_ID, literal(schedule.getUserId()));
        fields.append("triggerType", literal(schedule.getTriggerType() != null ? schedule.getTriggerType().name() : null));
        fields.append("cronExpression", literal(schedule.getCronExpression()));
        fields.append("heartbeatIntervalSeconds", literal(schedule.getHeartbeatIntervalSeconds()));
        fields.append("oneTimeAt", literal(schedule.getOneTimeAt()));
        fields.append("timeZone", literal(schedule.getTimeZone()));
        fields.append("message", literal(schedule.getMessage()));
        fields.append("conversationStrategy", literal(schedule.getConversationStrategy()));
        fields.append("maxCostPerFire", literal(schedule.getMaxCostPerFire()));
        fields.append("allowSelfScheduling", literal(schedule.isAllowSelfScheduling()));
        // A stored email approval gate is sticky like the taint it travels with: the
        // decision is the write's own, so a caller's copy read before the gate was
        // armed cannot write it away.
        String storedGate = "$" + METADATA + "." + EmailApprovalGate.SCHEDULE_METADATA_KEY;
        Document edited = literal(schedule.getMetadata());
        fields.append(METADATA, new Document("$cond", List.of(
                new Document("$ne", Arrays.asList(new Document("$ifNull", Arrays.asList(storedGate, null)), null)),
                new Document("$mergeObjects", Arrays.asList(new Document("$ifNull", Arrays.asList(edited, new Document())),
                        new Document(EmailApprovalGate.SCHEDULE_METADATA_KEY, storedGate))),
                edited)));
        fields.append(UPDATED_AT, literal(epochMillis(now)));
        fields.append(NEXT_FIRE, new Document("$cond", List.of(
                new Document("$in", List.of(new Document("$ifNull", Arrays.asList("$" + FIRE_STATUS, null)), UNRESOLVED_RUN_STATUSES)),
                new Document("$ifNull", Arrays.asList("$" + NEXT_FIRE, null)),
                literal(schedule.getNextFire() == null ? null : epochMillis(schedule.getNextFire())))));
        return List.of(new Document("$set", fields));
    }

    /**
     * Single-field {@code $set} of the persistent conversation id — see
     * {@link IScheduleStore#setPersistentConversationId} for why the fire path must
     * not go through {@link #updateSchedule}.
     */
    @Override
    public void setPersistentConversationId(String scheduleId, String conversationId) throws IResourceStore.ResourceStoreException {
        try {
            long nowMs = epochMillis(Instant.now());
            scheduleCollection.updateOne(eq(ID, scheduleId),
                    combine(set(PERSISTENT_CONVERSATION_ID, conversationId), set(UPDATED_AT, nowMs)));
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to set persistent conversation id for " + scheduleId, e);
        }
    }

    /**
     * One update of {@code metadata.turnOrigin} alone — see
     * {@link IScheduleStore#setTurnOrigin}. An aggregation-pipeline update, so a
     * schedule stored with {@code metadata: null} gets a metadata document instead
     * of failing the dotted {@code $set}.
     */
    @Override
    public void setTurnOrigin(String scheduleId, String origin)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        if (origin == null) {
            return;
        }
        UpdateResult result;
        try {
            var merged = new Document("$mergeObjects",
                    Arrays.asList("$" + METADATA, new Document(TurnOrigin.CONTEXT_KEY, raisedOrigin(origin))));
            result = scheduleCollection.updateOne(eq(ID, scheduleId),
                    List.of(new Document("$set", new Document(METADATA, merged).append(UPDATED_AT, epochMillis(Instant.now())))));
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to set the origin of schedule " + scheduleId, e);
        }
        if (result.getMatchedCount() == 0) {
            throw new IResourceStore.ResourceNotFoundException("Schedule with id=" + scheduleId + " not found");
        }
    }

    /**
     * Single-field {@code $set} fenced to the attempt's claim — see
     * {@link IScheduleStore#recordPersistentConversation}.
     */
    @Override
    public boolean recordPersistentConversation(String scheduleId, String conversationId, String expectedFireId)
            throws IResourceStore.ResourceStoreException {
        try {
            UpdateResult result = scheduleCollection.updateOne(claimedBy(scheduleId, expectedFireId),
                    combine(set(PERSISTENT_CONVERSATION_ID, conversationId), set(UPDATED_AT, epochMillis(Instant.now()))));
            return result.getMatchedCount() == 1;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to record the persistent conversation of " + scheduleId, e);
        }
    }

    /**
     * Conditional single-field clear — see
     * {@link IScheduleStore#clearPersistentConversation}.
     */
    @Override
    public boolean clearPersistentConversation(String scheduleId, String expectedConversationId, FireStatus expectedFireStatus,
                                               String expectedFireId)
            throws IResourceStore.ResourceStoreException {
        try {
            // eq(field, null) also matches a row without the field.
            UpdateResult result = scheduleCollection.updateOne(
                    and(eq(ID, scheduleId), eq(PERSISTENT_CONVERSATION_ID, expectedConversationId),
                            eq(FIRE_STATUS, expectedFireStatus == null ? null : expectedFireStatus.name()), eq(FIRE_ID, expectedFireId)),
                    combine(set(PERSISTENT_CONVERSATION_ID, null), set(UPDATED_AT, epochMillis(Instant.now()))));
            return result.getMatchedCount() == 1;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to clear the persistent conversation of " + scheduleId, e);
        }
    }

    /**
     * Two-field {@code $set}, conditional in the filter — see
     * {@link IScheduleStore#recordOccurrenceConversation}. {@code ne} also matches
     * a row that has no such field yet (written before it existed).
     */
    @Override
    public boolean recordOccurrenceConversation(String scheduleId, String runId, String conversationId, String replacedConversationId,
                                                String expectedFireId)
            throws IResourceStore.ResourceStoreException {
        try {
            UpdateResult result = scheduleCollection.updateOne(
                    and(claimedBy(scheduleId, expectedFireId),
                            or(ne(OCCURRENCE_RUN_ID, runId), eq(OCCURRENCE_CONVERSATION_ID, replacedConversationId))),
                    combine(set(OCCURRENCE_RUN_ID, runId), set(OCCURRENCE_CONVERSATION_ID, conversationId),
                            set(UPDATED_AT, epochMillis(Instant.now()))));
            return result.getMatchedCount() == 1;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to record the occurrence conversation of " + scheduleId, e);
        }
    }

    // Fix #3: Atomic field-level updates instead of replaceOne() for targeted
    // changes
    @Override
    public void setScheduleEnabled(String scheduleId, boolean enabled, Instant nextFire, String disabledReason)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        if (!writeEnabled(scheduleId, enabled, nextFire, disabledReason, null, null, false)) {
            throw new IResourceStore.ResourceNotFoundException("Schedule with id=" + scheduleId + " not found");
        }
    }

    @Override
    public boolean enableIfTimingUnchanged(String scheduleId, Instant nextFire, ScheduleTiming expectedTiming, String turnOrigin)
            throws IResourceStore.ResourceStoreException {
        return writeEnabled(scheduleId, true, nextFire, null, Objects.requireNonNull(expectedTiming), turnOrigin, true);
    }

    /**
     * One update of {@code fields}: a plain {@code $set}, or, when the write also
     * carries an origin taint, an aggregation-pipeline update that merges the taint
     * into {@code metadata} in the same write (a stored {@code metadata: null} gets
     * a document). The taint is only ever added, never cleared.
     */
    private UpdateResult updateFields(Bson filter, Map<String, Object> fields, String turnOrigin) {
        if (turnOrigin == null) {
            var updates = new ArrayList<Bson>();
            fields.forEach((name, value) -> updates.add(set(name, value)));
            return scheduleCollection.updateOne(filter, combine(updates));
        }
        Document stage = new Document();
        fields.forEach((name, value) -> stage.append(name, literal(value)));
        stage.append(METADATA, new Document("$mergeObjects",
                Arrays.asList("$" + METADATA, new Document(TurnOrigin.CONTEXT_KEY, raisedOrigin(turnOrigin)))));
        return scheduleCollection.updateOne(filter, List.of(new Document("$set", stage)));
    }

    /**
     * @param releaseClaim
     *            {@code true} for the operator's {@code /enable}: a CLAIMED row is
     *            reset too, in the same single write as the switch (see
     *            {@link IScheduleStore#enableIfTimingUnchanged}); {@code false} for
     *            the deploy hook, which leaves a running fire's claim alone
     */
    private boolean writeEnabled(String scheduleId, boolean enabled, Instant nextFire, String disabledReason, ScheduleTiming expectedTiming,
                                 String turnOrigin, boolean releaseClaim)
            throws IResourceStore.ResourceStoreException {
        try {
            Instant now = Instant.now();
            var updates = new LinkedHashMap<String, Object>();
            updates.put(ENABLED, enabled);
            updates.put(UPDATED_AT, epochMillis(now));
            updates.put(DISABLED_REASON, enabled ? null : disabledReason);

            Bson filter = expectedTiming == null ? eq(ID, scheduleId) : and(eq(ID, scheduleId), timingIs(expectedTiming));

            if (enabled) {
                // Clearing the failure state is what "enable" MEANS, and it must not
                // depend on whether a nextFire could be computed: a re-enabled schedule
                // that stays FAILED/DEAD_LETTERED with a non-zero failCount can never be
                // claimed again.
                //
                // The deploy hook's enable (releaseClaim false) resets in a separate,
                // conditional write, because a row a fire holds right now is left exactly
                // as that fire claimed it: putting a CLAIMED row back to PENDING makes it
                // claimable while the fire is still running, and the second fire's new
                // fireId then shuts the first one out of its own markCompleted. The
                // running fire settles the row when it ends; a claim whose holder died is
                // taken over by the poller once its lease is up. Written BEFORE the
                // switch: if the node stops between the two writes, the row is left
                // disabled (and reset, which a disabled row does not mind), never enabled
                // with a failure state nothing can claim.
                //
                // The operator's /enable (releaseClaim true) releases a claim, so it has
                // no row to leave out and resets in the switch itself: one write, which
                // the timing condition either applies whole or not at all (a 409 writes
                // nothing).
                var reset = new LinkedHashMap<String, Object>();
                reset.put(FIRE_STATUS, FireStatus.PENDING.name());
                reset.put(FAIL_COUNT, 0);
                reset.put(NEXT_RETRY_AT, null);
                // A fresh start: no earlier run's record may reach its retries (a running
                // fire, which still needs them, is not reset here at all).
                reset.put(OCCURRENCE_RUN_ID, null);
                reset.put(OCCURRENCE_CONVERSATION_ID, null);
                if (nextFire != null) {
                    reset.put(NEXT_FIRE, epochMillis(nextFire));
                }
                if (releaseClaim) {
                    updates.putAll(reset);
                } else {
                    updateFields(and(filter, ne(FIRE_STATUS, FireStatus.CLAIMED.name())), reset, null);
                }
            }

            UpdateResult result = updateFields(filter, updates, turnOrigin);
            return result != null && result.getMatchedCount() > 0;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to set enabled for " + scheduleId, e);
        }
    }

    @Override
    public boolean transitionDisabledSchedule(String scheduleId, String expectedReason, String newReason)
            throws IResourceStore.ResourceStoreException {
        try {
            // The precondition is in the filter, so the transition and the check are one
            // atomic write.
            UpdateResult result = scheduleCollection.updateOne(
                    and(eq(ID, scheduleId), eq(ENABLED, false), eq(DISABLED_REASON, expectedReason)),
                    combine(set(ENABLED, newReason == null), set(DISABLED_REASON, newReason), set(UPDATED_AT, epochMillis(Instant.now()))));
            return result.getModifiedCount() == 1;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to change the disabled reason of schedule " + scheduleId, e);
        }
    }

    @Override
    public boolean armIfUnarmed(String scheduleId, Instant nextFire) throws IResourceStore.ResourceStoreException {
        try {
            // The nextFire condition lives in the FILTER, not in a read-then-write:
            // every node's repair sweep touches this row at the same moment, and the
            // update is what decides which of them wins. eq(NEXT_FIRE, null) matches a
            // stored null and a missing field alike, which is what "never armed" looks
            // like across the rows this repair exists for. A row that already has a
            // fire time keeps it, fireStatus included — re-arming a CLAIMED row would
            // steal it from the node currently running it.
            UpdateResult result = scheduleCollection.updateOne(
                    and(eq(ID, scheduleId), eq(ENABLED, true), eq(NEXT_FIRE, null)),
                    combine(set(NEXT_FIRE, epochMillis(nextFire)), set(FIRE_STATUS, FireStatus.PENDING.name()),
                            set(UPDATED_AT, epochMillis(Instant.now()))));
            return result.getModifiedCount() == 1;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to arm schedule " + scheduleId, e);
        }
    }

    @Override
    public void deleteSchedule(String scheduleId) throws IResourceStore.ResourceStoreException {
        try {
            // Fire logs first: they are unreachable once the schedule is gone, and each
            // one carries a conversationId — leaving them behind orphans personal data
            // that no erasure path can find again.
            deleteFireLogsByScheduleId(scheduleId);
            scheduleCollection.deleteOne(eq(ID, scheduleId));
            // Second pass, for the same reason the bulk cascades run one — and this is
            // the more likely path to need it, being the one an operator uses to remove
            // a schedule that is firing right now. MongoDB cannot span the two
            // collections in one transaction, so a fire log written between the two
            // statements above would outlive its schedule carrying a conversationId
            // nothing can find again. See {@link #sweepFireLogsOf}.
            sweepFireLogsOf(List.of(scheduleId));
            LOGGER.infof("Deleted schedule id=%s", sanitize(scheduleId));
        } catch (IResourceStore.ResourceStoreException e) {
            throw e;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete schedule " + scheduleId, e);
        }
    }

    @Override
    public int deleteSchedulesByAgentId(String agentId) throws IResourceStore.ResourceStoreException {
        try {
            List<String> ids = deleteFireLogsOfSchedulesMatching(eq(AGENT_ID, agentId));
            var result = scheduleCollection.deleteMany(eq(AGENT_ID, agentId));
            sweepFireLogsOf(ids);
            int count = (int) result.getDeletedCount();
            if (count > 0) {
                LOGGER.infof("Cascade-deleted %d schedule(s) for Agent %s", count, sanitize(agentId));
            }
            return count;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete schedules for Agent " + agentId, e);
        }
    }

    /**
     * Indexed bulk override of the portable default: a left-behind schedule keeps
     * firing conversations under an erased user's id, so this runs on every GDPR
     * erasure and must not degrade to a full scan.
     */
    @Override
    public int deleteSchedulesByUserId(String userId) throws IResourceStore.ResourceStoreException {
        if (userId == null || userId.isBlank()) {
            return 0;
        }
        try {
            // The fire logs go with them: each carries a conversationId of the user
            // being erased, and once the schedule row is gone nothing can find them.
            List<String> ids = deleteFireLogsOfSchedulesMatching(eq(USER_ID, userId));
            var result = scheduleCollection.deleteMany(eq(USER_ID, userId));
            sweepFireLogsOf(ids);
            int count = (int) result.getDeletedCount();
            if (count > 0) {
                LOGGER.infof("Erased %d schedule(s) owned by user %s", count, sanitize(userId));
            }
            return count;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete schedules for user", e);
        }
    }

    @Override
    public int deleteSchedulesByName(String name) throws IResourceStore.ResourceStoreException {
        try {
            List<String> ids = deleteFireLogsOfSchedulesMatching(eq(NAME, name));
            var result = scheduleCollection.deleteMany(eq(NAME, name));
            sweepFireLogsOf(ids);
            int count = (int) result.getDeletedCount();
            if (count > 0) {
                LOGGER.infof("Deleted %d schedule(s) with name '%s'", count, sanitize(name));
            }
            return count;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete schedules by name: " + name, e);
        }
    }

    @Override
    public int deleteUsedUpOneShotsByName(String name) throws IResourceStore.ResourceStoreException {
        try {
            // Exactly what markCompleted leaves behind for a one-shot: disabled, PENDING,
            // no next fire, fired, unclaimed and with no disabledReason. A pending,
            // claimed (FIRE_STATUS CLAIMED), failed, dead-lettered, undeploy-disabled or
            // hand-disabled row (which keeps its nextFire) does not match.
            Bson usedUp = and(eq(NAME, name), eq(ENABLED, false), eq(FIRE_STATUS, FireStatus.PENDING.name()), eq(NEXT_FIRE, null),
                    ne(LAST_FIRED, null), eq(DISABLED_REASON, null), eq(CLAIMED_BY, null));
            List<String> ids = deleteFireLogsOfSchedulesMatching(usedUp);
            if (ids.isEmpty()) {
                return 0;
            }
            // Only the rows whose fire logs were just cascaded: a row that became used
            // up in between is left for the next prune rather than orphaning its logs.
            var result = scheduleCollection.deleteMany(and(usedUp, in(ID, ids)));
            sweepFireLogsOf(ids);
            int count = (int) result.getDeletedCount();
            if (count > 0) {
                LOGGER.infof("Pruned %d used-up one-shot schedule(s) with name '%s'", count, sanitize(name));
            }
            return count;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to prune used-up schedules by name: " + name, e);
        }
    }

    @Override
    public int countPendingSchedulesByName(String name) throws IResourceStore.ResourceStoreException {
        try {
            // From the primary: a cancel that cannot delete the rows reports a failed
            // withdrawal only when this count finds one that can still fire, and a lagging
            // replica that had not applied an enable a moment ago answered 0.
            return (int) schedulePrimaryReadCollection.countDocuments(and(eq(NAME, name),
                    or(eq(ENABLED, true), eq(DISABLED_REASON, ScheduleConfiguration.DISABLED_BY_UNDEPLOY))));
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to count pending schedules by name: " + name, e);
        }
    }

    @Override
    public int countEnabledSchedulesCreatedBy(String createdBy) throws IResourceStore.ResourceStoreException {
        try {
            Bson creator = createdBy != null ? eq(CREATED_BY, createdBy) : ne(CREATED_BY, null);
            return (int) scheduleCollection.countDocuments(and(eq(ENABLED, true), creator));
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to count enabled schedules", e);
        }
    }

    @Override
    public Optional<ScheduleConfiguration> readScheduleByName(String name) throws IResourceStore.ResourceStoreException {
        try {
            Document doc = scheduleCollection.find(eq(NAME, name)).first();
            return doc == null ? Optional.empty() : Optional.of(fromDocument(doc));
        } catch (IResourceStore.ResourceStoreException e) {
            throw e;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to read schedule by name: " + name, e);
        }
    }

    @Override
    public List<ScheduleConfiguration> readSchedulesByName(String name, int limit) throws IResourceStore.ResourceStoreException {
        if (limit <= 0) {
            return new ArrayList<>(); // Mongo's limit(0) means "no limit"; PostgreSQL returns nothing
        }
        // The primary: the HITL recovery sweep deletes and re-creates rows on what this
        // returns, and a lagging secondary that misses the armed row (or shows a stale
        // enabled flag) would have it treated as missing.
        int rawLimit = rawRowsToScan(limit);
        List<ScheduleConfiguration> result = new ArrayList<>();
        int scanned = 0;
        try (var cursor = schedulePrimaryReadCollection.find(eq(NAME, name)).limit(rawLimit).iterator()) {
            while (result.size() < limit && cursor.hasNext()) {
                Document doc = cursor.next();
                scanned++;
                try {
                    result.add(fromDocument(doc));
                } catch (Exception e) {
                    // One undecodable row must not hide its readable siblings (see the
                    // interface): it is left in place, and named so it can be removed.
                    LOGGER.warnf("Schedule %s named '%s' cannot be decoded — skipped: %s", sanitize(String.valueOf(doc.get(ID))),
                            sanitize(name), sanitize(e.getMessage()));
                }
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to read schedules by name", e);
        }
        if (result.size() < limit && scanned >= rawLimit) {
            // Fewer than `limit` decodable rows, but the scan stopped at its cap: rows
            // may remain unseen, so a short result would falsely look complete.
            throw new IResourceStore.ResourceStoreException("Too many undecodable schedules under one name to read them completely");
        }
        return result;
    }

    /**
     * How many undecodable rows {@link #readSchedulesByName} reads past before it
     * gives up: it keeps reading until it has {@code limit} decodable rows, so a
     * result shorter than {@code limit} is complete, and fails beyond this.
     */
    private static final int UNDECODABLE_ALLOWANCE = 100;

    private static int rawRowsToScan(int limit) {
        return (int) Math.min((long) limit + UNDECODABLE_ALLOWANCE, Integer.MAX_VALUE);
    }

    @Override
    public List<ScheduleConfiguration> readAllSchedules(int limit) throws IResourceStore.ResourceStoreException {
        // Fix #12: bounded result set
        return readSchedulesWithFilter(new Document(), limit);
    }

    @Override
    public List<ScheduleConfiguration> readAllSchedules(int limit, int offset, boolean excludeHitlTimeouts, ScheduleOwnerScope ownerScope)
            throws IResourceStore.ResourceStoreException {
        return readSchedulePage(ownerScoped(redacted(new Document(), excludeHitlTimeouts), ownerScope), limit, offset);
    }

    @Override
    public List<ScheduleConfiguration> readSchedulesByAgentId(String agentId) throws IResourceStore.ResourceStoreException {
        // Every row, not a page: see the interface. A limit of 0 is "no limit" to the
        // driver.
        return readSchedulesWithFilter(new Document(AGENT_ID, agentId), 0);
    }

    @Override
    public List<ScheduleConfiguration> readSchedulesByAgentId(String agentId, int limit, int offset, boolean excludeHitlTimeouts,
                                                              ScheduleOwnerScope ownerScope)
            throws IResourceStore.ResourceStoreException {
        return readSchedulePage(ownerScoped(redacted(new Document(AGENT_ID, agentId), excludeHitlTimeouts), ownerScope), limit, offset);
    }

    /**
     * Add the owner restriction of {@code ownerScope} to a listing filter, so
     * limit/offset count only the rows the caller may see: the caller's own
     * schedules plus shared ones (no owner, blank owner, or the system placeholder)
     * — the same set as
     * {@link ScheduleOwnerScope#admits(String, String, java.util.Map)}, including
     * its creator and team-cadence refinements. {@code eq(field, null)} also
     * matches documents with no {@code userId} at all.
     */
    static Bson ownerScoped(Bson filter, ScheduleOwnerScope ownerScope) {
        if (ownerScope == null || ownerScope.unrestricted()) {
            return filter;
        }
        List<Bson> shared = List.of(
                eq(USER_ID, null),
                regex(USER_ID, "^\\s*$"),
                eq(USER_ID, ScheduleOwnerScope.SHARED_OWNER));
        List<Bson> visible = new ArrayList<>();
        if (!ownerScope.sharedCreatedByCallerOnly()) {
            visible.addAll(shared);
        } else if (ownerScope.callerId() != null) {
            visible.add(and(or(shared), eq(CREATED_BY, ownerScope.callerId())));
        }
        if (ownerScope.callerId() != null) {
            visible.add(eq(USER_ID, ownerScope.callerId()));
        }
        if (ownerScope.includeTeamCadences()) {
            visible.add(eq(METADATA + "." + TeamCadenceService.METADATA_TYPE_KEY, TeamCadenceService.METADATA_TYPE_CADENCE));
        }
        // An empty $or is rejected by the server; a scope that admits nothing (no
        // caller id, shared rows restricted to their creator) matches no document.
        return visible.isEmpty() ? and(filter, eq("_id", null)) : and(filter, or(visible));
    }

    /**
     * Add the HITL approval-timeout exclusion to a listing filter when the caller
     * may not see those schedules — see
     * {@link IScheduleStore#readAllSchedules(int, int, boolean)} for why this
     * belongs in the query and not in a post-filter.
     * <p>
     * {@code $ne} also matches documents with no {@code metadata} at all, which is
     * what is wanted: only an explicit {@code hitlType=hitl_timeout} is redacted.
     */
    private static Bson redacted(Bson filter, boolean excludeHitlTimeouts) {
        if (!excludeHitlTimeouts) {
            return filter;
        }
        return and(filter, ne(METADATA + "." + HitlSchedules.METADATA_TYPE_KEY, HitlSchedules.METADATA_TYPE_TIMEOUT));
    }

    // ========================= Polling & Claiming =========================

    /**
     * The database's clock in epoch milliseconds, the unit {@code claimedAt} is
     * stored in. A claim writes {@code claimedAt} with it and every lease check
     * compares against it, so the instances' own clocks never meet in one
     * comparison — see {@link IScheduleStore#tryClaim}.
     */
    private static Document dbNowMs() {
        return new Document("$toLong", "$$NOW");
    }

    /**
     * A CLAIMED row's lease has run out: {@code claimedAt <= dbNow - lease}. The
     * one definition {@link #findDueSchedules} and the claim share — they MUST
     * agree, else expired CLAIMED rows are returned every poll but never re-fired.
     * <p>
     * {@code $expr} orders a null or missing {@code claimedAt} below every number,
     * so a CLAIMED row without one counts as expired and is reclaimed rather than
     * left stuck. Every claim writes the field; such a row comes only from
     * {@link #createSchedule}, which stores the caller's {@code fireStatus} as
     * given (PostgreSQL's always inserts PENDING, so it never holds one).
     */
    private static Bson leaseExpired(Duration lease) {
        return and(eq(FIRE_STATUS, FireStatus.CLAIMED.name()),
                expr(new Document("$lte", List.of("$" + CLAIMED_AT, new Document("$subtract", List.of(dbNowMs(), lease.toMillis()))))));
    }

    @Override
    public List<ScheduleConfiguration> findDueSchedules(Instant now, Duration lease, int maxRetries)
            throws IResourceStore.ResourceStoreException {
        try {
            long nowMs = epochMillis(now);

            // Due = enabled AND nextFire <= now AND
            // (PENDING OR (CLAIMED + lease expired) OR (FAILED + retry due + under max
            // retries))
            Bson pendingFilter = eq(FIRE_STATUS, FireStatus.PENDING.name());
            Bson leaseExpiredFilter = leaseExpired(lease);
            Bson retryDueFilter = and(eq(FIRE_STATUS, FireStatus.FAILED.name()), lte(NEXT_RETRY_AT, nowMs), lt(FAIL_COUNT, maxRetries));

            Bson filter = and(eq(ENABLED, true), lte(NEXT_FIRE, nowMs), or(pendingFilter, leaseExpiredFilter, retryDueFilter));

            // Most overdue first, _id breaking ties. With more due rows than one poll
            // batch, an unsorted limit hands back whichever rows the storage engine
            // meets first — the same subset every poll — so the rest wait for that
            // subset to drain regardless of how long they have been due. The sort has
            // _id as its tie-break, which no index carries, so MongoDB sorts the due rows
            // in memory (bounded by the limit); the index only narrows which rows those
            // are — see idx_schedules_due_by_status.
            //
            // An undecodable row is skipped but stays due, so it keeps its place at the
            // head of that order: the scan reads past such rows (up to the same allowance
            // readSchedulesByName uses) until it has a full batch of decodable ones, or
            // they would fill every poll's batch and starve the readable rows behind them.
            int rawLimit = rawRowsToScan(pollBatchSize);
            List<ScheduleConfiguration> result = new ArrayList<>();
            int skipped = 0;
            try (var cursor = scheduleCollection.find(filter).sort(new Document(NEXT_FIRE, 1).append(ID, 1)).limit(rawLimit)
                    .iterator()) {
                while (result.size() < pollBatchSize && cursor.hasNext()) {
                    Document doc = cursor.next();
                    try {
                        result.add(fromDocument(doc));
                    } catch (Exception e) {
                        // It cannot be fired either way, so it is left in place and named so
                        // it can be removed.
                        skipped++;
                        LOGGER.warnf("Due schedule %s cannot be decoded — skipped: %s", sanitize(String.valueOf(doc.get(ID))),
                                sanitize(e.getMessage()));
                    }
                }
            }
            if (result.size() < pollBatchSize && result.size() + skipped >= rawLimit) {
                LOGGER.errorf("%d undecodable due schedules at the head of the poll order — due rows behind them wait until "
                        + "they are removed", skipped);
            }
            return result;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to find due schedules", e);
        }
    }

    @Override
    public Optional<ScheduleConfiguration> tryClaim(String scheduleId, String instanceId, Instant now, Duration lease)
            throws IResourceStore.ResourceStoreException {
        return claim(scheduleId, instanceId, now, lease, true, null);
    }

    @Override
    public Optional<ScheduleConfiguration> tryClaim(String scheduleId, String instanceId, Instant now, Duration lease, Instant expectedNextFire)
            throws IResourceStore.ResourceStoreException {
        return claim(scheduleId, instanceId, now, lease, true, expectedNextFire);
    }

    @Override
    public Optional<ScheduleConfiguration> tryClaimAnyTime(String scheduleId, String instanceId, Instant now, Duration lease)
            throws IResourceStore.ResourceStoreException {
        return claim(scheduleId, instanceId, now, lease, false, null);
    }

    /**
     * The CAS claim behind {@link #tryClaim} ({@code dueOnly}) and
     * {@link #tryClaimAnyTime}. {@code findOneAndUpdate} hands back the document as
     * it was before the update (its default), read by the write itself on the
     * primary — the authoritative pre-claim row (see
     * {@link IScheduleStore#tryClaim}).
     */
    private Optional<ScheduleConfiguration> claim(String scheduleId, String instanceId, Instant now, Duration lease, boolean dueOnly,
                                                  Instant expectedNextFire)
            throws IResourceStore.ResourceStoreException {
        try {
            long nowMs = epochMillis(now);

            // Atomic CAS with complete guards. Claim if PENDING, FAILED with retry
            // due, OR a CLAIMED row whose lease expired — the last clause steals a
            // crashed/wedged instance's claim.
            // enabled is re-checked here, not only in findDueSchedules: a schedule
            // disabled between the poll's read and this claim was fired anyway. The
            // due term likewise: a schedule another instance fired and re-armed in
            // that window is PENDING again, with a future nextFire.
            Bson claimable = and(eq(ID, scheduleId), eq(ENABLED, true),
                    or(eq(FIRE_STATUS, FireStatus.PENDING.name()),
                            and(eq(FIRE_STATUS, FireStatus.FAILED.name()), lte(NEXT_RETRY_AT, nowMs)),
                            // Note: maxRetries guard is in findDueSchedules —
                            // we trust the poller already filtered, but adding
                            // the retryAt guard prevents premature claiming
                            leaseExpired(lease)));
            Bson filter = dueOnly ? and(claimable, lte(NEXT_FIRE, nowMs)) : claimable;
            if (expectedNextFire != null) {
                // The due time the caller read, which the fire's run id derives from.
                filter = and(filter, eq(NEXT_FIRE, epochMillis(expectedNextFire)));
            }

            // A pipeline update, so that claimedAt comes from the database's clock.
            // $literal keeps a string value that starts with '$' from being read as
            // a field path.
            List<Bson> update = List.of(new Document("$set",
                    new Document(FIRE_STATUS, FireStatus.CLAIMED.name()).append(CLAIMED_BY, new Document("$literal", instanceId))
                            .append(CLAIMED_AT, dbNowMs())
                            .append(FIRE_ID, new Document("$literal", IScheduleStore.fireIdOf(scheduleId, now)))
                            .append(UPDATED_AT, nowMs)));

            Document before = scheduleCollection.findOneAndUpdate(filter, update);
            if (before == null) {
                return Optional.empty();
            }
            LOGGER.debugf("Claimed schedule %s on instance %s", scheduleId, instanceId);
            return Optional.of(fromDocument(before));
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to claim schedule " + scheduleId, e);
        }
    }

    /**
     * The filter for an outcome write, fenced to the claim that produced it.
     * <p>
     * {@code scheduleId} alone is not enough once a lease can be stolen: a fire
     * that overran its lease, and whose row has since been re-claimed by a
     * replacement fire, would otherwise release or fail the REPLACEMENT's claim on
     * its way out — putting the row back to PENDING while a fire is still running,
     * so the next poll starts a third copy. Matching {@code fireId} as well makes
     * the late write match nothing, which is exactly right: the row no longer
     * belongs to that fire.
     * <p>
     * The row must also still be {@code CLAIMED}. A claim can be released without
     * its {@code fireId} being cleared — {@code /enable} and {@code /retry} put the
     * row back to PENDING for a fresh occurrence while a (manual) fire may still be
     * running — and a fireId match alone let that fire's late outcome undo the
     * release: a completed one-shot disabled the schedule that {@code /enable} had
     * just re-armed. See
     * {@link IScheduleStore#markCompleted(String, String, Instant)}.
     */
    private static Bson claimedBy(String scheduleId, String expectedFireId) {
        return expectedFireId == null
                ? eq(ID, scheduleId)
                : and(eq(ID, scheduleId), eq(FIRE_ID, expectedFireId), eq(FIRE_STATUS, FireStatus.CLAIMED.name()));
    }

    /**
     * The statuses of a row on an unresolved run - see
     * FireStatus#holdsUnresolvedRun.
     */
    private static final List<String> UNRESOLVED_RUN_STATUSES = Arrays.stream(FireStatus.values()).filter(FireStatus::holdsUnresolvedRun)
            .map(FireStatus::name).toList();

    /** A pipeline value taken as it is, never as a field path or an expression. */
    private static Document literal(Object value) {
        return new Document("$literal", value);
    }

    /**
     * The condition of a resolution that re-arms from the stored timing: the timing
     * fields still hold what the deadline was computed from (see
     * {@link IScheduleStore#completeIfTimingUnchanged}). {@code eq(field, null)}
     * also matches a missing field. A row without a trigger type reads back as
     * {@code CRON}, the model's default, so an expected {@code CRON} matches it
     * too.
     */
    private static Bson timingIs(ScheduleTiming timing) {
        String type = timing.triggerType() != null ? timing.triggerType().name() : null;
        Bson triggerType = ScheduleConfiguration.TriggerType.CRON.name().equals(type)
                ? or(eq("triggerType", type), eq("triggerType", null))
                : eq("triggerType", type);
        return and(triggerType, eq("cronExpression", timing.cronExpression()), eq("heartbeatIntervalSeconds", timing.heartbeatIntervalSeconds()),
                eq("timeZone", timing.timeZone()), eq("oneTimeAt", timing.oneTimeAt()));
    }

    @Override
    public void markCompleted(String scheduleId, String expectedFireId, Instant nextFire, String disabledReason)
            throws IResourceStore.ResourceStoreException {
        complete(scheduleId, expectedFireId, nextFire, disabledReason, null);
    }

    @Override
    public boolean completeIfTimingUnchanged(String scheduleId, String expectedFireId, Instant nextFire, String disabledReason,
                                             ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException {
        return complete(scheduleId, expectedFireId, nextFire, disabledReason, Objects.requireNonNull(expectedTiming));
    }

    private boolean complete(String scheduleId, String expectedFireId, Instant nextFire, String disabledReason, ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException {
        try {
            long nowMs = epochMillis(Instant.now());
            var updates = new ArrayList<Bson>();
            updates.add(set(FIRE_STATUS, FireStatus.PENDING.name()));
            updates.add(set(LAST_FIRED, nowMs));
            updates.add(set(FAIL_COUNT, 0));
            updates.add(set(CLAIMED_BY, null));
            updates.add(set(CLAIMED_AT, null));
            updates.add(set(FIRE_ID, null));
            updates.add(set(NEXT_RETRY_AT, null));
            updates.add(set(UPDATED_AT, nowMs));
            // The occurrence is over: its record must not reach the next one (see
            // IScheduleStore#recordOccurrenceConversation).
            updates.add(set(OCCURRENCE_RUN_ID, null));
            updates.add(set(OCCURRENCE_CONVERSATION_ID, null));

            // Fix #5: If nextFire is null (one-shot), disable the schedule
            if (nextFire != null) {
                updates.add(set(NEXT_FIRE, epochMillis(nextFire)));
            } else {
                updates.add(set(ENABLED, false));
                updates.add(set(NEXT_FIRE, null));
                if (disabledReason != null) {
                    // In the same fenced update: see IScheduleStore#markCompleted.
                    updates.add(set(DISABLED_REASON, disabledReason));
                }
            }

            Bson filter = claimedBy(scheduleId, expectedFireId);
            UpdateResult result = scheduleCollection.updateOne(expectedTiming == null ? filter : and(filter, timingIs(expectedTiming)),
                    combine(updates));
            return result != null && result.getMatchedCount() == 1;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to mark completed: " + scheduleId, e);
        }
    }

    @Override
    public void markFailed(String scheduleId, String expectedFireId, Instant nextRetryAt) throws IResourceStore.ResourceStoreException {
        try {
            long nowMs = epochMillis(Instant.now());
            Bson update = combine(set(FIRE_STATUS, FireStatus.FAILED.name()), set(NEXT_RETRY_AT, epochMillis(nextRetryAt)), set(CLAIMED_BY, null),
                    set(CLAIMED_AT, null), inc(FAIL_COUNT, 1), set(UPDATED_AT, nowMs));
            scheduleCollection.updateOne(claimedBy(scheduleId, expectedFireId), update);
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to mark failed: " + scheduleId, e);
        }
    }

    @Override
    public void releaseClaim(String scheduleId, String expectedFireId, Instant nextRetryAt) throws IResourceStore.ResourceStoreException {
        try {
            long nowMs = epochMillis(Instant.now());
            Bson update = combine(set(FIRE_STATUS, FireStatus.FAILED.name()), set(NEXT_RETRY_AT, epochMillis(nextRetryAt)), set(CLAIMED_BY, null),
                    set(CLAIMED_AT, null), set(UPDATED_AT, nowMs));
            scheduleCollection.updateOne(claimedBy(scheduleId, expectedFireId), update);
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to release claim: " + scheduleId, e);
        }
    }

    /**
     * Note what is NOT written here: no {@code failCount} (neither reset nor
     * incremented), no {@code lastFired}, no {@code nextRetryAt}. A skipped turn
     * never ran, so it is neither a success nor a failure — see
     * {@link IScheduleStore#markSkipped}.
     */
    @Override
    public void markSkipped(String scheduleId, String expectedFireId, Instant nextFire) throws IResourceStore.ResourceStoreException {
        skip(scheduleId, expectedFireId, nextFire, null);
    }

    @Override
    public boolean skipIfTimingUnchanged(String scheduleId, String expectedFireId, Instant nextFire, ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException {
        return skip(scheduleId, expectedFireId, nextFire, Objects.requireNonNull(expectedTiming));
    }

    private boolean skip(String scheduleId, String expectedFireId, Instant nextFire, ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException {
        try {
            long nowMs = epochMillis(Instant.now());
            Bson update = combine(set(FIRE_STATUS, FireStatus.PENDING.name()), set(NEXT_FIRE, epochMillis(nextFire)), set(CLAIMED_BY, null),
                    set(CLAIMED_AT, null), set(FIRE_ID, null), set(OCCURRENCE_RUN_ID, null), set(OCCURRENCE_CONVERSATION_ID, null),
                    set(UPDATED_AT, nowMs));
            Bson filter = claimedBy(scheduleId, expectedFireId);
            UpdateResult result = scheduleCollection.updateOne(expectedTiming == null ? filter : and(filter, timingIs(expectedTiming)), update);
            return result != null && result.getMatchedCount() == 1;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to mark skipped: " + scheduleId, e);
        }
    }

    @Override
    public void markDeadLettered(String scheduleId, String expectedFireId) throws IResourceStore.ResourceStoreException {
        try {
            long nowMs = epochMillis(Instant.now());
            Bson update = combine(set(FIRE_STATUS, FireStatus.DEAD_LETTERED.name()), set(CLAIMED_BY, null), set(CLAIMED_AT, null),
                    set(UPDATED_AT, nowMs));
            scheduleCollection.updateOne(claimedBy(scheduleId, expectedFireId), update);
            LOGGER.warnf("Schedule %s dead-lettered after max retries", scheduleId);
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to dead-letter: " + scheduleId, e);
        }
    }

    @Override
    public void requeueDeadLetter(String scheduleId) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        try {
            long nowMs = epochMillis(Instant.now());
            Bson filter = and(eq(ID, scheduleId), eq(FIRE_STATUS, FireStatus.DEAD_LETTERED.name()));
            Bson update = combine(set(FIRE_STATUS, FireStatus.PENDING.name()), set(FAIL_COUNT, 0), set(NEXT_RETRY_AT, null), set(CLAIMED_BY, null),
                    set(CLAIMED_AT, null), set(NEXT_FIRE, nowMs), // fire immediately on next poll
                    set(OCCURRENCE_RUN_ID, null), set(OCCURRENCE_CONVERSATION_ID, null), set(UPDATED_AT, nowMs));
            UpdateResult result = scheduleCollection.updateOne(filter, update);
            if (result.getMatchedCount() == 0) {
                throw new IResourceStore.ResourceNotFoundException("Schedule " + scheduleId + " not found or not in DEAD_LETTERED state");
            }
            LOGGER.infof("Requeued dead-lettered schedule %s", sanitize(scheduleId));
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to requeue: " + scheduleId, e);
        }
    }

    @Override
    public void dismissDeadLetter(String scheduleId, Instant nextFire)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        if (!dismiss(scheduleId, nextFire, null, null)) {
            throw new IResourceStore.ResourceNotFoundException("Schedule " + scheduleId + " not found or not in DEAD_LETTERED state");
        }
        LOGGER.infof("Dismissed dead-lettered schedule %s", sanitize(scheduleId));
    }

    @Override
    public boolean dismissDeadLetterIfTimingUnchanged(String scheduleId, Instant nextFire, ScheduleTiming expectedTiming, String turnOrigin)
            throws IResourceStore.ResourceStoreException {
        boolean dismissed = dismiss(scheduleId, nextFire, Objects.requireNonNull(expectedTiming), turnOrigin);
        if (dismissed) {
            LOGGER.infof("Dismissed dead-lettered schedule %s", sanitize(scheduleId));
        }
        return dismissed;
    }

    private boolean dismiss(String scheduleId, Instant nextFire, ScheduleTiming expectedTiming, String turnOrigin)
            throws IResourceStore.ResourceStoreException {
        try {
            long nowMs = epochMillis(Instant.now());
            Bson filter = and(eq(ID, scheduleId), eq(FIRE_STATUS, FireStatus.DEAD_LETTERED.name()));
            if (expectedTiming != null) {
                filter = and(filter, timingIs(expectedTiming));
            }
            var updates = new LinkedHashMap<String, Object>();
            updates.put(FIRE_STATUS, FireStatus.PENDING.name());
            updates.put(FAIL_COUNT, 0);
            updates.put(CLAIMED_BY, null);
            updates.put(CLAIMED_AT, null);
            updates.put(FIRE_ID, null);
            updates.put(NEXT_RETRY_AT, null);
            updates.put(OCCURRENCE_RUN_ID, null);
            updates.put(OCCURRENCE_CONVERSATION_ID, null);
            updates.put(UPDATED_AT, nowMs);
            if (nextFire != null) {
                updates.put(NEXT_FIRE, epochMillis(nextFire));
            } else {
                updates.put(ENABLED, false);
                updates.put(NEXT_FIRE, null);
            }
            UpdateResult result = updateFields(filter, updates, turnOrigin);
            return result != null && result.getMatchedCount() == 1;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to dismiss dead letter: " + scheduleId, e);
        }
    }

    // ========================= Fire Log =========================

    /**
     * Insert the fire log, then confirm its schedule still exists and remove the
     * log again if it does not — so a fire log can never durably outlive the
     * schedule it belongs to.
     * <p>
     * This is the write-side half of the erasure guarantee, and the half that
     * actually closes the window. {@link #deleteFireLogsOfSchedulesMatching} and
     * {@link #sweepFireLogsOf} remove the logs that exist when they run, but
     * neither can stop a fire that is mid-flight at that moment from inserting its
     * log afterwards — and an erasure is exactly when a schedule is most likely to
     * be mid-fire. That late document would carry the erased user's conversationId
     * with no schedule left to find it by.
     * <p>
     * MongoDB offers no cross-collection transaction and no conditional insert, so
     * the guard cannot be a pre-check: reading the schedule <em>before</em>
     * inserting just moves the race, because the delete can land between the read
     * and the insert. Verifying <em>after</em> the insert has no such gap. Take the
     * delete's three steps D1 (delete logs), D2 (delete schedules), D3 (sweep logs)
     * against this method's W1 (insert), W2 (re-read schedule), W3 (compensate):
     * <ul>
     * <li>D2 lands before W2 — W2 sees no schedule, and W3 removes the log.</li>
     * <li>D2 lands after W2 — W1's document already exists, so D1 (if still to run)
     * or D3 removes it.</li>
     * </ul>
     * There is no ordering in which the log both survives and its schedule is gone.
     * The compensating delete is safe by construction: it fires only when the
     * schedule is absent, which is precisely when the log is an orphan.
     * <p>
     * That argument holds only if W2 observes D2, so W2 goes through
     * {@link #schedulePrimaryReadCollection} and asks for the primary EXPLICITLY.
     * It is not enough that the delete used {@code WriteConcern.MAJORITY}: an
     * unqualified read follows the client default, and if that ever left the
     * primary it could be answered by a lagging secondary that still holds the
     * just-deleted schedule — W3 would not fire, and the log would survive its
     * schedule carrying the erased user's conversationId.
     * <p>
     * A failure of the compensating delete is reported rather than swallowed — the
     * schedule is gone by then, so the caller has to be able to tell a written log
     * from a possibly-orphaned one. Callers in {@code ScheduleFireExecutor} already
     * log and continue, so a failed log write never fails the fire itself.
     */
    @Override
    public void logFire(ScheduleFireLog fireLog) throws IResourceStore.ResourceStoreException {
        try {
            Document doc = toDocument(fireLog);
            doc.put(ID, fireLog.id());
            writeFireLogInstants(doc, fireLog);
            fireLogCollection.insertOne(doc);
            if (schedulePrimaryReadCollection.find(eq(ID, fireLog.scheduleId())).projection(new Document(ID, 1)).first() == null) {
                fireLogCollection.deleteOne(eq(ID, fireLog.id()));
                LOGGER.debugf("Dropped fire log for schedule %s: the schedule was deleted while it was firing",
                        sanitize(fireLog.scheduleId()));
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to log fire", e);
        }
    }

    @Override
    public List<ScheduleFireLog> readFireLogs(String scheduleId, int limit) throws IResourceStore.ResourceStoreException {
        try {
            List<ScheduleFireLog> logs = new ArrayList<>();
            for (var doc : fireLogCollection.find(eq(SCHEDULE_ID, scheduleId)).sort(new Document(STARTED_AT, -1)).limit(limit)) {
                logs.add(fireLogFromDocument(doc));
            }
            return logs;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to read fire logs", e);
        }
    }

    @Override
    public List<ScheduleFireLog> readFailedFireLogs(int limit) throws IResourceStore.ResourceStoreException {
        try {
            List<ScheduleFireLog> logs = new ArrayList<>();
            Bson filter = or(eq(STATUS, FireStatus.FAILED.name()), eq(STATUS, FireStatus.DEAD_LETTERED.name()));
            for (var doc : fireLogCollection.find(filter).sort(new Document(STARTED_AT, -1)).limit(limit)) {
                logs.add(fireLogFromDocument(doc));
            }
            return logs;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to read failed fire logs", e);
        }
    }

    // ========================= Helpers =========================

    private List<ScheduleConfiguration> readSchedulesWithFilter(Bson filter, int limit) throws IResourceStore.ResourceStoreException {
        try (var cursor = scheduleCollection.find(filter).limit(limit).iterator()) {
            List<ScheduleConfiguration> result = new ArrayList<>();
            while (cursor.hasNext()) {
                result.add(fromDocument(cursor.next()));
            }
            return result;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to read schedules", e);
        }
    }

    /**
     * A deterministically ordered page — newest created first, {@code _id} breaking
     * ties. Both halves matter: an unsorted {@code find().limit()} returns an
     * arbitrary subset, and {@code createdAt} alone is not unique (schedules
     * created in a burst share a millisecond), so paging without the tie-breaker
     * skips and repeats rows.
     */
    private List<ScheduleConfiguration> readSchedulePage(Bson filter, int limit, int offset) throws IResourceStore.ResourceStoreException {
        try {
            List<ScheduleConfiguration> result = new ArrayList<>();
            var cursor = scheduleCollection.find(filter).sort(new Document("createdAt", -1).append(ID, -1)).skip(Math.max(0, offset)).limit(limit);
            for (var doc : cursor) {
                result.add(fromDocument(doc));
            }
            return result;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to read schedules", e);
        }
    }

    @Override
    public int deleteFireLogsByScheduleId(String scheduleId) throws IResourceStore.ResourceStoreException {
        try {
            return (int) fireLogCollection.deleteMany(eq(SCHEDULE_ID, scheduleId)).getDeletedCount();
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete fire logs for schedule " + scheduleId, e);
        }
    }

    @Override
    public int deleteFireLogsOlderThan(Instant cutoff) throws IResourceStore.ResourceStoreException {
        try {
            return (int) fireLogCollection.deleteMany(lt(STARTED_AT, epochMillis(cutoff))).getDeletedCount();
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to prune fire logs", e);
        }
    }

    /**
     * Cascade the fire logs of every schedule matching {@code filter}. Two steps
     * because the fire log only carries the scheduleId — resolve the ids first,
     * then delete their logs in one call.
     * <p>
     * MongoDB has no cross-collection transaction to offer here (PostgreSQL runs
     * the same cascade as one), so this pass is not atomic with the schedule delete
     * that follows it: a fire log written between the two — by an executor that is
     * mid-fire on one of these schedules — would survive its schedule and carry the
     * erased user's conversationId with nothing left to find it by. Hence the
     * second pass in {@link #sweepFireLogsOf}, over the ids resolved here, once the
     * schedules are gone. A fire that commits after even THAT would still orphan
     * its log, which is why the window is closed at the write side instead:
     * {@link #logFire} verifies the schedule after inserting and removes the log
     * again if it has gone. The two passes here remain the belt-and-braces for logs
     * already written before the delete — including by a replica that had not yet
     * observed it.
     * <p>
     * The id resolution reads the PRIMARY ({@link #schedulePrimaryReadCollection}).
     * The ids are not just this pass's input, they are also the sweep's — so a
     * lagging secondary omitting a schedule the caller's {@code deleteMany} then
     * removes on the primary would drop that schedule out of BOTH cascade passes
     * and strand its logs permanently.
     *
     * @return the ids of the matched schedules, for the post-delete sweep
     */
    private List<String> deleteFireLogsOfSchedulesMatching(Bson filter) throws IResourceStore.ResourceStoreException {
        try {
            List<String> ids = new ArrayList<>();
            for (var doc : schedulePrimaryReadCollection.find(filter).projection(new Document(ID, 1))) {
                Object id = doc.get(ID);
                if (id != null) {
                    ids.add(id.toString());
                }
            }
            if (!ids.isEmpty()) {
                fireLogCollection.deleteMany(in(SCHEDULE_ID, ids));
            }
            return ids;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to cascade-delete fire logs", e);
        }
    }

    /**
     * Second cascade pass, run AFTER the schedules themselves are deleted, over the
     * ids the first pass covered — the ones resolved by
     * {@link #deleteFireLogsOfSchedulesMatching} for a bulk cascade, or the single
     * id of {@link #deleteSchedule}. It costs one indexed {@code deleteMany} and
     * catches every log written during the window described on that method — the
     * usual case being an in-flight fire of a schedule that is being erased.
     */
    private void sweepFireLogsOf(List<String> ids) throws IResourceStore.ResourceStoreException {
        if (ids.isEmpty()) {
            return;
        }
        try {
            fireLogCollection.deleteMany(in(SCHEDULE_ID, ids));
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to sweep cascade-deleted fire logs", e);
        }
    }

    /**
     * Overwrite every schedule {@link Instant} field on the document with an
     * epoch-millisecond {@code Long} taken straight from the source object's
     * getters.
     * <p>
     * This is deliberately independent of the shared JSON mapper. With
     * {@code write-dates-as-timestamps=true} plus {@code JavaTimeModule} (default
     * {@code WRITE_DATE_TIMESTAMPS_AS_NANOSECONDS}), an Instant serializes as
     * fractional <em>seconds</em> — e.g.
     * {@code Instant.ofEpochMilli(1719964800123L)} becomes
     * {@code 1719964800.123000000} — which, deserialized into a {@link Document},
     * is a {@link Double}. Rounding that to a {@code Long} yields epoch
     * <em>seconds</em> (~1.7e9), 1000x smaller than the epoch millis (~1.7e12) that
     * {@link #findDueSchedules} compares against, so every future-armed schedule
     * would look immediately due — and would diverge from
     * {@link ai.labs.eddi.datastore.postgres.PostgresScheduleStore}, which stores
     * epoch millis. Reading is handled symmetrically by {@link #readEpochMillis}.
     */
    private static void writeScheduleInstants(Document doc, ScheduleConfiguration schedule) {
        putEpochMillis(doc, "nextFire", schedule.getNextFire());
        putEpochMillis(doc, "lastFired", schedule.getLastFired());
        putEpochMillis(doc, "claimedAt", schedule.getClaimedAt());
        putEpochMillis(doc, "nextRetryAt", schedule.getNextRetryAt());
        putEpochMillis(doc, "createdAt", schedule.getCreatedAt());
        putEpochMillis(doc, "updatedAt", schedule.getUpdatedAt());
    }

    private static void writeFireLogInstants(Document doc, ScheduleFireLog fireLog) {
        putEpochMillis(doc, "fireTime", fireLog.fireTime());
        putEpochMillis(doc, "startedAt", fireLog.startedAt());
        putEpochMillis(doc, "completedAt", fireLog.completedAt());
    }

    private static void putEpochMillis(Document doc, String field, Instant instant) {
        doc.put(field, instant == null ? null : instant.toEpochMilli());
    }

    /**
     * Read an epoch-millisecond date field written by {@link #putEpochMillis}. The
     * shared mapper reads a bare integer as epoch-<em>seconds</em> (JavaTimeModule
     * default), so schedule date fields are always coerced here rather than
     * deserialized by Jackson — mirroring PostgresScheduleStore's column reads.
     */
    private static Instant readEpochMillis(Document doc, String field) {
        Object val = doc.get(field);
        return val instanceof Number num ? Instant.ofEpochMilli(num.longValue()) : null;
    }

    private static void stripFields(Document doc, String... fields) {
        for (String field : fields) {
            doc.remove(field);
        }
    }

    private static long epochMillis(Instant instant) {
        return instant.toEpochMilli();
    }

    private Document toDocument(Object obj) throws IResourceStore.ResourceStoreException {
        try {
            return jsonSerialization.deserialize(jsonSerialization.serialize(obj), Document.class);
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Serialization failed", e);
        }
    }

    private ScheduleConfiguration fromDocument(Document doc) throws IResourceStore.ResourceStoreException {
        try {
            if (doc.containsKey(ID)) {
                doc.put("id", doc.get(ID));
            }
            // Date fields are epoch-millis Longs (see writeScheduleInstants). Capture
            // them here and strip them before the Jackson build, because the shared
            // mapper reads a bare integer as epoch-SECONDS and would mangle them.
            Instant nextFire = readEpochMillis(doc, "nextFire");
            Instant lastFired = readEpochMillis(doc, "lastFired");
            Instant claimedAt = readEpochMillis(doc, "claimedAt");
            Instant nextRetryAt = readEpochMillis(doc, "nextRetryAt");
            Instant createdAt = readEpochMillis(doc, "createdAt");
            Instant updatedAt = readEpochMillis(doc, "updatedAt");
            stripFields(doc, "nextFire", "lastFired", "claimedAt", "nextRetryAt", "createdAt", "updatedAt");
            // Fire-path state the model keeps out of JSON (so a client can neither see
            // nor set it): read here, not by the Jackson build.
            String occurrenceRunId = doc.get(OCCURRENCE_RUN_ID) instanceof String s ? s : null;
            String occurrenceConversationId = doc.get(OCCURRENCE_CONVERSATION_ID) instanceof String s ? s : null;
            stripFields(doc, OCCURRENCE_RUN_ID, OCCURRENCE_CONVERSATION_ID);

            ScheduleConfiguration config = documentBuilder.build(doc, ScheduleConfiguration.class);
            config.setOccurrenceRunId(occurrenceRunId);
            config.setOccurrenceConversationId(occurrenceConversationId);
            config.setNextFire(nextFire);
            config.setLastFired(lastFired);
            config.setClaimedAt(claimedAt);
            config.setNextRetryAt(nextRetryAt);
            config.setCreatedAt(createdAt);
            config.setUpdatedAt(updatedAt);
            return config;
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Deserialization failed", e);
        }
    }

    private ScheduleFireLog fireLogFromDocument(Document doc) throws IResourceStore.ResourceStoreException {
        try {
            if (doc.containsKey(ID)) {
                doc.put("id", doc.get(ID));
            }
            // See fromDocument — coerce the epoch-millis date fields ourselves rather
            // than let the shared mapper read them as epoch-seconds.
            Instant fireTime = readEpochMillis(doc, "fireTime");
            Instant startedAt = readEpochMillis(doc, "startedAt");
            Instant completedAt = readEpochMillis(doc, "completedAt");
            stripFields(doc, "fireTime", "startedAt", "completedAt");

            ScheduleFireLog log = documentBuilder.build(doc, ScheduleFireLog.class);
            return new ScheduleFireLog(log.id(), log.scheduleId(), log.fireId(), fireTime, startedAt, completedAt, log.status(),
                    log.instanceId(), log.conversationId(), log.errorMessage(), log.attemptNumber(), log.cost());
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Deserialization failed", e);
        }
    }
}
