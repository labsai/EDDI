/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.org.OrgCollections;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationPauseException;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.memory.model.ConversationActivitySummary;
import ai.labs.eddi.engine.memory.model.ConversationGenerationCandidate;
import ai.labs.eddi.engine.memory.model.GenerationUpgradeOutcome;
import ai.labs.eddi.engine.memory.model.ConversationListingSummary;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.ContinuationWithdrawal;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import ai.labs.eddi.engine.memory.model.StepAgentVersions;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.BsonArray;
import org.bson.BsonBinaryReader;
import org.bson.BsonDocument;
import org.bson.BsonDocumentReader;
import org.bson.BsonDocumentWriter;
import org.bson.BsonInvalidOperationException;
import org.bson.BsonNumber;
import org.bson.BsonType;
import org.bson.BsonValue;
import org.bson.ByteBuf;
import org.bson.Document;
import org.bson.RawBsonDocument;
import org.bson.codecs.BsonDocumentCodec;
import org.bson.codecs.DecoderContext;
import org.bson.codecs.EncoderContext;
import org.bson.conversions.Bson;
import org.bson.io.BasicOutputBuffer;
import org.bson.io.BsonInput;
import org.bson.types.ObjectId;
import org.jboss.logging.Logger;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import com.mongodb.client.FindIterable;
import static ai.labs.eddi.engine.model.Context.ContextType.valueOf;
import static ai.labs.eddi.engine.memory.model.ConversationState.ENDED;

/**
 * MongoDB implementation of {@link IConversationMemoryStore}.
 * <p>
 * {@code DataStoreProducers} picks this store or
 * {@code PostgresConversationMemoryStore} by {@code eddi.datastore.type}.
 *
 * @author ginccc
 */
@ApplicationScoped
@DefaultBean
public class ConversationMemoryStore implements IConversationMemoryStore, IResourceStore<ConversationMemorySnapshot> {
    private static final Logger LOGGER = Logger.getLogger(ConversationMemoryStore.class);
    private static final String CONVERSATION_COLLECTION = "conversationmemories";
    private static final String OBJECT_ID = "_id";
    private static final String KEY_CONTEXT = "context";
    private static final String KEY_TYPE = "type";
    private static final String KEY_VALUE = "value";
    private static final String KEY_SECRET = "secret";
    private static final String KEY_AGENT_ID = "agentId";
    private static final String KEY_AGENT_VERSION = "agentVersion";
    private static final String KEY_COMPATIBILITY_GENERATION = "compatibilityGeneration";
    private static final String KEY_END_REASON = "endReason";
    private static final String KEY_CONVERSATION_STATE = "conversationState";
    private static final String KEY_USER_ID = "userId";
    private static final String KEY_ENVIRONMENT = "environment";
    /** Computed by the listing projection; never stored. */
    private static final String KEY_STEP_COUNT = "stepCount";
    private static final String KEY_STEP_VERSIONS = "stepVersions";
    /** Computed by the activity projection; never stored. */
    private static final String KEY_LAST_INTERACTION = "lastInteraction";
    /**
     * Optimistic-concurrency revision — see
     * {@link ConversationMemorySnapshot#getRevision()}.
     */
    private static final String KEY_REVISION = "_rev";
    /**
     * The revision created by the last full-document (history-rewriting) write —
     * see {@link ConversationMemorySnapshot#getHistoryRevision()}.
     */
    private static final String KEY_HISTORY_REVISION = "_histRev";
    /**
     * The highest cluster fencing token a write of this document carried — see
     * {@link ConversationMemorySnapshot#getFence()}. Absent on documents only ever
     * written in single-node mode.
     */
    private static final String KEY_FENCE = "_fence";
    private static final String KEY_A2A_PEER = "a2aPeer";
    private static final String KEY_CONVERSATION_STEPS = "conversationSteps";
    /** The self-continuation outbox record — see {@link PendingContinuation}. */
    private static final String KEY_PENDING_CONTINUATION = "pendingContinuation";
    /** What was withdrawn — see {@link ContinuationWithdrawal}. */
    private static final String KEY_CONTINUATION_WITHDRAWAL = "continuationWithdrawal";
    private static final String KEY_CONTINUATION_WITHDRAWAL_VERSION = KEY_CONTINUATION_WITHDRAWAL + ".version";
    private static final String KEY_PENDING_CONTINUATION_DECIDED_AT = KEY_PENDING_CONTINUATION + ".decidedAt";
    private static final String KEY_PENDING_CONTINUATION_SWEEP_AT = KEY_PENDING_CONTINUATION + ".sweepAt";
    private static final String KEY_PENDING_CONTINUATION_SWEEP_ATTEMPTS = KEY_PENDING_CONTINUATION + ".sweepAttempts";
    /**
     * The sweep's index. Named apart from the {@code decidedAt} index an earlier
     * build of #1180 created, which ordered failing records in front of the rest.
     */
    static final String PENDING_CONTINUATION_INDEX = "idx_pending_continuation_sweep";
    private static final String KEY_CONVERSATION_OUTPUTS = "conversationOutputs";
    private static final String KEY_REDO_CACHE = "redoCache";
    /**
     * The totals the tail read computes on the server; never stored, and removed
     * from the document before it is decoded.
     */
    private static final String KEY_TAIL_TOTALS = "__eddiTailTotals";
    /**
     * Pending-batch fields that only resume reads: the frozen LLM transcript, the
     * gating assistant message, the running trace, the batch fingerprint and the
     * plan nonce. Neither the simple projection (an allow-list without them) nor
     * the approver projection (which nulls them) serves or reads any of them, so
     * the reads behind those projections leave them on the server — see
     * {@link ConversationMemoryTail}. Each call's raw arguments are read: what an
     * approver is shown is derived from them.
     */
    private static final List<String> RESUME_ONLY_BATCH_FIELDS = List.of("hitlPendingToolCalls.chatTranscriptJson",
            "hitlPendingToolCalls.gatingAssistantMessageJson", "hitlPendingToolCalls.traceSoFar", "hitlPendingToolCalls.fingerprint",
            "hitlPendingToolCalls.planNonce");
    /**
     * Keys the append path handles with a dedicated operator, so they must not also
     * be {@code $set} or {@code $unset}: the two step/output arrays are pushed to,
     * {@code _rev} is incremented, and {@code _id} is the filter (MongoDB refuses
     * to update it). {@code continuationWithdrawal} is left as it is stored: only a
     * withdrawal writes it.
     */
    private static final Set<String> APPEND_HANDLED_KEYS = Set.of(OBJECT_ID, KEY_REVISION, KEY_HISTORY_REVISION,
            KEY_CONVERSATION_STEPS, KEY_CONVERSATION_OUTPUTS, KEY_FENCE, KEY_CONTINUATION_WITHDRAWAL);
    /**
     * States a say turn's append must never be applied over — see
     * {@link #appendPreconditions(long)}.
     */
    private static final List<String> NON_APPENDABLE_STATES = List.of(ENDED.name(),
            ConversationState.AWAITING_HUMAN.name(), ConversationState.IN_PROGRESS.name());
    /**
     * How many times an append re-applies itself on a newer revision before giving
     * up and reporting the conflict. Bounded rather than unbounded so a
     * pathological write-storm on one conversation cannot pin a pipeline thread;
     * the loop only repeats when another writer commits between this attempt's
     * filter and its write, which needs a genuinely concurrent writer each time.
     */
    private static final int MAX_APPEND_ATTEMPTS = 5;
    private final MongoCollection<Document> conversationCollectionDocument;
    private final MongoCollection<ConversationMemorySnapshot> conversationCollectionObject;

    @Inject
    public ConversationMemoryStore(MongoDatabase database) {
        // Read from the primary, named explicitly whatever the client default: every
        // turn loads the conversation it is about to write: a load from a lagging
        // secondary missed the turn just before it, so a conversation just created
        // was "not found", or a turn ran on a snapshot without the previous turn and
        // its write then put back the properties that turn had changed. Writes go to
        // the primary anyway; this makes the reads that decide them see what it holds.
        MongoDatabase primary = database.withReadPreference(ReadPreference.primary());
        this.conversationCollectionDocument = primary.getCollection(CONVERSATION_COLLECTION, Document.class);
        this.conversationCollectionObject = primary.getCollection(CONVERSATION_COLLECTION, ConversationMemorySnapshot.class);
        conversationCollectionDocument.createIndex(Indexes.ascending(KEY_CONVERSATION_STATE));
        conversationCollectionDocument.createIndex(Indexes.ascending(KEY_AGENT_ID));
        conversationCollectionDocument.createIndex(Indexes.ascending(KEY_AGENT_VERSION));
        // owner-scoped pending-approvals inbox: filter by (state, userId) in-query
        conversationCollectionDocument.createIndex(Indexes.ascending(KEY_CONVERSATION_STATE, "userId"));
        // The conversation listing's state filter reads the ids in one state off this
        // index alone (a covered query): the plain state index would fetch every
        // matching conversation document just to read its _id.
        conversationCollectionDocument.createIndex(Indexes.ascending(KEY_CONVERSATION_STATE, OBJECT_ID));
    }

    /**
     * Where the sweep's index is built: a virtual thread, started by the first
     * sweep read, so neither the first boot of an upgrade nor anything that merely
     * constructs the store waits for a scan of the whole collection.
     */
    Consumer<Runnable> indexBuildLauncher = task -> Thread.ofVirtual().name("mongo-pending-continuation-index").start(task);
    private final AtomicBoolean pendingContinuationIndexBuildStarted = new AtomicBoolean();
    private volatile boolean pendingContinuationIndexReady;

    /**
     * The continuation recovery sweep's index (#1180). Sparse: only a conversation
     * whose latest step decided to continue — and whose record no sweep has handled
     * yet — carries {@code pendingContinuation.sweepAt}, so the index holds the
     * jobs in flight and nothing else, and the sweep's range read never touches the
     * rest of the collection. Ordered by {@code sweepAt}, the record's place in the
     * sweep's queue, so a record a sweep moved back after a failure is read after
     * the ones already waiting. Built after the constructor returns: it arrived
     * after the collection held production data, and the build scans all of it
     * once. Until it exists the sweep reads nothing.
     */
    void buildPendingContinuationIndex() {
        try {
            conversationCollectionDocument.createIndex(Indexes.ascending(KEY_PENDING_CONTINUATION_SWEEP_AT),
                    new IndexOptions().sparse(true).name(PENDING_CONTINUATION_INDEX));
            pendingContinuationIndexReady = true;
        } catch (RuntimeException e) {
            // The next sweep tries again.
            pendingContinuationIndexBuildStarted.set(false);
            LOGGER.warnf("Could not build the index %s (%s); continuation crash recovery waits for it and "
                    + "the next sweep retries (docs/long-jobs.md#crash-recovery).", PENDING_CONTINUATION_INDEX, e.getMessage());
        }
    }

    @Override
    public String storeConversationMemorySnapshot(ConversationMemorySnapshot snapshot) throws IResourceStore.ResourceStoreException {
        stamp(snapshot);
        IConversationMemoryStore.carryQueuePlace(this, snapshot);
        String conversationId = snapshot.getConversationId();
        if (conversationId != null) {
            if (isPureAppend(snapshot)) {
                appendConversationSteps(snapshot);
                return conversationId;
            }
            long expectedRevision = snapshot.getRevision();
            // The revision the write creates. Set BEFORE the replace, because
            // replaceOne serializes the snapshot as-is — the stored _rev has to be the
            // new one, or every subsequent write would match the same revision and the
            // guard would never fire.
            snapshot.setRevision(expectedRevision + 1);
            long loadedHistoryRevision = snapshot.getHistoryRevision();
            // A full-document write rewrites the history (or may), so it records itself as
            // the latest rewrite. An append in flight elsewhere reads this to learn that
            // re-applying its push would no longer land on the history it was built on.
            snapshot.setHistoryRevision(expectedRevision + 1);
            Long loadedFence = snapshot.getFence();
            snapshot.setFence(snapshot.effectiveFence());
            // No upsert on purpose: a missing document means the conversation was
            // deleted while the turn was running (GDPR erasure, retention sweep).
            // Ignoring matchedCount discarded the turn's memory silently and still
            // returned a normal response to the caller — surface the conflict instead.
            if (!replaceKeepingFence(fullReplaceFilter(conversationId, expectedRevision, snapshot), snapshot)) {
                // Restore the revision so the caller's snapshot still describes the
                // document it was derived from — a retry must re-present the revision
                // it actually loaded, not the one this attempt failed to create.
                snapshot.setRevision(expectedRevision);
                snapshot.setHistoryRevision(loadedHistoryRevision);
                snapshot.setFence(loadedFence);
                throw conversationNotWritten(conversationId, expectedRevision, snapshot.getFenceToken());
            }
            snapshot.setPersistedStepCount(snapshot.getConversationSteps().size());
        } else {
            snapshot.setId(new ObjectId().toString());
            // A fresh conversation starts at revision 1, so a legacy-shaped document
            // (no _rev, read as UNVERSIONED_REVISION) can never be mistaken for one.
            snapshot.setRevision(ConversationMemorySnapshot.UNVERSIONED_REVISION + 1);
            snapshot.setHistoryRevision(ConversationMemorySnapshot.UNVERSIONED_REVISION + 1);
            // org-stamped: storeConversationMemorySnapshot stamps the snapshot first
            conversationCollectionObject.insertOne(snapshot);
            snapshot.setPersistedStepCount(snapshot.getConversationSteps().size());
        }

        return snapshot.getConversationId();
    }

