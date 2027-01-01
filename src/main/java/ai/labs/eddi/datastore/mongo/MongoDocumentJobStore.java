/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.ClaimPlaces;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobStoreException;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoException;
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
import org.bson.BsonType;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.gt;
import static com.mongodb.client.model.Filters.gte;
import static com.mongodb.client.model.Filters.in;
import static com.mongodb.client.model.Filters.regex;
import static com.mongodb.client.model.Filters.not;
import static com.mongodb.client.model.Filters.lt;
import static com.mongodb.client.model.Filters.lte;
import static com.mongodb.client.model.Filters.ne;
import static com.mongodb.client.model.Filters.or;
import static com.mongodb.client.model.Filters.type;
import static com.mongodb.client.model.Projections.include;

/**
 * MongoDB {@link IDocumentJobStore}: one document per job in
 * {@code document_jobs}.
 * <p>
 * The idempotency key is a unique compound index over
 * {@code (ownerKey, rootRef, stages, configHash)}: a second insert with the
 * same key fails with a duplicate-key error on whichever node runs it and is
 * answered with the stored job. Because that index is what makes
 * {@link #create} idempotent, {@code create} refuses to insert while it could
 * not be created; every other method works without it. The index pass is
 * bounded by {@link #INDEX_TIMEOUT_SECONDS} and retried after
 * {@link #INDEX_RETRY_MILLIS}.
 * <p>
 * Every state change is one {@code findOneAndUpdate}/{@code updateOne}/
 * {@code updateMany} whose filter carries the state it moves from (and, for a
 * runner's writes, {@code claimedBy} and {@code claims}), so two nodes never
 * both win. A claim also takes a place among its user's and its team's running
 * jobs, which partial unique indexes give out once ({@link ClaimPlaces}).
 *
 * @since 6.8.0
 */
@ApplicationScoped
@DefaultBean
public class MongoDocumentJobStore implements IDocumentJobStore {

    private static final Logger LOGGER = Logger.getLogger(MongoDocumentJobStore.class);

    static final String COLLECTION = "document_jobs";
    static final String PAGES_COLLECTION = "document_job_pages";
    static final String F_PAGES_USER = "_id.user";
    static final String F_PAGES_DAY = "_id.day";
    static final String F_PAGES = "pages";
    static final long INDEX_TIMEOUT_SECONDS = 10;
    static final long INDEX_RETRY_MILLIS = 60 * 1000L;

    static final String F_ID = "_id";
    static final String F_OWNER_SCOPE = "ownerScope";
    static final String F_OWNER_KEY = "ownerKey";
    static final String F_ROOT = "rootRef";
    static final String F_STAGES = "stages";
    static final String F_CONFIG_HASH = "configHash";
    static final String F_STATE = "state";
    static final String F_USER = "actingUserId";
    static final String F_TEAMS = "actingTeams";
    static final String F_TENANT = "actingTenantId";
    static final String F_REQUESTED_BY = "requestedBy";
    static final String F_CLAIMED_BY = "claimedBy";
    static final String F_HEARTBEAT = "heartbeatAt";
    static final String F_ATTEMPTS = "attempts";
    static final String F_CLAIMS = "claims";
    static final String F_REOPENS = "reopens";
    /** {@link ClaimPlaces}; held only while the job is RUNNING. */
    static final String F_USER_PLACE = "userPlace";
    static final String F_TEAM_PLACE = "teamPlace";
    static final String F_WINDOWS_DONE = "windowsDone";
    static final String F_FAILED_WINDOWS = "failedWindows";
    static final String F_PAGES_DONE = "pagesDone";
    static final String F_PAGES_TOTAL = "pagesTotal";
    static final String F_COST = "costUsd";
    static final String F_REASON = "reason";
    static final String F_CREATED = "createdAt";
    static final String F_UPDATED = "updatedAt";

    /**
     * Part of every write that takes a job out of RUNNING. An older instance, in a
     * rolling upgrade or a rollback, moves a job to RUNNING without writing places,
     * so one left on the record would collide with the job that holds it since.
     */
    private static final Bson NO_PLACES = Updates.combine(Updates.set(F_USER_PLACE, null), Updates.set(F_TEAM_PLACE, null));

    private static final List<String> ACTIVE = DocumentJob.names(State.QUEUED, State.RUNNING);

