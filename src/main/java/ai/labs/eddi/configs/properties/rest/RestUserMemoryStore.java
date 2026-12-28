/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.rest;

import ai.labs.eddi.configs.properties.IRestUserMemoryStore;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.UserMemoryWriteRules;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.GroupMemoryAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.PageBounds;
import io.quarkus.security.identity.SecurityIdentity;
import org.jboss.logging.Logger;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;

/**
 * REST implementation for persistent user memory operations.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@OrgBound
public class RestUserMemoryStore implements IRestUserMemoryStore {

    private final IUserMemoryStore userMemoryStore;
    private final SecurityIdentity identity;
    private final OwnershipValidator ownershipValidator;
    private final GroupMemoryAccessGuard groupMemoryAccessGuard;

    private static final Logger LOGGER = Logger.getLogger(RestUserMemoryStore.class);

    @Inject
    public RestUserMemoryStore(IUserMemoryStore userMemoryStore,
            SecurityIdentity identity,
            OwnershipValidator ownershipValidator,
            GroupMemoryAccessGuard groupMemoryAccessGuard) {
        this.userMemoryStore = userMemoryStore;
        this.identity = identity;
        this.ownershipValidator = ownershipValidator;
        this.groupMemoryAccessGuard = groupMemoryAccessGuard;
    }

    @Override
    public List<UserMemoryEntry> getAllMemories(String userId) {
        ownershipValidator.validateUserAccess(identity, userId);
        try {
            return userMemoryStore.getAllEntries(userId);
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.error("Failed to get all memories for user: " + userId, e);
            throw new InternalServerErrorException(e.getLocalizedMessage());
        }
    }

    @Override
    public List<UserMemoryEntry> getVisibleMemories(String userId, String agentId, List<String> groupIds, String recallOrder, int maxEntries) {
        ownershipValidator.validateUserAccess(identity, userId);
        PageBounds.requireLimit(maxEntries);
        // Every group a recall names must be one the caller is entitled to: a group id
        // also admits the team-owned "group:<id>" lessons a RETRO writes, so taking the
        // ids verbatim let anybody read any team's lessons by naming its group id. USE
        // on the group under workspaces; taking part in it (a discussion of their own,
        // or HUMAN membership) without — see GroupMemoryAccessGuard.
        groupMemoryAccessGuard.requireEntitledToEach(groupIds);
        try {
            return userMemoryStore.getVisibleEntries(userId, agentId, groupIds != null ? groupIds : List.of(), recallOrder, maxEntries);
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.error("Failed to get visible memories for user: " + userId, e);
            throw new InternalServerErrorException(e.getLocalizedMessage());
        }
    }

    @Override
    public List<UserMemoryEntry> searchMemories(String userId, String query) {
        ownershipValidator.validateUserAccess(identity, userId);
        try {
            return userMemoryStore.filterEntries(userId, query);
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.error("Failed to search memories for user: " + userId, e);
            throw new InternalServerErrorException(e.getLocalizedMessage());
        }
    }

    @Override
    public List<UserMemoryEntry> getMemoriesByCategory(String userId, String category) {
        ownershipValidator.validateUserAccess(identity, userId);
        try {
            return userMemoryStore.getEntriesByCategory(userId, category);
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.error("Failed to get memories by category for user: " + userId, e);
            throw new InternalServerErrorException(e.getLocalizedMessage());
        }
    }

    @Override
    public Response getMemoryByKey(String userId, String key) {
        ownershipValidator.validateUserAccess(identity, userId);
        try {
            var entry = userMemoryStore.getByKey(userId, key);
            if (entry.isPresent()) {
                return Response.ok(entry.get()).build();
            } else {
                throw new NotFoundException("No memory with key '" + key + "' found for user: " + userId);
            }
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.error("Failed to get memory by key for user: " + userId, e);
            throw new InternalServerErrorException(e.getLocalizedMessage());
        }
    }

    @Override
    public Response upsertMemory(UserMemoryEntry entry) {
        String violation = UserMemoryWriteRules.validate(entry);
        if (violation != null) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", violation)).build();
        }
        // Ownership first: a caller with no access to this user learns nothing
        // about which keys are reserved — they get the same 403 as for any key.
        ownershipValidator.validateUserAccess(identity, entry.userId());
        if (IUserMemoryStore.isRefusedWriteKey(entry.key())) {
            return reservedKeyRefusal(entry.key());
        }
        try {
            // The origin taint is provenance (UserMemoryWriteRules#originOfWrite): a
            // request a mail-started turn made stores its taint; an administrator's body
            // decides otherwise; anyone else's write keeps the taint of the entry it
            // replaces, so an ordinary user can neither set nor clear it.
            UserMemoryEntry statement = UserMemoryWriteRules.withDefaults(entry);
            String writerTaint = TurnOrigin.current();
            boolean administrator = ownershipValidator.isAdmin(identity);
            String replaced = writerTaint == null && !administrator ? originOfReplaced(statement) : null;
            String origin = UserMemoryWriteRules.originOfWrite(writerTaint, statement.origin(), administrator, replaced);
            String id = userMemoryStore.upsert(statement.withOrigin(origin));
            return Response.ok(Map.of("id", id)).build();
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.error("Failed to upsert memory entry", e);
            throw new InternalServerErrorException(e.getLocalizedMessage());
        }
    }

    @Override
    public Response deleteMemory(String entryId) {
        try {
            var entry = userMemoryStore.findEntryById(entryId);
            if (entry.isEmpty()) {
                throw new NotFoundException("Memory entry not found: " + entryId);
            }
            ownershipValidator.validateUserAccess(identity, entry.get().userId());
            if (UserMemoryWriteRules.isDocumentCardKey(entry.get().key())) {
                // A memory card goes with its library document: removing the document
                // removes the card.
                return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", UserMemoryWriteRules.documentCardKeyRefusal()))
                        .build();
            }
            if (IUserMemoryStore.isReservedKey(entry.get().key())) {
                // Deleting the Art. 18 row is what the admin unrestrict endpoint does,
                // with an audit entry. Here it let a restricted user release themselves.
                return reservedKeyRefusal(entry.get().key());
            }
            userMemoryStore.deleteEntry(entryId);
            return Response.noContent().build();
        } catch (NotFoundException e) {
            throw e;
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.error("Failed to delete memory entry: " + LogSanitizer.sanitize(entryId), e);
            throw new InternalServerErrorException(e.getLocalizedMessage());
        }
    }

    @Override
    public Response deleteAllForUser(String userId) {
        ownershipValidator.validateUserAccess(identity, userId);
        try {
            // Housekeeping, not an Art. 17 erasure (that is the GDPR admin endpoint):
            // the GDPR bookkeeping rows survive it.
            userMemoryStore.deleteAllExceptReserved(userId);
            return Response.noContent().build();
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.error("Failed to delete all memories for user: " + userId, e);
            throw new InternalServerErrorException(e.getLocalizedMessage());
        }
    }

    @Override
    public Response countMemories(String userId) {
        ownershipValidator.validateUserAccess(identity, userId);
        try {
            long count = userMemoryStore.countEntries(userId);
            return Response.ok(Map.of("userId", userId, "count", count)).build();
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.error("Failed to count memories for user: " + userId, e);
            throw new InternalServerErrorException(e.getLocalizedMessage());
        }
    }

    /**
     * The origin of the stored entry an upsert of {@code statement} replaces, or
     * null when there is none or it is untainted.
     */
    private String originOfReplaced(UserMemoryEntry statement) throws IResourceStore.ResourceStoreException {
        for (UserMemoryEntry stored : userMemoryStore.getAllEntries(statement.userId())) {
            if (IUserMemoryStore.atUpsertIdentity(statement, stored) && stored.isTainted()) {
                return stored.origin();
            }
        }
        return null;
    }

    private static Response reservedKeyRefusal(String key) {
        return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", new IUserMemoryStore.ReservedMemoryKeyException(key).getMessage()))
                .build();
    }
}