    @Override
    public boolean storeConversationMemorySnapshotIfState(ConversationMemorySnapshot snapshot, ConversationState expectedState)
            throws IResourceStore.ResourceStoreException {
        stamp(snapshot);
        IConversationMemoryStore.carryQueuePlace(this, snapshot);
        String conversationId = snapshot.getConversationId();
        if (conversationId == null || expectedState == null) {
            // A conditional store only makes sense against an existing document with a
            // known expected state. expectedState can now be null when the caller
            // derives it from a live lookup (say-path preTurnPersistedState, undo/redo
            // loaded state) and the document was deleted concurrently — treat that as a
            // CAS miss (discard) rather than NPE on expectedState.name().
            return false;
        }
        long expectedRevision = snapshot.getRevision();
        var filter = Filters.and(
                revisionFilter(conversationId, expectedRevision),
                Filters.eq(KEY_CONVERSATION_STATE, expectedState.name()));
        // Atomic compare-and-store on BOTH arbiters: replaces the whole document
        // (including its new state) only while the persisted state still equals
        // expectedState AND nothing has written the document since this snapshot was
        // loaded. The state half keeps a concurrent terminal writer
        // (ENDED/EXECUTION_INTERRUPTED) from being overwritten; the revision half keeps
        // a concurrent NON-terminal writer — a say turn that appended a step while an
        // undo was in flight — from being overwritten too, which the state filter alone
        // cannot see because both writers leave the same state behind.
        long loadedHistoryRevision = snapshot.getHistoryRevision();
        Long loadedFence = snapshot.getFence();
        snapshot.setRevision(expectedRevision + 1);
        snapshot.setHistoryRevision(expectedRevision + 1);
        snapshot.setFence(snapshot.effectiveFence());
        if (!replaceKeepingFence(filter, snapshot)) {
            snapshot.setRevision(expectedRevision);
            snapshot.setHistoryRevision(loadedHistoryRevision);
            snapshot.setFence(loadedFence);
            // A6: a miss caused by the fence is not "a concurrent writer moved the
            // state" — another node holds the conversation now, and this write must be
            // dead-lettered like any other fenced write, not silently discarded.
            throwIfFenced(conversationId, snapshot.getFenceToken());
            return false;
        }
        snapshot.setPersistedStepCount(snapshot.getConversationSteps().size());
        return true;
    }

    /**
     * How often a full-document write re-tries after it missed only because a newer
     * lease holder raised {@code _fence} since the document was loaded.
     */
    private static final int MAX_FENCE_ADOPTIONS = 3;

    /**
     * Replaces the document under {@code filter} without ever moving its
     * {@code _fence} backwards (A4).
     * <p>
     * {@code replaceOne} writes the snapshot's {@code _fence} verbatim, which is
     * the value loaded with the document (raised to the write's own token, if it
     * has one). A raise by a newer lease holder does not move {@code _rev}, so an
     * unfenced writer — a degraded-mode turn, a schedule carrying properties, an
     * undo outside the coordinator — that loaded before the raise used to pass the
     * revision guard and put the old fence back, after which the stale holder the
     * raise had shut out could write again. So the filter also requires that the
     * stored fence is not above the one being written; on a miss caused by exactly
     * that, the write adopts the stored fence and tries again — a {@code $max} in
     * two steps, which {@code replaceOne} cannot express in one. Only an unfenced
     * write can miss this way: a fenced one writes at least its own token, and a
     * higher stored fence refuses it through {@link #withFence} anyway.
     *
     * @return whether the document was replaced; {@code false} leaves the reason to
     *         the caller (the snapshot then carries the fence of the last attempt)
     */
    private boolean replaceKeepingFence(Bson filter, ConversationMemorySnapshot snapshot) {
        Long fenceToken = snapshot.getFenceToken();
        for (int attempt = 0;; attempt++) {
            Bson guarded = Filters.and(withFence(filter, fenceToken), fenceNotAbove(snapshot.getFence()),
                    withdrawalNotAbove(snapshot.getContinuationWithdrawal()));
            // replaceOne drops every field the snapshot lacks, and the A2A peer mark may
            // have been set since it was loaded: miss on a marked document instead.
            boolean marked = Boolean.TRUE.equals(snapshot.getA2aPeer());
            // org-stamped: both callers stamp the snapshot first
            var result = conversationCollectionObject.replaceOne(
                    scoped(marked ? guarded : Filters.and(guarded, Filters.ne(KEY_A2A_PEER, true))), snapshot);
            if (result.getMatchedCount() > 0) {
                return true;
            }
            if (!marked && isA2aPeer(snapshot.getConversationId())) {
                snapshot.setA2aPeer(Boolean.TRUE);
                // Not a fence adoption: does not use up one of those attempts.
                attempt--;
                continue;
            }
            if (adoptNewerWithdrawal(snapshot, storedWithdrawal(snapshot.getConversationId()))) {
                // A cancel landed since the load. It must not fail this write, and this
                // write must not undo it: keep what it recorded and try again.
                attempt--;
                continue;
            }
            if (fenceToken != null || attempt >= MAX_FENCE_ADOPTIONS) {
                return false;
            }
            Long storedFence = storedFence(snapshot.getConversationId());
            if (storedFence == null || (snapshot.getFence() != null && storedFence <= snapshot.getFence())) {
                // Not the fence: the revision, the state or the document itself.
                return false;
            }
            snapshot.setFence(storedFence);
        }
    }

    /**
     * The document's {@code _fence} is absent or not above {@code written}, so
     * writing {@code written} does not lower it.
     */
    static Bson fenceNotAbove(Long written) {
        if (written == null) {
            return Filters.or(Filters.exists(KEY_FENCE, false), Filters.eq(KEY_FENCE, null));
        }
        return Filters.or(Filters.exists(KEY_FENCE, false), Filters.eq(KEY_FENCE, null), Filters.lte(KEY_FENCE, written));
    }

    /**
     * The stored withdrawal is absent or not newer than the one a write carries, so
     * the write neither lowers it nor brings back a decision it withdrew.
     */
    private static Bson withdrawalNotAbove(ContinuationWithdrawal loaded) {
        Bson absent = Filters.eq(KEY_CONTINUATION_WITHDRAWAL_VERSION, null);
        return loaded == null ? absent : Filters.or(absent, Filters.lte(KEY_CONTINUATION_WITHDRAWAL_VERSION, loaded.version()));
    }

    /**
     * Takes a stored withdrawal newer than the loaded one into {@code snapshot},
     * and drops the snapshot's pending continuation when it covers it.
     *
     * @return whether the snapshot changed, so a write that missed may be retried
     */
    private static boolean adoptNewerWithdrawal(ConversationMemorySnapshot snapshot, ContinuationWithdrawal stored) {
        ContinuationWithdrawal loaded = snapshot.getContinuationWithdrawal();
        if (stored == null || loaded != null && stored.version() <= loaded.version()) {
            return false;
        }
        snapshot.setContinuationWithdrawal(stored);
        if (stored.covers(snapshot.getPendingContinuation())) {
            snapshot.setPendingContinuation(null);
        }
        return true;
    }

    private ContinuationWithdrawal storedWithdrawal(String conversationId) {
        Document stored = conversationCollectionDocument.find(scoped(Filters.eq(OBJECT_ID, new ObjectId(conversationId))))
                .projection(new Document(KEY_CONTINUATION_WITHDRAWAL, 1)).first();
        return stored != null ? continuationWithdrawalOf(stored.get(KEY_CONTINUATION_WITHDRAWAL)) : null;
    }

    private static ContinuationWithdrawal continuationWithdrawalOf(Object value) {
        if (!(value instanceof Document stored)) {
            return null;
        }
        List<String> withdrawn = new ArrayList<>();
        if (stored.get("withdrawn") instanceof List<?> ids) {
            ids.forEach(id -> withdrawn.add(String.valueOf(id)));
        }
        return new ContinuationWithdrawal(longOrUnversioned(stored.get("epoch")), longOrUnversioned(stored.get("version")), withdrawn);
    }

    /**
     * The stored {@code _fence}, or {@code null} when absent or the document is
     * gone.
     */
    private Long storedFence(String conversationId) {
        Document stored = conversationCollectionDocument.find(scoped(Filters.eq(OBJECT_ID, new ObjectId(conversationId))))
                .projection(new Document(KEY_FENCE, 1)).first();
        return stored != null && stored.get(KEY_FENCE) instanceof Number fence ? fence.longValue() : null;
    }

    /**
     * Throws {@link ConversationFencedException} when a write carrying
     * {@code fenceToken} missed because a newer lease holder raised the fence.
     */
    private void throwIfFenced(String conversationId, Long fenceToken) throws ConversationFencedException {
        if (fenceToken == null) {
            return;
        }
        Long storedFence = storedFence(conversationId);
        if (storedFence != null && storedFence > fenceToken) {
            throw new ConversationFencedException(conversationId, fenceToken, storedFence);
        }
    }

    /**
     * The revision guard of a full-document write, plus: never over a stored
     * {@code ENDED} unless this write ends the conversation itself.
     * <p>
     * {@link #setConversationState} ends a conversation with a narrow {@code $set}
     * that leaves {@code _rev} alone, so the revision filter cannot see it. A turn
     * that was already running when the conversation was ended — a rerun, or any
     * memory whose append baseline is unknown and therefore takes this path — would
     * otherwise replace the whole document, terminal state included, and bring the
     * conversation back to READY with post-termination side effects. The append
     * path has refused this from the start ({@link #appendPreconditions}); this is
     * the same rule for the other write shape. {@code $ne} also matches a document
     * with no state field, so legacy documents stay writable.
     */
    private static Bson fullReplaceFilter(String conversationId, long expectedRevision, ConversationMemorySnapshot snapshot) {
        Bson revision = revisionFilter(conversationId, expectedRevision);
        if (snapshot.getConversationState() == ENDED) {
            return revision;
        }
        return Filters.and(revision, Filters.ne(KEY_CONVERSATION_STATE, ENDED.name()));
    }

    /**
     * Whether this write only <em>adds</em> steps to the document it was derived
     * from, which is what every ordinary conversation turn does.
     * <p>
     * All three conditions matter:
     * <ul>
     * <li>the snapshot knows the persisted step count — so it came from a load
     * whose steps and outputs agreed, and was not rewritten by an undo or a redo
     * (both reset the count; see
     * {@code ConversationMemory.forgetPersistedStepCount})</li>
     * <li>steps and outputs are still in step with each other, so one count
     * identifies the new tail of both</li>
     * <li>the count grew — a rerun re-executes the current step without starting a
     * new one, so it lands here with no growth and takes the full-document replace,
     * which is the only shape that can persist a change to an existing step</li>
     * </ul>
     * <p>
     * <b>What leaving the prefix untouched rests on — a convention, not a type.</b>
     * The memory API makes writing to an earlier step awkward:
     * {@code IConversationStepStack.get}/{@code peek} return
     * {@code IConversationStep}, which has no {@code storeData}; only
     * {@code getCurrentStep()} returns an {@code IWritableConversationStep}. It
     * does not make it impossible: the {@code IData} those steps hand out has
     * setters, their {@code getConversationOutput()} is a mutable map, and so is
     * every entry of {@code getConversationOutputs()}. No production code mutates a
     * prior step today — the readers (InputParserTask, MemoryItemConverter, the
     * behavior-rule matchers, PropertySetterTask, ConversationHistoryBuilder,
     * ConversationSummarizer, ContextualToolsProvider) only read, and
     * LifecycleManager's strict-write handling touches the current step only. A
     * future caller that did would have its change dropped on the next append,
     * which is why this is written down here.
     */
    private static boolean isPureAppend(ConversationMemorySnapshot snapshot) {
        int baseline = snapshot.getPersistedStepCount();
        int steps = snapshot.getConversationSteps().size();
        int outputs = snapshot.getConversationOutputs().size();
        return baseline >= 0 && steps == outputs && steps > baseline;
    }