    /**
     * The jobs of an owner scope this release knows (absent means the default): the
     * sweep neither starts nor fails the others, which a later release wrote.
     */
    private static final Bson KNOWN_SCOPE = in(F_OWNER_SCOPE,
            Stream.concat(Stream.of(OwnerScope.values()).map(OwnerScope::name), Stream.of("", null)).toList());
    /** The jobs of a state this release knows. */
    private static final Bson KNOWN_STATE = in(F_STATE, DocumentJob.names(State.values()));
    private static final List<String> REOPENABLE = DocumentJob.names(State.FAILED, State.CANCELLED);

    private final MongoCollection<Document> jobs;
    private final MongoCollection<Document> pageCounts;
    private final LongSupplier nowMillis;
    private volatile boolean indexesReady;
    private volatile boolean keyIndexed;
    private volatile boolean placesIndexed;
    private volatile long nextIndexAttemptAtMillis;

    @Inject
    public MongoDocumentJobStore(MongoDatabase database) {
        this(database, System::currentTimeMillis);
    }

    /** With a clock (tests). */
    MongoDocumentJobStore(MongoDatabase database, LongSupplier nowMillis) {
        this.jobs = database.getCollection(COLLECTION);
        this.pageCounts = database.getCollection(PAGES_COLLECTION);
        this.nowMillis = nowMillis;
    }

