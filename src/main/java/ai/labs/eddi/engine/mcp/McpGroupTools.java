/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.engine.org.OrgBound;
import java.time.Instant;
import ai.labs.eddi.configs.rest.StrictConfigurationParser;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.configs.groups.IRestAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.configs.groups.templates.GroupTemplateService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.groups.rest.RestGroupWorkspace;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskDefinition;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig;
import ai.labs.eddi.configs.groups.model.DiscussionStylePresets;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IRestGroupConversation.AttachmentRef;
import ai.labs.eddi.engine.hitl.context.ApprovalContextViews;
import ai.labs.eddi.engine.internal.groups.GroupAttachmentLimits;
import ai.labs.eddi.engine.internal.groups.GroupQuestionLimits;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.utils.LogSanitizer;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static ai.labs.eddi.engine.mcp.McpToolUtils.*;

/**
 * MCP tools for managing agent groups and group conversations. Exposes CRUD for
 * group configurations and discussion orchestration as MCP-compliant tools.
 * <p>
 * Phase 10 — Group Conversations
 *
 * @author ginccc
 */
@ApplicationScoped
@McpErrorResults
@McpAuditBinding
@OrgBound
public class McpGroupTools {

    private static final Logger LOGGER = Logger.getLogger(McpGroupTools.class);

    /** What a cut group conversation tells the caller about getting the rest. */
    private static final String GROUP_RESULT_HINT = "The group conversation is too large for one result, so only the newest transcript entries are returned (totalTranscript says how many "
            + "there are). The full transcript stays stored: "
            + "read it through the REST API (GET /groups/{groupId}/conversations/{groupConversationId}) or inspect single members' conversations with read_conversation_log.";
    /**
     * What an over-long list_group_conversations page tells the caller: a list
     * cannot be shortened entry by entry, so only the envelope is returned.
     */
    private static final String GROUP_LIST_HINT = "These group conversations are too large for one result. Ask for a smaller limit, or read a "
            + "single one with read_group_conversation.";
    /** How much of a conversation's question a size-bounded listing keeps. */
    private static final int LIST_QUESTION_CHARS = 500;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final IRestAgentGroupStore groupStore;
    private final IGroupConversationService groupConversationService;
    private final IJsonSerialization jsonSerialization;

    /**
     * Strict deserialisation for the config bodies this surface accepts — the same
     * check REST's {@code StrictConfigurationBodyInterceptor} applies, which never
     * fires for these in-process calls. See {@code StrictConfigurationParser}.
     */
    private final StrictConfigurationParser configParser;
    private final SecurityIdentity identity;
    private final OwnershipValidator ownershipValidator;
    private final IGroupWorkspaceStore workspaceStore;
    private final GroupTemplateService templateService;
    private final ResourceAccessGuard resourceAccessGuard;
    private final boolean authEnabled;

    /*
     * The limits RestGroupConversation re-checks a discussion's inline attachments
     * against (GroupAttachmentLimits). Field-injected like there; the initialisers
     * are the shipped defaults, for unit tests that construct this bean directly.
     */
    @ConfigProperty(name = "eddi.attachments.max-size-bytes", defaultValue = "20971520")
    long maxAttachmentBytes = 20_971_520L;

    @ConfigProperty(name = "eddi.attachments.max-per-conversation", defaultValue = "50")
    int maxAttachmentsPerConversation = 50;

    @ConfigProperty(name = "eddi.attachments.max-total-bytes-per-conversation", defaultValue = "104857600")
    long maxAttachmentBytesPerConversation = 104_857_600L;

    @Inject
    public McpGroupTools(IRestAgentGroupStore groupStore, IGroupConversationService groupConversationService, IJsonSerialization jsonSerialization,
            StrictConfigurationParser configParser, SecurityIdentity identity, OwnershipValidator ownershipValidator,
            IGroupWorkspaceStore workspaceStore, GroupTemplateService templateService, ResourceAccessGuard resourceAccessGuard,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authEnabled) {
        this.resourceAccessGuard = resourceAccessGuard;
        this.configParser = configParser;
        this.groupStore = groupStore;
        this.groupConversationService = groupConversationService;
        this.jsonSerialization = jsonSerialization;
        this.identity = identity;
        this.ownershipValidator = ownershipValidator;
        this.workspaceStore = workspaceStore;
        this.templateService = templateService;
        this.authEnabled = authEnabled;
    }

    /**
     * MCP parity with the REST surface: a specific group conversation may only be
     * read or mutated by its owner (or an admin). The MCP role check alone is a
     * coarse gate — without this, any caller holding the baseline MCP role could
     * read, append to, re-run or close ANOTHER user's group conversation, while the
     * equivalent REST endpoints all enforce {@code requireOwnerOrAdminStrict}
     * (403).
     * <p>
     * Strict, like REST (L2): a record with no owner is an administrator's alone.
     * The lenient check admitted every caller holding the baseline MCP role —
     * {@code eddi-viewer} included — to read, continue, close or delete it.
     *
     * @return the conversation the check was made against, so a caller that needs
     *         more of it reads the same state rather than loading it again
     */
    private GroupConversation requireConversationOwner(String groupConversationId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        GroupConversation gc = groupConversationService.readGroupConversation(groupConversationId);
        ownershipValidator.requireOwnerOrAdminStrict(identity, gc.getUserId(), "group conversation");
        return gc;
    }

    /**
     * Resolves the owner to record on a conversation created over MCP. With auth
     * enabled this is the CALLING principal (a blank {@code userId} resolves to the
     * caller, and a non-admin naming someone else is rejected) — so the creator can
     * subsequently read/continue/close their own conversation through the ownership
     * gate, and cannot create one owned by another user. The legacy "mcp-client"
     * default only applies when auth is off (with auth on, the role gate has
     * already rejected anonymous callers before this runs).
     */
    private String resolveOwner(String userId) {
        String resolved = ownershipValidator.validateAndResolveUserId(identity, userId);
        return resolved != null && !resolved.isBlank() ? resolved : "mcp-client";
    }