    /**
     * Persists a pure-append turn by pushing only the new steps and outputs,
     * instead of shipping and rewriting the entire document.
     * <p>
     * <b>Why this exists.</b> Conversations on a production 5.x database average
     * 410 KB, so appending one step used to send 410 KB over the wire, rewrite the
     * whole document and put the whole document in the oplog — per turn. That same
     * whole-document cost is what made the 6.x startup migration take 24 minutes on
     * that database.
     * <p>
     * <b>It is also the repair for a lost update.</b> Because the operation only
     * adds to the tail, a revision conflict can be retried rather than reported:
     * reload the revision, re-apply the same push on top of whatever the winner
     * wrote, and both turns survive. That is not available to a full-document
     * replace, whose "retry" would be the overwrite this whole change exists to
     * prevent.
     * <p>
     * <b>The field set is derived, not listed.</b> Everything the snapshot encodes
     * is {@code $set}, and every key of
     * {@link ConversationMemorySnapshot#TOP_LEVEL_KEYS} it did NOT encode is
     * {@code $unset} — so the non-array part of the document ends up exactly as
     * {@code replaceOne} would have left it, including fields the turn cleared to
     * null (the HITL bookmark, every time {@code clearStaleToolPauseState} runs). A
     * hand-written field list here would silently stop persisting the next field
     * somebody adds, which would be a worse bug than the one this fixes.
     */
    private void appendConversationSteps(ConversationMemorySnapshot snapshot) throws IResourceStore.ResourceStoreException {
        String conversationId = snapshot.getConversationId();
        int baseline = snapshot.getPersistedStepCount();
        int totalSteps = snapshot.getConversationSteps().size();
        // The revision this turn was LOADED at. Kept apart from the per-attempt
        // revision
        // below: it is what the retry precondition compares against, and it is what a
        // conflict report must name.
        final long loadedRevision = snapshot.getRevision();
        final Long fenceToken = snapshot.getFenceToken();
        RawAppendUpdate append = rawAppendUpdate(encodeWithTailOnlyRaw(snapshot, baseline), fenceToken);
        RawBsonDocument update = append.update();
        // What the append adds to whatever document it lands on, for the size re-check
        // of a merged append.
        Long maxDocumentBytes = snapshot.getMaxDocumentBytes();
        long tailBytes = append.tailBytes();

        long attemptRevision = loadedRevision;
        for (int attempt = 1;; attempt++) {
            Bson preconditions = Filters.and(revisionFilter(conversationId, attemptRevision), appendPreconditions(loadedRevision));
            if (snapshot.getPendingContinuation() != null) {
                // Only a turn that decided to continue can bring a withdrawn decision back.
                preconditions = Filters.and(preconditions, withdrawalNotAbove(snapshot.getContinuationWithdrawal()));
            }
            var filter = withFence(preconditions, fenceToken);
            var result = conversationCollectionDocument.updateOne(scoped(filter), update);
            if (result.getMatchedCount() > 0) {
                if (attemptRevision == loadedRevision) {
                    snapshot.setRevision(loadedRevision + 1);
                    snapshot.setPersistedStepCount(totalSteps);
                } else {
                    markMerged(snapshot, loadedRevision);
                }
                return;
            }
            boolean sizeBound = maxDocumentBytes != null && maxDocumentBytes > 0;
            var projection = new Document(KEY_REVISION, 1).append(KEY_HISTORY_REVISION, 1).append(KEY_CONVERSATION_STATE, 1)
                    .append(KEY_FENCE, 1).append(KEY_CONTINUATION_WITHDRAWAL, 1);
            if (sizeBound) {
                projection.append(KEY_STORED_SIZE, new Document("$bsonSize", "$$ROOT"));
            }
            var stored = conversationCollectionDocument.find(scoped(Filters.eq(OBJECT_ID, new ObjectId(conversationId)))).projection(projection)
                    .first();
            if (stored == null) {
                // Gone, not contended — there is nothing to append to.
                throw conversationNotWritten(conversationId, loadedRevision, null);
            }
            if (fenceToken != null && stored.get(KEY_FENCE) instanceof Number storedFence && storedFence.longValue() > fenceToken) {
                // A newer lease holder has written: this is a zombie write. Never retried.
                throw new ConversationFencedException(conversationId, fenceToken, storedFence.longValue());
            }
            long storedRevision = longOrUnversioned(stored.get(KEY_REVISION));
            long storedHistoryRevision = longOrUnversioned(stored.get(KEY_HISTORY_REVISION));
            Object storedState = stored.get(KEY_CONVERSATION_STATE);
            if (storedHistoryRevision > loadedRevision || isNonAppendableState(storedState)) {
                // The winner did not merely append: it rewrote the history (an undo, a
                // redo, a rerun, a HITL pause or resume commit) or moved the conversation
                // into a state a say turn must never overwrite (ENDED, AWAITING_HUMAN,
                // IN_PROGRESS). Re-applying our $set/$unset on top of that would erase a
                // pending approval, resurrect an ended conversation, or push our step
                // after a history it was never an answer to. Refuse and report.
                throw new ConcurrentConversationModificationException(conversationId, loadedRevision);
            }
            if (attempt >= MAX_APPEND_ATTEMPTS) {
                LOGGER.warnf("Gave up appending the turn of conversation %s after %d attempts (loaded revision %d, now %d)",
                        LogSanitizer.sanitize(conversationId), attempt, loadedRevision, storedRevision);
                throw new ConcurrentConversationModificationException(conversationId, loadedRevision);
            }
            if (sizeBound && stored.get(KEY_STORED_SIZE) instanceof Number storedSize) {
                // The size guard checked the history this turn loaded plus its tail; the
                // retry lands the tail on the winner's longer document. Re-checked against
                // the document as it stands at storedRevision, and the retry is bound to
                // that revision: a further write in between misses and is checked again.
                long merged = storedSize.longValue() + tailBytes;
                if (merged > maxDocumentBytes) {
                    throw new ConversationTooLargeException(conversationId, merged, maxDocumentBytes);
                }
            }
            if (adoptNewerWithdrawal(snapshot, continuationWithdrawalOf(stored.get(KEY_CONTINUATION_WITHDRAWAL)))) {
                // A cancel landed since the load: the turn is stored all the same, without
                // the continuation the cancel withdrew.
                update = rawAppendUpdate(encodeWithTailOnlyRaw(snapshot, baseline), fenceToken).update();
            }
            // Every write since our load was itself an append, so our history is still a
            // prefix of the stored one: re-apply the SAME push after the winner's steps.
            // The $set fields stay last-writer-wins, which is the pre-existing semantics.
            LOGGER.debugf("Retrying the append for conversation %s: revision moved from %d to %d",
                    LogSanitizer.sanitize(conversationId), attemptRevision, storedRevision);
            attemptRevision = storedRevision;
        }
    }

    /**
     * Conditions every append attempt must meet besides the revision, evaluated in
     * the same atomic filter so there is no check-then-act window.
     * <ul>
     * <li><b>No history rewrite since the load.</b> Every full-document write
     * stamps {@code _histRev} with the revision it creates; appends leave it alone.
     * So {@code _histRev <= loadedRevision} holds exactly when every write since
     * this turn loaded was an append — the only case in which pushing our tail
     * after the winner's is correct.</li>
     * <li><b>A state a say turn may complete over.</b> Never AWAITING_HUMAN (a
     * pause another instance committed — overwriting it erases the approval while
     * its timeout stays armed), IN_PROGRESS (a resume is running) or ENDED. The
     * narrow {@code setConversationState(ENDED)} does not bump the revision, so
     * without this an in-flight turn on another instance would resurrect an ended
     * conversation.</li>
     * </ul>
     */
    private static Bson appendPreconditions(long loadedRevision) {
        return Filters.and(
                Filters.or(Filters.lte(KEY_HISTORY_REVISION, loadedRevision), Filters.exists(KEY_HISTORY_REVISION, false)),
                Filters.nin(KEY_CONVERSATION_STATE, NON_APPENDABLE_STATES));
    }

    /**
     * Adds the fencing condition to a write filter: the document must not carry a
     * fencing token newer than the one this write carries. {@code null} (single
     * node, or a degraded-mode turn) adds nothing — today's filter, unchanged.
     */
    static Bson withFence(Bson filter, Long fenceToken) {
        if (fenceToken == null) {
            return filter;
        }
        return Filters.and(filter, Filters.or(Filters.exists(KEY_FENCE, false), Filters.lte(KEY_FENCE, fenceToken)));
    }

    /**
     * Projected size of the stored document on an append retry; never a stored
     * field.
     */
    private static final String KEY_STORED_SIZE = "_storedSize";

    /** The encoded size of {@code document}, in bytes. */
    private static long bsonSize(BsonDocument document) {
        return new RawBsonDocument(document, new BsonDocumentCodec()).getByteBuffer().remaining();
    }

    private static boolean isNonAppendableState(Object storedState) {
        return storedState != null && NON_APPENDABLE_STATES.contains(storedState.toString());
    }

    /**
     * After a retried (merged) append the document holds the winner's steps
     * followed by ours, but the live memory holds only ours. It must no longer
     * claim to mirror the document: leave the snapshot on the revision it was
     * LOADED at and forget the step baseline, so any further write from this memory
     * is refused as a conflict instead of silently erasing the winner's step.
     */
    private static void markMerged(ConversationMemorySnapshot snapshot, long loadedRevision) {
        snapshot.setRevision(loadedRevision);
        snapshot.setPersistedStepCount(ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT);
    }

    /**
     * Encodes the snapshot through the collection's own codec, so the append writes
     * byte-for-byte what {@code replaceOne} would have written for the same fields
     * — but with the two arrays swapped for their new tails first, so the stored
     * history is neither re-serialized nor re-sent.
     * <p>
     * Encoded once, to BSON bytes: the Jackson codec produces bytes and pipes them
     * into a {@code BsonBinaryWriter} as one copy, and {@link #rawAppendUpdate}
     * cuts the update out of those bytes. The update used to be built from a
     * {@link BsonDocument} tree of the same encoding, which the driver then walked
     * and serialised a second time.
     */
    RawBsonDocument encodeWithTailOnlyRaw(ConversationMemorySnapshot snapshot, int baseline) {
        var steps = snapshot.getConversationSteps();
        var outputs = snapshot.getConversationOutputs();
        snapshot.setConversationSteps(new ArrayList<>(steps.subList(baseline, steps.size())));
        snapshot.setConversationOutputs(new ArrayList<>(outputs.subList(baseline, outputs.size())));
        try {
            return new RawBsonDocument(snapshot, conversationCollectionObject.getCodecRegistry().get(ConversationMemorySnapshot.class));
        } finally {
            snapshot.setConversationSteps(steps);
            snapshot.setConversationOutputs(outputs);
        }
    }

    /**
     * The tree encoding the append used before {@link #encodeWithTailOnlyRaw}: kept
     * only so a test can prove both produce the same update.
     */
    BsonDocument encodeWithTailOnly(ConversationMemorySnapshot snapshot, int baseline) {
        var steps = snapshot.getConversationSteps();
        var outputs = snapshot.getConversationOutputs();
        snapshot.setConversationSteps(new ArrayList<>(steps.subList(baseline, steps.size())));
        snapshot.setConversationOutputs(new ArrayList<>(outputs.subList(baseline, outputs.size())));
        try {
            var codec = conversationCollectionObject.getCodecRegistry().get(ConversationMemorySnapshot.class);
            var writer = new BsonDocumentWriter(new BsonDocument());
            codec.encode(writer, snapshot, EncoderContext.builder().build());
            return writer.getDocument();
        } finally {
            snapshot.setConversationSteps(steps);
            snapshot.setConversationOutputs(outputs);
        }
    }

    /**
     * The update the append used to build from {@link #encodeWithTailOnly}, and the
     * tail size it computed from it: kept only for the comparison test.
     */
    static Bson treeAppendUpdate(BsonDocument encoded, Long fenceToken) {
        List<Bson> operations = new ArrayList<>();
        for (var field : encoded.entrySet()) {
            if (!APPEND_HANDLED_KEYS.contains(field.getKey())) {
                operations.add(Updates.set(field.getKey(), field.getValue()));
            }
        }
        for (String key : ConversationMemorySnapshot.TOP_LEVEL_KEYS) {
            if (!APPEND_HANDLED_KEYS.contains(key) && !KEY_A2A_PEER.equals(key) && !encoded.containsKey(key)) {
                operations.add(Updates.unset(key));
            }
        }
        operations.add(Updates.pushEach(KEY_CONVERSATION_STEPS, List.copyOf(encoded.getArray(KEY_CONVERSATION_STEPS))));
        operations.add(Updates.pushEach(KEY_CONVERSATION_OUTPUTS, List.copyOf(encoded.getArray(KEY_CONVERSATION_OUTPUTS))));
        operations.add(Updates.inc(KEY_REVISION, 1L));
        if (fenceToken != null) {
            operations.add(Updates.max(KEY_FENCE, fenceToken));
        }
        return Updates.combine(operations);
    }

    /** See {@link #treeAppendUpdate}. */
    static long treeTailBytes(BsonDocument encoded) {
        return bsonSize(new BsonDocument(KEY_CONVERSATION_STEPS, encoded.getArray(KEY_CONVERSATION_STEPS))
                .append(KEY_CONVERSATION_OUTPUTS, encoded.getArray(KEY_CONVERSATION_OUTPUTS)));
    }

    /**
     * An append's update document, and the size the pushed tails add to the
     * document they land on.
     */
    record RawAppendUpdate(RawBsonDocument update, long tailBytes) {
    }

