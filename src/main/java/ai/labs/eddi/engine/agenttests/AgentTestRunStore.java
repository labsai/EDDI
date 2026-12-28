/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import java.util.Map;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Comparator;
import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Backend-agnostic store for {@link AgentTestRun} records, through
 * {@link IResourceStorageFactory} (MongoDB or PostgreSQL) at a single version —
 * the same pattern as {@code GroupConversationStore}.
 *
 * @since 6.5.0
 */
@ApplicationScoped
public class AgentTestRunStore implements IAgentTestRunStore {

    private static final Logger LOGGER = Logger.getLogger(AgentTestRunStore.class);

    public static final String COLLECTION_NAME = "agenttestruns";
    private static final int SINGLE_VERSION = 1;
    private static final String FIELD_AGENT_ID = "agentId";
    private static final String FIELD_STARTED_AT = "startedAt";
    private static final String FIELD_STATUS = "status";
    private static final String FIELD_STARTED_BY = "startedBy";
    private static final String FIELD_ERROR = "error";
    private static final String FIELD_CANCELLED_BY = "cancelledBy";
    private static final String FIELD_HEARTBEAT_AT = "heartbeatAt";
    private static final String FIELD_CONVERSATION_CLEANUP = "conversationCleanup";

    static final String STARTER_ERASED = "Stopped because the account that started the run was erased.";

    /** Attempts to change one run that other nodes keep writing to. */
    private static final int CHANGE_ATTEMPTS = 5;

    /**
     * Agent ids are hex ObjectIds or UUIDs. Anything else cannot have runs, and is
     * refused before it reaches either backend's query.
     */
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private final IResourceStorage<AgentTestRun> storage;

