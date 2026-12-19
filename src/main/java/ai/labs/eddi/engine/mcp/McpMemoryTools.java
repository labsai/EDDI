/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.UserMemoryWriteRules;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.GroupMemoryAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.TurnOrigin;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.engine.mcp.McpToolUtils.MAX_PAGE_SIZE;
import static ai.labs.eddi.engine.mcp.McpToolUtils.clampLimit;
import static ai.labs.eddi.engine.mcp.McpToolUtils.errorJson;
import static ai.labs.eddi.engine.mcp.McpToolUtils.requireAnyRole;
import static ai.labs.eddi.engine.mcp.McpToolUtils.safeMessage;
import static ai.labs.eddi.engine.mcp.McpToolUtils.toolFailure;

/**
 * MCP tools for managing persistent user memories. Exposes CRUD, search, and
 * GDPR-compliant deletion as MCP-compliant tools.
 *
 * <p>
 * Reads need {@link McpRoles#CONVERSE} and are limited to the caller's own
 * userId (ownership-guarded); writes and deletes are
 * {@link McpRoles#ADMIN_ONLY}.
 *
 * <p>
 * Phase 11a — Persistent User Memory MCP integration.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@McpErrorResults
@McpAuditBinding
@OrgBound
public class McpMemoryTools {

    private static final Logger LOGGER = Logger.getLogger(McpMemoryTools.class);

    private final IUserMemoryStore userMemoryStore;
    private final IJsonSerialization jsonSerialization;
    private final SecurityIdentity identity;
    private final OwnershipValidator ownershipValidator;
    private final GroupMemoryAccessGuard groupMemoryAccessGuard;
    private final boolean authEnabled;

    @Inject
    public McpMemoryTools(IUserMemoryStore userMemoryStore, IJsonSerialization jsonSerialization, SecurityIdentity identity,
            OwnershipValidator ownershipValidator, GroupMemoryAccessGuard groupMemoryAccessGuard,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authEnabled) {
        this.groupMemoryAccessGuard = groupMemoryAccessGuard;
        this.userMemoryStore = userMemoryStore;
        this.jsonSerialization = jsonSerialization;
        this.identity = identity;
        this.ownershipValidator = ownershipValidator;
        this.authEnabled = authEnabled;
    }

    /** {@link #listUserMemories(String, Integer, Integer)} from the first entry. */
    public String listUserMemories(String userId, Integer limit) {
        return listUserMemories(userId, limit, null);
    }

    @Tool(name = "list_user_memories", description = "List persistent memory entries for a user, one page at a time, newest update first. "
            + "Returns structured facts, preferences, and context that agents have remembered about the user. "
            + "The result carries total, offset, limit and truncated=true when more entries follow: ask for the next page with "
            + "offset = offset + count.")
    public String listUserMemories(@ToolArg(description = "User ID (required)") String userId,
                                   @ToolArg(description = "Maximum number of entries to return (default: 50, max: 200)",
                                            required = false) Integer limit,
                                   @ToolArg(description = "Number of entries to skip, for paging (default: 0)", required = false) Integer offset) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_user_memories"));
        if (userId == null || userId.isBlank())
            return errorJson("userId is required");
        ownershipValidator.validateUserAccess(identity, userId);
        try {
            // Only the page is loaded (the store pages, newest update first), plus a count.
            long total = userMemoryStore.countEntries(userId);
            int maxEntries = clampLimit(limit, 50, MAX_PAGE_SIZE);
            int from = Math.max(offset != null ? offset : 0, 0);
            var page = userMemoryStore.getEntriesPage(userId, from, maxEntries);
            long to = (long) from + page.size();

            var result = new LinkedHashMap<String, Object>();
            result.put("userId", userId);
            result.put("count", page.size());
            result.put("total", total);
            result.put("offset", from);
            result.put("limit", maxEntries);
            result.put("truncated", to < total);
            if (to < total) {
                result.put("hint", "More entries follow: call again with offset=" + to + ".");
            }
            result.put("memories", page);
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            LOGGER.error("MCP list_user_memories failed for user: " + userId, e);
            return toolFailure(LOGGER, "list_user_memories", "Failed to list memories", e);
        }
    }

    @Tool(name = "get_visible_memories", description = "Get memories visible to a specific agent, "
            + "considering self/group/global visibility scopes. "
            + "Returns the memories that would be injected into a conversation with this agent.")
    // Not a pure read: with order=most_accessed the store counts the read
    // as an access (accessCount + 1), which changes what is recalled into
    // later conversations — so it is audited like the mutators.
    @McpAudited(subject = 0, target = 1)
    public String getVisibleMemories(@ToolArg(description = "User ID (required)") String userId,
                                     @ToolArg(description = "Agent ID to check visibility for (required)") String agentId,
                                     @ToolArg(description = "Comma-separated group IDs (optional)", required = false) String groupIds,
                                     @ToolArg(description = "Recall order: 'most_recent' or 'most_accessed' (default: most_recent)",
                                              required = false) String order,
                                     @ToolArg(description = "Maximum number of entries (default: 50)", required = false) Integer limit) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("get_visible_memories"));
        if (userId == null || userId.isBlank())
            return errorJson("userId is required");
        ownershipValidator.validateUserAccess(identity, userId);
        if (agentId == null || agentId.isBlank())
            return errorJson("agentId is required");
        try {
            List<String> groups = groupIds != null && !groupIds.isBlank()
                    ? Arrays.stream(groupIds.split(",")).map(String::trim).filter(id -> !id.isEmpty()).toList()
                    : List.of();
            try {
                // Same rule as REST: naming a group must not unlock its team memories.
                groupMemoryAccessGuard.requireEntitledToEach(groups);
            } catch (ForbiddenException e) {
                return errorJson("Access denied: you do not have access to one of the named groups");
            }
            String recallOrder = order != null && !order.isBlank() ? order : "most_recent";
            int maxEntries = clampLimit(limit, 50, MAX_PAGE_SIZE);

            var entries = userMemoryStore.getVisibleEntries(userId, agentId, groups, recallOrder, maxEntries);

            var result = new LinkedHashMap<String, Object>();
            result.put("userId", userId);
            result.put("agentId", agentId);
            result.put("count", entries.size());
            result.put("memories", entries);
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            LOGGER.error("MCP get_visible_memories failed", e);
            return toolFailure(LOGGER, "get_visible_memories", "Failed to get visible memories", e);
        }
    }

    /**
     * {@link #searchUserMemories(String, String, Integer)} with the default limit.
     */
    public String searchUserMemories(String userId, String query) {
        return searchUserMemories(userId, query, null);
    }

    @Tool(name = "search_user_memories", description = "Search user memories by keyword. " + "Filters across memory keys and values. "
            + "At most 'limit' entries are returned (default 50, max 200); truncated=true says more matched — narrow the query.")
    public String searchUserMemories(@ToolArg(description = "User ID (required)") String userId,
                                     @ToolArg(description = "Search query (required)") String query,
                                     @ToolArg(description = "Maximum number of entries to return (default: 50, max: 200)",
                                              required = false) Integer limit) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("search_user_memories"));
        if (userId == null || userId.isBlank())
            return errorJson("userId is required");
        ownershipValidator.validateUserAccess(identity, userId);
        if (query == null || query.isBlank())
            return errorJson("query is required");
        try {
            var matches = userMemoryStore.filterEntries(userId, query);
            int maxEntries = clampLimit(limit, 50, MAX_PAGE_SIZE);
            var entries = matches.size() > maxEntries ? matches.subList(0, maxEntries) : matches;

            var result = new LinkedHashMap<String, Object>();
            result.put("userId", userId);
            result.put("query", query);
            result.put("count", entries.size());
            result.put("total", matches.size());
            result.put("limit", maxEntries);
            result.put("truncated", matches.size() > maxEntries);
            if (matches.size() > maxEntries) {
                result.put("hint", "More entries matched: narrow the query.");
            }
            result.put("memories", entries);
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            LOGGER.error("MCP search_user_memories failed", e);
            return toolFailure(LOGGER, "search_user_memories", "Failed to search memories", e);
        }
    }

    @Tool(name = "get_memory_by_key", description = "Get a specific memory entry by its key name.")
    public String getMemoryByKey(@ToolArg(description = "User ID (required)") String userId,
                                 @ToolArg(description = "Memory key name (required)") String key) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("get_memory_by_key"));
        if (userId == null || userId.isBlank())
            return errorJson("userId is required");
        ownershipValidator.validateUserAccess(identity, userId);
        if (key == null || key.isBlank())
            return errorJson("key is required");
        try {
            var entry = userMemoryStore.getByKey(userId, key);
            if (entry.isPresent()) {
                return jsonSerialization.serialize(entry.get());
            } else {
                return errorJson("No memory found with key '" + key + "' for user: " + userId);
            }
        } catch (Exception e) {
            LOGGER.error("MCP get_memory_by_key failed", e);
            return toolFailure(LOGGER, "get_memory_by_key", "Failed to get memory", e);
        }
    }

    @Tool(name = "upsert_user_memory", description = "Insert or update a user memory entry. "
            + "Upsert semantics: self/group memories are keyed by (userId, key, agentId); " + "global memories are keyed by (userId, key).")
    @McpAudited(subject = 0)
    public String upsertUserMemory(@ToolArg(description = "User ID (required)") String userId,
                                   @ToolArg(description = "Memory key/name (required)") String key,
                                   @ToolArg(description = "Memory value (required)") String value,
                                   @ToolArg(description = "Source agent ID (required)") String agentId,
                                   @ToolArg(description = "Category: 'preference', 'fact', or 'context' (default: fact)",
                                            required = false) String category,
                                   @ToolArg(description = "Visibility: 'self', 'group', or 'global' (default: self)",
                                            required = false) String visibility,
                                   @ToolArg(description = "Comma-separated group IDs (optional; required for 'group' visibility, which no one can read without one)",
                                            required = false) String groupIds) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("upsert_user_memory"));
        if (userId == null || userId.isBlank())
            return errorJson("userId is required");
        if (key == null || key.isBlank())
            return errorJson("key is required");
        if (value == null || value.isBlank())
            return errorJson("value is required");
        if (agentId == null || agentId.isBlank())
            return errorJson("agentId is required");
        if (IUserMemoryStore.isRefusedWriteKey(key))
            return errorJson(safeMessage(new IUserMemoryStore.ReservedMemoryKeyException(key), "The key is reserved"));
        // Checked before the category is normalised: fromToolCall would quietly turn
        // "document" into "fact".
        if (UserMemoryWriteRules.isDocumentCategory(category))
            return errorJson("category must be one of " + UserMemoryWriteRules.CATEGORIES);
        try {
            var vis = visibility != null && !visibility.isBlank() ? Visibility.valueOf(visibility.trim().toLowerCase()) : Visibility.self;
            List<String> groups = groupIds == null || groupIds.isBlank()
                    ? List.of()
                    : Arrays.stream(groupIds.split(",")).map(String::trim).filter(g -> !g.isEmpty()).toList();

            // The caller's taint (UserMemoryEntry#origin): an MCP call a mail-started turn
            // made carries it, and no untainted conversation is then shown the value.
            var entry = UserMemoryEntry.fromToolCall(userId, agentId, null, groups, key, value, category, vis).withOrigin(TurnOrigin.current());
            // The same floor the REST API enforces — MCP used to accept a key REST
            // rejected, any value size, and a group entry with no group.
            String violation = UserMemoryWriteRules.validate(entry);
            if (violation != null) {
                return errorJson(violation);
            }

            String id = userMemoryStore.upsert(entry);

            return jsonSerialization.serialize(Map.of("id", id, "key", key, "status", "upserted"));
        } catch (IllegalArgumentException e) {
            return errorJson("Invalid visibility value. Use: self, group, or global");
        } catch (Exception e) {
            LOGGER.error("MCP upsert_user_memory failed", e);
            return toolFailure(LOGGER, "upsert_user_memory", "Failed to upsert memory", e);
        }
    }

    @Tool(name = "delete_user_memory", description = "Delete a specific memory entry by its database ID.")
    @McpAudited(target = 0)
    public String deleteUserMemory(@ToolArg(description = "Memory entry ID (required)") String entryId) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("delete_user_memory"));
        if (entryId == null || entryId.isBlank())
            return errorJson("entryId is required");
        try {
            var existing = userMemoryStore.findEntryById(entryId);
            if (existing.isEmpty()) {
                // As the REST endpoint answers 404: reporting "deleted" for an id that
                // names nothing (a typo, an id from the other datastore) told the caller
                // a deletion had happened.
                return errorJson("Memory entry not found: " + entryId);
            }
            if (UserMemoryWriteRules.isDocumentCardKey(existing.get().key())) {
                // A memory card goes with its library document.
                return errorJson(UserMemoryWriteRules.documentCardKeyRefusal());
            }
            if (IUserMemoryStore.isReservedKey(existing.get().key())) {
                // The Art. 18 flag is lifted through the GDPR admin unrestrict endpoint, which
                // audits it.
                return errorJson(safeMessage(new IUserMemoryStore.ReservedMemoryKeyException(existing.get().key()), "The key is reserved"));
            }
            userMemoryStore.deleteEntry(entryId);
            return jsonSerialization.serialize(Map.of("entryId", entryId, "status", "deleted"));
        } catch (Exception e) {
            LOGGER.error("MCP delete_user_memory failed", e);
            return toolFailure(LOGGER, "delete_user_memory", "Failed to delete memory", e);
        }
    }

    @Tool(name = "delete_all_user_memories", description = "Delete ALL memories for a user. "
            + "This action is irreversible! GDPR bookkeeping entries (keys starting with '_gdpr_') are kept; "
            + "use delete_user_data for a full GDPR Art. 17 erasure.")
    @McpAudited(subject = 0)
    public String deleteAllUserMemories(@ToolArg(description = "User ID (required)") String userId,
                                        @ToolArg(description = "Confirmation: must be 'CONFIRM' to proceed") String confirmation) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("delete_all_user_memories"));
        if (userId == null || userId.isBlank())
            return errorJson("userId is required");
        if (!"CONFIRM".equals(confirmation)) {
            return errorJson("You must pass confirmation='CONFIRM' to delete all memories. This action is irreversible.");
        }
        try {
            // Keeps the GDPR bookkeeping rows: this is memory housekeeping, and an Art. 18
            // restriction must not disappear as a side effect of it (delete_user_data is
            // the full Art. 17 erasure, and it does remove them).
            long count = userMemoryStore.deleteAllExceptReserved(userId);
            return jsonSerialization.serialize(Map.of("userId", userId, "entriesDeleted", count, "status", "deleted"));
        } catch (Exception e) {
            LOGGER.error("MCP delete_all_user_memories failed", e);
            return toolFailure(LOGGER, "delete_all_user_memories", "Failed to delete memories", e);
        }
    }

    @Tool(name = "count_user_memories", description = "Count the number of memory entries for a user.")
    public String countUserMemories(@ToolArg(description = "User ID (required)") String userId) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("count_user_memories"));
        if (userId == null || userId.isBlank())
            return errorJson("userId is required");
        ownershipValidator.validateUserAccess(identity, userId);
        try {
            long count = userMemoryStore.countEntries(userId);
            return jsonSerialization.serialize(Map.of("userId", userId, "count", count));
        } catch (Exception e) {
            LOGGER.error("MCP count_user_memories failed", e);
            return toolFailure(LOGGER, "count_user_memories", "Failed to count memories", e);
        }
    }
}