    /**
     * The append's update, cut out of the snapshot's encoded bytes:
     * <ul>
     * <li>{@code $set} — every top-level element except
     * {@link #APPEND_HANDLED_KEYS}, copied verbatim (type, name and value bytes) in
     * encoding order;</li>
     * <li>{@code $unset} — every key of
     * {@link ConversationMemorySnapshot#TOP_LEVEL_KEYS} the encoding left out, in
     * that set's iteration order, valued {@code ""};</li>
     * <li>{@code $push} — {@code {$each: tail}} for the step and output arrays,
     * each array's bytes copied verbatim;</li>
     * <li>{@code $inc} {@code _rev} by {@code 1L}, and {@code $max} of
     * {@code _fence} when the write is fenced.</li>
     * </ul>
     * That is the field order, the operator order and the BSON types
     * {@code Updates.combine} produced for the same operations
     * ({@link #treeAppendUpdate}), so the server receives the same update and
     * leaves the same document behind. Nested content is copied, never decoded.
     */
    static RawAppendUpdate rawAppendUpdate(RawBsonDocument encoded, Long fenceToken) {
        ByteBuf source = encoded.getByteBuffer();
        byte[] bytes = new byte[source.remaining()];
        source.get(bytes);
        int stepsStart = -1;
        int stepsEnd = -1;
        int outputsStart = -1;
        int outputsEnd = -1;
        // Element boundaries of the fields to $set: [start, end) pairs.
        int[] setElements = new int[16];
        int setCount = 0;
        Set<String> present = new HashSet<>();
        try (BsonBinaryReader reader = new BsonBinaryReader(ByteBuffer.wrap(bytes))) {
            BsonInput input = reader.getBsonInput();
            reader.readStartDocument();
            while (true) {
                int elementStart = input.getPosition();
                BsonType type = reader.readBsonType();
                if (type == BsonType.END_OF_DOCUMENT) {
                    break;
                }
                String name = reader.readName();
                int valueStart = input.getPosition();
                reader.skipValue();
                int end = input.getPosition();
                if (!present.add(name)) {
                    // A tree keeps the last of two equal keys; copied verbatim, both would
                    // reach $set and the server would refuse the whole update.
                    throw new IllegalStateException("The encoded snapshot carries the top-level key '" + name
                            + "' twice; the append cannot $set it");
                }
                if (KEY_CONVERSATION_STEPS.equals(name)) {
                    requireArray(type);
                    stepsStart = valueStart;
                    stepsEnd = end;
                } else if (KEY_CONVERSATION_OUTPUTS.equals(name)) {
                    requireArray(type);
                    outputsStart = valueStart;
                    outputsEnd = end;
                } else if (!APPEND_HANDLED_KEYS.contains(name)) {
                    if (setCount * 2 + 2 > setElements.length) {
                        setElements = Arrays.copyOf(setElements, setElements.length * 2);
                    }
                    setElements[setCount * 2] = elementStart;
                    setElements[setCount * 2 + 1] = end;
                    setCount++;
                }
            }
        }
        if (stepsStart < 0 || outputsStart < 0) {
            // What BsonDocument.getArray answered for an absent key.
            throw new BsonInvalidOperationException("Document does not contain key "
                    + (stepsStart < 0 ? KEY_CONVERSATION_STEPS : KEY_CONVERSATION_OUTPUTS));
        }

        BasicOutputBuffer out = new BasicOutputBuffer(bytes.length + 256);
        int documentStart = out.getPosition();
        out.writeInt32(0);
        if (setCount > 0) {
            int operatorStart = startOperator(out, "$set");
            for (int i = 0; i < setCount; i++) {
                out.writeBytes(bytes, setElements[i * 2], setElements[i * 2 + 1] - setElements[i * 2]);
            }
            endDocument(out, operatorStart);
        }
        int unsetStart = -1;
        for (String key : ConversationMemorySnapshot.TOP_LEVEL_KEYS) {
            // The A2A peer mark is only ever set: a turn loaded before it must not
            // remove it.
            if (!APPEND_HANDLED_KEYS.contains(key) && !KEY_A2A_PEER.equals(key) && !present.contains(key)) {
                if (unsetStart < 0) {
                    unsetStart = startOperator(out, "$unset");
                }
                // Updates.unset(key) is {key: ""}.
                out.writeByte(BsonType.STRING.getValue());
                out.writeCString(key);
                out.writeString("");
            }
        }
        if (unsetStart >= 0) {
            endDocument(out, unsetStart);
        }
        int pushStart = startOperator(out, "$push");
        writeEach(out, KEY_CONVERSATION_STEPS, bytes, stepsStart, stepsEnd);
        writeEach(out, KEY_CONVERSATION_OUTPUTS, bytes, outputsStart, outputsEnd);
        endDocument(out, pushStart);
        int incStart = startOperator(out, "$inc");
        out.writeByte(BsonType.INT64.getValue());
        out.writeCString(KEY_REVISION);
        out.writeInt64(1L);
        endDocument(out, incStart);
        if (fenceToken != null) {
            // $max: the stored fence only ever grows, whichever fenced writer lands last.
            int maxStart = startOperator(out, "$max");
            out.writeByte(BsonType.INT64.getValue());
            out.writeCString(KEY_FENCE);
            out.writeInt64(fenceToken);
            endDocument(out, maxStart);
        }
        endDocument(out, documentStart);

        // {conversationSteps: [...], conversationOutputs: [...]}: length prefix, two
        // array elements (type byte, name, terminator, value), document terminator.
        long tailBytes = 4L + 1 + KEY_CONVERSATION_STEPS.length() + 1 + (stepsEnd - stepsStart) + 1 + KEY_CONVERSATION_OUTPUTS.length() + 1
                + (outputsEnd - outputsStart) + 1;
        return new RawAppendUpdate(new RawBsonDocument(out.getInternalBuffer(), 0, out.getPosition()), tailBytes);
    }

    /**
     * What {@code BsonValue.asArray()} answered for a value of another type (a
     * {@code null} included): the step and output tails must be arrays, or the
     * copied {@code $each} would be malformed.
     */
    private static void requireArray(BsonType type) {
        if (type != BsonType.ARRAY) {
            throw new BsonInvalidOperationException(String.format("Value expected to be of type %s is of unexpected type %s", BsonType.ARRAY, type));
        }
    }

    /**
     * Writes {@code name: {} } up to its open body; returns where its length goes.
     */
    private static int startOperator(BasicOutputBuffer out, String name) {
        out.writeByte(BsonType.DOCUMENT.getValue());
        out.writeCString(name);
        int start = out.getPosition();
        out.writeInt32(0);
        return start;
    }

    /** Terminates the document whose length prefix sits at {@code start}. */
    private static void endDocument(BasicOutputBuffer out, int start) {
        out.writeByte(0);
        out.writeInt32(start, out.getPosition() - start);
    }

    /** {@code name: {$each: <array>}} with the array's encoded bytes. */
    private static void writeEach(BasicOutputBuffer out, String name, byte[] bytes, int arrayStart, int arrayEnd) {
        int start = startOperator(out, name);
        out.writeByte(BsonType.ARRAY.getValue());
        out.writeCString("$each");
        out.writeBytes(bytes, arrayStart, arrayEnd - arrayStart);
        endDocument(out, start);
    }

    private static long longOrUnversioned(Object value) {
        // Absent on a document written before the field existed.
        return value instanceof Number number ? number.longValue() : ConversationMemorySnapshot.UNVERSIONED_REVISION;
    }

    /**
     * Matches the conversation only while it still holds {@code expectedRevision}.
     * <p>
     * {@code UNVERSIONED_REVISION} needs the {@code $or}: a document written before
     * {@code _rev} existed has no such field, and MongoDB's {@code {_rev: 0}} does
     * not match a missing field. Without this, every pre-upgrade conversation's
     * next write would be refused as a phantom conflict.
     */
    private static Bson revisionFilter(String conversationId, long expectedRevision) {
        var idFilter = Filters.eq(OBJECT_ID, new ObjectId(conversationId));
        if (expectedRevision == ConversationMemorySnapshot.UNVERSIONED_REVISION) {
            return Filters.and(idFilter,
                    Filters.or(Filters.eq(KEY_REVISION, expectedRevision), Filters.exists(KEY_REVISION, false)));
        }
        return Filters.and(idFilter, Filters.eq(KEY_REVISION, expectedRevision));
    }

    /**
     * A zero-match write has exactly two causes, and they need different answers
     * from the caller, so tell them apart with one extra point-read of the id
     * alone: the document is gone (deleted mid-turn — nothing to retry against) or
     * it is there at a different revision (another writer committed first — a retry
     * from a fresh load can still land).
     */
    private IResourceStore.ResourceStoreException conversationNotWritten(String conversationId, long expectedRevision, Long fenceToken) {
        Document stored = conversationCollectionDocument
                .find(scoped(Filters.eq(OBJECT_ID, new ObjectId(conversationId))))
                .projection(new Document(OBJECT_ID, 1).append(KEY_FENCE, 1)).first();
        if (stored != null && fenceToken != null && stored.get(KEY_FENCE) instanceof Number storedFence
                && storedFence.longValue() > fenceToken) {
            return new ConversationFencedException(conversationId, fenceToken, storedFence.longValue());
        }
        boolean stillExists = stored != null;
        if (stillExists) {
            return new ConcurrentConversationModificationException(conversationId, expectedRevision);
        }
        return new IResourceStore.ResourceStoreException(
                "Conversation '" + conversationId + "' no longer exists — the turn was NOT persisted. "
                        + "The conversation document was deleted concurrently (e.g. erasure or retention cleanup).");
    }

    /**
     * Every filter and every leading {@code $match} on the conversation collection
     * goes through {@link OrgCollections#filter}: unchanged before the marker,
     * limited to the bound org after it (plan §8.3). That includes the re-reads
     * that explain a missed write, so another org's document reads as gone, not as
     * a concurrent modification.
     */
    private static Bson scoped(Bson filter) {
        return OrgCollections.filter(filter);
    }

    /**
     * Sets the snapshot's org to the bound org before any write, overwriting what
     * it carried (plan §6.4, §8.1). Every write path encodes the snapshot, so the
     * org lands on the document with the write itself: a full replace, an insert
     * and an append's {@code $set} alike. Without it, an append would
     * {@code $unset} the field, because {@code orgId} is one of
     * {@link ConversationMemorySnapshot#TOP_LEVEL_KEYS}.
     */
    private static void stamp(ConversationMemorySnapshot snapshot) {
        snapshot.setOrgId(OrgContext.require().value());
    }

    /**
     * Whether {@code conversationId} can name a document here at all. An id that is
     * not an ObjectId — a UUID from a PostgreSQL deployment, a typo, {@code xyz} —
     * names nothing: every lookup answers "not found" and every write to it is a
     * no-op, exactly like a well-formed id that does not exist. {@code new
     * ObjectId(id)} used to throw {@link IllegalArgumentException} for it instead,
     * which surfaced as a 400 on a GET and a 500 on a POST, while the PostgreSQL
     * store answered 404 for the same request (see {@code PostgresIds}).
     */
    static boolean isStorableId(String conversationId) {
        return conversationId != null && ObjectId.isValid(conversationId);
    }

    @Override
    public ConversationMemorySnapshot loadConversationMemorySnapshot(String conversationId) {
        if (!isStorableId(conversationId)) {
            return null;
        }
        return finishLoad(conversationId, conversationCollectionObject.find(scoped(new Document(OBJECT_ID, new ObjectId(conversationId)))).first());
    }

    /**
     * The full snapshot minus {@link #RESUME_ONLY_BATCH_FIELDS} — see
     * {@link IConversationMemoryStore#loadConversationMemorySnapshotForApprover}.
     */
    @Override
    public ConversationMemorySnapshot loadConversationMemorySnapshotForApprover(String conversationId) {
        if (!isStorableId(conversationId)) {
            return null;
        }
        return finishLoad(conversationId, conversationCollectionObject.find(scoped(new Document(OBJECT_ID, new ObjectId(conversationId))))
                .projection(Projections.exclude(RESUME_ONLY_BATCH_FIELDS)).first());
    }

    /**
     * One aggregation that sends the document without its history: the last step
     * and the last output, no redo cache, no resume-only batch fields — plus the
     * totals the current-step projection needs from what was left behind (step,
     * output and redo counts, and the spend entries' values for the conversation
     * cost), computed on the server. See {@link ConversationMemoryTail}.
     * <p>
     * A document that still stores a step under EDDI 5's {@code packages} key
     * (which the load's {@code @JsonAlias} reads, but these server-side expressions
     * do not) is loaded in full instead, so its cost is never under-counted.
     */
    @Override
    public ConversationMemoryTail loadConversationMemoryTail(String conversationId) {
        if (!isStorableId(conversationId)) {
            return null;
        }
        // org-scoped: tailPipeline leads with a scoped $match
        var document = conversationCollectionDocument.withDocumentClass(BsonDocument.class).aggregate(tailPipeline(new ObjectId(conversationId)))
                .first();
        if (document == null) {
            return null;
        }
        var totals = document.getDocument(KEY_TAIL_TOTALS);
        document.remove(KEY_TAIL_TOTALS);
        if (totals.getBoolean("legacySteps").getValue()) {
            var full = loadConversationMemorySnapshot(conversationId);
            return full == null ? null : ConversationMemoryTail.ofFullSnapshot(full);
        }
        var codec = conversationCollectionObject.getCodecRegistry().get(ConversationMemorySnapshot.class);
        var snapshot = finishLoad(conversationId, codec.decode(new BsonDocumentReader(document), DecoderContext.builder().build()));
        return ConversationMemoryTail.ofProjection(snapshot, totals.getNumber("steps").intValue(), totals.getNumber("outputs").intValue(),
                totals.getNumber("redo").intValue(), spendValues(totals.getArray("liveSpend")), spendValues(totals.getArray("redoSpend")));
    }

    private static List<Bson> tailPipeline(ObjectId conversationId) {
        String steps = "$" + KEY_CONVERSATION_STEPS;
        String outputs = "$" + KEY_CONVERSATION_OUTPUTS;
        String redoCache = "$" + KEY_REDO_CACHE;
        var totals = new Document("steps", new Document("$size", arrayOrEmpty(steps)))
                .append("outputs", new Document("$size", arrayOrEmpty(outputs)))
                .append("redo", new Document("$size", arrayOrEmpty(redoCache)))
                .append("liveSpend", spendValuesExpression(steps))
                .append("redoSpend", spendValuesExpression(redoCache))
                .append("legacySteps", new Document("$or", List.of(storesLegacySteps(steps), storesLegacySteps(redoCache))));
        // Only an array is cut down. Any other stored shape is left exactly as it is,
        // so it decodes — or fails to — the way the full load would.
        var set = new Document(KEY_TAIL_TOTALS, totals)
                .append(KEY_CONVERSATION_STEPS, lastElementIfArray(steps))
                .append(KEY_CONVERSATION_OUTPUTS, lastElementIfArray(outputs));
        var unset = new ArrayList<>(RESUME_ONLY_BATCH_FIELDS);
        unset.add(KEY_REDO_CACHE);
        return List.of(Aggregates.match(scoped(Filters.eq(OBJECT_ID, conversationId))), new Document("$set", set), new Document("$unset", unset));
    }