    /**
     * Uniform, non-leaking denial for a caller who may not run (or read the
     * workspace of) a group. Same wording whether the group is private or absent
     * from the caller's view, so the refusal is not an existence oracle.
     */
    private String groupAccessDenied(String tool, String groupId) {
        LOGGER.warnf("%s denied: caller lacks access to group %s", tool, LogSanitizer.sanitize(groupId));
        return errorJson("Access denied: you do not have access to this group");
    }

    /**
     * Uniform, non-leaking denial for an MCP call on someone else's conversation.
     */
    private String accessDenied(String tool, String groupConversationId) {
        // WARN, not INFO: an authorization denial is a security-relevant event that log
        // monitoring should be able to alert on.
        LOGGER.warnf("%s denied: caller does not own group conversation %s",
                tool, LogSanitizer.sanitize(groupConversationId));
        return errorJson("Access denied: you do not own this group conversation");
    }

    /**
     * The error a group tool answers with when it fails. The caller's own mistakes
     * — a validation refusal EDDI raised, unparseable JSON in an argument, a 4xx
     * from the store such as a validation message, a stale version — are described,
     * because the caller can act on them ({@link McpToolUtils#isCallerFacing}
     * decides, so an {@link IllegalArgumentException} a library raised is not one
     * of them). A missing group or conversation is reported as such, and an access
     * refusal from a guard the store runs (an assigned agent the caller may not
     * use, which REST answers with 403) as {@code FORBIDDEN}, the way
     * {@link McpToolUtils#toolFailure(Logger, String, String, Throwable)} answers
     * it. Anything else is a server-side failure: its exception text can carry
     * datastore or configuration detail (and a {@code NullPointerException} reads
     * literally as "null"), so it is logged under a short reference id and the
     * caller gets a fixed message with errorCode {@code INTERNAL} and that
     * reference.
     */
    private String failure(String tool, String message, Exception e) {
        if (e instanceof ForbiddenException denied) {
            return accessRefusal(LOGGER, tool, message, denied);
        }
        if (e instanceof IResourceStore.ResourceNotFoundException || e instanceof NotFoundException) {
            LOGGER.debugf("%s: not found: %s", tool, LogSanitizer.sanitize(e.getMessage()));
            return errorJson(message + ": not found", "NOT_FOUND", null);
        }
        // A JSON argument with broken syntax reaches here as the
        // IllegalArgumentException
        // of readCallerJson (caller-facing, naming the argument and the position). Any
        // other JsonProcessingException is valid JSON of the wrong shape: the caller's
        // mistake too, said with a fixed text (databind's message can name model
        // classes).
        if (e instanceof JsonProcessingException) {
            LOGGER.debugf("%s rejected: %s", tool, LogSanitizer.sanitize(describe(e)));
            return errorJson(message + ": a JSON argument does not have the expected shape");
        }
        if (isCallerFacing(e)) {
            LOGGER.debugf("%s rejected: %s", tool, LogSanitizer.sanitize(describe(e)));
            return errorJson(message + ": " + safeMessage(e, "the request was refused"));
        }
        return internalFailure(LOGGER, tool, message, e);
    }

    // --- Discovery ---