    @Inject
    public AgentTestRunStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder) {
        this.storage = storageFactory.create(COLLECTION_NAME, documentBuilder, AgentTestRun.class, FIELD_AGENT_ID, FIELD_STARTED_AT, FIELD_STATUS,
                FIELD_CONVERSATION_CLEANUP);
    }

    @Override
    public String create(AgentTestRun run) throws IResourceStore.ResourceStoreException {
        try {
            // The backend assigns the id on the first write (MongoDB has none before it).
            var resource = storage.newResource(run);
            // Once: every read adds the id, and a second write could put back what
            // somebody else changed in between.
            storage.store(resource);
            return resource.getId();
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to create agent test run: " + e.getMessage(), e);
        }
    }

    @Override
    public void update(AgentTestRun run) throws IResourceStore.ResourceStoreException {
        if (run.id() == null) {
            throw new IllegalArgumentException("run.id is required to update a run");
        }
        try {
            storage.store(storage.newResource(run.id(), SINGLE_VERSION, run));
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to update agent test run: " + e.getMessage(), e);
        }
    }

    @Override
    public void updateIfHeartbeat(AgentTestRun run, long expectedHeartbeatAt)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        if (run.id() == null) {
            throw new IllegalArgumentException("run.id is required to update a run");
        }
        try {
            storage.storeIfFieldEquals(storage.newResource(run.id(), SINGLE_VERSION, run), FIELD_HEARTBEAT_AT, expectedHeartbeatAt);
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to update agent test run: " + e.getMessage(), e);
        }
    }

    @Override
    public void updateIfWithoutHeartbeat(AgentTestRun run, AgentTestRun asRead)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        Map<String, String> expected = new HashMap<>();
        expected.put(FIELD_HEARTBEAT_AT, null);
        expected.put(FIELD_STATUS, asRead.status().name());
        expected.put(FIELD_STARTED_BY, asRead.startedBy());
        expected.put(FIELD_ERROR, asRead.error());
        expected.put(FIELD_CANCELLED_BY, asRead.cancelledBy());
        expected.put(FIELD_CONVERSATION_CLEANUP, asRead.conversationCleanup());
        try {
            storage.storeIfFieldsEqual(storage.newResource(asRead.id(), SINGLE_VERSION, run), expected);
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to update agent test run: " + e.getMessage(), e);
        }
    }

    @Override
    public AgentTestRun read(String runId) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        if (runId == null || !SAFE_ID.matcher(runId).matches()) {
            throw new IResourceStore.ResourceNotFoundException("Agent test run not found.");
        }
        try {
            var resource = storage.read(runId, SINGLE_VERSION);
            if (resource == null) {
                throw new IResourceStore.ResourceNotFoundException("Agent test run not found.");
            }
            return resource.getData().withId(runId);
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read agent test run: " + e.getMessage(), e);
        }
    }

    @Override
    public List<AgentTestRun> listByAgent(String agentId, int index, int limit) throws IResourceStore.ResourceStoreException {
        var results = new ArrayList<AgentTestRun>();
        // index is a page number; idsByAgent takes the number of rows to skip.
        // The page size storage applies (a limit below 1, or above its cap, is resolved
        // there), so
        // the offset never skips or repeats a row.
        int skip = (int) Math.min(Integer.MAX_VALUE, (long) Math.max(0, index) * IResourceStorage.resolveLimit(limit));
        for (var id : idsByAgent(agentId, skip, limit)) {
            try {
                var resource = storage.read(id.getId(), SINGLE_VERSION);
                if (resource != null) {
                    results.add(resource.getData().withId(id.getId()));
                }
            } catch (IOException e) {
                LOGGER.warnf("Could not read agent test run %s: %s", sanitize(id.getId()), e.getMessage());
            }
        }
        return results;
    }

    @Override
    public List<AgentTestRun> listByStatus(AgentTestRun.Status status, int limit) throws IResourceStore.ResourceStoreException {
        return firstBy(FIELD_STATUS, status.name(), limit);
    }

    @Override
    public List<AgentTestRun> listAwaitingCleanup(int limit) throws IResourceStore.ResourceStoreException {
        return firstBy(FIELD_CONVERSATION_CLEANUP, AgentTestRun.CLEANUP_PENDING, limit);
    }

    /** A run that cannot be read is left out and takes no other's place. */
    private List<AgentTestRun> firstBy(String field, String value, int limit) throws IResourceStore.ResourceStoreException {
        var results = new ArrayList<AgentTestRun>();
        int pageSize = IResourceStorage.resolveLimit(limit);
        List<IResourceStore.IResourceId> ids;
        int skip = 0;
        do {
            ids = idsBy(field, value, skip, pageSize);
            for (var id : ids) {
                if (results.size() >= limit) {
                    break;
                }
                try {
                    var resource = storage.read(id.getId(), SINGLE_VERSION);
                    if (resource != null) {
                        results.add(resource.getData().withId(id.getId()));
                    }
                } catch (IOException e) {
                    LOGGER.warnf("Could not read agent test run %s: %s", sanitize(id.getId()), e.getMessage());
                }
            }
            skip += pageSize;
        } while (results.size() < limit && ids.size() >= pageSize);
        return results;
    }

    @Override
    public List<AgentTestRun> listNaming(String person, int limit) throws IResourceStore.ResourceStoreException {
        Map<String, AgentTestRun> named = new LinkedHashMap<>();
        for (AgentTestRun run : listBy(FIELD_STARTED_BY, person, limit)) {
            named.put(run.id(), run);
        }
        for (AgentTestRun run : listBy(FIELD_CANCELLED_BY, person, limit)) {
            named.putIfAbsent(run.id(), run);
        }
        // Recorded before the canceller had a field of its own.
        for (AgentTestRun run : listBy(FIELD_ERROR, AgentTestRun.cancelledText(person), limit)) {
            named.putIfAbsent(run.id(), run);
        }
        return named.values().stream()
                .sorted(Comparator.comparing(AgentTestRun::startedAt, Comparator.nullsLast(Comparator.reverseOrder()))).limit(limit).toList();
    }

    private List<AgentTestRun> listBy(String field, String value, int limit) throws IResourceStore.ResourceStoreException {
        var results = new ArrayList<AgentTestRun>();
        // One page holds at most MAX_RESULT_LIMIT rows, whatever was asked for.
        for (int skip = 0; results.size() < limit; skip += IResourceStorage.MAX_RESULT_LIMIT) {
            var ids = idsBy(field, value, skip, IResourceStorage.MAX_RESULT_LIMIT);
            for (var id : ids) {
                AgentTestRun run = readIfPresent(id.getId());
                if (run != null && results.size() < limit) {
                    results.add(run);
                }
            }
            if (ids.size() < IResourceStorage.MAX_RESULT_LIMIT) {
                break;
            }
        }
        return results;
    }

    @Override
    public int pseudonymize(String person, String pseudonym) throws IResourceStore.ResourceStoreException {
        return pseudonymize(FIELD_STARTED_BY, person, person, pseudonym)
                + pseudonymize(FIELD_CANCELLED_BY, person, person, pseudonym)
                + pseudonymize(FIELD_ERROR, AgentTestRun.cancelledText(person), person, pseudonym);
    }

    private int pseudonymize(String field, String value, String person, String pseudonym) throws IResourceStore.ResourceStoreException {
        int changed = 0;
        List<IResourceStore.IResourceId> ids;
        do {
            // Always the first page: a changed run no longer matches.
            ids = idsBy(field, value, 0, IResourceStorage.MAX_RESULT_LIMIT);
            for (var id : ids) {
                if (pseudonymizeRun(id.getId(), person, pseudonym)) {
                    changed++;
                }
            }
        } while (ids.size() >= IResourceStorage.MAX_RESULT_LIMIT);
        return changed;
    }

    private boolean pseudonymizeRun(String runId, String person, String pseudonym) throws IResourceStore.ResourceStoreException {
        for (int attempt = 0; attempt < CHANGE_ATTEMPTS; attempt++) {
            AgentTestRun run = readIfPresent(runId);
            if (run == null) {
                return false;
            }
            AgentTestRun changed = run.withoutPerson(person, pseudonym);
            if (run.status() == AgentTestRun.Status.RUNNING && person.equals(run.startedBy())) {
                changed = changed.aborted(STARTER_ERASED, System.currentTimeMillis());
            }
            try {
                if (run.heartbeatAt() == null) {
                    updateIfWithoutHeartbeat(changed, run);
                } else {
                    updateIfHeartbeat(changed, run.heartbeatAt());
                }
                return true;
            } catch (IResourceStore.ResourceNotFoundException e) {
                return false;
            } catch (IResourceStore.ResourceModifiedException e) {
                // the run was written meanwhile: read it again
            }
        }
        throw new IResourceStore.ResourceStoreException("An agent test run kept changing while a name on it was replaced");
    }

    private AgentTestRun readIfPresent(String runId) throws IResourceStore.ResourceStoreException {
        try {
            return read(runId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        }
    }

    private List<IResourceStore.IResourceId> idsBy(String field, String value, int skip, int limit)
            throws IResourceStore.ResourceStoreException {
        try {
            var filter = new IResourceFilter.QueryFilters(List.of(IResourceFilter.QueryFilter.exact(field, value)));
            return storage.findResources(new IResourceFilter.QueryFilters[]{filter}, FIELD_STARTED_AT, skip, limit);
        } catch (RuntimeException e) {
            throw new IResourceStore.ResourceStoreException("Failed to list agent test runs: " + e.getMessage(), e);
        }
    }

    @Override
    public int pruneOlderRuns(String agentId, int keep) throws IResourceStore.ResourceStoreException {
        if (keep < 1) {
            keep = 1;
        }
        int deleted = 0;
        // Bounded sweep: anything beyond one page of surplus is caught by the next run.
        for (var id : idsByAgent(agentId, keep, IResourceStorage.MAX_RESULT_LIMIT)) {
            if (deleteEnded(id.getId())) {
                deleted++;
            }
        }
        return deleted;
    }

    /**
     * A run that executes stores its result here, and the conversations of a closed
     * run are found through its record only. The delete checks both again: a run
     * can be marked after it was read here.
     */
    private boolean deleteEnded(String runId) {
        try {
            AgentTestRun run = readIfPresent(runId);
            if (run == null || run.status() == AgentTestRun.Status.RUNNING || run.conversationCleanup() != null) {
                return false;
            }
            Map<String, String> expected = new HashMap<>();
            expected.put(FIELD_STATUS, run.status() != null ? run.status().name() : null);
            expected.put(FIELD_CONVERSATION_CLEANUP, null);
            return storage.removeIfFieldsEqual(runId, expected);
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            LOGGER.warnf("Agent test run %s is older than the runs to keep, but was not deleted: %s", sanitize(runId),
                    sanitize(e.getMessage()));
            return false;
        }
    }

    private List<IResourceStore.IResourceId> idsByAgent(String agentId, int index, int limit) throws IResourceStore.ResourceStoreException {
        if (agentId == null || !SAFE_ID.matcher(agentId).matches()) {
            return List.of();
        }
        try {
            var filter = new IResourceFilter.QueryFilters(List.of(IResourceFilter.QueryFilter.exact(FIELD_AGENT_ID, agentId)));
            return storage.findResources(new IResourceFilter.QueryFilters[]{filter}, FIELD_STARTED_AT, Math.max(index, 0), limit);
        } catch (RuntimeException e) {
            throw new IResourceStore.ResourceStoreException("Failed to list agent test runs: " + e.getMessage(), e);
        }
    }
}