    private static Document arrayOrEmpty(String path) {
        return new Document("$cond", Arrays.asList(new Document("$isArray", path), path, List.of()));
    }

    private static Document lastElementIfArray(String path) {
        return new Document("$cond", Arrays.asList(new Document("$isArray", path), new Document("$slice", Arrays.asList(path, -1)), path));
    }

    /**
     * The {@code result} of every {@code audit:cost} and
     * {@code audit:discarded_cost} entry of the steps at {@code path}, in document
     * order (step, workflow, entry) — the order
     * {@code ConversationMemoryUtilities#conversationCost} sums them in, so the
     * Java-side sum is bit-identical. Unfiltered by type: the same
     * finite-non-negative-number test is applied in Java.
     */
    private static Document spendValuesExpression(String path) {
        var spendEntries = new Document("$filter", new Document("input", arrayOrEmpty("$$this.lifecycleTasks")).append("as", "entry")
                .append("cond", new Document("$in", Arrays.asList("$$entry.key",
                        List.of(MemoryKeys.AUDIT_COST, MemoryKeys.AUDIT_DISCARDED_COST, MemoryKeys.AUDIT_DELEGATED_COST)))));
        var perWorkflow = new Document("$map", new Document("input", spendEntries).append("as", "entry").append("in", "$$entry.result"));
        var perStep = new Document("$reduce", new Document("input", arrayOrEmpty("$$this.workflows")).append("initialValue", List.of())
                .append("in", new Document("$concatArrays", Arrays.asList("$$value", perWorkflow))));
        return new Document("$reduce", new Document("input", arrayOrEmpty(path)).append("initialValue", List.of())
                .append("in", new Document("$concatArrays", Arrays.asList("$$value", perStep))));
    }

    private static Document storesLegacySteps(String path) {
        return new Document("$anyElementTrue", List.of(new Document("$map", new Document("input", arrayOrEmpty(path)).append("as", "step")
                .append("in", new Document("$ne", Arrays.asList(new Document("$type", "$$step.packages"), "missing"))))));
    }

    /**
     * The spend values as the full load's Jackson decoding sees them: a number
     * stays a number (its {@code doubleValue()} is all the sum reads), anything
     * else is not one.
     */
    private static List<Object> spendValues(BsonArray values) {
        var spend = new ArrayList<Object>(values.size());
        for (BsonValue value : values) {
            spend.add(value instanceof BsonNumber number ? number.doubleValue() : null);
        }
        return spend;
    }

    /**
     * What every snapshot load does after the query: restore the typed context
     * entries and set the id.
     */
    private static ConversationMemorySnapshot finishLoad(String conversationId, ConversationMemorySnapshot memorySnapshot) {
        if (memorySnapshot == null) {
            return null;
        }

        for (var conversationStep : memorySnapshot.getConversationSteps()) {
            for (var aWorkflow : conversationStep.getWorkflows()) {
                for (var lifecycleTask : aWorkflow.getLifecycleTasks()) {
                    if (lifecycleTask.getKey().startsWith(KEY_CONTEXT)) {
                        var result = lifecycleTask.getResult();
                        if (result instanceof LinkedHashMap<?, ?>) {
                            @SuppressWarnings("unchecked")
                            var map = (LinkedHashMap<String, Object>) result;
                            // Degrade per entry: a context entry written without a "type",
                            // or with a ContextType a NEWER version knows and this one does
                            // not, must not fail the load of the WHOLE conversation. Leave
                            // the raw map in place and warn.
                            Object rawType = map.get(KEY_TYPE);
                            if (rawType == null) {
                                LOGGER.warnf("Conversation '%s': context entry '%s' has no '%s' field — left unconverted.",
                                        LogSanitizer.sanitize(conversationId), LogSanitizer.sanitize(lifecycleTask.getKey()), KEY_TYPE);
                                continue;
                            }
                            try {
                                var context = new Context(valueOf(rawType.toString()), map.get(KEY_VALUE));
                                // Keep the secret flag. A HITL resume may re-supply a secret only
                                // for a key the paused turn stored as one, and both the check
                                // (ConversationHitlService#validateResumeContext) and the injection
                                // (Conversation#injectResumeSecretContext) read it from this snapshot.
                                if (map.get(KEY_SECRET) instanceof Boolean secret) {
                                    context.setSecret(secret);
                                }
                                lifecycleTask.setResult(context);
                            } catch (IllegalArgumentException e) {
                                LOGGER.warnf("Conversation '%s': context entry '%s' has unknown %s '%s' — left unconverted.",
                                        LogSanitizer.sanitize(conversationId), LogSanitizer.sanitize(lifecycleTask.getKey()), KEY_TYPE,
                                        LogSanitizer.sanitize(String.valueOf(rawType)));
                            }
                        }
                    }
                }
            }
        }

        memorySnapshot.setConversationId(conversationId);
        return memorySnapshot;
    }