    @Tool(description = "Describe all available discussion styles for agent " + "groups. Returns the name, phase flow, and recommended use case "
            + "for each style (ROUND_TABLE, PEER_REVIEW, DEVIL_ADVOCATE, " + "DELPHI, DEBATE, TASK_FORCE, NEGOTIATION, plus CUSTOM). Call this "
            + "before create_group to choose the right style.")
    public String describe_discussion_styles() {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("describe_discussion_styles"));
        return """
                ## Discussion Styles

                ### ROUND_TABLE (default)
                Flow: Opinion → Discussion (N rounds) → Synthesis
                Use when: Brainstorming, open-ended exploration, general Q&A panels.
                Member roles: none required.

                ### PEER_REVIEW
                Flow: Opinion → Critique (each agent reviews each peer) → Revision → Synthesis
                Use when: Code review, document review, proposal evaluation — anywhere structured feedback matters.
                Member roles: none required. All members critique all others.

                ### DEVIL_ADVOCATE
                Flow: Opinion → Challenge (devil argues against consensus) → Defense → Synthesis
                Use when: Risk assessment, stress-testing assumptions, identifying blind spots.
                Member roles: assign one member role=DEVIL_ADVOCATE.

                ### DELPHI
                Flow: Independent Opinion → Anonymous Sharing → Revised Opinion → ... → Synthesis
                Use when: Forecasting, reducing groupthink, getting unbiased independent estimates.
                Member roles: none required. Opinions are anonymized between rounds.

                ### DEBATE
                Flow: Pro Opening → Con Opening → Pro Rebuttal → Con Rebuttal → Judge
                Use when: Evaluating trade-offs, pro/con analysis, technology comparisons.
                Member roles: assign members role=PRO or role=CON. Moderator acts as judge.

                ### TASK_FORCE
                Flow: Plan → Execute (parallel) → Verify → Synthesis
                TASK_FORCE — Collaborative task accomplishment. The moderator decomposes the
                goal into tasks, each agent executes their assigned tasks in parallel, a
                verification phase checks results, and a synthesis phase combines everything.
                Best for: concrete deliverables, divide-and-conquer goals, project-style work.
                Member roles: none required. Moderator handles planning and synthesis.
                Optional: pass pre-configured tasks via the `tasks` parameter to skip the
                PLAN phase entirely.

                ### NEGOTIATION
                Flow: Positions & Interests → Opening Proposals → Bargaining (N rounds) → Arbitration → Synthesis
                Trade, not win/lose. Members state interests independently (they do not see each
                other first), then exchange proposals and bargain with a concession ledger tracking
                what each side gave up. Arbitration is SKIPPED when agreement is reached — the
                moderator only rules when bargaining failed to converge.
                Use when: surfacing trade-offs, splitting scarce budget or scope, drafting a
                compromise both sides can sign.
                Member roles: none required. Moderator arbitrates and synthesizes.

                ### CUSTOM
                Flow: whatever you define via the `phases` parameter.
                Use when: none of the presets fit — you need your own phase sequence, per-phase
                turn order, context scope, voting, or approval gates.
                Member roles: as your phases require.

                ## Nested Groups (Group-of-Groups)
                Members can be other groups (memberTypes=GROUP). The sub-group runs its
                own full discussion and its synthesized answer becomes the member's response.
                Use this for parallel review panels, red-team vs blue-team, or tournament brackets.

                ## Parameters
                - maxRounds: controls repeat count for ROUND_TABLE and DELPHI (default 2)
                - moderatorAgentId: required for synthesis/judging phase
                - memberRoles: comma-separated roles matching member positions
                - memberTypes: comma-separated types: AGENT (default) or GROUP
                - tasks: (TASK_FORCE only) JSON array of pre-configured task definitions.
                  Each task: {"subject":"...","description":"...","assignToRole":"ALL",
                  "dependsOn":[],"priority":0}. If provided, the PLAN phase is skipped.
                """;
    }

    // --- Group Config CRUD ---

    @Tool(description = "List all agent group configurations. Returns " + "descriptors with name, ID, and last modified date.")
    public String list_groups(@ToolArg(description = "Filter by group name (optional)", required = false) String filter,
                              @ToolArg(description = "Page index, 0-based (default: 0)", required = false, defaultValue = "0") String index,
                              @ToolArg(description = "Page size (default: 20)", required = false, defaultValue = "20") String limit) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_groups"));
        try {
            int idx = parseIntOrDefault(index, 0);
            int lim = clampLimit(parseIntOrDefault(limit, 20), 20, 100);
            String flt = filter != null ? filter : "";
            List<DocumentDescriptor> descriptors = groupStore.readGroupDescriptors(flt, idx, lim);
            return jsonSerialization.serialize(descriptors);
        } catch (Exception e) {
            return failure("list_groups", "Failed to list groups", e);
        }
    }

    @Tool(description = "Read a group configuration including its members, " + "discussion style, phases, and protocol settings.")
    public String read_group(@ToolArg(description = "Group configuration ID") String groupId,
                             @ToolArg(description = "Version number (default: latest; 0 also means latest)", required = false) String version) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("read_group"));
        try {
            int ver = parseIntOrDefault(version, 0);
            if (ver == 0) {
                ver = groupStore.getCurrentVersion(groupId);
            }
            AgentGroupConfiguration config = groupStore.readGroup(groupId, ver);
            return jsonSerialization.serialize(config);
        } catch (Exception e) {
            return failure("read_group", "Failed to read group", e);
        }
    }

    @Tool(description = "Create a new agent group for multi-agent discussions. " + "Call describe_discussion_styles first to choose a style. "
            + "Members can be agents (default) or nested groups (memberTypes=GROUP).")
    @McpAudited
    public String create_group(@ToolArg(description = "Group name (required)") String name,
                               @ToolArg(description = "Group description (optional)", required = false) String description,
                               @ToolArg(description = "Comma-separated member IDs (required) — agent IDs, or group IDs for members typed GROUP in memberTypes") String memberAgentIds,
                               @ToolArg(description = "Comma-separated display names (optional)", required = false) String memberDisplayNames,
                               @ToolArg(description = "Comma-separated member roles: PARTICIPANT, DEVIL_ADVOCATE, PRO, CON (optional)",
                                        required = false) String memberRoles,
                               @ToolArg(description = "Comma-separated member types: AGENT (default) or GROUP for nested groups (optional)",
                                        required = false) String memberTypes,
                               @ToolArg(description = "Moderator agent ID (optional)", required = false) String moderatorAgentId,
                               @ToolArg(description = "Discussion style: ROUND_TABLE, PEER_REVIEW, DEVIL_ADVOCATE, DELPHI, DEBATE, TASK_FORCE, NEGOTIATION, CUSTOM (default: ROUND_TABLE). An unknown style is rejected; see describe_discussion_styles",
                                        required = false, defaultValue = "ROUND_TABLE") String style,
                               @ToolArg(description = "Max rounds (default: 2)", required = false, defaultValue = "2") String maxRounds,
                               @ToolArg(description = "Maximum total agent turns across all phases (default: 50). Safety cap to prevent runaway discussions.",
                                        required = false) String maxTurns,
                               @ToolArg(description = "JSON array of pre-configured tasks for TASK_FORCE style (optional). Each element: {\"subject\":\"...\",\"description\":\"...\",\"assignToRole\":\"ALL\",\"dependsOn\":[],\"priority\":0}. If provided, the PLAN phase is skipped.",
                                        required = false) String tasks) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("create_group"));
        try {
            if (name == null || name.isBlank()) {
                return errorJson("name is required", "BAD_REQUEST", null);
            }
            if (memberAgentIds == null || Arrays.stream(memberAgentIds.split(",")).allMatch(String::isBlank)) {
                return errorJson("memberAgentIds is required: name at least one member", "BAD_REQUEST", null);
            }
            // An unknown style is refused rather than quietly turned into ROUND_TABLE:
            // the caller asked for a specific protocol and would otherwise get a
            // different discussion than the one it configured, with nothing saying so.
            DiscussionStyle discussionStyle = DiscussionStyle.ROUND_TABLE;
            if (style != null && !style.isBlank()) {
                try {
                    discussionStyle = DiscussionStyle.valueOf(style.trim().toUpperCase());
                } catch (IllegalArgumentException e) {
                    return errorJson("Unknown discussion style '" + style.trim() + "'. Valid styles: "
                            + Arrays.stream(DiscussionStyle.values()).map(Enum::name).collect(Collectors.joining(", ")),
                            "BAD_REQUEST", null);
                }
            }

            AgentGroupConfiguration config = new AgentGroupConfiguration();
            config.setName(name);
            config.setDescription(description);

            // Parse members
            String[] agentIds = memberAgentIds.split(",");
            String[] displayNames = memberDisplayNames != null ? memberDisplayNames.split(",") : new String[0];
            String[] roles = memberRoles != null ? memberRoles.split(",") : new String[0];
            String[] types = memberTypes != null ? memberTypes.split(",") : new String[0];

            List<GroupMember> members = new ArrayList<>();
            for (int i = 0; i < agentIds.length; i++) {
                String displayName = i < displayNames.length ? displayNames[i].trim() : "Agent " + (i + 1);
                String role = i < roles.length && !roles[i].trim().isBlank() ? roles[i].trim().toUpperCase() : null;
                if ("PARTICIPANT".equals(role)) {
                    role = null;
                }
                var type = i < types.length && "GROUP".equalsIgnoreCase(types[i].trim())
                        ? AgentGroupConfiguration.MemberType.GROUP
                        : AgentGroupConfiguration.MemberType.AGENT;
                members.add(new GroupMember(agentIds[i].trim(), displayName, i + 1, role, type));
            }
            config.setMembers(members);

            if (moderatorAgentId != null && !moderatorAgentId.isBlank()) {
                config.setModeratorAgentId(moderatorAgentId.trim());
            }

            config.setStyle(discussionStyle);
            config.setMaxRounds(parseIntOrDefault(maxRounds, 2));

            // Pre-configured tasks (TASK_FORCE style — skips PLAN phase)
            if (tasks != null && !tasks.isBlank()) {
                try {
                    TaskDefinition[] taskArray = jsonSerialization.deserialize(tasks, TaskDefinition[].class);
                    config.setTasks(List.of(taskArray));
                } catch (Exception ex) {
                    // Curated: the parser's own message names model classes and field
                    // paths (CWE-209), which is not the caller's business.
                    LOGGER.debugf("create_group: tasks JSON rejected: %s", ex.getMessage());
                    return errorJson("Invalid tasks JSON: expected a JSON array of task definitions "
                            + "(subject, description, assignToRole, dependsOn, priority, assignmentMode)");
                }
            }

            // Protocol with maxTurns safety cap. The timeout/retry figures come from
            // ProtocolConfig's own defaults — hard-coding 60 here meant every
            // MCP-created group silently ran at the value the 180s default was
            // introduced to replace.
            int mt = parseIntOrDefault(maxTurns, 0);
            config.setProtocol(new ProtocolConfig(ProtocolConfig.DEFAULT_AGENT_TIMEOUT_SECONDS, ProtocolConfig.MemberFailurePolicy.SKIP,
                    ProtocolConfig.DEFAULT_MAX_RETRIES, ProtocolConfig.MemberUnavailablePolicy.SKIP, mt));

            Response response = groupStore.createGroup(config);
            String location = response.getLocation() != null ? response.getLocation().toString() : "";
            String groupId = extractIdFromLocation(location);

            // Build a rich response for AI clients
            var phases = DiscussionStylePresets.expand(discussionStyle, config.getMaxRounds());
            var phaseNames = phases.stream().map(p -> p.name()).toList();

            return ("Created group '%s' (style=%s, %d members, " + "moderator=%s)\nID: %s\nPhases: %s").formatted(name, discussionStyle,
                    members.size(), moderatorAgentId != null ? moderatorAgentId : "none", groupId, String.join(" → ", phaseNames));
        } catch (Exception e) {
            return failure("create_group", "Failed to create group", e);
        }
    }

    @Tool(description = "Update an existing agent group. Pass the full " + "configuration as JSON.")
    @McpAudited(target = 0)
    public String update_group(@ToolArg(description = "Group ID") String groupId,
                               @ToolArg(description = "Version number to update (default: latest; 0 also means latest)",
                                        required = false) String version,
                               @ToolArg(description = "Full JSON configuration body") String configJson) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("update_group"));
        try {
            int ver = parseIntOrDefault(version, 0);
            // Same strictness as PUT /groupstore/groups — AgentGroupConfiguration is a
            // first-party config model, so a typo'd key must be rejected here too
            // rather than dropped into a silently different group.
            AgentGroupConfiguration config = configParser.parse(configJson, AgentGroupConfiguration.class);
            groupStore.updateGroup(groupId, ver, config);
            return "Updated group " + groupId;
        } catch (Exception e) {
            return failure("update_group", "Failed to update group", e);
        }
    }

    @Tool(description = "Delete an agent group configuration")
    @McpAudited(target = 0)
    public String delete_group(@ToolArg(description = "Group ID") String groupId,
                               @ToolArg(description = "Version number to delete (default: latest; 0 also means latest)",
                                        required = false) String version) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("delete_group"));
        try {
            int ver = parseIntOrDefault(version, 0);
            groupStore.deleteGroup(groupId, ver, false);
            return "Deleted group " + groupId;
        } catch (Exception e) {
            return failure("delete_group", "Failed to delete group", e);
        }
    }

    // --- Group Conversation ---

    @Tool(description = "Start a structured multi-agent discussion and wait for it to complete. "
            + "All configured member agents participate using the group's discussion style. "
            + "Returns the full GroupConversation including transcript, task list (for TASK_FORCE), "
            + "dynamic agent tracking, and synthesized answer. "
            + "Check 'outcome': ANSWERED, NO_ANSWER (COMPLETED without an answer — see 'outcomeReason') or FAILED "
            + "(no member answered); a transcript entry whose 'outcome' is not ANSWERED is a member that did not answer. "
            + "WARNING: TASK_FORCE discussions with many agents/tasks can take several minutes. "
            + "For long-running discussions, use start_group_discussion instead (returns immediately, "
            + "poll with read_group_conversation).")
    public String discuss_with_group(@ToolArg(description = "Group configuration ID (from create_group " + "or list_groups)") String groupId,
                                     @ToolArg(description = "The question or topic for the group to " + "discuss") String question,
                                     @ToolArg(description = "User ID (optional). With authorization enabled this defaults to the calling user and may not name another user.",
                                              required = false) String userId,
                                     @ToolArg(description = McpAttachmentArguments.GROUP_DESCRIPTION,
                                              required = false) String attachments) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("discuss_with_group"));
        // The ceilings REST holds a question to: no validator sees an in-process MCP
        // call, and the question is fanned out to every member in every phase.
        String rejection = GroupQuestionLimits.rejectionReason(question, userId);
        if (rejection != null) {
            return errorJson(rejection, "BAD_REQUEST", null);
        }
        // A storageRef is refused here, before anything else: the binder admits one
        // only from a trusted source conversation, which an MCP call never has.
        var files = McpAttachmentArguments.parse(attachments, false, maxAttachmentBytes);
        if (files.isRefused()) {
            return errorJson(files.error(), "BAD_REQUEST", null);
        }
        List<AttachmentRef> refs = McpAttachmentArguments.toRefs(files.entries());
        rejection = GroupAttachmentLimits.rejectionReason(refs, maxAttachmentBytes, maxAttachmentsPerConversation,
                maxAttachmentBytesPerConversation);
        if (rejection != null) {
            return errorJson(rejection, "BAD_REQUEST", null);
        }
        try {
            // Parity with REST: running a group is the USE act on it (see
            // RestGroupConversation#requireGroupUseAccess).
            resourceAccessGuard.requireUseAccess(groupId, "group");
        } catch (ForbiddenException e) {
            return groupAccessDenied("discuss_with_group", groupId);
        }
        try {
            String user = resolveOwner(userId);
            // The overload only when there are files, as REST does: the plain call stays
            // exactly what it was.
            List<Attachment> shared = GroupAttachmentLimits.toAttachments(refs);
            GroupConversation gc = shared == null
                    ? groupConversationService.discuss(groupId, question, user, 0)
                    : groupConversationService.discuss(groupId, question, user, 0, null, shared);
            return bounded(jsonSerialization.serialize(gc), MAX_RESULT_CHARS, GROUP_RESULT_HINT, "transcript");
        } catch (ForbiddenException e) {
            return errorJson("Access denied: you cannot start a conversation as another user");
        } catch (IGroupConversationService.DiscussionRefusedException e) {
            // REST's 409: the engine's own refusal text, with the discussion it stored as
            // FAILED.
            LOGGER.infof("discuss_with_group refused for group %s: %s", LogSanitizer.sanitize(groupId), LogSanitizer.sanitize(e.getMessage()));
            return errorJson(e.callerMessage(), "CONFLICT",
                    e.getGroupConversationId() == null ? null : Map.of("groupConversationId", e.getGroupConversationId()));
        } catch (IGroupConversationService.GroupAttachmentRejectedException e) {
            // The texts REST answers with: the scope, never the store's message.
            LOGGER.infof("discuss_with_group rejected (attachment %s quota) for group %s", e.getScope(), LogSanitizer.sanitize(groupId));
            return errorJson(GroupAttachmentLimits.quotaRejection(e.getScope()), "BAD_REQUEST", null);
        } catch (Exception e) {
            return failure("discuss_with_group", "Failed to run group discussion", e);
        }
    }

    @Tool(description = "Read a group conversation including its full transcript, task list "
            + "(for TASK_FORCE discussions with per-task status, assignments, and results), "
            + "dynamic agent tracking (createdAgentIds, retainedAgentIds), synthesized answer, "
            + "the structured decision record in the 'decision' field "
            + "(verdict/vote/agreement/award, if one was reached), "
            + "and conversation state with its 'outcome' and 'outcomeReason' (COMPLETED with outcome NO_ANSWER "
            + "ended without an answer). Use this to poll for completion after start_group_discussion, "
            + "or to inspect task-level results after a TASK_FORCE discussion.")
    public String read_group_conversation(
                                          @ToolArg(description = "Group conversation ID (from "
                                                  + "discuss_with_group, start_group_discussion, "
                                                  + "or list_group_conversations)") String groupConversationId) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("read_group_conversation"));
        try {
            GroupConversation gc = groupConversationService.readGroupConversation(groupConversationId);
            ownershipValidator.requireOwnerOrAdminStrict(identity, gc.getUserId(), "group conversation");
            // The same serve-time pass the REST group views run: the stored context was
            // rendered by whatever build wrote it, and the redaction rules are per build.
            gc.setHitlApprovalContext(ApprovalContextViews.reRedacted(gc.getHitlApprovalContext()));
            return bounded(jsonSerialization.serialize(gc), MAX_RESULT_CHARS, GROUP_RESULT_HINT, "transcript");
        } catch (ForbiddenException e) {
            return accessDenied("read_group_conversation", groupConversationId);
        } catch (Exception e) {
            return failure("read_group_conversation", "Failed to read group conversation", e);
        }
    }

    @Tool(description = "List past group conversation transcripts for a " + "group. Returns conversation IDs, state, question, and " + "timestamps.")
    public String list_group_conversations(@ToolArg(description = "Group configuration ID") String groupId,
                                           @ToolArg(description = "Page index, 0-based (default: 0)", required = false,
                                                    defaultValue = "0") String index,
                                           @ToolArg(description = "Page size (default: 20)", required = false, defaultValue = "20") String limit) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_group_conversations"));
        try {
            int idx = parseIntOrDefault(index, 0);
            int lim = clampLimit(parseIntOrDefault(limit, 20), 20, 100);
            // Owner-filter (mirrors RestGroupConversation.listGroupConversations): these
            // are FULL conversation documents (transcript, synthesized answer). Without
            // this the per-conversation ownership gate is pointless — a non-owner could
            // just list the group and read everyone's transcripts. Applied in the query,
            // so idx/lim page through the caller's own conversations rather than
            // through everyone's with the others then removed.
            List<GroupConversation> conversations;
            if (ownershipValidator.isAuthEnabled() && identity != null && !identity.isAnonymous()
                    && !identity.hasRole("eddi-admin")) {
                // A nameless principal owns nothing — an empty list, not an NPE.
                String callerId = OwnershipValidator.principalName(identity);
                conversations = callerId == null
                        ? List.of()
                        : groupConversationService.listGroupConversations(groupId, callerId, idx, lim).stream()
                                .filter(gc -> callerId.equals(gc.getUserId()))
                                .toList();
            } else {
                conversations = groupConversationService.listGroupConversations(groupId, idx, lim);
            }
            String full = jsonSerialization.serialize(conversations);
            if (full == null || full.length() <= MAX_RESULT_CHARS) {
                return full;
            }
            // Too large with their transcripts: the advertised listing (IDs, state,
            // question, timestamps) instead, shortened entry by entry so the IDs of the
            // entries that remain can still be read with read_group_conversation.
            List<Map<String, Object>> summaries = new ArrayList<>();
            for (GroupConversation gc : conversations) {
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("id", gc.getId());
                summary.put("groupId", gc.getGroupId());
                summary.put("state", gc.getState() == null ? null : gc.getState().name());
                String question = gc.getOriginalQuestion();
                summary.put("originalQuestion", question != null && question.length() > LIST_QUESTION_CHARS
                        ? question.substring(0, LIST_QUESTION_CHARS)
                        : question);
                summary.put("created", gc.getCreated() == null ? null : gc.getCreated().toString());
                summary.put("lastModified", gc.getLastModified() == null ? null : gc.getLastModified().toString());
                summaries.add(summary);
            }
            return bounded(MAPPER.writeValueAsString(Map.of("conversations", summaries)), MAX_RESULT_CHARS, GROUP_LIST_HINT, "conversations");
        } catch (Exception e) {
            return failure("list_group_conversations", "Failed to list group conversations", e);
        }
    }

    // --- Async Discussion + Delete ---

    @Tool(description = "Start a group discussion asynchronously and return immediately "
            + "with the conversation ID and IN_PROGRESS state. Use this instead of "
            + "discuss_with_group for TASK_FORCE or other long-running discussions. "
            + "Poll with read_group_conversation to check progress. It has ended once the state is "
            + "COMPLETED, FAILED, REJECTED (a human declined it) or CANCELLED, and is waiting on a "
            + "person while AWAITING_APPROVAL or AWAITING_HUMAN_INPUT.")
    public String start_group_discussion(
                                         @ToolArg(description = "Group configuration ID (from create_group or list_groups)") String groupId,
                                         @ToolArg(description = "The question or topic for the group to discuss") String question,
                                         @ToolArg(description = "User ID (optional). With authorization enabled this defaults to the calling user and may not name another user.",
                                                  required = false) String userId) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("start_group_discussion"));
        String rejection = GroupQuestionLimits.rejectionReason(question, userId);
        if (rejection != null) {
            return errorJson(rejection, "BAD_REQUEST", null);
        }
        try {
            resourceAccessGuard.requireUseAccess(groupId, "group");
        } catch (ForbiddenException e) {
            return groupAccessDenied("start_group_discussion", groupId);
        }
        try {
            String user = resolveOwner(userId);
            GroupConversation gc = groupConversationService.startAndDiscussAsync(groupId, question, user, null);
            return jsonSerialization.serialize(Map.of(
                    "groupConversationId", gc.getId(),
                    "state", String.valueOf(gc.getState()),
                    "message", "Discussion started. Poll read_group_conversation with this ID to check progress."));
        } catch (ForbiddenException e) {
            return errorJson("Access denied: you cannot start a conversation as another user");
        } catch (Exception e) {
            return failure("start_group_discussion", "Failed to start group discussion", e);
        }
    }

    @Tool(description = "Delete a group conversation. Its shared artifacts and any ephemeral agents "
            + "created for it are deleted; the members' own conversations are ENDED, not deleted, and "
            + "remain readable afterwards.")
    @McpAudited(target = 0)
    public String delete_group_conversation(
                                            @ToolArg(description = "Group conversation ID to delete") String groupConversationId) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("delete_group_conversation"));
        try {
            requireConversationOwner(groupConversationId);
            groupConversationService.deleteGroupConversation(groupConversationId);
            return "Deleted group conversation " + groupConversationId;
        } catch (ForbiddenException e) {
            return accessDenied("delete_group_conversation", groupConversationId);
        } catch (Exception e) {
            return failure("delete_group_conversation", "Failed to delete group conversation", e);
        }
    }

    // --- Follow-up Operations ---

    @Tool(description = "Ask a follow-up question to a specific member agent in a "
            + "completed group conversation. The agent retains full context from "
            + "the discussion. Both the question and response are recorded on the "
            + "group transcript. Works for any member including the moderator. "
            + "The targetAgentId accepts either an agent ID or a member's display name.")
    public String followup_with_member(
                                       @ToolArg(description = "Group conversation ID") String groupConversationId,
                                       @ToolArg(description = "Agent ID or display name of the member to address") String targetAgentId,
                                       @ToolArg(description = "The follow-up question") String question) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("followup_with_member"));
        String rejection = GroupQuestionLimits.followUpRejectionReason(question, targetAgentId, null);
        if (rejection != null) {
            return errorJson(rejection, "BAD_REQUEST", null);
        }
        try {
            GroupConversation owned = requireConversationOwner(groupConversationId);
            // A follow-up runs a member agent, like a continuation: re-check USE on
            // the group itself, not only ownership of the transcript.
            try {
                resourceAccessGuard.requireUseAccess(owned.getGroupId(), "group");
            } catch (ForbiddenException e) {
                return groupAccessDenied("followup_with_member", owned.getGroupId());
            }
            GroupConversation gc = groupConversationService.followUpWithMember(
                    groupConversationId, targetAgentId, question);
            return bounded(jsonSerialization.serialize(gc), MAX_RESULT_CHARS, GROUP_RESULT_HINT, "transcript");
        } catch (ForbiddenException e) {
            return accessDenied("followup_with_member", groupConversationId);
        } catch (IGroupConversationService.GroupEmailGateLostException e) {
            return errorJson(IGroupConversationService.GroupEmailGateLostException.MESSAGE, "EMAIL_GATE_LOST", null);
        } catch (Exception e) {
            // Curated payload — never echo the raw exception text to MCP callers
            // (info exposure). Full detail (with stack trace) goes to the server log.
            // Matches the McpHitlTools convention.
            LOGGER.error("followup_with_member failed", e);
            return errorJson("Failed to process follow-up with member", "INTERNAL", null);
        }
    }

    @Tool(description = "Continue a completed group conversation with a new question. "
            + "All agents re-run through the full discussion phases, retaining memory "
            + "of prior rounds. The round counter increments. Returns the updated "
            + "GroupConversation with new synthesis.")
    public String continue_group_discussion(
                                            @ToolArg(description = "Group conversation ID") String groupConversationId,
                                            @ToolArg(description = "The follow-up question for the group") String question) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("continue_group_discussion"));
        String rejection = GroupQuestionLimits.rejectionReason(question, null);
        if (rejection != null) {
            return errorJson(rejection, "BAD_REQUEST", null);
        }
        GroupConversation owned;
        try {
            owned = requireConversationOwner(groupConversationId);
        } catch (ForbiddenException e) {
            return accessDenied("continue_group_discussion", groupConversationId);
        } catch (Exception e) {
            LOGGER.error("continue_group_discussion failed", e);
            return errorJson("Failed to continue group discussion", "INTERNAL", null);
        }
        try {
            // A continuation re-runs every member: re-check USE on the group itself.
            String groupId = owned.getGroupId();
            try {
                resourceAccessGuard.requireUseAccess(groupId, "group");
            } catch (ForbiddenException e) {
                return groupAccessDenied("continue_group_discussion", groupId);
            }
            GroupConversation gc = groupConversationService.continueDiscussion(
                    groupConversationId, question, null);
            return bounded(jsonSerialization.serialize(gc), MAX_RESULT_CHARS, GROUP_RESULT_HINT, "transcript");
        } catch (ForbiddenException e) {
            return accessDenied("continue_group_discussion", groupConversationId);
        } catch (IGroupConversationService.DiscussionRefusedException e) {
            // The same refusal discuss_with_group reports: a continuation re-runs the
            // PLAN phase, which can refuse on the cumulative cost.
            LOGGER.infof("continue_group_discussion refused for %s: %s", LogSanitizer.sanitize(groupConversationId),
                    LogSanitizer.sanitize(e.getMessage()));
            return errorJson(e.callerMessage(), "CONFLICT",
                    e.getGroupConversationId() == null ? null : Map.of("groupConversationId", e.getGroupConversationId()));
        } catch (IGroupConversationService.GroupEmailGateLostException e) {
            return errorJson(IGroupConversationService.GroupEmailGateLostException.MESSAGE, "EMAIL_GATE_LOST", null);
        } catch (Exception e) {
            LOGGER.error("continue_group_discussion failed", e);
            return errorJson("Failed to continue group discussion", "INTERNAL", null);
        }
    }

    @Tool(description = "Close a group conversation permanently. Ends all member "
            + "conversations and cleans up dynamically-created agents. No further "
            + "follow-ups or continuations are possible after closing. "
            + "Returns the closed GroupConversation.")
    @McpAudited(target = 0)
    public String close_group_conversation(
                                           @ToolArg(description = "Group conversation ID") String groupConversationId) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("close_group_conversation"));
        try {
            requireConversationOwner(groupConversationId);
            GroupConversation gc = groupConversationService.closeGroupConversation(groupConversationId);
            return bounded(jsonSerialization.serialize(gc), MAX_RESULT_CHARS, GROUP_RESULT_HINT, "transcript");
        } catch (ForbiddenException e) {
            return accessDenied("close_group_conversation", groupConversationId);
        } catch (Exception e) {
            LOGGER.error("close_group_conversation failed", e);
            return errorJson("Failed to close group conversation", "INTERNAL", null);
        }
    }

    // =================================================================
    // I13 — standing-team workspace (backlog for human PMs)
    // =================================================================

    @Tool(description = "Add a task to a standing team's backlog (I13). The backlog persists across "
            + "discussions; scheduled cadences pull executable tasks from it into task-force runs. "
            + "Higher priority runs earlier. Returns the created task.")
    @McpAudited(target = 0)
    public String add_team_task(@ToolArg(description = "Group configuration ID") String groupId,
                                @ToolArg(description = "Task subject (short, unique within the backlog)") String subject,
                                @ToolArg(description = "Task description (optional)", required = false) String description,
                                @ToolArg(description = "Priority, higher runs earlier (default: 0)", required = false,
                                         defaultValue = "0") String priority,
                                @ToolArg(description = "Only to file the task as a bet: what is believed. Needs metric and reviewDate too",
                                         required = false) String hypothesis,
                                @ToolArg(description = "With hypothesis: what judges the bet", required = false) String metric,
                                @ToolArg(description = "With hypothesis: the value that counts as success", required = false) String target,
                                @ToolArg(description = "With hypothesis: ISO date the bet is due for a verdict, e.g. 2026-12-01",
                                         required = false) String reviewDate) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("add_team_task"));
        try {
            if (subject == null || subject.isBlank()) {
                return errorJson("subject is required");
            }
            SharedTaskList.Bet bet;
            try {
                bet = SharedTaskList.Bet.of(hypothesis, metric, target, reviewDate);
            } catch (IllegalArgumentException e) {
                return errorJson(safeMessage(e, "Invalid bet"));
            }
            if (subject.trim().length() > SharedTaskList.MAX_AGENT_TASK_SUBJECT_LENGTH) {
                return errorJson("subject exceeds " + SharedTaskList.MAX_AGENT_TASK_SUBJECT_LENGTH + " characters");
            }
            if (description != null && description.length() > SharedTaskList.MAX_AGENT_TASK_DESCRIPTION_LENGTH) {
                return errorJson("description exceeds " + SharedTaskList.MAX_AGENT_TASK_DESCRIPTION_LENGTH + " characters");
            }
            if (groupStore.getCurrentResourceId(groupId) == null) {
                return errorJson("Group not found: " + groupId);
            }
            // Parity with RestGroupWorkspace.addBacklogTask: the backlog is part of the
            // group, and writing to it is an EDIT of the group.
            if (!resourceAccessGuard.hasAccess(groupId, AccessLevel.EDIT)) {
                return groupAccessDenied("add_team_task", groupId);
            }
            String trimmedSubject = subject.trim();
            // Optimistic-concurrency retry — same reasoning as the REST surface: a
            // lost CAS re-reads and re-validates so concurrent adds cannot drop
            // each other or slip past the cap.
            for (int attempt = 0; attempt < RestGroupWorkspace.MAX_CAS_ATTEMPTS; attempt++) {
                var workspace = workspaceStore.readOrCreate(groupId);
                if (workspace.getBacklog().size() >= GroupWorkspace.MAX_BACKLOG_SIZE) {
                    return errorJson("The backlog already holds " + GroupWorkspace.MAX_BACKLOG_SIZE
                            + " tasks — complete or delete existing tasks before adding more");
                }
                if (workspace.getBacklog().getTasks().stream().anyMatch(t -> trimmedSubject.equalsIgnoreCase(t.subject()))) {
                    return errorJson("A backlog task with that subject already exists — writeback matches outcomes "
                            + "by subject, so subjects must be unique");
                }
                var task = workspace.getBacklog().addTask(new TaskItem(
                        trimmedSubject, description != null ? description : "", parseIntOrDefault(priority, 0), bet));
                if (workspaceStore.casRevision(workspace)) {
                    return jsonSerialization.serialize(task);
                }
            }
            return errorJson("The workspace is being modified concurrently — retry the request");
        } catch (Exception e) {
            return failure("add_team_task", "Failed to add team task", e);
        }
    }

    @Tool(description = "List a standing team's backlog (I13): every task with its status, priority, "
            + "assignee and verification outcome.")
    public String list_team_backlog(@ToolArg(description = "Group configuration ID") String groupId,
                                    @ToolArg(description = "true to list only the bets whose review date has arrived and have no verdict yet",
                                             required = false) Boolean dueForReview) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_team_backlog"));
        try {
            if (groupStore.getCurrentResourceId(groupId) == null) {
                return errorJson("Group not found: " + groupId);
            }
            // Parity with RestGroupWorkspace.readBacklog: VIEW on the group.
            if (!resourceAccessGuard.hasAccess(groupId, AccessLevel.VIEW)) {
                return groupAccessDenied("list_team_backlog", groupId);
            }
            var workspace = workspaceStore.find(groupId);
            if (Boolean.TRUE.equals(dueForReview)) {
                return jsonSerialization.serialize(
                        workspace != null ? workspace.getBacklog().findDueReviews(Instant.now()) : List.of());
            }
            return jsonSerialization.serialize(
                    workspace != null ? workspace.getBacklog().getTasks() : List.of());
        } catch (Exception e) {
            return failure("list_team_backlog", "Failed to list team backlog", e);
        }
    }

    // =================================================================
    // I10 — org/team preset templates
    // =================================================================

    @Tool(description = "List the packaged group templates (I10): research-pod, editorial-team, ops-task-force, "
            + "decision-board, negotiation-table. Each entry names its required roles — the keys "
            + "create_group_from_template expects.")
    public String list_group_templates() {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_group_templates"));
        try {
            return jsonSerialization.serialize(templateService.list());
        } catch (Exception e) {
            return failure("list_group_templates", "Failed to list group templates", e);
        }
    }

    @Tool(description = "Create a group from a packaged template (I10) by assigning agents to its named roles. "
            + "roleAssignments is a JSON object mapping role -> agent id (for HUMAN roles: the principal id). "
            + "Saves through the normal store path, so every save-time validation applies.")
    @McpAudited(target = 0)
    public String create_group_from_template(@ToolArg(description = "Template id, e.g. 'research-pod'") String templateId,
                                             @ToolArg(description = "Name for the new group (optional; defaults to the template's name)",
                                                      required = false) String name,
                                             @ToolArg(description = "JSON object: role -> agent id") String roleAssignments) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("create_group_from_template"));
        try {
            Map<String, String> assignments = roleAssignments != null && !roleAssignments.isBlank()
                    ? readCallerJson("roleAssignments", () -> MAPPER.readValue(roleAssignments, new TypeReference<Map<String, String>>() {
                    }))
                    : Map.of();
            AgentGroupConfiguration config = templateService.instantiate(templateId, name, assignments);
            Response response = groupStore.createGroup(config);
            if (response.getStatus() >= 300) {
                return errorJson("Group creation failed with status " + response.getStatus());
            }
            String location = response.getLocation() != null ? response.getLocation().toString() : "";
            return "Created group '" + config.getName() + "' from template '" + templateId + "'"
                    + (location.isEmpty() ? "" : " at " + location);
        } catch (Exception e) {
            return failure("create_group_from_template", "Failed to create group from template", e);
        }
    }
}