    /**
     * Creates the indexes that are missing, bounded in time; never throws. Each
     * group stands for itself: {@link #keyIndexed} is what {@link #create} needs,
     * {@link #placesIndexed} what the numbered places of a claim need.
     */
    private void ensureIndexes() {
        if (indexesReady || nowMillis.getAsLong() < nextIndexAttemptAtMillis) {
            return;
        }
        synchronized (this) {
            if (indexesReady || nowMillis.getAsLong() < nextIndexAttemptAtMillis) {
                return;
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(INDEX_TIMEOUT_SECONDS);
            keyIndexed = keyIndexed || built("new document jobs are refused",
                    () -> index(deadline, Indexes.ascending(F_OWNER_KEY, F_ROOT, F_STAGES, F_CONFIG_HASH),
                            new IndexOptions().name("idx_document_jobs_key").unique(true)));
            placesIndexed = placesIndexed || built("nodes that start jobs at the same moment can pass the per-user and per-team limits", () -> {
                place(deadline, F_USER_PLACE);
                place(deadline, F_TEAM_PLACE);
            });
            boolean lookups = built("the queries of document jobs are slower", () -> {
                index(deadline, Indexes.ascending(F_STATE, F_CREATED), new IndexOptions().name("idx_document_jobs_state_created"));
                index(deadline, Indexes.ascending(F_STATE, F_HEARTBEAT), new IndexOptions().name("idx_document_jobs_state_heartbeat"));
                index(deadline, Indexes.ascending(F_STATE, F_CLAIMED_BY), new IndexOptions().name("idx_document_jobs_state_claimed"));
                index(deadline, Indexes.ascending(F_ROOT), new IndexOptions().name("idx_document_jobs_root"));
                index(deadline, Indexes.ascending(F_USER, F_STATE), new IndexOptions().name("idx_document_jobs_user"));
                index(deadline, Indexes.ascending(F_REQUESTED_BY), new IndexOptions().name("idx_document_jobs_requester"));
                long remaining = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                pageCounts.withTimeout(remaining, TimeUnit.MILLISECONDS).createIndex(Indexes.ascending(F_PAGES_USER),
                        new IndexOptions().name("idx_document_job_pages_user"));
            });
            indexesReady = keyIndexed && placesIndexed && lookups;
            if (!indexesReady) {
                nextIndexAttemptAtMillis = nowMillis.getAsLong() + INDEX_RETRY_MILLIS;
            }
        }
    }

    /** Whether {@code build} went through; else says what follows from it. */
    private static boolean built(String otherwise, Runnable build) {
        try {
            build.run();
            return true;
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not create an index of %s; until a retry succeeds, %s: %s", COLLECTION, otherwise, sanitize(e.getMessage()));
            return false;
        }
    }

    /** Lets one running job at a time have a place. */
    private void place(long deadlineNanos, String field) {
        index(deadlineNanos, Indexes.ascending(field), new IndexOptions().name("idx_document_jobs_" + field).unique(true)
                .partialFilterExpression(and(eq(F_STATE, State.RUNNING.name()), type(field, BsonType.STRING))));
    }

    private void index(long deadlineNanos, Bson keys, IndexOptions options) {
        long remaining = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
        jobs.withTimeout(remaining, TimeUnit.MILLISECONDS).createIndex(keys, options);
    }

    @Override
    public DocumentJob create(DocumentJob job) {
        ensureIndexes();
        if (!keyIndexed) {
            throw new DocumentJobStoreException("The key index of " + COLLECTION + " does not exist, so a new job's key cannot be kept unique");
        }
        try {
            for (int attempt = 0; attempt < 3; attempt++) {
                DocumentJob stored = job.withId(new ObjectId().toHexString());
                try {
                    jobs.insertOne(toDocument(stored));
                    return stored;
                } catch (MongoException e) {
                    if (ErrorCategory.fromErrorCode(e.getCode()) != ErrorCategory.DUPLICATE_KEY) {
                        throw e;
                    }
                }
                Optional<DocumentJob> existing = findByKey(job.ownerKey(), job.rootRef(), job.stages(), job.configHash());
                if (existing.isPresent()) {
                    return existing.get();
                }
                // The job with this key was deleted between the insert and the read: try again.
            }
            throw new DocumentJobStoreException("Could not store a document job: its key kept changing");
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not store a document job", e);
        }
    }

    @Override
    public Optional<DocumentJob> read(String jobId) {
        return first(eq(F_ID, jobId));
    }

    @Override
    public Optional<DocumentJob> findByKey(String ownerKey, String rootRef, Collection<Stage> stages, String configHash) {
        return first(and(eq(F_OWNER_KEY, ownerKey), eq(F_ROOT, rootRef), eq(F_STAGES, DocumentJob.stagesKey(stages)),
                eq(F_CONFIG_HASH, configHash)));
    }

    @Override
    public Optional<DocumentJob> reopen(String jobId, ActingAs actingAs, String requestedBy, Instant now, DocumentJob judged) {
        ActingAs acting = actingAs == null ? ActingAs.NOBODY : actingAs;
        Bson update = Updates.combine(Updates.set(F_STATE, State.QUEUED.name()), Updates.set(F_ATTEMPTS, 0), Updates.set(F_CLAIMED_BY, null),
                Updates.set(F_HEARTBEAT, null), Updates.set(F_REASON, null), Updates.set(F_USER, acting.userId()),
                Updates.set(F_TEAMS, acting.teams()), Updates.set(F_TENANT, acting.tenantId()), Updates.set(F_REQUESTED_BY, requestedBy),
                // Progress starts over; what was spent stays spent.
                Updates.set(F_WINDOWS_DONE, 0), Updates.set(F_FAILED_WINDOWS, List.of()), Updates.set(F_PAGES_DONE, 0),
                Updates.set(F_PAGES_TOTAL, null), Updates.set(F_UPDATED, date(now)), Updates.inc(F_REOPENS, 1), NO_PLACES);
        Bson ended = and(eq(F_ID, jobId), in(F_STATE, REOPENABLE));
        if (judged != null) {
            ended = and(ended, eq(F_STATE, judged.state().name()), readAs(F_CLAIMS, judged.claims()), readAs(F_REOPENS, judged.reopens()),
                    eq(F_REASON, judged.reason()));
        }
        return findAndUpdate(ended, update);
    }

    /**
     * A count as it was read: a job written before the count existed has none,
     * which reads as 0.
     */
    private static Bson readAs(String field, int value) {
        return value == 0 ? in(field, 0, null) : eq(field, value);
    }

    @Override
    public Optional<DocumentJob> claim(String jobId, String instanceId, Instant now, int maxPerUser, int maxPerTeam) {
        ensureIndexes();
        // Without their indexes places would not be unique, and two equal ones would
        // keep the index from being built: such a claim takes none and only counts.
        boolean numbered = placesIndexed;
        try {
            for (int i = 0; i < ClaimPlaces.TRIES; i++) {
                Optional<DocumentJob> job = read(jobId).filter(found -> found.state() == State.QUEUED);
                Optional<ClaimPlaces> places = job.flatMap(found -> ClaimPlaces.free(found, running(), maxPerUser, maxPerTeam));
                if (places.isEmpty()) {
                    return Optional.empty();
                }
                try {
                    Document claimed = claim(job.get(), instanceId, now, numbered ? places.get() : ClaimPlaces.NONE);
                    if (claimed != null) {
                        return Optional.of(fromDocument(claimed));
                    }
                } catch (MongoException e) {
                    if (ErrorCategory.fromErrorCode(e.getCode()) != ErrorCategory.DUPLICATE_KEY) {
                        throw e;
                    }
                }
                // Another claim took the place, or the job changed: look again.
            }
            return Optional.empty();
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not claim a document job", e);
        }
    }

    /** What the running jobs of every node take. */
    private List<ClaimPlaces.Running> running() {
        List<ClaimPlaces.Running> running = new ArrayList<>();
        for (Document job : jobs.find(eq(F_STATE, State.RUNNING.name()))
                .projection(include(F_USER, F_OWNER_SCOPE, F_OWNER_KEY, F_USER_PLACE, F_TEAM_PLACE))) {
            running.add(new ClaimPlaces.Running(job.getString(F_USER), job.getString(F_OWNER_SCOPE), job.getString(F_OWNER_KEY),
                    new ClaimPlaces(job.getString(F_USER_PLACE), job.getString(F_TEAM_PLACE))));
        }
        return running;
    }

    /** The claimed job; null when it is no longer what was read. */
    private Document claim(DocumentJob job, String instanceId, Instant now, ClaimPlaces places) {
        Bson update = Updates.combine(Updates.set(F_USER_PLACE, places.user()), Updates.set(F_TEAM_PLACE, places.team()),
                Updates.set(F_STATE, State.RUNNING.name()), Updates.set(F_CLAIMED_BY, instanceId),
                Updates.set(F_HEARTBEAT, date(now)), Updates.set(F_UPDATED, date(now)), Updates.set(F_REASON, null),
                Updates.inc(F_ATTEMPTS, 1), Updates.inc(F_CLAIMS, 1));
        return jobs.findOneAndUpdate(and(eq(F_ID, job.id()), eq(F_STATE, State.QUEUED.name()), eq(F_USER, job.actingAs().userId()),
                eq(F_OWNER_KEY, job.ownerKey())), update, new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
    }

    @Override
    public boolean heartbeat(String jobId, String instanceId, int claim, Progress progress, Instant now) {
        Bson update = Updates.combine(progressUpdate(progress), Updates.set(F_HEARTBEAT, date(now)), Updates.set(F_UPDATED, date(now)));
        return updateOne(claimHeld(jobId, instanceId, claim), update);
    }

    @Override
    public boolean finish(String jobId, String instanceId, int claim, State terminal, Progress progress, String reason) {
        requireFinishState(terminal);
        Bson update = Updates.combine(Updates.set(F_STATE, terminal.name()), progressUpdate(progress), Updates.set(F_REASON, reason),
                Updates.set(F_UPDATED, date(Instant.now())), NO_PLACES);
        return updateOne(claimHeldOrFailedStale(jobId, instanceId, claim), update);
    }

    /** The claim is held, or {@link #failStale} ended the job under it. */
    private static Bson claimHeldOrFailedStale(String jobId, String instanceId, int claim) {
        return or(claimHeld(jobId, instanceId, claim), and(eq(F_ID, jobId), eq(F_STATE, State.FAILED.name()),
                eq(F_REASON, DocumentJob.REASON_ATTEMPTS_EXHAUSTED), eq(F_CLAIMED_BY, instanceId), eq(F_CLAIMS, claim)));
    }

    static void requireFinishState(State terminal) {
        if (terminal != State.READY && terminal != State.PARTIAL && terminal != State.FAILED) {
            throw new IllegalArgumentException("A job finishes READY, PARTIAL or FAILED, not " + terminal);
        }
    }

    @Override
    public boolean cancel(String jobId, String reason) {
        return updateOne(and(eq(F_ID, jobId), in(F_STATE, ACTIVE)), cancelled(reason));
    }

    @Override
    public boolean cancelQueued(String jobId, Instant updatedAt, String reason) {
        return updateOne(and(eq(F_ID, jobId), eq(F_STATE, State.QUEUED.name()), eq(F_UPDATED, date(updatedAt))), cancelled(reason));
    }

    @Override
    public boolean cancelClaimed(String jobId, String instanceId, int claim, String reason) {
        return updateOne(claimHeld(jobId, instanceId, claim), cancelled(reason));
    }

    @Override
    public int requeueStale(Instant staleBefore, int maxAttempts) {
        Bson update = Updates.combine(Updates.set(F_STATE, State.QUEUED.name()), Updates.set(F_CLAIMED_BY, null),
                Updates.set(F_REASON, DocumentJob.REASON_INTERRUPTED), Updates.set(F_UPDATED, date(Instant.now())), NO_PLACES);
        return updateMany(and(eq(F_STATE, State.RUNNING.name()), KNOWN_SCOPE, lt(F_HEARTBEAT, date(staleBefore)), lt(F_ATTEMPTS, maxAttempts)),
                update);
    }

    @Override
    public int failStale(Instant staleBefore, int maxAttempts) {
        Bson update = Updates.combine(Updates.set(F_STATE, State.FAILED.name()), Updates.set(F_REASON, DocumentJob.REASON_ATTEMPTS_EXHAUSTED),
                Updates.set(F_UPDATED, date(Instant.now())), NO_PLACES);
        return updateMany(and(eq(F_STATE, State.RUNNING.name()), KNOWN_SCOPE, lt(F_HEARTBEAT, date(staleBefore)), gte(F_ATTEMPTS, maxAttempts)),
                update);
    }

    @Override
    public List<DocumentJob> queuedRoundRobin(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<DocumentJob> oldestFirst = findReadable(and(eq(F_STATE, State.QUEUED.name()), KNOWN_SCOPE), Sorts.ascending(F_CREATED, F_ID),
                QUEUE_SCAN);
        return IDocumentJobStore.roundRobin(oldestFirst, limit);
    }

    @Override
    public int cancelByRoot(String rootRef) {
        return updateMany(and(eq(F_ROOT, rootRef), in(F_STATE, ACTIVE)), cancelled(DocumentJob.REASON_ROOT_DELETED));
    }

    @Override
    public long deleteByRoot(String rootRef) {
        return deleteOfRoot(eq(F_ROOT, rootRef));
    }

    @Override
    public long deleteReadableByRoot(String rootRef) {
        return deleteOfRoot(and(eq(F_ROOT, rootRef), KNOWN_SCOPE, KNOWN_STATE));
    }

    private long deleteOfRoot(Bson filter) {
        try {
            return jobs.deleteMany(filter).getDeletedCount();
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not delete the document jobs of a root", e);
        }
    }

    @Override
    public int cancelByUser(String userId) {
        if (userId == null) {
            return 0;
        }
        return updateMany(and(ofUser(userId), in(F_STATE, ACTIVE)), cancelled(DocumentJob.REASON_USER_ERASED));
    }

    @Override
    public long deleteByUser(String userId) {
        if (userId == null) {
            return 0L;
        }
        try {
            return jobs.deleteMany(ofUser(userId)).getDeletedCount() + pageCounts.deleteMany(eq(F_PAGES_USER, userId)).getDeletedCount();
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not delete a user's document jobs", e);
        }
    }

    @Override
    public int rekeyOwner(String rootRef, String newOwnerKey, OwnerScope newScope) {
        OwnerScope scope = newScope == null ? OwnerScope.CONVERSATION : newScope;
        int moved = 0;
        try {
            for (Document job : jobs.find(and(eq(F_ROOT, rootRef), ne(F_OWNER_KEY, newOwnerKey)))) {
                // Only move the job if it still has the owner this read saw: a concurrent owner
                // change must not be undone.
                if (rekeyJob(job.getString(F_ID), job.getString(F_OWNER_KEY), newOwnerKey, scope)) {
                    moved++;
                }
            }
            return moved;
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not move the document jobs of a root to its new owner", e);
        }
    }

    @Override
    public boolean rekeyJob(String jobId, String expectedOwnerKey, String newOwnerKey, OwnerScope newScope) {
        Bson asRead = and(eq(F_ID, jobId), eq(F_OWNER_KEY, expectedOwnerKey));
        try {
            return jobs.updateOne(asRead, Updates.combine(Updates.set(F_OWNER_KEY, newOwnerKey), Updates.set(F_OWNER_SCOPE, newScope.name()),
                    // The place is the earlier owner's.
                    Updates.set(F_TEAM_PLACE, null), Updates.set(F_UPDATED, date(Instant.now())))).getModifiedCount() > 0;
        } catch (MongoException e) {
            if (ErrorCategory.fromErrorCode(e.getCode()) != ErrorCategory.DUPLICATE_KEY) {
                throw new DocumentJobStoreException("Could not move a document job to its root's owner", e);
            }
        }
        try {
            // The new owner already has this work queued or done: that job covers it.
            jobs.deleteOne(asRead);
            return false;
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not remove a document job its root's owner already has", e);
        }
    }

    @Override
    public JobPage page(String afterJobIdOrNull, int limit) {
        if (limit <= 0) {
            return new JobPage(List.of(), null);
        }
        List<DocumentJob> found = new ArrayList<>();
        int rows = 0;
        String last = null;
        try {
            Bson filter = afterJobIdOrNull == null ? new Document() : gt(F_ID, afterJobIdOrNull);
            for (Document document : jobs.find(filter).sort(Sorts.ascending(F_ID)).limit(limit)) {
                rows++;
                last = document.getString(F_ID);
                addReadable(found, document);
            }
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not read document jobs", e);
        }
        return new JobPage(found, rows < limit ? null : last);
    }

    @Override
    public List<DocumentJob> findByRoot(String rootRef, int max) {
        return findReadable(eq(F_ROOT, rootRef), Sorts.descending(F_CREATED, F_ID), max);
    }

    @Override
    public List<DocumentJob> findByRootWithout(String rootRef, Set<Stage> excluded, int max) {
        List<Bson> filters = new ArrayList<>();
        filters.add(eq(F_ROOT, rootRef));
        // The stages are stored as their names joined; no name is part of another.
        excluded.forEach(stage -> filters.add(not(regex(F_STAGES, stage.name()))));
        return findReadable(and(filters), Sorts.descending(F_CREATED, F_ID), max);
    }

    @Override
    public List<DocumentJob> findByUser(String userId, int max) {
        if (userId == null) {
            return List.of();
        }
        return find(ofUser(userId), Sorts.descending(F_CREATED, F_ID), max);
    }

    @Override
    public long count(State state) {
        return count(eq(F_STATE, state.name()));
    }

    @Override
    public long countRunningOn(String instanceId) {
        return count(and(eq(F_STATE, State.RUNNING.name()), eq(F_CLAIMED_BY, instanceId)));
    }

    @Override
    public long countForUser(String userId, State state) {
        return userId == null ? 0L : count(and(eq(F_USER, userId), eq(F_STATE, state.name())));
    }

    @Override
    public long countWaitingPlaces(String userId, String exceptRoot) {
        if (userId == null) {
            return 0L;
        }
        // One read for both counts; a user's waiting jobs are few (the limit itself).
        long summaries = 0;
        Set<String> roots = new HashSet<>();
        try {
            for (Document job : jobs.find(and(eq(F_USER, userId), eq(F_STATE, State.QUEUED.name()))).projection(include(F_ROOT, F_STAGES))) {
                if (String.valueOf(job.getString(F_STAGES)).contains(Stage.SUMMARY.name())) {
                    summaries++;
                } else if (!Objects.equals(job.getString(F_ROOT), exceptRoot)) {
                    roots.add(job.getString(F_ROOT));
                }
            }
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not count document jobs", e);
        }
        return summaries + roots.size();
    }

    @Override
    public long countForTeam(String teamOwnerKey, State state) {
        return teamOwnerKey == null
                ? 0L
                : count(and(eq(F_OWNER_KEY, teamOwnerKey), eq(F_OWNER_SCOPE, OwnerScope.TEAM.name()), eq(F_STATE, state.name())));
    }

    // --- WP-4.3b ---

    @Override
    public boolean postpone(String jobId, String instanceId, int claim, Progress progress, boolean countsAsAttempt,
                            String reason) {
        List<Bson> updates = new ArrayList<>(List.of(Updates.set(F_STATE, State.QUEUED.name()), Updates.set(F_CLAIMED_BY, null),
                progressUpdate(progress), Updates.set(F_REASON, reason), Updates.set(F_UPDATED, date(Instant.now())), NO_PLACES));
        if (!countsAsAttempt) {
            updates.add(Updates.inc(F_ATTEMPTS, -1));
        }
        return updateOne(claimHeldOrFailedStale(jobId, instanceId, claim), Updates.combine(updates));
    }

    /** The key of one user's count for one day. */
    private static Document pageKey(String userId, LocalDate day) {
        return new Document("user", userId).append("day", day.toString());
    }

    @Override
    public boolean chargePages(String userId, LocalDate day, int pages, long limit) {
        if (userId == null || day == null || pages <= 0) {
            return true;
        }
        try {
            // Matches only a count below the limit; when the day's count is full the
            // upsert tries to insert a second document with the same key and fails.
            pageCounts.updateOne(and(eq(F_ID, pageKey(userId, day)), lt(F_PAGES, limit)), Updates.inc(F_PAGES, (long) pages),
                    new UpdateOptions().upsert(true));
            return true;
        } catch (MongoException e) {
            if (ErrorCategory.fromErrorCode(e.getCode()) == ErrorCategory.DUPLICATE_KEY) {
                return false;
            }
            throw new DocumentJobStoreException("Could not count a user's document pages", e);
        }
    }

    @Override
    public void refundPages(String userId, LocalDate day, int pages) {
        if (userId == null || day == null || pages <= 0) {
            return;
        }
        try {
            Document key = pageKey(userId, day);
            // No upsert: a row an erasure deleted stays deleted.
            pageCounts.updateOne(eq(F_ID, key), Updates.inc(F_PAGES, -(long) pages));
            pageCounts.deleteOne(and(eq(F_ID, key), lte(F_PAGES, 0L)));
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not take back a user's document page charge", e);
        }
    }

    @Override
    public long pagesCharged(String userId, LocalDate day) {
        if (userId == null || day == null) {
            return 0L;
        }
        try {
            Document count = pageCounts.find(eq(F_ID, pageKey(userId, day))).first();
            return count != null && count.get(F_PAGES) instanceof Number n ? n.longValue() : 0L;
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not read a user's document page count", e);
        }
    }

    @Override
    public long prunePageCounts(LocalDate before) {
        if (before == null) {
            return 0L;
        }
        try {
            // ISO dates order as strings do.
            return pageCounts.deleteMany(lt(F_PAGES_DAY, before.toString())).getDeletedCount();
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not delete old document page counts", e);
        }
    }

    @Override
    public Map<LocalDate, Long> pageCountsOfUser(String userId) {
        if (userId == null) {
            return Map.of();
        }
        try {
            Map<LocalDate, Long> counts = new TreeMap<>();
            for (Document count : pageCounts.find(eq(F_PAGES_USER, userId))) {
                Document key = count.get(F_ID, Document.class);
                if (key != null && key.getString("day") != null && count.get(F_PAGES) instanceof Number n) {
                    counts.put(LocalDate.parse(key.getString("day")), n.longValue());
                }
            }
            return new LinkedHashMap<>(counts);
        } catch (RuntimeException e) {
            throw new DocumentJobStoreException("Could not read a user's document page counts", e);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static Bson ofUser(String userId) {
        return or(eq(F_USER, userId), eq(F_REQUESTED_BY, userId));
    }

    private static Bson claimHeld(String jobId, String instanceId, int claim) {
        return and(eq(F_ID, jobId), eq(F_STATE, State.RUNNING.name()), eq(F_CLAIMED_BY, instanceId), eq(F_CLAIMS, claim));
    }

    private static Bson cancelled(String reason) {
        return Updates.combine(Updates.set(F_STATE, State.CANCELLED.name()), Updates.set(F_REASON, reason),
                Updates.set(F_UPDATED, date(Instant.now())), NO_PLACES);
    }

    private static Bson progressUpdate(Progress progress) {
        Progress p = progress == null ? Progress.NONE : progress;
        return Updates.combine(Updates.set(F_WINDOWS_DONE, p.windowsDone()), Updates.set(F_FAILED_WINDOWS, p.failedWindows()),
                Updates.set(F_PAGES_DONE, p.pagesDone()), Updates.set(F_PAGES_TOTAL, p.pagesTotal()), Updates.set(F_COST, p.costUsd()));
    }

    private Optional<DocumentJob> first(Bson filter) {
        try {
            return Optional.ofNullable(jobs.find(filter).first()).map(MongoDocumentJobStore::fromDocument);
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not read a document job", e);
        }
    }

    /** Adds the job, or passes over one this release cannot read. */
    private static void addReadable(List<DocumentJob> jobs, Document document) {
        try {
            jobs.add(fromDocument(document));
        } catch (RuntimeException e) {
            LOGGER.debugf("Document job %s is left out: this release cannot read it (%s)", document.get(F_ID), e.getClass().getSimpleName());
        }
    }

    /** As {@link #find}, without the jobs this release cannot read. */
    private List<DocumentJob> findReadable(Bson filter, Bson sort, int max) {
        return find(filter, sort, max, MongoDocumentJobStore::addReadable);
    }

    private List<DocumentJob> find(Bson filter, Bson sort, int max) {
        return find(filter, sort, max, (found, document) -> found.add(fromDocument(document)));
    }

    private List<DocumentJob> find(Bson filter, Bson sort, int max, BiConsumer<List<DocumentJob>, Document> add) {
        if (max <= 0) {
            return List.of();
        }
        try {
            List<DocumentJob> found = new ArrayList<>();
            for (Document document : jobs.find(filter).sort(sort).limit(max)) {
                add.accept(found, document);
            }
            return found;
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not read document jobs", e);
        }
    }

    private Optional<DocumentJob> findAndUpdate(Bson filter, Bson update) {
        try {
            Document after = jobs.findOneAndUpdate(filter, update, new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
            return Optional.ofNullable(after).map(MongoDocumentJobStore::fromDocument);
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not update a document job", e);
        }
    }

    private boolean updateOne(Bson filter, Bson update) {
        try {
            return jobs.updateOne(filter, update).getMatchedCount() > 0;
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not update a document job", e);
        }
    }

    private int updateMany(Bson filter, Bson update) {
        try {
            return (int) jobs.updateMany(filter, update).getModifiedCount();
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not update document jobs", e);
        }
    }

    private long count(Bson filter) {
        try {
            return jobs.countDocuments(filter);
        } catch (MongoException e) {
            throw new DocumentJobStoreException("Could not count document jobs", e);
        }
    }

    private static Date date(Instant instant) {
        return instant == null ? null : Date.from(instant);
    }

    private static Instant instant(Document document, String field) {
        Date date = document.getDate(field);
        return date == null ? null : date.toInstant();
    }

    static Document toDocument(DocumentJob job) {
        Progress p = job.progress();
        return new Document(F_ID, job.id()).append(F_OWNER_SCOPE, job.ownerScope().name()).append(F_OWNER_KEY, job.ownerKey())
                .append(F_ROOT, job.rootRef()).append(F_STAGES, job.stagesKey()).append(F_CONFIG_HASH, job.configHash())
                .append(F_STATE, job.state().name()).append(F_USER, job.actingAs().userId()).append(F_TEAMS, job.actingAs().teams())
                .append(F_TENANT, job.actingAs().tenantId()).append(F_REQUESTED_BY, job.requestedBy()).append(F_CLAIMED_BY, job.claimedBy())
                .append(F_HEARTBEAT, date(job.heartbeatAt())).append(F_ATTEMPTS, job.attempts()).append(F_CLAIMS, job.claims())
                .append(F_REOPENS, job.reopens())
                .append(F_WINDOWS_DONE, p.windowsDone())
                .append(F_FAILED_WINDOWS, p.failedWindows()).append(F_PAGES_DONE, p.pagesDone()).append(F_PAGES_TOTAL, p.pagesTotal())
                .append(F_COST, p.costUsd()).append(F_REASON, job.reason()).append(F_CREATED, date(job.createdAt()))
                .append(F_UPDATED, date(job.updatedAt()));
    }

    static DocumentJob fromDocument(Document document) {
        Object id = document.get(F_ID);
        Progress progress = new Progress(intValue(document, F_WINDOWS_DONE), document.getList(F_FAILED_WINDOWS, String.class),
                intValue(document, F_PAGES_DONE), document.get(F_PAGES_TOTAL) instanceof Number n ? n.intValue() : null,
                document.get(F_COST) instanceof Number n ? n.doubleValue() : 0.0);
        return new DocumentJob(id == null ? null : id.toString(), OwnerScope.fromStored(document.getString(F_OWNER_SCOPE)),
                document.getString(F_OWNER_KEY), document.getString(F_ROOT), DocumentJob.parseStages(document.getString(F_STAGES)),
                document.getString(F_CONFIG_HASH), State.valueOf(document.getString(F_STATE)),
                new ActingAs(document.getString(F_USER), document.getList(F_TEAMS, String.class), document.getString(F_TENANT)),
                document.getString(F_REQUESTED_BY), document.getString(F_CLAIMED_BY), instant(document, F_HEARTBEAT), intValue(document, F_ATTEMPTS),
                intValue(document, F_CLAIMS), intValue(document, F_REOPENS),
                progress, document.getString(F_REASON), instant(document, F_CREATED), instant(document, F_UPDATED));
    }

    private static int intValue(Document document, String field) {
        return document.get(field) instanceof Number n ? n.intValue() : 0;
    }
}