    @Override
    public List<ConversationMemorySnapshot> loadActiveConversationMemorySnapshot(String agentId, Integer agentVersion)
            throws IResourceStore.ResourceStoreException {

        try {
            ArrayList<ConversationMemorySnapshot> retRet = new ArrayList<>();

            Document query = new Document();
            query.put(KEY_AGENT_ID, agentId);
            if (agentVersion != null) {
                // null means every version; putting it would match only documents
                // that carry no version at all.
                query.put(KEY_AGENT_VERSION, agentVersion);
            }
            query.put(KEY_CONVERSATION_STATE, new Document("$ne", ENDED.toString()));

            conversationCollectionObject.find(scoped(query)).forEach(retRet::add);
            return retRet;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    /**
     * The newest step-data timestamp of a conversation, as a server-side
     * expression:
     * {@code conversationSteps[].workflows[].lifecycleTasks[].timestamp}, flattened
     * and reduced with {@code $max}. {@code $max} ignores nulls, so a conversation
     * whose data carries no timestamp yields {@code null} — which callers must test
     * for explicitly, because in a comparison {@code null} sorts below every date.
     */
    private static Document lastInteractionExpression() {
        var timestampsOfStep = new Document("$reduce", new Document("input", new Document("$ifNull", List.of("$$this.workflows", List.of())))
                .append("initialValue", List.of())
                .append("in", new Document("$concatArrays", List.of("$$value", new Document("$map",
                        new Document("input", new Document("$ifNull", List.of("$$this.lifecycleTasks", List.of())))
                                .append("as", "task").append("in", toDate("$$task.timestamp")))))));
        var allTimestamps = new Document("$reduce", new Document("input", new Document("$ifNull", List.of("$" + KEY_CONVERSATION_STEPS, List.of())))
                .append("initialValue", List.of())
                .append("in", new Document("$concatArrays", List.of("$$value", timestampsOfStep))));
        return new Document("$max", allTimestamps);
    }

    /**
     * The stored timestamp as a date, whatever shape it was written in: the
     * persistence mapper writes {@code java.util.Date} as an ISO-8601 string, while
     * a document from EDDI 5 or a differently configured mapper may hold a BSON
     * date or epoch milliseconds. Anything unreadable becomes {@code null}, which
     * {@code $max} ignores.
     */
    private static Document toDate(String path) {
        return new Document("$convert", new Document("input", path).append("to", "date").append("onError", null).append("onNull", null));
    }

    private static Instant instantOrNull(Object storedDate) {
        return storedDate instanceof Date date ? date.toInstant() : null;
    }

    private static ConversationActivitySummary toActivitySummary(Document document) {
        Object agentVersion = document.get(KEY_AGENT_VERSION);
        return new ConversationActivitySummary(document.get(OBJECT_ID).toString(), conversationStateOrNull(document.get(KEY_CONVERSATION_STATE)),
                document.getString(KEY_AGENT_ID), agentVersion instanceof Number number ? number.intValue() : null,
                instantOrNull(document.get(KEY_LAST_INTERACTION)));
    }

    private static final Bson ACTIVITY_PROJECTION = Projections.fields(
            Projections.include(KEY_CONVERSATION_STATE, KEY_AGENT_ID, KEY_AGENT_VERSION),
            Projections.computed(KEY_LAST_INTERACTION, lastInteractionExpression()));

    @Override
    public List<ConversationActivitySummary> loadOpenConversationActivity(String agentId, Integer agentVersion, String afterConversationId,
                                                                          int limit)
            throws IResourceStore.ResourceStoreException {
        try {
            var filters = new ArrayList<Bson>();
            filters.add(Filters.eq(KEY_AGENT_ID, agentId));
            if (agentVersion != null) {
                filters.add(Filters.eq(KEY_AGENT_VERSION, agentVersion));
            }
            filters.add(Filters.ne(KEY_CONVERSATION_STATE, ENDED.toString()));
            if (afterConversationId != null) {
                filters.add(Filters.gt(OBJECT_ID, new ObjectId(afterConversationId)));
            }
            var batch = new ArrayList<ConversationActivitySummary>();
            conversationCollectionDocument.find(scoped(Filters.and(filters))).projection(ACTIVITY_PROJECTION).sort(Sorts.ascending(OBJECT_ID))
                    .limit(limit)
                    .forEach(document -> batch.add(toActivitySummary(document)));
            return batch;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public ConversationActivitySummary loadConversationActivity(String conversationId) throws IResourceStore.ResourceStoreException {
        try {
            if (conversationId == null || !ObjectId.isValid(conversationId)) {
                return null;
            }
            Document document = conversationCollectionDocument.find(scoped(Filters.eq(OBJECT_ID, new ObjectId(conversationId))))
                    .projection(ACTIVITY_PROJECTION).first();
            return document == null ? null : toActivitySummary(document);
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    /**
     * No generation (absent or null — {@code eq(key, null)} matches both) or one
     * lower than {@code target}. {@code lt} alone would skip the very conversations
     * that started before generations existed.
     */
    private static Bson generationBelow(int target) {
        return Filters.or(Filters.eq(KEY_COMPATIBILITY_GENERATION, null), Filters.lt(KEY_COMPATIBILITY_GENERATION, target));
    }

    @Override
    public List<ConversationGenerationCandidate> loadGenerationUpgradeCandidates(String agentId, Collection<Integer> agentVersions,
                                                                                 int belowGeneration, String afterConversationId, int limit)
            throws IResourceStore.ResourceStoreException {
        try {
            var filters = new ArrayList<Bson>();
            filters.add(Filters.eq(KEY_AGENT_ID, agentId));
            if (agentVersions != null && !agentVersions.isEmpty()) {
                filters.add(Filters.in(KEY_AGENT_VERSION, agentVersions));
            }
            filters.add(generationBelow(belowGeneration));
            // Ended conversations are never written, so left in they would stay candidates
            // forever and crowd out the ones that can move (they are counted separately).
            filters.add(Filters.ne(KEY_CONVERSATION_STATE, ENDED.name()));
            if (afterConversationId != null) {
                filters.add(Filters.gt(OBJECT_ID, new ObjectId(afterConversationId)));
            }
            var batch = new ArrayList<ConversationGenerationCandidate>();
            conversationCollectionDocument.find(scoped(Filters.and(filters)))
                    .projection(Projections.include(KEY_CONVERSATION_STATE, KEY_AGENT_VERSION, KEY_COMPATIBILITY_GENERATION))
                    .sort(Sorts.ascending(OBJECT_ID)).limit(limit).forEach(document -> {
                        Object version = document.get(KEY_AGENT_VERSION);
                        Object generation = document.get(KEY_COMPATIBILITY_GENERATION);
                        batch.add(new ConversationGenerationCandidate(document.get(OBJECT_ID).toString(),
                                conversationStateOrNull(document.get(KEY_CONVERSATION_STATE)),
                                version instanceof Number number ? number.intValue() : null,
                                generation instanceof Number number ? number.intValue() : null));
                    });
            return batch;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public boolean isValidConversationId(String id) {
        return isStorableId(id);
    }

    @Override
    public Map<Integer, Long> countEndedGenerationUpgradeCandidates(String agentId, Collection<Integer> agentVersions, int belowGeneration)
            throws IResourceStore.ResourceStoreException {
        try {
            var filters = new ArrayList<Bson>();
            filters.add(Filters.eq(KEY_AGENT_ID, agentId));
            if (agentVersions != null && !agentVersions.isEmpty()) {
                filters.add(Filters.in(KEY_AGENT_VERSION, agentVersions));
            }
            filters.add(generationBelow(belowGeneration));
            filters.add(Filters.eq(KEY_CONVERSATION_STATE, ENDED.name()));
            Map<Integer, Long> counts = new HashMap<>();
            conversationCollectionDocument
                    .aggregate(List.of(Aggregates.match(scoped(Filters.and(filters))),
                            Aggregates.group("$" + KEY_AGENT_VERSION, Accumulators.sum("n", 1L))))
                    .forEach(document -> {
                        if (document.get(OBJECT_ID) instanceof Number version && document.get("n") instanceof Number n) {
                            counts.put(version.intValue(), n.longValue());
                        }
                    });
            return counts;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public GenerationUpgradeOutcome upgradeCompatibilityGeneration(String conversationId, String agentId, int targetGeneration)
            throws IResourceStore.ResourceStoreException {
        if (!isStorableId(conversationId)) {
            return GenerationUpgradeOutcome.NOT_FOUND;
        }
        try {
            var id = new ObjectId(conversationId);
            var upgradableStates = GenerationUpgradeOutcome.UPGRADABLE_STATES.stream().map(ConversationState::name).toList();
            Bson filter = Filters.and(Filters.eq(OBJECT_ID, id), Filters.eq(KEY_AGENT_ID, agentId),
                    Filters.in(KEY_CONVERSATION_STATE, upgradableStates), generationBelow(targetGeneration));
            // An aggregation-pipeline update, because the history revision must become the
            // revision this write creates and an update document cannot read the old value.
            // _histRev is what makes an append that loaded the old document refuse instead
            // of re-applying its stale $set of the generation on top of this write.
            Document newRevision = new Document("$add", Arrays.asList(new Document("$ifNull", Arrays.asList("$" + KEY_REVISION, 0L)), 1L));
            var set = new Document(KEY_COMPATIBILITY_GENERATION, targetGeneration).append(KEY_REVISION, newRevision)
                    .append(KEY_HISTORY_REVISION, newRevision);
            var result = conversationCollectionDocument.updateOne(scoped(filter), List.of(new Document("$set", set)));
            if (result.getMatchedCount() > 0) {
                return GenerationUpgradeOutcome.UPGRADED;
            }
            Document stored = conversationCollectionDocument.find(scoped(Filters.eq(OBJECT_ID, id)))
                    .projection(new Document(KEY_AGENT_ID, 1).append(KEY_CONVERSATION_STATE, 1).append(KEY_COMPATIBILITY_GENERATION, 1)).first();
            if (stored == null) {
                return GenerationUpgradeOutcome.NOT_FOUND;
            }
            Object generation = stored.get(KEY_COMPATIBILITY_GENERATION);
            return GenerationUpgradeOutcome.whyNotUpgraded(true, agentId != null && agentId.equals(stored.getString(KEY_AGENT_ID)),
                    generation instanceof Number number ? number.intValue() : null, targetGeneration,
                    conversationStateOrNull(stored.get(KEY_CONVERSATION_STATE)));
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public long endIdleConversations(Instant idleSince, String agentId, String endReason, boolean dryRun)
            throws IResourceStore.ResourceStoreException {
        try {
            var lastInteraction = lastInteractionExpression();
            var filters = new ArrayList<Bson>();
            filters.add(Filters.eq(KEY_CONVERSATION_STATE, ConversationState.READY.name()));
            if (agentId != null) {
                filters.add(Filters.eq(KEY_AGENT_ID, agentId));
            }
            // "No timestamp" is null, and null sorts below every date: without the
            // $ne guard a conversation that cannot be proven idle would be ended.
            filters.add(Filters.expr(new Document("$and", List.of(new Document("$ne", Arrays.asList(lastInteraction, null)),
                    new Document("$lt", List.of(lastInteraction, Date.from(idleSince)))))));
            Bson filter = Filters.and(filters);
            if (dryRun) {
                return conversationCollectionDocument.countDocuments(scoped(filter));
            }
            var set = new ArrayList<Bson>();
            set.add(Updates.set(KEY_CONVERSATION_STATE, ENDED.name()));
            if (endReason != null) {
                set.add(Updates.set(KEY_END_REASON, endReason));
            }
            return conversationCollectionDocument.updateMany(scoped(filter), Updates.combine(set)).getModifiedCount();
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public void setConversationState(String conversationId, ConversationState conversationState) {
        if (!isStorableId(conversationId)) {
            return;
        }
        var updateConversationStateField = new Document("$set", new Document(KEY_CONVERSATION_STATE, conversationState.name()));

        conversationCollectionDocument.updateOne(scoped(new Document(OBJECT_ID, new ObjectId(conversationId))), updateConversationStateField);
    }

    @Override
    public void markA2aPeer(String conversationId) {
        if (!isStorableId(conversationId)) {
            return;
        }
        // Matches an unmarked conversation only: a peer's later messages write nothing.
        conversationCollectionDocument.updateOne(
                scoped(Filters.and(Filters.eq(OBJECT_ID, new ObjectId(conversationId)), Filters.ne(KEY_A2A_PEER, true))),
                Updates.set(KEY_A2A_PEER, true));
    }

    @Override
    public boolean isA2aPeer(String conversationId) {
        if (!isStorableId(conversationId)) {
            return false;
        }
        return conversationCollectionDocument
                .find(scoped(Filters.and(Filters.eq(OBJECT_ID, new ObjectId(conversationId)), Filters.eq(KEY_A2A_PEER, true))))
                .projection(new Document(OBJECT_ID, 1)).first() != null;
    }

    /**
     * One {@code findOneAndUpdate} that returns the state from before the write.
     */
    @Override
    public ConversationState swapConversationState(String conversationId, ConversationState conversationState) {
        if (!isStorableId(conversationId)) {
            return null;
        }
        Document before = conversationCollectionDocument.findOneAndUpdate(scoped(new Document(OBJECT_ID, new ObjectId(conversationId))),
                Updates.set(KEY_CONVERSATION_STATE, conversationState.name()), new FindOneAndUpdateOptions()
                        .projection(new Document(KEY_CONVERSATION_STATE, 1).append(OBJECT_ID, 0)).returnDocument(ReturnDocument.BEFORE));
        Object previous = before == null ? null : before.get(KEY_CONVERSATION_STATE);
        // Already written: an unknown value must not fail the end after the fact.
        return PreviousConversationState.parse(previous == null ? null : previous.toString(), conversationId, conversationState);
    }

    @Override
    public void setConversationEndReason(String conversationId, String endReason) {
        if (!isStorableId(conversationId)) {
            return;
        }
        conversationCollectionDocument.updateOne(scoped(new Document(OBJECT_ID, new ObjectId(conversationId))),
                new Document("$set", new Document(KEY_END_REASON, endReason)));
    }

    @Override
    public void deleteConversationMemorySnapshot(String conversationId) {
        if (!isStorableId(conversationId)) {
            return;
        }
        conversationCollectionDocument.deleteOne(scoped(new Document(OBJECT_ID, new ObjectId(conversationId))));
    }

    /**
     * One {@code $in} query with a projection: the steps are counted by the server
     * ({@code $size}) and never sent, so a listing page costs one round trip and a
     * few fields per conversation instead of a full document load per row.
     */
    @Override
    public Map<String, ConversationListingSummary> loadListingSummaries(Collection<String> conversationIds) {
        Map<String, ConversationListingSummary> summaries = new HashMap<>();
        Map<ObjectId, String> requested = new HashMap<>();
        for (String conversationId : conversationIds) {
            if (conversationId != null && ObjectId.isValid(conversationId)) {
                requested.put(new ObjectId(conversationId), conversationId);
            }
        }
        if (requested.isEmpty()) {
            return summaries;
        }

        Bson projection = Projections.fields(
                Projections.include(KEY_USER_ID, KEY_ENVIRONMENT, KEY_CONVERSATION_STATE, KEY_AGENT_ID, KEY_AGENT_VERSION),
                Projections.computed(KEY_STEP_COUNT,
                        new Document("$size", new Document("$ifNull", List.of("$" + KEY_CONVERSATION_STEPS, List.of())))));
        for (Document document : conversationCollectionDocument.find(scoped(Filters.in(OBJECT_ID, requested.keySet()))).projection(projection)) {
            String conversationId = requested.get(document.getObjectId(OBJECT_ID));
            Object environment = document.get(KEY_ENVIRONMENT);
            Object agentVersion = document.get(KEY_AGENT_VERSION);
            Object stepCount = document.get(KEY_STEP_COUNT);
            summaries.put(conversationId, new ConversationListingSummary(conversationId, document.getString(KEY_USER_ID),
                    environment == null ? null : Deployment.Environment.fromString(environment.toString()),
                    conversationStateOrNull(document.get(KEY_CONVERSATION_STATE)), document.getString(KEY_AGENT_ID),
                    agentVersion instanceof Number number ? number.intValue() : null,
                    stepCount instanceof Number number ? number.intValue() : 0));
        }
        return summaries;
    }

    /**
     * One {@code $in} query; the server picks the recorded versions out of the
     * steps, and no step is sent.
     */
    @Override
    public Map<String, List<Set<Integer>>> loadStepAgentVersions(Collection<String> conversationIds) {
        Map<String, List<Set<Integer>>> versions = new HashMap<>();
        Map<ObjectId, String> requested = new HashMap<>();
        for (String conversationId : conversationIds) {
            if (conversationId != null && ObjectId.isValid(conversationId)) {
                requested.put(new ObjectId(conversationId), conversationId);
            }
        }
        if (requested.isEmpty()) {
            return versions;
        }
        Bson projection = Projections.fields(Projections.computed(KEY_STEP_VERSIONS, stepVersionsExpression("$" + KEY_CONVERSATION_STEPS)));
        for (Document document : conversationCollectionDocument.find(scoped(Filters.in(OBJECT_ID, requested.keySet()))).projection(projection)) {
            List<Set<Integer>> steps = new ArrayList<>();
            if (document.get(KEY_STEP_VERSIONS) instanceof List<?> recorded) {
                for (Object step : recorded) {
                    steps.add(StepAgentVersions.fromRecorded(step instanceof List<?> values ? values : null));
                }
            }
            versions.put(requested.get(document.getObjectId(OBJECT_ID)), steps);
        }
        return versions;
    }

    /**
     * Per step of {@code path}, the {@code result} of each of its
     * {@link StepAgentVersions#KEYS} entries.
     */
    private static Document stepVersionsExpression(String path) {
        var entries = new Document("$filter", new Document("input", arrayOrEmpty("$$this.lifecycleTasks")).append("as", "entry")
                .append("cond", new Document("$in", Arrays.asList("$$entry.key", StepAgentVersions.KEYS))));
        var perWorkflow = new Document("$map", new Document("input", entries).append("as", "entry").append("in", "$$entry.result"));
        var perStep = new Document("$reduce", new Document("input", arrayOrEmpty("$$step.workflows")).append("initialValue", List.of())
                .append("in", new Document("$concatArrays", Arrays.asList("$$value", perWorkflow))));
        return new Document("$map", new Document("input", arrayOrEmpty(path)).append("as", "step").append("in", perStep));
    }

    /**
     * One {@code $in} query projected to {@code _id}, sent to the primary with the
     * default read concern whatever the client's read preference: the orphan sweep
     * deletes what this does not return, so a secondary that lags behind a new
     * conversation must not answer. Ids are resolved as
     * {@link #loadListingSummaries} resolves them — a malformed one cannot be
     * stored, so it is not returned.
     */
    @Override
    public Set<String> existingConversationIds(Collection<String> conversationIds) {
        Set<String> existing = new HashSet<>();
        // Every requested spelling of an id (hex is case-insensitive): each is returned
        // when the conversation exists.
        Map<ObjectId, List<String>> requested = new HashMap<>();
        for (String conversationId : conversationIds) {
            if (conversationId != null && ObjectId.isValid(conversationId)) {
                requested.computeIfAbsent(new ObjectId(conversationId), k -> new ArrayList<>()).add(conversationId);
            }
        }
        if (requested.isEmpty()) {
            return existing;
        }
        MongoCollection<Document> primary = conversationCollectionDocument.withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.DEFAULT);
        for (Document document : primary.find(scoped(Filters.in(OBJECT_ID, requested.keySet()))).projection(Projections.include(OBJECT_ID))) {
            List<String> spellings = requested.get(document.getObjectId(OBJECT_ID));
            if (spellings != null) {
                existing.addAll(spellings);
            }
        }
        return existing;
    }

    private static ConversationState conversationStateOrNull(Object storedState) {
        if (storedState == null) {
            return null;
        }
        try {
            return ConversationState.valueOf(storedState.toString());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    public ConversationState getConversationState(String conversationId) {
        if (!isStorableId(conversationId)) {
            return null;
        }
        Document conversationMemoryDocument = conversationCollectionDocument.find(scoped(new Document(OBJECT_ID, new ObjectId(conversationId))))
                .projection(new Document(KEY_CONVERSATION_STATE, 1).append(OBJECT_ID, 0)).first();
        if (conversationMemoryDocument == null) {
            return null;
        }
        if (conversationMemoryDocument.containsKey(KEY_CONVERSATION_STATE)) {
            return ConversationState.valueOf(conversationMemoryDocument.get(KEY_CONVERSATION_STATE).toString());
        }
        return null;
    }

    @Override
    public Long getRevision(String conversationId) {
        if (!isStorableId(conversationId)) {
            return null;
        }
        Document stored = conversationCollectionDocument.find(scoped(Filters.eq(OBJECT_ID, new ObjectId(conversationId))))
                .projection(new Document(KEY_REVISION, 1)).first();
        return stored == null ? null : longOrUnversioned(stored.get(KEY_REVISION));
    }

    @Override
    public StateAndRevision getStateAndRevision(String conversationId) {
        if (!isStorableId(conversationId)) {
            return new StateAndRevision(null, null);
        }
        Document stored = conversationCollectionDocument.find(scoped(Filters.eq(OBJECT_ID, new ObjectId(conversationId))))
                .projection(new Document(KEY_CONVERSATION_STATE, 1).append(KEY_REVISION, 1).append(KEY_FENCE, 1)
                        .append(KEY_CONTINUATION_WITHDRAWAL, 1))
                .first();
        if (stored == null) {
            return new StateAndRevision(null, null);
        }
        Object state = stored.get(KEY_CONVERSATION_STATE);
        return new StateAndRevision(state != null ? ConversationState.valueOf(state.toString()) : null,
                longOrUnversioned(stored.get(KEY_REVISION)), stored.get(KEY_FENCE) instanceof Number fence ? fence.longValue() : null,
                continuationWithdrawalOf(stored.get(KEY_CONTINUATION_WITHDRAWAL)));
    }

    @Override
    public Long getActiveConversationCount(String agentId, Integer agentVersion) {
        // Plan §10(a): AWAITING_HUMAN conversations do not count as active — with
        // the default WAIT_INDEFINITELY policy a single forgotten approval would
        // otherwise block undeploy and old-version GC forever. A paused
        // conversation whose agent was undeployed keeps its pause; resume then
        // reports 409 "agent not deployed" and restores the pause.
        Bson query = Filters.and(Filters.eq(KEY_AGENT_ID, agentId), Filters.eq(KEY_AGENT_VERSION, agentVersion),
                Filters.nin(KEY_CONVERSATION_STATE,
                        ENDED.toString(), ConversationState.AWAITING_HUMAN.toString()));
        return conversationCollectionDocument.countDocuments(scoped(query));
    }

    @Override
    public Map<Integer, Long> getActiveConversationCountsByGeneration(String agentId) {
        // One grouped count; a conversation without the field groups under a null _id.
        Bson open = Filters.and(Filters.eq(KEY_AGENT_ID, agentId),
                Filters.nin(KEY_CONVERSATION_STATE, ENDED.toString(), ConversationState.AWAITING_HUMAN.toString()));
        Map<Integer, Long> counts = new LinkedHashMap<>();
        for (Document group : conversationCollectionDocument.aggregate(List.of(Aggregates.match(scoped(open)),
                Aggregates.group("$" + KEY_COMPATIBILITY_GENERATION, Accumulators.sum("n", 1L))))) {
            Object generation = group.get("_id");
            counts.merge(generation instanceof Number number ? Integer.valueOf(number.intValue()) : null,
                    ((Number) group.get("n")).longValue(), Long::sum);
        }
        return counts;
    }

    @Override
    public ConversationUsage getConversationUsage(String agentId) {
        Bson byAgent = Filters.eq(KEY_AGENT_ID, agentId);
        long total = conversationCollectionDocument.countDocuments(scoped(byAgent));
        long active = conversationCollectionDocument
                .countDocuments(scoped(Filters.and(byAgent, Filters.ne(KEY_CONVERSATION_STATE, ENDED.toString()))));
        long users = conversationCollectionDocument.distinct("userId", scoped(byAgent), String.class).into(new ArrayList<>()).size();
        return new ConversationUsage(total, active, users);
    }

    @Override
    public List<String> getEndedConversationIds() {
        List<String> ids = new ArrayList<>();
        conversationCollectionDocument.find(scoped(Filters.eq(KEY_CONVERSATION_STATE, ENDED.toString())))
                .forEach(document -> ids.add(document.get(OBJECT_ID).toString()));
        return ids;
    }

    @Override
    public boolean compareAndSetState(String conversationId, ConversationState expected, ConversationState target) {
        if (!isStorableId(conversationId)) {
            return false;
        }
        var filter = Filters.and(
                Filters.eq(OBJECT_ID, new ObjectId(conversationId)),
                Filters.eq(KEY_CONVERSATION_STATE, expected.name()));
        var update = new Document("$set", new Document(KEY_CONVERSATION_STATE, target.name()));
        var result = conversationCollectionDocument.updateOne(scoped(filter), update);
        // matchedCount (not modifiedCount) so a no-op CAS (expected == target) still
        // reports success — consistent with storeConversationMemorySnapshotIfState.
        return result.getMatchedCount() > 0;
    }

    @Override
    public StateAndPause getStateAndPauseFromPrimary(String conversationId) {
        if (!isStorableId(conversationId)) {
            return null;
        }
        Document stored = conversationCollectionDocument.withReadPreference(ReadPreference.primary())
                .find(scoped(Filters.eq(OBJECT_ID, new ObjectId(conversationId))))
                .projection(new Document(KEY_CONVERSATION_STATE, 1).append(KEY_HITL_PAUSED_AT, 1)).first();
        if (stored == null) {
            return null;
        }
        Object state = stored.get(KEY_CONVERSATION_STATE);
        // As endIfStateAndNotPaused: an absent field and an explicit null both mean
        // "not paused".
        return new StateAndPause(state != null ? ConversationState.valueOf(state.toString()) : null, stored.get(KEY_HITL_PAUSED_AT) != null);
    }

    @Override
    public boolean endIfStateAndNotPaused(String conversationId, ConversationState expected) {
        if (!isStorableId(conversationId)) {
            return false;
        }
        // eq(field, null) matches an absent field as well as an explicit null.
        var filter = Filters.and(
                Filters.eq(OBJECT_ID, new ObjectId(conversationId)),
                Filters.eq(KEY_CONVERSATION_STATE, expected.name()),
                Filters.eq(KEY_HITL_PAUSED_AT, null));
        var update = new Document("$set", new Document(KEY_CONVERSATION_STATE, ConversationState.ENDED.name()));
        return conversationCollectionDocument.updateOne(scoped(filter), update).getMatchedCount() > 0;
    }

    @Override
    public boolean compareAndSetStateFenced(String conversationId, ConversationState expected, ConversationState target, long fence) {
        if (!isStorableId(conversationId)) {
            return false;
        }
        var filter = withFence(Filters.and(
                Filters.eq(OBJECT_ID, new ObjectId(conversationId)),
                Filters.eq(KEY_CONVERSATION_STATE, expected.name())), fence);
        var update = new Document("$set", new Document(KEY_CONVERSATION_STATE, target.name()));
        return conversationCollectionDocument.updateOne(scoped(filter), update).getMatchedCount() > 0;
    }

    @Override
    public List<String> findConversationIdsByState(ConversationState state, int limit) {
        var stateIdIndex = Indexes.ascending(KEY_CONVERSATION_STATE, OBJECT_ID);
        try {
            // Projection of _id alone, with the {conversationState, _id} index: covered,
            // so no conversation document is read.
            return idsInState(state, limit, stateIdIndex);
        } catch (MongoException e) {
            // The index could not be built at startup (a hint to a missing index is an
            // error): the same answer, at the cost of fetching the documents.
            LOGGER.warnf("The {conversationState: 1, _id: 1} index is unavailable, reading ids by state without it: %s", e.getMessage());
            return idsInState(state, limit, null);
        }
    }

    private List<String> idsInState(ConversationState state, int limit, Bson hint) {
        List<String> ids = new ArrayList<>();
        var query = conversationCollectionDocument.find(scoped(Filters.eq(KEY_CONVERSATION_STATE, state.name())))
                .projection(new Document(OBJECT_ID, 1))
                .limit(Math.max(1, limit));
        if (hint != null) {
            query = query.hint(hint);
        }
        query.forEach(document -> ids.add(document.get(OBJECT_ID).toString()));
        return ids;
    }

    @Override
    public List<String> findConversationIdsByState(ConversationState state) {
        List<String> ids = new ArrayList<>();
        conversationCollectionDocument.find(scoped(Filters.eq(KEY_CONVERSATION_STATE, state.name())))
                .projection(new Document(OBJECT_ID, 1))
                .forEach(document -> ids.add(document.get(OBJECT_ID).toString()));
        return ids;
    }

    private static final String KEY_HITL_PAUSED_AT = "hitlPausedAt";

    /**
     * Projected fields for pending-approval summaries — never the full document.
     * {@code hitlPendingToolCalls.calls.toolName} pulls in ONLY the tool names
     * (never {@code argumentsRaw}/{@code argumentsRedacted}) so this bulk listing
     * stays cheap and never risks exposing tool-call arguments.
     */
    private static final Bson PENDING_SUMMARY_PROJECTION = Projections.include(KEY_AGENT_ID, "userId",
            KEY_HITL_PAUSED_AT, "hitlPauseReason", "hitlTimeoutPolicy", "hitlApprovalTimeout",
            "hitlPauseType", "hitlPendingToolCalls.calls.toolName");

    @Override
    public List<PendingApprovalSummary> findPendingApprovalSummaries(int limit) {
        // Single bounded, projected query on the indexed state field — the
        // (potentially multi-MB) step/output data of paused conversations is
        // never deserialized, and there are no per-id point-reads (this listing
        // is polled and backs the crash-recovery sweep).
        return pendingOldestFirst(Filters.eq(KEY_CONVERSATION_STATE, ConversationState.AWAITING_HUMAN.name()), limit);
    }

    @Override
    public List<PendingApprovalSummary> findPendingApprovalSummaries(String ownerUserId, int limit) {
        // Owner filter INSIDE the query: the limit applies after the restriction,
        // so a user's inbox is complete even behind a large global backlog.
        return pendingOldestFirst(Filters.and(
                Filters.eq(KEY_CONVERSATION_STATE, ConversationState.AWAITING_HUMAN.name()),
                Filters.eq("userId", ownerUserId)), limit);
    }

    /**
     * Oldest pause first, pauses without a {@code hitlPausedAt} last, then the
     * limit. Unordered, the limit kept an arbitrary sample: past it, the oldest
     * approval could be the one left out — and the oldest is exactly what the
     * retention sweep and {@code eddi_hitl_pending_oldest_age_seconds} need.
     * MongoDB sorts a missing field FIRST, so the dated and the undated pauses are
     * two reads; the second runs only when the first left room under the limit.
     */
    private List<PendingApprovalSummary> pendingOldestFirst(Bson filter, int limit) {
        List<PendingApprovalSummary> out = collectPendingSummaries(
                conversationCollectionObject.find(scoped(Filters.and(filter, Filters.ne(KEY_HITL_PAUSED_AT, null))))
                        .projection(PENDING_SUMMARY_PROJECTION)
                        .sort(Sorts.ascending(KEY_HITL_PAUSED_AT))
                        .limit(limit));
        if (out.size() < limit) {
            out.addAll(collectPendingSummaries(
                    conversationCollectionObject.find(scoped(Filters.and(filter, Filters.eq(KEY_HITL_PAUSED_AT, null))))
                            .projection(PENDING_SUMMARY_PROJECTION)
                            .limit(limit - out.size())));
        }
        return out;
    }

    private List<PendingApprovalSummary> collectPendingSummaries(
                                                                 FindIterable<ConversationMemorySnapshot> snapshots) {
        List<PendingApprovalSummary> out = new ArrayList<>();
        snapshots.forEach(snapshot -> {
            var summary = new PendingApprovalSummary(
                    snapshot.getConversationId(), snapshot.getAgentId(), snapshot.getUserId(),
                    snapshot.getHitlPausedAt(), snapshot.getHitlPauseReason(),
                    snapshot.getHitlTimeoutPolicy() != null ? snapshot.getHitlTimeoutPolicy().name() : null);
            summary.setApprovalTimeout(snapshot.getHitlApprovalTimeout());
            // A rule pause written before the pause type survived clearToolPauseState()
            // is stored with a null type; every pause that is not a tool gate is a RULE
            // pause, and docs/hitl.md promises the field on every entry.
            summary.setPauseType(snapshot.getHitlPauseType() != null
                    ? snapshot.getHitlPauseType()
                    : ConversationPauseException.PauseOrigin.RULE.name());
            if (snapshot.getHitlPendingToolCalls() != null && snapshot.getHitlPendingToolCalls().getCalls() != null) {
                summary.setToolNames(snapshot.getHitlPendingToolCalls().getCalls().stream()
                        .map(PendingToolCallBatch.PendingToolCall::getToolName)
                        .toList());
            }
            out.add(summary);
        });
        return out;
    }

    @Override
    public long raiseFence(String conversationId, long fence) {
        // $max: never lowers; the revision is deliberately not touched, so the turn
        // that is about to write on the revision it loaded does not conflict with it.
        // One round trip that also answers the fence the document carried before it:
        // below `fence` the raise moved it, otherwise it is the stored fence.
        Document before = conversationCollectionDocument.findOneAndUpdate(
                scoped(Filters.eq(OBJECT_ID, new ObjectId(conversationId))),
                Updates.max(KEY_FENCE, fence),
                new FindOneAndUpdateOptions().projection(new Document(KEY_FENCE, 1)).returnDocument(ReturnDocument.BEFORE));
        return before != null && before.get(KEY_FENCE) instanceof Number stored ? stored.longValue() : 0;
    }

    @Override
    public boolean liftFence(String conversationId, long expected, long lifted) {
        return conversationCollectionDocument.updateOne(
                scoped(Filters.and(Filters.eq(OBJECT_ID, new ObjectId(conversationId)), Filters.eq(KEY_FENCE, expected))),
                Updates.set(KEY_FENCE, lifted)).getModifiedCount() == 1;
    }

    @Override
    public void clearHitlBookmark(String conversationId) {
        if (!isStorableId(conversationId)) {
            return;
        }
        var unset = new Document();
        // Terminal cleanup (end/cancel) must remove ALL pause state, including the
        // tool-level HITL fields — otherwise a stale hitlPauseType / pending batch
        // would linger on an ended or cancelled conversation document.
        for (String field : List.of("hitlPausedWorkflowId", "hitlPausedAbsoluteTaskIndex", "hitlPausedAt",
                "hitlPauseReason", "hitlTimeoutPolicy", "hitlApprovalTimeout", "hitlApprovalContext", "hitlPlanHash",
                "hitlPauseType", "hitlPendingToolCalls")) {
            unset.append(field, "");
        }
        conversationCollectionDocument.updateOne(
                scoped(new Document(OBJECT_ID, new ObjectId(conversationId))),
                new Document("$unset", unset));
    }

    @Override
    public List<PendingContinuationCandidate> findPendingContinuations(long dueBefore, int limit) {
        List<PendingContinuationCandidate> out = new ArrayList<>();
        if (!pendingContinuationIndexReady) {
            // Never a collection scan every minute: nothing is swept until the index is
            // built. The records wait in the documents meanwhile.
            if (pendingContinuationIndexBuildStarted.compareAndSet(false, true)) {
                indexBuildLauncher.accept(this::buildPendingContinuationIndex);
            }
            return out;
        }
        conversationCollectionDocument.find(scoped(Filters.lt(KEY_PENDING_CONTINUATION_SWEEP_AT, dueBefore)))
                .sort(Sorts.ascending(KEY_PENDING_CONTINUATION_SWEEP_AT))
                .projection(Projections.include(KEY_AGENT_ID, KEY_USER_ID, KEY_CONVERSATION_STATE, KEY_PENDING_CONTINUATION))
                .limit(Math.max(1, limit))
                .forEach(document -> {
                    // A record that cannot be read is listed all the same, without a number:
                    // skipped here it would keep its place at the head of the index and take a
                    // slot of every read. The sweep moves it back.
                    PendingContinuation pending = pendingContinuationOf(document.get(KEY_PENDING_CONTINUATION));
                    if (pending == null) {
                        pending = unreadablePendingContinuation(document.get(KEY_PENDING_CONTINUATION));
                    }
                    out.add(new PendingContinuationCandidate(document.get(OBJECT_ID).toString(), document.getString(KEY_AGENT_ID),
                            document.getString(KEY_USER_ID), conversationStateOrNull(document.get(KEY_CONVERSATION_STATE)), pending));
                });
        return out;
    }

    @Override
    public PendingContinuationCandidate readPendingContinuation(String conversationId) {
        if (!isStorableId(conversationId)) {
            return null;
        }
        // From the primary, named explicitly whatever the client default: a lagging
        // secondary could still show a record that a cancel or a newer turn already
        // removed or replaced — which a recovery would then take as still pending.
        Document document = conversationCollectionDocument.withReadPreference(ReadPreference.primary())
                .find(scoped(Filters.eq(OBJECT_ID, new ObjectId(conversationId))))
                .projection(Projections.include(KEY_AGENT_ID, KEY_USER_ID, KEY_CONVERSATION_STATE, KEY_PENDING_CONTINUATION)).first();
        PendingContinuation pending = document != null ? pendingContinuationOf(document.get(KEY_PENDING_CONTINUATION)) : null;
        return pending != null
                ? new PendingContinuationCandidate(conversationId, document.getString(KEY_AGENT_ID), document.getString(KEY_USER_ID),
                        conversationStateOrNull(document.get(KEY_CONVERSATION_STATE)), pending)
                : null;
    }

    @Override
    public boolean markPendingContinuationHandled(String conversationId, int number, String decisionId) {
        if (!isStorableId(conversationId)) {
            return false;
        }
        // Narrow on purpose: neither _rev nor _fence moves, so a turn in flight is not
        // refused for it. MATCHED, not modified: a record another sweep already marked
        // still names the continuation.
        return conversationCollectionDocument
                .updateOne(scoped(pendingContinuationFilter(conversationId, number, decisionId)),
                        Updates.combine(Updates.unset(KEY_PENDING_CONTINUATION_DECIDED_AT), Updates.unset(KEY_PENDING_CONTINUATION_SWEEP_AT)))
                .getMatchedCount() > 0;
    }

    @Override
    public boolean deferPendingContinuation(String conversationId, Integer number, String decisionId, long expectedSweepAt, long sweepAt,
                                            int attempts) {
        if (!isStorableId(conversationId)) {
            return false;
        }
        // Narrow, like the mark: neither _rev nor _fence moves. Only while the record
        // is still where the sweep read it — a mark removes sweepAt, a newer turn
        // writes its own.
        Bson filter = Filters.and(pendingContinuationFilter(conversationId, number, decisionId),
                Filters.eq(KEY_PENDING_CONTINUATION_SWEEP_AT, expectedSweepAt));
        return conversationCollectionDocument
                .updateOne(scoped(filter), Updates.combine(Updates.set(KEY_PENDING_CONTINUATION_SWEEP_AT, sweepAt),
                        Updates.set(KEY_PENDING_CONTINUATION_SWEEP_ATTEMPTS, attempts)))
                .getMatchedCount() > 0;
    }

    @Override
    public boolean clearPendingContinuation(String conversationId, Integer expectedNumber, String expectedDecisionId) {
        if (!isStorableId(conversationId)) {
            return false;
        }
        // One narrow update that hands back the record as it was, so whether it was
        // still unhandled is read from the same write that removed it. Neither _rev
        // nor _fence moves.
        Document before = conversationCollectionDocument.findOneAndUpdate(
                scoped(pendingContinuationFilter(conversationId, expectedNumber, expectedDecisionId)),
                Updates.unset(KEY_PENDING_CONTINUATION), new FindOneAndUpdateOptions()
                        .projection(Projections.include(KEY_PENDING_CONTINUATION_DECIDED_AT)).returnDocument(ReturnDocument.BEFORE));
        return before != null && before.get(KEY_PENDING_CONTINUATION) instanceof Document record && record.get("decidedAt") != null;
    }

    @Override
    public boolean withdrawContinuations(String conversationId, long epochAtLeast, Collection<String> scheduleIds) {
        if (!isStorableId(conversationId)) {
            return false;
        }
        var pending = "$" + KEY_PENDING_CONTINUATION;
        // A record without an epoch can only be recognised by its name later on.
        var unnumbered = new Document("$cond", Arrays.asList(
                new Document("$and", Arrays.asList(
                        new Document("$eq", Arrays.asList(new Document("$type", pending + ".decisionId"), "string")),
                        new Document("$lte", Arrays.asList(pending + ".epoch", null)))),
                List.of(pending + ".decisionId"), List.of()));
        var epoch = new Document("$max", Arrays.asList(epochAtLeast,
                new Document("$add", Arrays.asList(withdrawalNumber("epoch"), 1L))));
        return withdraw(Filters.eq(OBJECT_ID, new ObjectId(conversationId)), epoch,
                new Document("$concatArrays", Arrays.asList(unnumbered, new Document("$literal", List.copyOf(scheduleIds)))), "$$REMOVE");
    }

    @Override
    public boolean withdrawContinuation(String conversationId, int number, String decisionId, String scheduleId) {
        if (!isStorableId(conversationId)) {
            return false;
        }
        var pending = "$" + KEY_PENDING_CONTINUATION;
        var named = new Document("$and", Arrays.asList(
                new Document("$eq", Arrays.asList(pending + ".number", number)),
                new Document("$eq", Arrays.asList(new Document("$ifNull", Arrays.asList(pending + ".decisionId", null)),
                        new Document("$literal", decisionId)))));
        Bson id = Filters.eq(OBJECT_ID, new ObjectId(conversationId));
        Document before = withdrawReturningRecord(id, withdrawalNumber("epoch"),
                new Document("$literal", List.of(decisionId != null ? decisionId : scheduleId)),
                new Document("$cond", Arrays.asList(named, "$$REMOVE", pending)));
        return before != null && Objects.equals(before.get("decisionId"), decisionId)
                && before.get("number") instanceof Number stored && stored.intValue() == number && before.get("decidedAt") != null;
    }

    private boolean withdraw(Bson filter, Object epoch, Object withdrawnIds, Object pending) {
        Document before = withdrawReturningRecord(filter, epoch, withdrawnIds, pending);
        return before != null && before.get("decidedAt") != null;
    }

    /**
     * One update that records the withdrawal and removes the record it withdrew;
     * neither {@code _rev} nor {@code _fence} moves, so a turn in flight still
     * stores.
     *
     * @return the outbox record as it was before, or {@code null}
     */
    private Document withdrawReturningRecord(Bson filter, Object epoch, Object withdrawnIds, Object pending) {
        var ids = new Document("$slice", Arrays.asList(
                new Document("$concatArrays", Arrays.asList(
                        new Document("$ifNull", Arrays.asList("$" + KEY_CONTINUATION_WITHDRAWAL + ".withdrawn", List.of())), withdrawnIds)),
                -ContinuationWithdrawal.MAX_WITHDRAWN));
        var withdrawal = new Document("epoch", epoch)
                .append("version", new Document("$max", Arrays.asList(System.currentTimeMillis(),
                        new Document("$add", Arrays.asList(withdrawalNumber("version"), 1L)))))
                .append("withdrawn", ids);
        Document before = conversationCollectionDocument.findOneAndUpdate(scoped(filter),
                List.of(new Document("$set", new Document(KEY_CONTINUATION_WITHDRAWAL, withdrawal).append(KEY_PENDING_CONTINUATION, pending))),
                new FindOneAndUpdateOptions().projection(Projections.include(KEY_PENDING_CONTINUATION)).returnDocument(ReturnDocument.BEFORE));
        return before != null && before.get(KEY_PENDING_CONTINUATION) instanceof Document record ? record : null;
    }

    private static Document withdrawalNumber(String field) {
        return new Document("$ifNull", Arrays.asList("$" + KEY_CONTINUATION_WITHDRAWAL + "." + field, 0L));
    }

    @Override
    public ContinuationWithdrawal readContinuationWithdrawal(String conversationId) {
        return isStorableId(conversationId) ? storedWithdrawal(conversationId) : null;
    }

    /**
     * The conversation's record; with a number, only while it names that number and
     * decision. {@code eq(field, null)} also matches a record without a decision
     * id, which is what a null decision id means.
     */
    private static Bson pendingContinuationFilter(String conversationId, Integer number, String decisionId) {
        Bson filter = Filters.and(Filters.eq(OBJECT_ID, new ObjectId(conversationId)), Filters.exists(KEY_PENDING_CONTINUATION));
        return number != null
                ? Filters.and(filter, Filters.eq(KEY_PENDING_CONTINUATION + ".number", number),
                        Filters.eq(KEY_PENDING_CONTINUATION + ".decisionId", decisionId))
                : filter;
    }

    private static PendingContinuation pendingContinuationOf(Object value) {
        if (!(value instanceof Document record) || !(record.get("number") instanceof Number number)) {
            return null;
        }
        var pending = new PendingContinuation(number.intValue(),
                record.get("maxContinuations") instanceof Number max ? max.intValue() : null,
                record.get("input") instanceof String input ? input : null,
                record.get("environment") instanceof String environment ? environment : null,
                record.get("decidedAt") instanceof Number decidedAt ? decidedAt.longValue() : null,
                record.get("decisionId") instanceof String decisionId ? decisionId : null,
                record.get("booking") instanceof String booking ? booking : null);
        pending.setSweepAt(record.get("sweepAt") instanceof Number sweepAt ? sweepAt.longValue() : null);
        pending.setSweepAttempts(record.get("sweepAttempts") instanceof Number attempts ? attempts.intValue() : null);
        pending.setEpoch(record.get("epoch") instanceof Number epoch ? epoch.longValue() : null);
        return pending;
    }

    /**
     * What the sweep's read can still tell of a record it cannot read: its place in
     * the queue and its attempts, and no number.
     */
    private static PendingContinuation unreadablePendingContinuation(Object value) {
        var pending = new PendingContinuation();
        if (value instanceof Document record) {
            pending.setSweepAt(record.get("sweepAt") instanceof Number sweepAt ? sweepAt.longValue() : null);
            pending.setSweepAttempts(record.get("sweepAttempts") instanceof Number attempts ? attempts.intValue() : null);
        }
        return pending;
    }

    @Override
    public List<String> getConversationIdsByUserId(String userId) {
        return conversationIdsWhere(new Document("userId", userId));
    }

    @Override
    public List<String> getConversationIdsByUserIdPrefix(String prefix) {
        return conversationIdsWhere(new Document("userId", Pattern.compile("^" + Pattern.quote(prefix))));
    }

    private List<String> conversationIdsWhere(Document filter) {
        List<String> ids = new ArrayList<>();
        conversationCollectionDocument.find(scoped(filter))
                .projection(new Document(OBJECT_ID, 1))
                .forEach(document -> ids.add(document.get(OBJECT_ID).toString()));
        return ids;
    }

    @Override
    public long deleteConversationsByUserId(String userId) {
        return conversationCollectionDocument.deleteMany(scoped(new Document("userId", userId))).getDeletedCount();
    }

    @Override
    public ConversationMemorySnapshot readIncludingDeleted(String id, Integer version)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {

        return loadConversationMemorySnapshot(id);
    }

    @Override
    public IResourceStore.IResourceId create(ConversationMemorySnapshot content) throws IResourceStore.ResourceStoreException {
        final String conversationId = storeConversationMemorySnapshot(content);

        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return conversationId;
            }

            @Override
            public Integer getVersion() {
                return 0;
            }
        };
    }

    @Override
    public ConversationMemorySnapshot read(String id, Integer version) throws IResourceStore.ResourceNotFoundException {
        return loadConversationMemorySnapshot(id);
    }

    @Override
    public Integer update(String id, Integer version, ConversationMemorySnapshot content) throws IResourceStore.ResourceStoreException {
        storeConversationMemorySnapshot(content);
        return 0;
    }

    @Override
    public void delete(String id, Integer version) {
        // todo implement
    }

    @Override
    public void deleteAllPermanently(String id) {
        // todo implement
    }

    @Override
    public IResourceStore.IResourceId getCurrentResourceId(final String id) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return 0;
            }
        };
    }
}
