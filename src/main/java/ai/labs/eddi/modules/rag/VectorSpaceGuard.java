/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.model.VectorSpace;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.utils.LogSanitizer;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Knows which {@linkplain VectorSpace vector space} each knowledge base's
 * vectors are in, and refuses to search or write in another one.
 *
 * <h2>Two records, because two different things are true</h2>
 * <ul>
 * <li><b>Which model made the vectors</b> is a fact about a <em>knowledge
 * base</em>: retrieval and deletion are filtered by the chunk tag, so two
 * knowledge bases that share one table can hold different models without
 * touching each other. It is recorded per store <em>location</em> and <em>chunk
 * tag</em> ({@link KnowledgeBaseStorage#chunkKbId}) — the id in the per-id
 * layout, the name in the 6.5.0 layout, where two same-named knowledge bases
 * share the tag and so, by definition, one record.</li>
 * <li><b>The vector size</b> is a fact about the <em>table</em>: its column has
 * one. It is recorded per location, and for pgvector checked against the real
 * column ({@code atttypmod}), which nothing can contradict.</li>
 * </ul>
 * Both live in EDDI's own database, next to the ingestion state, keyed by a
 * digest. The alternative for pgvector, a metadata table in the vector
 * database, was rejected: no other store has an equivalent place and it needs
 * DDL rights.
 *
 * <h2>Knowledge bases from before this check</h2>
 * <p>
 * With no record, a knowledge base adopts the space it is configured for on its
 * first use, under its own key — so one knowledge base's adoption never tells
 * another to re-embed. That cannot be verified against the vectors already
 * there. It is not done when the configured space cannot be resolved
 * ({@code ${vars:…}} that did not resolve): the call is refused, retryable.
 *
 * <h2>In a cluster</h2>
 * <p>
 * Reads are cached per node for {@link #CACHE_TTL}. A search may therefore use
 * a record up to that old; a write never does
 * ({@link #requireCompatibleForWrite}), because a vector written into the wrong
 * space stays. A re-embed marks the record durably before it removes anything
 * ({@link #markRebuilding}), so every node refuses the knowledge base while it
 * is being rebuilt, and after a re-embed that died half-way.
 */
@ApplicationScoped
public class VectorSpaceGuard {

    private static final Logger LOGGER = Logger.getLogger(VectorSpaceGuard.class);

    static final String MODEL_PREFIX = "vector-space:model:";
    static final String SIZE_PREFIX = "vector-space:size:";

    /** Counter of refusals, tagged by reason only (never by knowledge base). */
    public static final String REFUSED_METRIC = "eddi.rag.vector_space.refused";

    /** Reads of a record are cached this long; this node's own writes are not. */
    static final Duration CACHE_TTL = Duration.ofSeconds(30);

    /** A refusal is logged at most this often per knowledge base. */
    static final Duration LOG_INTERVAL = Duration.ofMinutes(1);

    /** pgvector's {@code dimension} parameter default (OpenAI small). */
    public static final int PGVECTOR_DEFAULT_DIMENSION = 1536;

    private final IIngestionStateStore stateStore;
    private final GlobalVariableResolver variables;

    /**
     * The real column size of a pgvector table. Null in tests that build the guard
     * by hand.
     */
    @Inject
    EmbeddingStoreFactory storeFactory;

    @Inject
    MeterRegistry meterRegistry;

    /**
     * Redacts a vector store's failure for the log line. Field-injected; null in
     * tests that build the guard by hand, which then redact credential shapes only.
     */
    @Inject
    KnowledgeBaseFailureRedactor failureRedactor;

    private final Cache<String, String> recorded = Caffeine.newBuilder().maximumSize(4_000).expireAfterWrite(CACHE_TTL).build();
    private final Cache<String, Boolean> recentlyLogged = Caffeine.newBuilder().maximumSize(2_000).expireAfterWrite(LOG_INTERVAL).build();

    /** Locations whose adoption was logged already — once per process is enough. */
    private final Set<String> adoptionLogged = ConcurrentHashMap.newKeySet();

    /**
     * Knowledge bases being re-embedded by this instance, with how many re-embeds
     * of each are in flight here. A count, not a set: two re-embeds of one
     * knowledge base can overlap on a node — the second after the first one's claim
     * expired ({@link #REEMBED_CLAIM_LEASE}) — and the first one to finish must not
     * clear the flag the other still relies on.
     */
    private final Map<String, Integer> underMaintenance = new ConcurrentHashMap<>();
    /**
     * Where each knowledge base's rebuild mark was written, by knowledge base id:
     * the location a {@code ${vars:…}} store parameter resolved to when the mark
     * was set. {@link #unmarkRebuilding} puts the previous record back there, not
     * at whatever the variable names by the time a refused re-embed takes the mark
     * back.
     */
    private final Map<String, Identity> markedAt = new ConcurrentHashMap<>();

    /**
     * The key of a knowledge base's re-embed claim in the state store's run table.
     * Outside the {@code ragConfigId:sourceId} namespace of the source claims, like
     * the other keys of this class, so no source id can collide with it.
     */
    static final String REEMBED_CLAIM_PREFIX = "vector-space:reembed:";

    /**
     * How long a re-embed claim is honoured without being released. There is no
     * heartbeat: a node that dies holding the claim blocks re-embedding of that
     * knowledge base for this long, and a re-embed still working after it can be
     * taken over. Generous on purpose: it covers the embedding probe, the scan of
     * the other knowledge bases and the removal of every vector — a tagged delete
     * in a large table or collection can take minutes — and a takeover of a live
     * re-embed is the worse failure of the two. The same 30 minutes a document
     * replacement waits for its lease.
     */
    public static final Duration REEMBED_CLAIM_LEASE = Duration.ofMinutes(30);

    @Inject
    public VectorSpaceGuard(IIngestionStateStore stateStore, GlobalVariableResolver variables) {
        this.stateStore = stateStore;
        this.variables = variables;
    }

    /**
     * Gives the guard the factory that reads a pgvector table's real column size;
     * for tests built by hand.
     */
    public void useStoreFactory(EmbeddingStoreFactory factory) {
        this.storeFactory = factory;
    }

    /**
     * What the model record holds while a re-embed removes and rebuilds the
     * vectors, followed by what it held before. Durable and shared by every node: a
     * write anywhere in the cluster that reads it is refused, and a re-embed that
     * died half-way leaves it behind, so the knowledge base is refused — never
     * searched half-empty — until it is re-embedded again.
     */
    static final String REBUILDING_PREFIX = "rebuilding|";

    /**
     * What a check found.
     *
     * @param rebuilding
     *            a re-embed is removing and rebuilding the vectors, or one did not
     *            finish; search and ingest are refused until one does
     */
    public record Status(boolean applicable, VectorSpace stored, VectorSpace configured, boolean matches, boolean rebuilding) {
    }

    /**
     * Whether a vector space is tracked for this configuration: an external store
     * with a location and a chunk tag. An in-memory store is replaced when its
     * embedding configuration changes (see {@code EmbeddingStoreFactory}).
     */
    public static boolean applies(String ragConfigId, RagConfiguration config) {
        return identityOf(ragConfigId, config) != null;
    }

    private record Identity(String location, String chunkKbId) {
        String modelKey() {
            return MODEL_PREFIX + digest(location + "\n" + chunkKbId);
        }

        String sizeKey() {
            return SIZE_PREFIX + digest(location);
        }
    }

    private static Identity identityOf(String ragConfigId, RagConfiguration config) {
        return identityOf(null, ragConfigId, config);
    }

    private static Identity identityOf(GlobalVariableResolver resolver, String ragConfigId, RagConfiguration config) {
        String location = locationOf(resolver, ragConfigId, config);
        if (location == null) {
            return null;
        }
        try {
            return new Identity(location, KnowledgeBaseStorage.chunkKbId(ragConfigId, config));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Where the knowledge base's vectors are, with the global variables its store
     * parameters name resolved the way the store factory resolves them — so
     * {@code ${vars:host}} and the host it stands for are one location. Aliases a
     * resolver cannot see ({@code localhost} and {@code 127.0.0.1}, two DNS names
     * of one server, a vault reference and the secret it holds) are not recognised;
     * the documentation says so.
     *
     * @throws OperatorFailureException
     *             when a variable cannot be resolved now
     */
    public String locationOf(String ragConfigId, RagConfiguration config) {
        return locationOf(variables, ragConfigId, config);
    }

    private static String locationOf(GlobalVariableResolver resolver, String ragConfigId, RagConfiguration config) {
        RagConfiguration resolved = config;
        Map<String, String> params = config.getStoreParameters();
        if (resolver != null && params != null && params.values().stream().anyMatch(value -> value != null && value.contains("${"))) {
            Map<String, String> values;
            try {
                values = resolver.resolveAll(params);
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not resolve the store parameters of knowledge base '%s': %s", LogSanitizer.sanitize(config.getName()),
                        LogSanitizer.sanitize(String.valueOf(e.getMessage())));
                throw unresolved();
            }
            resolved = new RagConfiguration();
            resolved.setName(config.getName());
            resolved.setStoreNamespace(config.getStoreNamespace());
            resolved.setStoreType(config.getStoreType());
            resolved.setStoreParameters(values == null ? params : values);
        }
        return KnowledgeBaseStorage.vectorSpaceLocation(ragConfigId, resolved);
    }

    /**
     * The space {@code config} writes and searches in.
     *
     * @throws OperatorFailureException
     *             when a global variable it names cannot be resolved right now:
     *             nothing is judged, adopted or reset on text that is not the
     *             configuration's real value
     */
    public VectorSpace configured(RagConfiguration config) {
        Map<String, String> params = config.getEmbeddingParameters();
        if (params != null && !params.isEmpty()) {
            Map<String, String> resolved;
            try {
                resolved = variables == null ? params : variables.resolveAll(params);
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not resolve the embedding parameters of knowledge base '%s': %s",
                        LogSanitizer.sanitize(config.getName()), LogSanitizer.sanitize(String.valueOf(e.getMessage())));
                throw unresolved();
            }
            if (resolved != null) {
                params = resolved;
            }
        }
        VectorSpace space = VectorSpace.ofResolved(config, params);
        if (space == null) {
            throw unresolved();
        }
        return space;
    }

    private static OperatorFailureException unresolved() {
        return new OperatorFailureException("This knowledge base's embedding settings name a global variable that could not be "
                + "resolved right now, so its embedding space cannot be checked. Nothing was changed; try again.");
    }

    /**
     * Compares the recorded space with the configured one without changing
     * anything. Used by the status endpoint.
     */
    public Status status(String ragConfigId, RagConfiguration config) {
        Identity identity = identityOf(variables, ragConfigId, config);
        if (identity == null) {
            return new Status(false, null, null, true, false);
        }
        VectorSpace configured = configured(config);
        String raw = read(identity.modelKey(), false);
        if (isRebuilding(raw)) {
            return new Status(true, storedFrom(raw.substring(REBUILDING_PREFIX.length()), identity), configured, false, true);
        }
        VectorSpace stored = storedFrom(raw, identity);
        // The size that ingestion holds this knowledge base to (verifyDimension): a
        // pgvector table's real column first, the size recorded for the location
        // otherwise. A configured size that differs is reported now, not first by a
        // failed ingestion; an unknown size on either side is not a conflict.
        Integer column = "pgvector".equals(config.getStoreType()) ? realColumnDimension(ragConfigId, config) : null;
        Integer locationSize = column != null ? column : stored != null ? stored.dimension() : readSize(identity);
        boolean sizeConflicts = configured.dimension() != null && locationSize != null && !configured.dimension().equals(locationSize);
        if (stored == null) {
            // No model recorded for this knowledge base yet; the location may still hold
            // other knowledge bases' vectors, or a table, of a known size.
            return new Status(true, null, configured, !sizeConflicts, false);
        }
        return new Status(true, stored, configured, !configured.conflictsWith(stored) && !sizeConflicts, false);
    }

    private static boolean isRebuilding(String raw) {
        return raw != null && raw.startsWith(REBUILDING_PREFIX);
    }

    private VectorSpace storedFrom(String raw, Identity identity) {
        VectorSpace model = VectorSpace.decode(raw);
        if (model == null) {
            return null;
        }
        return model.withDimension(readSize(identity));
    }

    /**
     * The vector size recorded for the knowledge base's location, or null. Used by
     * a re-embed to see whether the size it is about to write is the one the
     * location holds.
     */
    public Integer recordedSize(String ragConfigId, RagConfiguration config) {
        Identity identity = identityOf(variables, ragConfigId, config);
        return identity == null ? null : readSize(identity);
    }

    private Integer readSize(Identity identity) {
        return readSize(identity, false);
    }

    private Integer readSize(Identity identity, boolean fresh) {
        String raw = read(identity.sizeKey(), fresh);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Refuses when the recorded space differs from the configured one; records the
     * configured one when there is none. A failure to read or write the record is
     * logged and lets the call through: an unavailable state store must not take
     * retrieval down, and nothing was found to be wrong.
     *
     * @throws VectorSpaceMismatchException
     *             on a mismatch, or while this knowledge base is being re-embedded
     * @throws OperatorFailureException
     *             when the configured space cannot be resolved
     */
    public void requireCompatible(String ragConfigId, RagConfiguration config) {
        requireCompatible(ragConfigId, config, false, false);
    }

    /**
     * {@link #requireCompatible} for a caller about to write vectors: the record is
     * read from the store, not from this node's cache, so a re-embed or a model
     * change made on another node a moment ago is seen — a write into the wrong
     * space would stay in the knowledge base, a stale search only lasts the cache's
     * lifetime. A knowledge base whose earlier content is still owed a removal is
     * refused as well ({@link #requireNoRemovalOwed}). Two state-store reads per
     * call.
     */
    public void requireCompatibleForWrite(String ragConfigId, RagConfiguration config) {
        requireCompatibleForWrite(ragConfigId, config, null);
    }

    /**
     * {@link #requireCompatibleForWrite} judging, and for a knowledge base with no
     * record recording, the space the writer's embedding model was built in
     * ({@code EmbeddingModelFactory#spaceOf}) rather than the configuration as it
     * resolves now. The two differ when a {@code ${vars:...}} in the embedding
     * parameters changed while the documents were being embedded: the vectors are
     * the held model's, and a record of the new value over them would accept every
     * later write of the new model into a knowledge base that holds the old one's
     * vectors.
     *
     * @param embeddedWith
     *            the space the vectors were made in; {@code null} when not known,
     *            and then the configuration is resolved now
     */
    public void requireCompatibleForWrite(String ragConfigId, RagConfiguration config, VectorSpace embeddedWith) {
        requireNoRemovalOwed(ragConfigId);
        requireCompatible(ragConfigId, config, true, true, embeddedWith);
    }

    /**
     * {@link #requireCompatibleForWrite} for a writer that has not embedded
     * anything yet: the same fresh check, but a knowledge base with no record is
     * not given one. Its first embedding may still fail — a provider error, a wrong
     * model name — and a model recorded then would refuse the corrected
     * configuration of a knowledge base that holds no vectors. The writer records
     * the model with {@link #requireCompatibleForWrite} once an embedding has come
     * back.
     */
    public void requireCompatibleBeforeEmbedding(String ragConfigId, RagConfiguration config) {
        requireNoRemovalOwed(ragConfigId);
        requireCompatible(ragConfigId, config, true, false, null);
    }

    /**
     * Nothing is ingested into a knowledge base whose earlier content is still owed
     * a removal.
     */
    public static class RemovalOwedException extends IllegalStateException {

        /** What a REST answer carries as {@code code} for this refusal. */
        public static final String CODE = "REMOVAL_OWED";

        public RemovalOwedException(String message) {
            super(message);
        }
    }

    /**
     * Refuses a write into a knowledge base while the removal of everything it held
     * is still owed. Such a removal is recorded when the knowledge base is erased
     * or permanently deleted and its vector store may not be opened yet; it deletes
     * by the knowledge base's tag once it may. The document of an erased knowledge
     * base is kept (a workflow may name it), so it could be given new settings and
     * new content — which the owed removal would then take with the old. Until the
     * removal is made, every writer is refused here: a document handed in directly,
     * a source's run, an import that ingests.
     *
     * @throws RemovalOwedException
     *             when such a removal is owed, or the records cannot be read
     */
    public void requireNoRemovalOwed(String ragConfigId) {
        boolean owed;
        try {
            owed = stateStore.pendingCleanups(ragConfigId).stream().anyMatch(IIngestionStateStore.PendingCleanup::isWholeKnowledgeBase);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not read the removals knowledge base %s is owed", LogSanitizer.sanitize(ragConfigId));
            throw new RemovalOwedException("Whether an earlier erasure of this knowledge base still owes a removal could not be read, so "
                    + "nothing is ingested for now. Try again.");
        }
        if (owed) {
            throw new RemovalOwedException("This knowledge base was erased, and what it held is still waiting to be removed from its "
                    + "vector store: the vault grant of the store's secret does not allow knowledge-base work yet. Nothing can be "
                    + "ingested into it until then, because the removal would take the new content with the old. Ask an administrator "
                    + "to open that secret's grant (allowedAgents [\"*\"]); the removal is then made by itself. Or create a new "
                    + "knowledge base.");
        }
    }

    private void requireCompatible(String ragConfigId, RagConfiguration config, boolean fresh, boolean adoptIfAbsent) {
        requireCompatible(ragConfigId, config, fresh, adoptIfAbsent, null);
    }

    private void requireCompatible(String ragConfigId, RagConfiguration config, boolean fresh, boolean adoptIfAbsent,
                                   VectorSpace embeddedWith) {
        Identity identity = identityOf(variables, ragConfigId, config);
        if (identity == null) {
            return;
        }
        if (underMaintenance.containsKey(ragConfigId)) {
            refused("maintenance");
            throw new VectorSpaceMismatchException(rebuildingMessage(ragConfigId));
        }
        VectorSpace configured = embeddedWith != null ? embeddedWith : configured(config);
        String raw;
        try {
            raw = read(identity.modelKey(), fresh);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not read the vector space of knowledge base %s", LogSanitizer.sanitize(ragConfigId));
            if (fresh) {
                throw unreadable();
            }
            // A search is let through: an unavailable state store must not take
            // retrieval down, and nothing was found to be wrong.
            return;
        }
        if (isRebuilding(raw)) {
            refused("maintenance");
            throw new VectorSpaceMismatchException(rebuildingMessage(ragConfigId));
        }
        VectorSpace model = VectorSpace.decode(raw);
        if (model == null) {
            // Only a writer records the model, as its vectors are the first ones made
            // in it. A search of a knowledge base with nothing recorded must not: one
            // that holds no vectors yet would be pinned to a model nothing was made
            // with, and correcting the model would then need a re-embed of an empty
            // knowledge base. A search that finds chunks records it afterwards
            // (adoptAfterRetrieval).
            if (adoptIfAbsent) {
                adopt(ragConfigId, config, identity, configured);
            }
            return;
        }
        // The model is judged before the size is even read: a known conflict is not
        // let through because the size record happens to be unavailable.
        if (!configured.sameModelAs(model)) {
            VectorSpace known = model;
            try {
                known = model.withDimension(readSize(identity, fresh));
            } catch (RuntimeException e) {
                // The message is only less exact without it.
            }
            refused("space");
            throw new VectorSpaceMismatchException(mismatchMessage(ragConfigId, known, configured));
        }
        VectorSpace stored;
        try {
            stored = model.withDimension(readSize(identity, fresh));
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not read the vector size of knowledge base %s", LogSanitizer.sanitize(ragConfigId));
            if (fresh) {
                throw unreadable();
            }
            return;
        }
        if (configured.conflictsWith(stored)) {
            refused("dimension");
            throw new VectorSpaceMismatchException(mismatchMessage(ragConfigId, stored, configured));
        }
    }

    /**
     * A writer is refused while the record cannot be read: a vector written into a
     * space that cannot be checked, or while another node is rebuilding, stays in
     * the knowledge base. Retryable; a search is not refused for this.
     */
    private static OperatorFailureException unreadable() {
        return new OperatorFailureException("This knowledge base's embedding space could not be read from the state store right now, "
                + "so nothing was written: vectors are not stored into a space that cannot be checked. Nothing was changed; try again.");
    }

    /**
     * Checks a measured vector size against what holds the vectors — the table's
     * real column for pgvector, the size recorded for the location otherwise — and,
     * when {@code record} is set and no size was known, records it.
     *
     * @param actual
     *            the size of an embedding the provider just returned
     * @param record
     *            whether to write the size down; true for ingestion, which is what
     *            decides it, false for a query
     * @throws VectorSpaceMismatchException
     *             when the size is not the one this knowledge base's vectors have
     */
    public void verifyDimension(String ragConfigId, RagConfiguration config, int actual, boolean record) {
        Identity identity = identityOf(variables, ragConfigId, config);
        if (identity == null || actual <= 0) {
            return;
        }
        if ("pgvector".equals(config.getStoreType())) {
            int declared = declaredPgVectorDimension(variables, config);
            Integer real = realColumnDimension(ragConfigId, config);
            int expected = real != null ? real : declared;
            if (expected > 0 && expected != actual) {
                refused("dimension");
                throw new VectorSpaceMismatchException("The embedding model returns vectors of " + actual + " dimensions, but this "
                        + "knowledge base's pgvector table " + (real != null ? "was made for " + real : "is configured for " + declared)
                        + " (storeParameters.dimension" + (config.getStoreParameters() != null && config.getStoreParameters().containsKey("dimension")
                                ? ""
                                : ", default " + PGVECTOR_DEFAULT_DIMENSION)
                        + "). Set storeParameters.dimension to " + actual + " and re-embed the knowledge base (POST /ragstore/rags/"
                        + ragConfigId + "/reembed): the table is recreated for the new size when no other knowledge base keeps rows in it; "
                        + "otherwise give this knowledge base a table of its own.");
            }
        }
        Integer size;
        try {
            // A write that is about to record the size reads it from the store: a size
            // another node recorded since this node cached its absence must be compared
            // with, not overwritten. (A search keeps the bounded cache.)
            size = readSize(identity, record);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not read the vector size of knowledge base %s; not checking it", LogSanitizer.sanitize(ragConfigId));
            if (record) {
                throw unreadable();
            }
            return;
        }
        if (size != null && size != actual) {
            refused("dimension");
            throw new VectorSpaceMismatchException("The embedding model returns vectors of " + actual + " dimensions, but this "
                    + "knowledge base's vector store holds vectors of " + size + ". Re-embed the knowledge base (POST /ragstore/rags/"
                    + ragConfigId + "/reembed) to rebuild its vectors in the new size; a store shared with other knowledge bases keeps "
                    + "one size, so give this one a location of its own if the others stay.");
        }
        if (record && size == null) {
            write(identity.sizeKey(), Integer.toString(actual));
        }
    }

    private Integer realColumnDimension(String ragConfigId, RagConfiguration config) {
        if (storeFactory == null) {
            return null;
        }
        try {
            // The catalogue only, remembered per store: this is asked for every document
            // and every query.
            return storeFactory.pgVectorColumnDimension(ragConfigId, config);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the real vector size of the pgvector table of knowledge base %s: %s",
                    LogSanitizer.sanitize(ragConfigId), KnowledgeBaseFailureRedactor.logText(failureRedactor, config, e));
            return null;
        }
    }

    /**
     * Records the configured space as the one this knowledge base's vectors are in,
     * with the size unknown — after they were removed to be made again.
     *
     * @param clearSize
     *            also forget the location's vector size: true when nothing else
     *            keeps vectors there
     */
    public void reset(String ragConfigId, RagConfiguration config, boolean clearSize) {
        Identity identity = identityOf(variables, ragConfigId, config);
        if (identity == null) {
            return;
        }
        // The location the mark was written at, not the one the configuration names
        // now: a store variable changed since would otherwise clear the mark at a store
        // that was not rebuilt, and leave the rebuilt one marked with nothing tracking
        // it.
        Identity marked = markedAt.remove(ragConfigId);
        if (marked != null) {
            identity = marked;
        }
        VectorSpace configured = configured(config);
        // The size first, the model last: the model write is what removes the rebuild
        // mark, so a failure before it leaves the knowledge base refused until the
        // re-embed is done, rather than published with the old size.
        if (clearSize) {
            write(identity.sizeKey(), "");
        }
        write(identity.modelKey(), configured.withDimension(null).encode());
    }

    /**
     * Writes the durable "being rebuilt" mark into the knowledge base's model
     * record, before anything is removed. Every node refuses search and ingest once
     * it reads the mark (a write at once — see {@link #requireCompatibleForWrite} —
     * a search within the cache's lifetime), and the mark outlives a crash of the
     * re-embed, so a knowledge base whose vectors may be half gone is refused
     * rather than answered from what is left. {@link #reset} replaces it;
     * {@link #unmarkRebuilding} puts back what was there when nothing was removed
     * after all.
     *
     * @return what the record held before, rebuild mark included, for
     *         {@link #unmarkRebuilding}; null when nothing is tracked for this
     *         configuration
     */
    public String markRebuilding(String ragConfigId, RagConfiguration config) {
        return mark(ragConfigId, config, null);
    }

    /**
     * {@link #markRebuilding} for a re-embed that holds the knowledge base's claim:
     * the mark is committed only while {@code claim} is still the re-embed claim,
     * in the state store's own write. A re-embed whose claim was reaped and taken
     * over while it waited — on a grant lookup, a slow store — cannot leave a
     * completed knowledge base marked as being rebuilt after its successor cleared
     * the mark.
     *
     * @throws IllegalStateException
     *             when the claim is no longer held; nothing was written
     */
    public String markRebuildingUnderClaim(String ragConfigId, RagConfiguration config, String claim) {
        return mark(ragConfigId, config, claim);
    }

    private String mark(String ragConfigId, RagConfiguration config, String claim) {
        Identity identity = identityOf(variables, ragConfigId, config);
        if (identity == null) {
            return null;
        }
        String previous = read(identity.modelKey(), true);
        // What the record held, mark included: a re-embed that did not finish left the
        // mark behind, and a retry that is refused before it removes anything must put
        // that mark back, not turn the knowledge base into one that looks whole.
        String held = previous == null ? "" : previous;
        // A re-embed that did not finish: what it saw before is still the truth.
        String before = isRebuilding(held) ? held.substring(REBUILDING_PREFIX.length()) : held;
        String marked = REBUILDING_PREFIX + before;
        if (claim == null) {
            write(identity.modelKey(), marked);
        } else {
            if (!stateStore.recordStoreFingerprintUnderClaim(identity.modelKey(), marked, reembedClaimKey(ragConfigId), claim)) {
                throw new IllegalStateException("the re-embed claim expired and another re-embed took the knowledge base over");
            }
            recorded.put(identity.modelKey(), marked);
        }
        markedAt.put(ragConfigId, identity);
        return held;
    }

    /**
     * Takes the mark back, restoring the record {@link #markRebuilding} returned:
     * for a re-embed that was refused before a single vector was removed.
     */
    public void unmarkRebuilding(String ragConfigId, RagConfiguration config, String previous) {
        // The record that was marked, not the one the configuration names now: a store
        // variable changed meanwhile would otherwise leave the marked record rebuilding
        // and write the previous value over another knowledge base location's record.
        Identity marked = markedAt.remove(ragConfigId);
        if (previous == null) {
            return;
        }
        String location;
        if (marked != null) {
            location = marked.modelKey();
        } else {
            Identity identity = identityOf(variables, ragConfigId, config);
            if (identity == null) {
                return;
            }
            location = identity.modelKey();
        }
        write(location, previous);
    }

    /**
     * {@link #unmarkRebuilding} for a re-embed that holds the knowledge base's
     * claim: the previous record is written back only while {@code claim} is still
     * the re-embed claim, in the state store's own write (see
     * {@link #markRebuildingUnderClaim}), at the location this re-embed marked. The
     * tracked entry is dropped only after that write succeeded, and only while it
     * still names that location, so a re-embed that took the claim over and marked
     * its own location keeps its mark.
     *
     * @return whether the record was put back; {@code false} when the claim is no
     *         longer held (nothing was written and the tracked entry is kept) or
     *         nothing is tracked
     */
    public boolean unmarkRebuildingUnderClaim(String ragConfigId, RagConfiguration config, String previous, String claim) {
        if (previous == null) {
            markedAt.remove(ragConfigId);
            return false;
        }
        Identity marked = markedAt.get(ragConfigId);
        if (marked == null) {
            return false;
        }
        String location = marked.modelKey();
        if (!stateStore.recordStoreFingerprintUnderClaim(location, previous, reembedClaimKey(ragConfigId), claim)) {
            return false;
        }
        recorded.put(location, previous);
        markedAt.remove(ragConfigId, marked);
        return true;
    }

    private static String rebuildingMessage(String ragConfigId) {
        return "This knowledge base is being re-embedded, or a re-embed of it did not finish: its vectors are removed and made "
                + "again, so searching and ingesting are refused until that is done. If none of its sources is running, re-embed "
                + "it again (POST /ragstore/rags/" + ragConfigId + "/reembed).";
    }

    /**
     * Marks a knowledge base as being re-embedded by this instance. Counted: every
     * call needs its own {@link #endMaintenance}, and the flag stays until the last
     * one.
     */
    public void beginMaintenance(String ragConfigId) {
        underMaintenance.merge(ragConfigId, 1, Integer::sum);
    }

    public void endMaintenance(String ragConfigId) {
        underMaintenance.computeIfPresent(ragConfigId, (id, count) -> count > 1 ? count - 1 : null);
    }

    /**
     * Takes the knowledge base's re-embed claim: exclusive, cluster-wide, and
     * expiring after {@link #REEMBED_CLAIM_LEASE}. Built on the run slot the
     * sources use ({@link IIngestionStateStore#startRun}), under a key of its own:
     * the state store's unique index on a key's {@code RUNNING} row is what makes
     * it exclusive on every node, and a claim left by a node that died is reaped
     * here, once its lease has passed, before the new one is taken.
     *
     * <p>
     * Every re-embed takes it, including one of a knowledge base without sources,
     * which has no source claim to exclude another re-embed with.
     *
     * @return the claim, for {@link #releaseReembed} and {@link #holdsReembed};
     *         empty when another re-embed holds it
     */
    public Optional<String> claimReembed(String ragConfigId) {
        String key = reembedClaimKey(ragConfigId);
        Instant now = Instant.now();
        // The cut-off only judges a claim without a deadline; every one taken here
        // carries one.
        stateStore.reapStaleRuns(key, now.minus(REEMBED_CLAIM_LEASE));
        return stateStore.startRun(key, now.plus(REEMBED_CLAIM_LEASE));
    }

    /**
     * Releases a claim from {@link #claimReembed}. Fenced on the claim: once it has
     * expired and another re-embed took the knowledge base over, this releases
     * nothing (the state store logs that the claim was already closed).
     */
    public void releaseReembed(String ragConfigId, String claim) {
        stateStore.finishRun(new IngestionRun(claim, reembedClaimKey(ragConfigId), IngestionRun.Status.MAINTENANCE, null,
                Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null));
    }

    /**
     * Whether {@code claim} is still the knowledge base's re-embed claim: false
     * once it expired and was reaped, or another re-embed holds the knowledge base.
     * A re-embed checks it before it writes the record, so one whose claim was
     * taken over does not clear the rebuild mark of the one that took it.
     */
    public boolean holdsReembed(String ragConfigId, String claim) {
        return stateStore.activeRun(reembedClaimKey(ragConfigId)).map(run -> claim.equals(run.runId())).orElse(false);
    }

    /**
     * Refuses a direct write while a re-embed of the knowledge base is in flight on
     * any node: while it holds its claim, from before it marks the record until
     * after it has reset it. Read from the state store, never cached, like the
     * record before a write; and like it, a write is refused when the claim cannot
     * be read. A claim older than its lease is not counted: its node died, and the
     * rebuild mark it may have left refuses the write anyway.
     *
     * <p>
     * A source run does not call this: it holds its source's claim, which a
     * re-embed must take first, and the runs a re-embed starts at its end are
     * started while it still holds its own claim.
     *
     * @throws VectorSpaceMismatchException
     *             while a re-embed holds the claim
     * @throws OperatorFailureException
     *             when the claim cannot be read
     */
    public void requireNoReembedInFlight(String ragConfigId, RagConfiguration config) {
        if (identityOf(variables, ragConfigId, config) == null) {
            return;
        }
        if (underMaintenance.containsKey(ragConfigId)) {
            refused("maintenance");
            throw new VectorSpaceMismatchException(rebuildingMessage(ragConfigId));
        }
        Optional<IngestionRun> claim;
        try {
            claim = stateStore.activeRun(reembedClaimKey(ragConfigId));
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not read the re-embed claim of knowledge base %s", LogSanitizer.sanitize(ragConfigId));
            throw unreadable();
        }
        Instant expired = Instant.now().minus(REEMBED_CLAIM_LEASE);
        if (claim.isPresent() && (claim.get().startedAt() == null || claim.get().startedAt().isAfter(expired))) {
            refused("maintenance");
            throw new VectorSpaceMismatchException(rebuildingMessage(ragConfigId));
        }
    }

    /** The state-store key of a knowledge base's re-embed claim. */
    public static String reembedClaimKey(String ragConfigId) {
        return REEMBED_CLAIM_PREFIX + ragConfigId;
    }

    /**
     * Logs a refusal at WARN, once a minute per knowledge base, without a stack
     * trace: a refused knowledge base is refused on every turn, and the turn is not
     * the news.
     */
    public void logRefusal(String ragConfigId, String knowledgeBaseName, Exception refusal) {
        if (recentlyLogged.asMap().putIfAbsent(ragConfigId, Boolean.TRUE) == null) {
            LOGGER.warnf("Knowledge base '%s' (%s) was refused: %s", LogSanitizer.sanitize(knowledgeBaseName),
                    LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(RagFailures.clientMessage(refusal)));
        }
    }

    /**
     * After a search that returned chunks: records the configured model for a
     * knowledge base that has none recorded — one created before EDDI tracked
     * vector spaces, whose vectors are evidently there. From then on a model change
     * is refused for it, as for any other. A search that found nothing records
     * nothing (see {@link #requireCompatible}). Never throws: the search has
     * already answered, and a mismatch found here refuses the next one.
     */
    public void adoptAfterRetrieval(String ragConfigId, RagConfiguration config) {
        adoptAfterRetrieval(ragConfigId, config, null);
    }

    /**
     * {@link #adoptAfterRetrieval} recording the space the search's embedding model
     * was built in ({@code EmbeddingModelFactory#spaceOf}), not the configuration
     * as it resolves now — see
     * {@link #requireCompatibleForWrite(String, RagConfiguration, VectorSpace)}.
     *
     * @param searchedWith
     *            the space the query was embedded in; {@code null} when not known,
     *            and then the configuration is resolved now
     */
    public void adoptAfterRetrieval(String ragConfigId, RagConfiguration config, VectorSpace searchedWith) {
        try {
            Identity identity = identityOf(variables, ragConfigId, config);
            if (identity == null || VectorSpace.decode(read(identity.modelKey(), false)) != null) {
                return;
            }
            adopt(ragConfigId, config, identity, searchedWith != null ? searchedWith : configured(config));
        } catch (VectorSpaceMismatchException | OperatorFailureException e) {
            // Refused from the next search on; this one has answered.
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not record the vector space of knowledge base %s: %s", LogSanitizer.sanitize(ragConfigId),
                    LogSanitizer.sanitize(String.valueOf(e.getMessage())));
        }
    }

    /**
     * Records the space {@code previous} is configured for, when nothing is
     * recorded for its location yet — called by an update that changes the
     * embedding model of a knowledge base in place, <em>before</em> the update is
     * stored. The record is otherwise only created by the first use, from the
     * configuration in force then, so a model changed before the first use since
     * the upgrade was adopted instead of refused, and old and new vectors mixed. A
     * record or a rebuild mark that exists is left alone: the write is conditional
     * on the record still being absent, so one that another writer stored since the
     * read is never replaced.
     *
     * <p>
     * Throws when the record cannot be established, so the caller leaves the old
     * configuration in force instead of storing a change the guard does not know
     * about.
     *
     * @throws VectorSpaceMismatchException
     *             when a re-embed holds the rebuild mark
     * @throws OperatorFailureException
     *             when the state store cannot be read or written
     */
    public void adoptPreviousIfAbsent(String ragConfigId, RagConfiguration previous) {
        try {
            Identity identity = identityOf(variables, ragConfigId, previous);
            if (identity == null) {
                return;
            }
            String current = read(identity.modelKey(), true);
            if (isRebuilding(current)) {
                // A re-embed claimed the knowledge base after the caller's check: a model
                // stored now would be recorded for vectors the old one is still making.
                throw new VectorSpaceMismatchException(rebuildingMessage(ragConfigId));
            }
            if (VectorSpace.decode(current) != null) {
                return;
            }
            VectorSpace before = configured(previous);
            if (!writeIfAbsent(identity.modelKey(), before.withDimension(null).encode())) {
                // A record appeared since the read, and stays - unless it is the
                // rebuild mark of a re-embed that started in between.
                if (isRebuilding(read(identity.modelKey(), true))) {
                    throw new VectorSpaceMismatchException(rebuildingMessage(ragConfigId));
                }
                return;
            }
            LOGGER.infof("Knowledge base %s had no recorded vector space when its embedding model was changed; recorded the previous "
                    + "one, %s, so the change is refused until the knowledge base is re-embedded", LogSanitizer.sanitize(ragConfigId),
                    before.describe());
        } catch (VectorSpaceMismatchException e) {
            throw e;
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not record the previous vector space of knowledge base %s", LogSanitizer.sanitize(ragConfigId));
            throw new OperatorFailureException("The embedding space the knowledge base is configured for now could not be recorded, so "
                    + "the change of embedding model was not stored: without that record the new model would be adopted and its vectors "
                    + "mixed with the old ones. Nothing was changed; try again.");
        }
    }

    private void adopt(String ragConfigId, RagConfiguration config, Identity identity, VectorSpace configured) {
        // The record was seen absent a moment ago, possibly in this node's cache: read
        // it
        // again from the store right before writing, so a rebuild mark or a record
        // another node wrote meanwhile is not replaced by an ordinary one; the write
        // below is conditional on the record still being absent, which closes the
        // window between this read and it.
        String current;
        try {
            current = read(identity.modelKey(), true);
        } catch (RuntimeException e) {
            // Not absorbed: a write must not go ahead on a record that could not be read.
            // (adoptAfterRetrieval, which only follows a search, catches it.)
            LOGGER.warnf(e, "Could not read the vector space of knowledge base %s", LogSanitizer.sanitize(ragConfigId));
            throw unreadable();
        }
        if (isRebuilding(current)) {
            refused("maintenance");
            throw new VectorSpaceMismatchException(rebuildingMessage(ragConfigId));
        }
        VectorSpace recordedNow = VectorSpace.decode(current);
        if (recordedNow != null) {
            if (!configured.sameModelAs(recordedNow)) {
                refused("space");
                throw new VectorSpaceMismatchException(mismatchMessage(ragConfigId, recordedNow, configured));
            }
            return;
        }
        try {
            // Conditional: a record another node wrote since the read above is not
            // replaced.
            if (!writeIfAbsent(identity.modelKey(), configured.withDimension(null).encode())) {
                String winner = read(identity.modelKey(), true);
                if (isRebuilding(winner)) {
                    refused("maintenance");
                    throw new VectorSpaceMismatchException(rebuildingMessage(ragConfigId));
                }
                VectorSpace recordedByOther = VectorSpace.decode(winner);
                if (recordedByOther != null && !configured.sameModelAs(recordedByOther)) {
                    refused("space");
                    throw new VectorSpaceMismatchException(mismatchMessage(ragConfigId, recordedByOther, configured));
                }
                return;
            }
        } catch (VectorSpaceMismatchException | OperatorFailureException e) {
            throw e;
        } catch (RuntimeException e) {
            // The winning record (or the conditional write itself) could not be read or
            // made: the write is refused like a fresh read that failed.
            LOGGER.warnf(e, "Could not record the vector space of knowledge base %s", LogSanitizer.sanitize(ragConfigId));
            throw unreadable();
        }
        if (adoptionLogged.add(identity.modelKey())) {
            LOGGER.infof("Knowledge base %s has no recorded vector space (it was created before EDDI tracked it). "
                    + "Adopting the configured one, %s; that cannot be verified against the vectors already in %s.",
                    LogSanitizer.sanitize(ragConfigId), configured.describe(), LogSanitizer.sanitize(config.getStoreType()));
        }
    }

    private String read(String key) {
        return read(key, false);
    }

    /**
     * @param fresh
     *            read from the state store, not from this node's cache (which is
     *            refreshed with what was read)
     */
    private String read(String key, boolean fresh) {
        String cached = fresh ? null : recorded.getIfPresent(key);
        if (cached == null) {
            cached = stateStore.storeFingerprint(key).orElse(null);
            // An absent record is remembered too (as ""): a knowledge base with no size
            // record would otherwise cost a state-store read on every agent turn.
            recorded.put(key, cached == null ? "" : cached);
        }
        return cached;
    }

    private void write(String key, String value) {
        stateStore.recordStoreFingerprint(key, value);
        recorded.put(key, value);
    }

    /**
     * Records the value only while nothing is recorded; {@code false}: a record
     * exists.
     */
    private boolean writeIfAbsent(String key, String value) {
        if (!stateStore.recordStoreFingerprintIfAbsent(key, value)) {
            recorded.invalidate(key);
            return false;
        }
        recorded.put(key, value);
        return true;
    }

    private void refused(String reason) {
        if (meterRegistry != null) {
            meterRegistry.counter(REFUSED_METRIC, "reason", reason).increment();
        }
    }

    static String mismatchMessage(String ragConfigId, VectorSpace stored, VectorSpace configured) {
        return "This knowledge base's vector store holds vectors made with " + stored.describe()
                + ", but it is now configured for " + configured.describe() + ". Vectors of different embedding "
                + "models cannot be searched together, so searching and ingesting are refused. Either change the "
                + "embedding settings back, or re-embed the knowledge base (POST /ragstore/rags/" + ragConfigId
                + "/reembed), which removes its vectors and ingests its sources again.";
    }

    /**
     * The vector size {@code storeParameters.dimension} declares for a pgvector
     * knowledge base, global variables resolved as the store factory resolves them
     * before it parses the value: the default when unset, {@code -1} when it is not
     * a number.
     *
     * @throws OperatorFailureException
     *             when a variable cannot be resolved now
     */
    public int declaredPgVectorDimension(RagConfiguration config) {
        return declaredPgVectorDimension(variables, config);
    }

    private static int declaredPgVectorDimension(GlobalVariableResolver resolver, RagConfiguration config) {
        Map<String, String> params = config.getStoreParameters();
        String raw = params == null ? null : params.get("dimension");
        if (raw != null && resolver != null && raw.contains("${")) {
            try {
                raw = resolver.resolveValue(raw);
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not resolve storeParameters.dimension of knowledge base '%s': %s",
                        LogSanitizer.sanitize(config.getName()), LogSanitizer.sanitize(String.valueOf(e.getMessage())));
                throw unresolved();
            }
        }
        if (raw == null || raw.isBlank()) {
            return PGVECTOR_DEFAULT_DIMENSION;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            // Not a number even once resolved; the store's own parsing reports it.
            return -1;
        }
    }

    /** A digest, because a location can contain a connection string. */
    static String digest(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8))).substring(0, 40);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
