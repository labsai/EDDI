/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.triggermanagement.IRestAgentTriggerStore;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.IRestDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.api.IRestAgentAdministration;
import ai.labs.eddi.engine.api.IRestAgentEngine;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.rest.IRestAuditStore;
import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.model.*;
import ai.labs.eddi.engine.triggermanagement.model.AgentTriggerConfiguration;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.engine.model.LogEntry;
import ai.labs.eddi.engine.memory.rest.IRestConversationStore;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.BoundedLogStore;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.engine.runtime.client.factory.RestInterfaceFactory;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.security.ConfigurationDetailAudience;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.modules.llm.impl.ToolBudgetEnforcement;
import ai.labs.eddi.utils.LogSanitizer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.*;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static ai.labs.eddi.engine.mcp.McpToolUtils.*;

/**
 * MCP tools for conversing with EDDI agents. Exposes Agent listing,
 * conversation management, and messaging as MCP-compliant tools via the Quarkus
 * MCP Server extension.
 *
 * <p>
 * Phase 8a — Item 35: Agent Conversations MCP Server (5 SP)
 *
 * @author ginccc
 */
@ApplicationScoped
@McpErrorResults
@OrgBound
public class McpConversationTools {

    private static final Logger LOGGER = Logger.getLogger(McpConversationTools.class);
    private static final int CONVERSATION_TIMEOUT_SECONDS = 60;
    private static final String SECTION_CONVERSATION_OUTPUTS = "conversationOutputs";
    /** The snapshot sections {@code returningFields} can select as a whole. */
    private static final Set<String> CONVERSATION_SECTIONS = Set.of("conversationSteps", SECTION_CONVERSATION_OUTPUTS,
            "conversationProperties");

    private final IConversationService conversationService;
    private final IRestAgentAdministration agentAdmin;
    private final IRestAgentStore agentStore;
    private final ResourceAccessGuard resourceAccessGuard;
    private final IRestInterfaceFactory restInterfaceFactory;
    private final IJsonSerialization jsonSerialization;
    private final BoundedLogStore boundedLogStore;
    private final IRestAuditStore auditStore;
    private final IRestAgentTriggerStore agentTriggerStore;
    private final IUserConversationStore userConversationStore;
    private final IRestAgentEngine restAgentEngine;
    private final SecurityIdentity identity;
    private final ConversationAccessGuard conversationAccessGuard;
    private final boolean authEnabled;

    // Field-injected per the AGENTS.md metrics pattern; the SimpleMeterRegistry
    // default keeps it non-null in unit tests that construct this bean directly
    // (CDI overwrites it with the real registry in production).
    @Inject
    MeterRegistry meterRegistry = new SimpleMeterRegistry();

    // Same pattern: the strict default for directly constructed unit tests.
    @Inject
    ClientContextGuard clientContextGuard = ClientContextGuard.strict();

    /**
     * The per-file ceiling of an inline file in the {@code attachments} argument —
     * the limit an upload is held to. The initialiser is the shipped default, for
     * unit tests that construct this bean directly.
     */
    @ConfigProperty(name = "eddi.attachments.max-size-bytes", defaultValue = "20971520")
    long maxAttachmentBytes = 20_971_520L;

    @Inject
    public McpConversationTools(IConversationService conversationService, IRestAgentAdministration agentAdmin, IRestAgentStore agentStore,
            IRestInterfaceFactory restInterfaceFactory, IJsonSerialization jsonSerialization, BoundedLogStore boundedLogStore,
            IRestAuditStore auditStore, IRestAgentTriggerStore agentTriggerStore, IUserConversationStore userConversationStore,
            IRestAgentEngine restAgentEngine, SecurityIdentity identity, ConversationAccessGuard conversationAccessGuard,
            ResourceAccessGuard resourceAccessGuard,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authEnabled) {
        this.resourceAccessGuard = resourceAccessGuard;
        this.conversationService = conversationService;
        this.agentAdmin = agentAdmin;
        this.agentStore = agentStore;
        this.restInterfaceFactory = restInterfaceFactory;
        this.jsonSerialization = jsonSerialization;
        this.boundedLogStore = boundedLogStore;
        this.auditStore = auditStore;
        this.agentTriggerStore = agentTriggerStore;
        this.userConversationStore = userConversationStore;
        this.restAgentEngine = restAgentEngine;
        this.identity = identity;
        this.conversationAccessGuard = conversationAccessGuard;
        this.authEnabled = authEnabled;
    }

    /**
     * Uniform ownership denial for an MCP call on someone else's conversation. The
     * message discloses neither the owner nor any conversation content and reads
     * the same for every gated tool. It covers the ownership denial only — a
     * genuinely missing conversation is reported by the tool's normal
     * not-found/error path, so the two are not guaranteed to be indistinguishable.
     */
    private String accessDenied(String tool, String conversationId) {
        LOGGER.infof("%s denied: caller does not own conversation %s", tool, LogSanitizer.sanitize(conversationId));
        meterRegistry.counter("eddi.mcp.conversation.access.denied", "tool", tool).increment();
        return errorJson("Access denied: you do not own this conversation");
    }

    /**
     * Uniform answer when a turn is refused. The turn guard refuses both a caller
     * who does not own the conversation and an owner who may no longer use its
     * agent (L4), so the answer names neither reason — as the REST surface does —
     * rather than tell an owner they do not own their own conversation. A new
     * conversation has no id yet; there the refusal is the USE check on the agent.
     */
    private String turnDenied(String tool, String conversationId) {
        meterRegistry.counter("eddi.mcp.conversation.access.denied", "tool", tool).increment();
        if (conversationId == null || conversationId.isBlank()) {
            LOGGER.infof("%s denied: caller may not use the agent", tool);
            return errorJson("Access denied: you may not use this agent");
        }
        LOGGER.infof("%s denied: caller may not continue conversation %s", tool, LogSanitizer.sanitize(conversationId));
        return errorJson("Access denied: you may not continue this conversation");
    }

    /**
     * Uniform answer when the conversation guard reports that a conversation has no
     * descriptor (never existed, or deleted) and the caller is not an admin. An
     * expected outcome of probing an id, so it is logged at debug, not as an error
     * with a stack trace — enumerating ids must not flood the log.
     */
    private String conversationNotFound(String tool, String conversationId) {
        LOGGER.debugf("%s: conversation %s not found", tool, LogSanitizer.sanitize(conversationId));
        return errorJson("Conversation not found");
    }

    @Tool(name = "list_agents", description = "List all deployed agents with their status, version, and name. "
            + "Returns a JSON array of Agent deployment statuses.")
    public String listAgents(@ToolArg(description = "Environment: 'production' (default) or 'test'", required = false,
                                      defaultValue = "production") String environment) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_agents"));
        try {
            var env = parseEnvironment(environment);
            List<AgentDeploymentStatus> statuses = agentAdmin.getDeploymentStatuses(env);
            return jsonSerialization.serialize(statuses);
        } catch (Exception e) {
            LOGGER.error("MCP list_agents failed", e);
            return toolFailure(LOGGER, "list_agents", "Failed to list agents", e);
        }
    }

    @Tool(name = "list_agent_configs", description = "List all Agent configurations (including those not yet deployed). "
            + "Returns a JSON array of Agent descriptors with name, description, and IDs.")
    public String listAgentConfigs(@ToolArg(description = "Filter string to search Agent names (optional)", required = false) String filter,
                                   @ToolArg(description = "Maximum number of results (default: 20)", required = false,
                                            defaultValue = "20") Integer limit) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_agent_configs"));
        try {
            int limitInt = clampLimit(limit, 20, MAX_PAGE_SIZE);
            String filterStr = filter != null ? filter : "";
            List<DocumentDescriptor> descriptors = agentStore.readAgentDescriptors(filterStr, 0, limitInt, "");
            return jsonSerialization.serialize(descriptors);
        } catch (Exception e) {
            LOGGER.error("MCP list_agent_configs failed", e);
            return toolFailure(LOGGER, "list_agent_configs", "Failed to list Agent configs", e);
        }
    }

    @Tool(name = "create_conversation", description = "Start a new conversation with a deployed agent. "
            + "Returns the conversationId which you need for subsequent talk_to_agent calls. "
            + "Tip: Use chat_with_agent instead if you want to send a message immediately.")
    public String createConversation(@ToolArg(description = "Agent ID (required)") String agentId,
                                     @ToolArg(description = "Environment: 'production' (default) or 'test'", required = false,
                                              defaultValue = "production") String environment) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("create_conversation"));
        if (agentId == null || agentId.isBlank())
            return errorJson("agentId is required");
        try {
            var env = parseEnvironment(environment);
            // Stamp the caller as owner (null when authorization is disabled — the
            // engine then assigns an anonymous id, as before). Without this, an
            // MCP-created conversation would belong to nobody and its own creator
            // could never read it back once the ownership gate applies.
            // The same USE gate the REST start endpoint applies. Without it an MCP client
            // holding only eddi-viewer — the lowest tier — could hold a full conversation
            // with any private agent by id, which is 403 over REST.
            resourceAccessGuard.requireAgentUseAccess(agentId);
            String ownerUserId = conversationAccessGuard.resolveOwnerUserId(null);
            ConversationResult result = conversationService.startConversation(env, agentId, ownerUserId, Collections.emptyMap());
            return jsonSerialization.serialize(Map.of("conversationId", result.conversationId(), "conversationUri",
                    result.conversationUri().toString(), "agentId", agentId, "environment", env.name()));
        } catch (Exception e) {
            LOGGER.error("MCP create_conversation failed for Agent " + agentId, e);
            return conversationFailure("create_conversation", "Failed to create conversation", e);
        }
    }

    @Tool(name = "talk_to_agent", description = "Send a message to a Agent in an existing conversation and get the agent's response. "
            + "You must first call create_conversation to get a conversationId, " + "or use chat_with_agent for a single-call alternative.")
    public String talkToAgent(@ToolArg(description = "Agent ID (required)") String agentId,
                              @ToolArg(description = "Conversation ID from create_conversation (required)") String conversationId,
                              @ToolArg(description = "The user message to send to the Agent (required)") String message,
                              @ToolArg(description = "Deprecated — ignored; the conversation keeps the environment it was started in (optional)",
                                       required = false) String environment,
                              @ToolArg(description = McpAttachmentArguments.ONE_TO_ONE_DESCRIPTION,
                                       required = false) String attachments) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("talk_to_agent"));
        if (agentId == null || agentId.isBlank())
            return errorJson("agentId is required");
        if (conversationId == null || conversationId.isBlank())
            return errorJson("conversationId is required");
        if (message == null || message.isBlank())
            return errorJson("message is required");
        var files = McpAttachmentArguments.parse(attachments, true, maxAttachmentBytes);
        if (files.isRefused())
            return errorJson(files.error(), "BAD_REQUEST", null);
        try {
            // Driving someone else's conversation is a write — gate it exactly like
            // the REST say() does, or a viewer could inject turns into another
            // user's conversation and read the agent's reply. Like say(), this also
            // re-checks USE on the conversation's agent (L4).
            conversationAccessGuard.requireConversationTurnAccess(conversationId);

            var snapshot = sendMessageAndWait(conversationId, message, files);

            // Finding 25: this turn itself paused for human approval — return a
            // structured PAUSED signal (not BUSY/error) so the MCP client can inform
            // its user and re-invoke after a reviewer decides.
            if (snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                return pausedForApprovalJson(agentId, conversationId, snapshot);
            }

            var result = buildConversationResponse(snapshot, null);
            return jsonSerialization.serialize(result);
        } catch (ForbiddenException e) {
            return turnDenied("talk_to_agent", conversationId);
        } catch (NotFoundException e) {
            return conversationNotFound("talk_to_agent", conversationId);
        } catch (IConversationService.ConversationAwaitingApprovalException e) {
            // Finding 25: already-paused at submit — say() rejects the input
            // synchronously. Report the pending approval instead of a generic error.
            return pausedForApprovalJson(agentId, conversationId);
        } catch (ConversationSkippedException e) {
            // H7: the turn was dropped without processing — report busy/not-active
            // instead of a stale previous-turn reply.
            if (e.state() == ConversationState.AWAITING_HUMAN) {
                // Finding 25: queued-then-paused — a deliberate pause, not busy.
                return pausedForApprovalJson(agentId, conversationId);
            }
            return skippedResultJson(conversationId, e.state());
        } catch (Exception e) {
            LOGGER.error("MCP talk_to_agent failed for Agent " + agentId + " conversation " + conversationId, e);
            return toolFailure(LOGGER, "talk_to_agent", "Failed to talk to agent", e);
        }
    }

    @Tool(name = "chat_with_agent", description = "Send a message to an agent, automatically creating a new conversation if needed. "
            + "This is the simplest way to interact with a Agent — combines create_conversation + "
            + "talk_to_agent into a single call. Returns the Agent response and conversationId " + "for follow-up messages.")
    public String chatWithAgent(@ToolArg(description = "Agent ID (required)") String agentId,
                                @ToolArg(description = "The user message to send to the Agent (required)") String message,
                                @ToolArg(description = "Conversation ID to continue (optional — a new conversation is created when omitted)",
                                         required = false) String conversationId,
                                @ToolArg(description = "Environment: 'production' (default) or 'test'; applies only when a new conversation is created",
                                         required = false, defaultValue = "production") String environment,
                                @ToolArg(description = McpAttachmentArguments.ONE_TO_ONE_DESCRIPTION,
                                         required = false) String attachments) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("chat_with_agent"));
        if (agentId == null || agentId.isBlank())
            return errorJson("agentId is required");
        if (message == null || message.isBlank())
            return errorJson("message is required");
        // Before a conversation is created, so a malformed argument leaves none behind.
        var files = McpAttachmentArguments.parse(attachments, true, maxAttachmentBytes);
        if (files.isRefused())
            return errorJson(files.error(), "BAD_REQUEST", null);
        // A conversation about to be created owns no file and holds no grant: a
        // storageRef could never be read there, and would be dropped silently.
        if ((conversationId == null || conversationId.isBlank()) && McpAttachmentArguments.hasStorageRef(files))
            return errorJson("A storageRef names a file of an existing conversation; a new conversation can read none. "
                    + "Pass that conversation's conversationId, or send the file inline (data + mimeType) or by url.", "BAD_REQUEST",
                    null);
        // O4: hoist convId out of the try so a freshly-created conversation id is
        // still in scope for the catch — otherwise a skip/pause after auto-creation
        // would report the (nullable) method arg and lose the real id.
        String convId = conversationId;
        try {
            var env = parseEnvironment(environment);

            // Step 1: Create conversation if not provided — stamping the caller as
            // owner. An existing conversation must instead be owned by the caller:
            // continuing another user's conversation is a write into it.
            if (convId == null || convId.isBlank()) {
                resourceAccessGuard.requireAgentUseAccess(agentId);
                String ownerUserId = conversationAccessGuard.resolveOwnerUserId(null);
                ConversationResult convResult = conversationService.startConversation(env, agentId, ownerUserId, Collections.emptyMap());
                convId = convResult.conversationId();
            } else {
                conversationAccessGuard.requireConversationTurnAccess(convId);
            }

            // Step 2: Send the message
            var snapshot = sendMessageAndWait(convId, message, files);

            // Finding 25: this turn itself paused for human approval — return a
            // structured PAUSED signal (not BUSY/error) so the MCP client can inform
            // its user and re-invoke after a reviewer decides.
            if (snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                return pausedForApprovalJson(agentId, convId, snapshot);
            }

            // Step 3: Return AI-agent-friendly summary + full snapshot
            var result = buildConversationResponse(snapshot, convId);
            result.putFirst("environment", env.name());
            result.putFirst("agentId", agentId);
            result.putFirst("conversationId", convId);
            return jsonSerialization.serialize(result);
        } catch (ForbiddenException e) {
            return turnDenied("chat_with_agent", convId);
        } catch (NotFoundException e) {
            return conversationNotFound("chat_with_agent", convId);
        } catch (IConversationService.ConversationAwaitingApprovalException e) {
            // Finding 25: already-paused at submit — say() rejects the input
            // synchronously. Report the pending approval instead of a generic error.
            return pausedForApprovalJson(agentId, convId);
        } catch (ConversationSkippedException e) {
            // H7: the turn was dropped without processing — report busy/not-active
            // instead of a stale previous-turn reply. convId carries the real id even
            // when auto-created above (O4).
            if (e.state() == ConversationState.AWAITING_HUMAN) {
                // Finding 25: queued-then-paused — a deliberate pause, not busy.
                return pausedForApprovalJson(agentId, convId);
            }
            return skippedResultJson(convId, e.state());
        } catch (Exception e) {
            LOGGER.error("MCP chat_with_agent failed for Agent " + agentId, e);
            return conversationFailure("chat_with_agent", "Failed to chat with agent", e);
        }
    }

    @Tool(name = "read_conversation", description = "Read conversation history and memory. "
            + "Returns the conversation memory snapshot. Use returningFields to limit "
            + "output size, or use read_conversation_log for a human-readable summary.")
    public String readConversation(@ToolArg(description = "Deprecated — ignored, resolved from the conversation (optional)",
                                            required = false) String agentId,
                                   @ToolArg(description = "Conversation ID (required)") String conversationId,
                                   @ToolArg(description = "Deprecated — ignored, resolved from the conversation (optional)",
                                            required = false) String environment,
                                   @ToolArg(description = "Return only the current (latest) step? (default: true)", required = false,
                                            defaultValue = "true") Boolean currentStepOnly,
                                   @ToolArg(description = "Return detailed internal data? (default: false)", required = false,
                                            defaultValue = "false") Boolean returnDetailed,
                                   @ToolArg(description = "Comma-separated list of what to return (optional). Section names (conversationSteps, conversationOutputs, conversationProperties) return whole sections; output keys (e.g. 'input,output,actions') return only those keys of conversationOutputs. Omitted or empty = everything.",
                                            required = false) String returningFields) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("read_conversation"));
        if (conversationId == null || conversationId.isBlank())
            return errorJson("conversationId is required");
        try {
            conversationAccessGuard.requireConversationOwner(conversationId);

            boolean stepOnly = currentStepOnly != null ? currentStepOnly : true;
            boolean detailed = returnDetailed != null ? returnDetailed : false;

            List<String> fields = Collections.emptyList();
            if (returningFields != null && !returningFields.isBlank()) {
                fields = Arrays.stream(returningFields.split(",")).map(String::trim).filter(f -> !f.isEmpty()).toList();
            }

            // The service filters by SECTION only. Handing it output keys such as
            // "input,output" (the example this tool advertises) matched no section, so
            // every section was dropped and the caller got an empty snapshot. Split
            // the two: sections go to the service; output keys select within
            // conversationOutputs, which is therefore always fetched when any are named.
            List<String> sections = fields.stream().filter(CONVERSATION_SECTIONS::contains).collect(Collectors.toCollection(ArrayList::new));
            List<String> outputKeys = fields.stream().filter(f -> !CONVERSATION_SECTIONS.contains(f)).toList();
            boolean wholeOutputsRequested = sections.contains(SECTION_CONVERSATION_OUTPUTS);
            if (!outputKeys.isEmpty() && !wholeOutputsRequested) {
                sections.add(SECTION_CONVERSATION_OUTPUTS);
            }

            var snapshot = ConfigurationDetailAudience.of(identity, resourceAccessGuard)
                    .render(conversationService.readConversation(conversationId, detailed, stepOnly, List.copyOf(sections)));

            // Field-level filtering on conversationOutputs, on filtered copies so the
            // original snapshot is not mutated. An explicitly requested
            // conversationOutputs section is returned whole.
            if (!outputKeys.isEmpty() && !wholeOutputsRequested && snapshot.getConversationOutputs() != null) {
                var filteredOutputs = snapshot.getConversationOutputs().stream()
                        .map(output -> {
                            var filtered = new ConversationOutput();
                            output.forEach((key, value) -> {
                                if (key instanceof String s && outputKeys.stream().anyMatch(f -> s.equals(f) || s.startsWith(f + ":"))) {
                                    filtered.put(key, value);
                                }
                            });
                            return filtered;
                        }).toList();
                snapshot.setConversationOutputs(filteredOutputs);
            }

            return bounded(jsonSerialization.serialize(snapshot), MAX_RESULT_CHARS,
                    "The conversation is too large for one result, so only the newest steps and outputs are returned (totalConversationSteps says "
                            + "how many there are). Ask for less: currentStepOnly=true, returningFields (e.g. 'input,output,actions'), "
                            + "or read_conversation_log with a logSize.",
                    "conversationSteps", "conversationOutputs");
        } catch (ForbiddenException e) {
            return accessDenied("read_conversation", conversationId);
        } catch (NotFoundException e) {
            return conversationNotFound("read_conversation", conversationId);
        } catch (Exception e) {
            LOGGER.error("MCP read_conversation failed for conversation " + conversationId, e);
            return toolFailure(LOGGER, "read_conversation", "Failed to read conversation", e);
        }
    }

    @Tool(name = "read_conversation_log", description = "Read conversation log as formatted text. "
            + "Returns the conversation history in a human-readable format. "
            + "This is the preferred tool for reviewing what was said in a conversation. "
            + "The result is bounded: the newest 50 steps by default (at most 500), and a text over 100,000 characters is cut "
            + "with a '[truncated: true …]' line at the end.")
    public String readConversationLog(@ToolArg(description = "Conversation ID (required)") String conversationId,
                                      @ToolArg(description = "Number of recent steps to include (default: 50, max: 500)",
                                               required = false) Integer logSize) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("read_conversation_log"));
        if (conversationId == null || conversationId.isBlank())
            return errorJson("conversationId is required");
        try {
            conversationAccessGuard.requireConversationOwner(conversationId);

            // Never "everything": the newest steps up to a bound, and the text itself is
            // cut at MAX_RESULT_CHARS with an explicit marker, so a long conversation
            // cannot flood the caller's context.
            int steps = clampLimit(logSize, DEFAULT_LOG_STEPS, MAX_LOG_STEPS);
            var result = conversationService.readConversationLog(conversationId, "text", steps);
            return boundedText(result.content().toString(), MAX_RESULT_CHARS,
                    "Ask for fewer steps with a smaller logSize (the newest steps are returned; at most " + MAX_LOG_STEPS + ").");
        } catch (ForbiddenException e) {
            return accessDenied("read_conversation_log", conversationId);
        } catch (NotFoundException e) {
            return conversationNotFound("read_conversation_log", conversationId);
        } catch (Exception e) {
            LOGGER.error("MCP read_conversation_log failed for conversation " + conversationId, e);
            return toolFailure(LOGGER, "read_conversation_log", "Failed to read conversation log", e);
        }
    }

    @Tool(name = "list_conversations", description = "List conversations for a specific agent. "
            + "Returns conversation descriptors with IDs, creation time, and state. "
            + "Useful for finding conversation IDs without knowing them beforehand.")
    public String listConversations(@ToolArg(description = "Agent ID (required)") String agentId,
                                    @ToolArg(description = "Filter by Agent version (default: all versions)", required = false) Integer agentVersion,
                                    @ToolArg(description = "Filter by state: 'READY', 'IN_PROGRESS', 'ENDED', 'ERROR' (default: all)",
                                             required = false) String conversationState,
                                    @ToolArg(description = "Maximum number of results (default: 20, max: 100)", required = false,
                                             defaultValue = "20") Integer limit) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_conversations"));
        if (agentId == null || agentId.isBlank())
            return errorJson("agentId is required");
        try {
            int limitInt = clampLimit(limit, 20, 100);
            int ver = agentVersion != null ? agentVersion : 0;

            // Parse ConversationState enum if provided
            ConversationState state = null;
            if (conversationState != null && !conversationState.isBlank()) {
                try {
                    state = ConversationState.valueOf(conversationState.trim().toUpperCase());
                } catch (IllegalArgumentException e) {
                    return errorJson("Invalid conversationState: " + conversationState
                            + ". Valid values: READY, IN_PROGRESS, ENDED, ERROR");
                }
            }

            IRestConversationStore convStore;
            try {
                convStore = restInterfaceFactory.get(IRestConversationStore.class);
            } catch (RestInterfaceFactory.RestInterfaceFactoryException e) {
                return toolFailure(LOGGER, "list_conversations", "Failed to get conversation store", e);
            }

            // Ownership filtering is enforced by the conversation store itself:
            // RestConversationStore owner-filters this listing and back-fills the page
            // for the caller, so a single call returns exactly the conversations this
            // caller may see — admins (and any caller when authorization is disabled)
            // get all, everyone else gets only their own. No MCP-side over-fetch loop
            // is needed (and passing a row count as the store's page index over-skipped
            // once past the first page).
            List<ConversationDescriptor> visible = convStore.readConversationDescriptors(0, limitInt, null, null, agentId, ver == 0 ? null : ver,
                    state, null);

            var result = new LinkedHashMap<String, Object>();
            result.put("agentId", agentId);
            result.put("count", visible.size());
            result.put("conversations", visible);
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            LOGGER.error("MCP list_conversations failed for Agent " + agentId, e);
            return toolFailure(LOGGER, "list_conversations", "Failed to list conversations", e);
        }
    }

    @Tool(name = "get_agent", description = "Get an agent's full configuration including its workflows, name, and description. "
            + "Returns the AgentConfiguration JSON with all workflow references.")
    public String getAgent(@ToolArg(description = "Agent ID (required)") String agentId,
                           @ToolArg(description = "Version number (default: latest)", required = false) Integer version) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("get_agent"));
        if (agentId == null || agentId.isBlank())
            return errorJson("agentId is required");
        try {
            // "default: latest" — this used to fall back to version 1, so an agent that
            // had been updated was silently answered with its first configuration.
            int ver = version != null && version > 0 ? version : agentStore.getCurrentVersion(agentId);
            AgentConfiguration config = agentStore.readAgent(agentId, ver);
            if (config == null) {
                return errorJson("Agent not found: " + agentId + " version " + ver);
            }

            // Read descriptor for name/description (direct by ID, not N+1)
            var result = new LinkedHashMap<String, Object>();
            result.put("agentId", agentId);
            result.put("version", ver);
            try {
                DocumentDescriptor descriptor = McpToolUtils.getRestStore(restInterfaceFactory, IRestDocumentDescriptorStore.class)
                        .readDescriptor(agentId, ver);
                if (descriptor != null) {
                    result.put("name", descriptor.getName());
                    result.put("description", descriptor.getDescription());
                }
            } catch (Exception e) {
                LOGGER.debug("Could not read Agent descriptor", e);
            }
            result.put("configuration", config);
            // The effective fallback for every LLM task of this agent whose
            // maxBudgetPerConversation does not set enforceBudget itself (M8): an
            // operator reading the stored ceiling must also see whether it refuses.
            result.put("toolBudgetEnforcedByDefault", ToolBudgetEnforcement.isEnforcedByDefault());
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            // An unknown id (or version) is the caller's mistake, not a server failure.
            // The store's ResourceNotFoundException arrives wrapped by the REST proxy
            // (ArcUndeclaredThrowableException), so toolFailure's instanceof checks
            // did not see it and answered INTERNAL with an ERROR stack trace.
            if (McpToolUtils.isNotFound(e)) {
                LOGGER.debugf("MCP get_agent: no agent %s", LogSanitizer.sanitize(agentId));
                return errorJson("Agent not found: " + agentId + (version != null && version > 0 ? " version " + version : ""), "NOT_FOUND",
                        null);
            }
            return toolFailure(LOGGER, "get_agent", "Failed to get agent", e);
        }
    }

    // ==================== Phase 8a.2: Diagnostic Tools ====================

    @Tool(name = "read_agent_logs", description = "Read recent server-side logs for a Agent or conversation. "
            + "Returns workflow execution logs, LLM provider errors, timeouts, and internal diagnostics "
            + "that are NOT visible in conversation memory. Essential for debugging 'why did the Agent fail?' "
            + "Filter by agentId, conversationId, and/or log level.")
    public String readAgentLogs(@ToolArg(description = "Filter by Agent ID (optional)", required = false) String agentId,
                                @ToolArg(description = "Filter by conversation ID (optional)", required = false) String conversationId,
                                @ToolArg(description = "Filter by log level: 'ERROR', 'WARN', 'INFO', 'DEBUG' (optional)",
                                         required = false) String level,
                                @ToolArg(description = "Maximum number of log entries to return (default: 50)", required = false,
                                         defaultValue = "50") Integer limit) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("read_agent_logs"));
        // An unscoped or agent-only read pulls from a shared server-side buffer that
        // mixes every user's workflow logs, provider errors and diagnostics — an
        // operator surface, not one user's data. The REST log endpoint
        // (IRestLogAdmin) is @RolesAllowed("eddi-admin") for exactly this reason;
        // require the same here so MCP is not the more permissive door. A
        // conversation-scoped read stays owner-or-admin (below) — BoundedLogStore
        // filters by exact conversationId, so it returns only that conversation's
        // lines. Gated before the try so an admin-role denial surfaces as a role
        // error rather than the ownership "Access denied" message.
        String convFilter = (conversationId != null && !conversationId.isBlank()) ? conversationId : null;
        if (convFilter == null) {
            // In addition to the observer tier above, which eddi-admin is part of.
            requireAnyRole(identity, authEnabled, McpRoles.ADMIN_ONLY);
        }
        try {
            int limitInt = clampLimit(limit, 50, MAX_PAGE_SIZE);
            String agentFilter = (agentId != null && !agentId.isBlank()) ? agentId : null;
            String levelFilter = (level != null && !level.isBlank()) ? level.toUpperCase() : null;

            // A conversation-scoped read is that one conversation's data — owner or
            // admin only. (Unscoped/agent-only was gated to admin above.)
            if (convFilter != null) {
                conversationAccessGuard.requireConversationOwner(convFilter);
            }

            List<LogEntry> entries = boundedLogStore.getEntries(agentFilter, convFilter, levelFilter, limitInt);

            var result = new LinkedHashMap<String, Object>();
            result.put("count", entries.size());
            result.put("limit", limitInt);
            if (agentFilter != null)
                result.put("agentId", agentFilter);
            if (convFilter != null)
                result.put("conversationId", convFilter);
            if (levelFilter != null)
                result.put("level", levelFilter);
            result.put("entries", entries);
            return jsonSerialization.serialize(result);
        } catch (ForbiddenException e) {
            return accessDenied("read_agent_logs", conversationId);
        } catch (NotFoundException e) {
            return conversationNotFound("read_agent_logs", conversationId);
        } catch (Exception e) {
            LOGGER.error("MCP read_agent_logs failed", e);
            return toolFailure(LOGGER, "read_agent_logs", "Failed to read Agent logs", e);
        }
    }

    @Tool(name = "read_audit_trail", description = "Read the audit trail for a conversation. "
            + "Returns per-task execution records including: taskId, taskType, input/output data, "
            + "LLM details (model, prompt — only with VIEW on the agent —, tokens, cost), tool calls, actions emitted, and timing. "
            + "This shows EXACTLY what happened at each workflow step — essential for optimizing Agent behavior.")
    public String readAuditTrail(@ToolArg(description = "Conversation ID (required)") String conversationId,
                                 @ToolArg(description = "Maximum number of entries to return (default: 20)", required = false,
                                          defaultValue = "20") Integer limit) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("read_audit_trail"));
        if (conversationId == null || conversationId.isBlank())
            return errorJson("conversationId is required");
        try {
            // The audit trail carries that conversation's prompts, tool calls and
            // costs — at least as sensitive as the transcript itself.
            conversationAccessGuard.requireConversationOwner(conversationId);

            int limitInt = clampLimit(limit, 20, MAX_PAGE_SIZE);
            List<AuditEntry> entries = auditStore.getAuditTrail(conversationId, 0, limitInt);

            var result = new LinkedHashMap<String, Object>();
            result.put("conversationId", conversationId);
            result.put("count", entries.size());
            result.put("entries", withPromptsVisibleToCaller(entries));
            return jsonSerialization.serialize(result);
        } catch (ForbiddenException e) {
            return accessDenied("read_audit_trail", conversationId);
        } catch (NotFoundException e) {
            return conversationNotFound("read_audit_trail", conversationId);
        } catch (Exception e) {
            LOGGER.error("MCP read_audit_trail failed for conversation " + conversationId, e);
            return toolFailure(LOGGER, "read_audit_trail", "Failed to read audit trail", e);
        }
    }

    /**
     * The {@code llmDetail} key LifecycleManager records the compiled prompt under.
     */
    static final String COMPILED_PROMPT = "compiledPrompt";

    static final String REDACTED_PROMPT = "[redacted: the compiled prompt is shown only to callers with VIEW on the agent]";

    /**
     * {@code llmDetail.compiledPrompt} is the agent's full system message plus its
     * prompt template, as LlmTask compiled them. Owning the conversation is not
     * enough to see that: under enforced workspaces an agent shared with
     * {@code USE} lets the recipient chat with it but not read its configuration,
     * and the prompt IS its configuration. Sharing materialises the agent's level
     * onto its LLM configs (ConfigGraphResolver), so VIEW on the agent is the same
     * decision without a graph walk per entry. Everything else in the entry —
     * model, tokens, cost, the model's reply to this caller — stays. With
     * workspaces off, or for an admin, {@code hasAccess} answers OWN and nothing
     * changes.
     */
    private List<AuditEntry> withPromptsVisibleToCaller(List<AuditEntry> entries) {
        Map<String, Boolean> mayView = new HashMap<>();
        List<AuditEntry> visible = new ArrayList<>(entries.size());
        for (AuditEntry entry : entries) {
            Map<String, Object> llmDetail = entry.llmDetail();
            if (llmDetail == null || !llmDetail.containsKey(COMPILED_PROMPT)
                    || mayView.computeIfAbsent(entry.agentId(), agentId -> resourceAccessGuard.hasAccess(agentId, AccessLevel.VIEW))) {
                visible.add(entry);
                continue;
            }
            Map<String, Object> redacted = new LinkedHashMap<>(llmDetail);
            redacted.put(COMPILED_PROMPT, REDACTED_PROMPT);
            // A presentation copy, not the ledger row: the HMAC and agent signature
            // cover the original payload, so keeping them would make an intact
            // entry look tampered to anyone who verifies it. The marker says why.
            visible.add(entry.withPayload(entry.input(), entry.output(), redacted, entry.toolCalls()).withHmac(null)
                    .withAgentSignature(null));
        }
        return visible;
    }

    @Tool(name = "discover_agents", description = "Discover deployed agents with their capabilities. "
            + "Returns an enriched list of deployed agents, cross-referenced with intent mappings "
            + "from Agent triggers. Each Agent entry includes: agentId, name, description, version, status, "
            + "and any intents it serves. This is the best way to find agents by purpose.")
    public String discoverAgents(@ToolArg(description = "Filter string to search Agent names and descriptions (optional)",
                                          required = false) String filter,
                                 @ToolArg(description = "Environment: 'production' (default) or 'test'", required = false,
                                          defaultValue = "production") String environment) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("discover_agents"));
        try {
            var env = parseEnvironment(environment);
            List<AgentDeploymentStatus> statuses = agentAdmin.getDeploymentStatuses(env);

            // Build agentId -> intents mapping from triggers
            Map<String, List<String>> agentIntents = new LinkedHashMap<>();
            try {
                List<AgentTriggerConfiguration> triggers = agentTriggerStore.readAllAgentTriggers();
                for (var trigger : triggers) {
                    for (var deployment : trigger.getAgentDeployments()) {
                        agentIntents.computeIfAbsent(deployment.getAgentId(), k -> new ArrayList<>()).add(trigger.getIntent());
                    }
                }
            } catch (Exception e) {
                LOGGER.warnv("Could not read Agent triggers for discovery: {0}", e.getMessage());
            }

            // Build enriched results
            var agents = new ArrayList<Map<String, Object>>();
            for (var status : statuses) {
                if (status.getDescriptor() != null && status.getDescriptor().isDeleted())
                    continue;

                String name = status.getDescriptor() != null ? status.getDescriptor().getName() : "";
                String desc = status.getDescriptor() != null ? status.getDescriptor().getDescription() : "";

                // Apply name filter if provided
                if (filter != null && !filter.isBlank()) {
                    boolean matches = (name != null && name.toLowerCase().contains(filter.toLowerCase()))
                            || (desc != null && desc.toLowerCase().contains(filter.toLowerCase()));
                    if (!matches)
                        continue;
                }

                var agentMap = new LinkedHashMap<String, Object>();
                agentMap.put("agentId", status.getAgentId());
                agentMap.put("name", name);
                agentMap.put("description", desc);
                agentMap.put("version", status.getAgentVersion());
                agentMap.put("status", status.getStatus().name());
                agentMap.put("environment", status.getEnvironment().name());
                List<String> intents = agentIntents.get(status.getAgentId());
                if (intents != null && !intents.isEmpty()) {
                    agentMap.put("intents", intents);
                }
                agents.add(agentMap);
            }

            var result = new LinkedHashMap<String, Object>();
            result.put("count", agents.size());
            result.put("agents", agents);
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            LOGGER.error("MCP discover_agents failed", e);
            return toolFailure(LOGGER, "discover_agents", "Failed to discover agents", e);
        }
    }

    @Tool(name = "chat_managed", description = "Send a message to a Agent using intent-based managed conversations. "
            + "Unlike chat_with_agent (which requires a agentId and creates multiple conversations), this "
            + "tool uses an 'intent' to find the right Agent and maintains exactly ONE conversation "
            + "per intent+userId — like a single chat window. The conversation is auto-created on "
            + "first message and reused on subsequent calls. Requires a Agent trigger to be configured "
            + "for the intent (see list_agent_triggers / create_agent_trigger).")
    public String chatManaged(@ToolArg(description = "Intent that maps to a Agent trigger (required). E.g. 'customer_support'") String intent,
                              @ToolArg(description = "User ID for conversation management (required)") String userId,
                              @ToolArg(description = "The user message to send (required)") String message,
                              @ToolArg(description = "Environment: 'production' (default) or 'test'", required = false,
                                       defaultValue = "production") String environment) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("chat_managed"));
        if (intent == null || intent.isBlank())
            return errorJson("intent is required");
        if (userId == null || userId.isBlank())
            return errorJson("userId is required");
        if (message == null || message.isBlank())
            return errorJson("message is required");

        try {
            var env = parseEnvironment(environment);

            // The userId here is a plain tool argument: without this check a caller
            // could name any userId and take over that user's managed conversation
            // for the intent. Admins may still act on another user's behalf.
            userId = conversationAccessGuard.resolveOwnerUserId(userId);

            // Step 1: Get or create the user conversation for this intent
            var userConversation = getOrCreateManagedConversation(intent, userId, env);
            var conversationId = userConversation.getConversationId();

            // The trigger check above looks at the trigger's CURRENT targets, but a
            // retained conversation runs on the agent it was started with. After a
            // retarget or a revoked share that agent may no longer be usable by this
            // caller — re-check the conversation's own agent, as talk_to_agent and the
            // REST say() do. The guard refuses a non-owner and an owner without USE
            // on the agent alike, so the answer is the neutral one, not the
            // "you do not own" message below.
            try {
                conversationAccessGuard.requireConversationTurnAccess(conversationId);
            } catch (ForbiddenException e) {
                return turnDenied("chat_managed", conversationId);
            }

            // Step 2: Send the message using the existing sendMessageAndWait helper.
            // Finding 25: a managed conversation already paused for human approval
            // throws synchronously — report the pending approval instead of hanging
            // on the timeout and returning a generic error on every call. The
            // mapping is intentionally preserved (NOT recreated) so re-invoking
            // after approval continues the same conversation.
            SimpleConversationMemorySnapshot snapshot;
            try {
                snapshot = sendMessageAndWait(conversationId, message);
            } catch (IConversationService.ConversationAwaitingApprovalException e) {
                return pausedForApprovalJson(intent, userId, userConversation.getAgentId(), conversationId);
            } catch (ConversationSkippedException e) {
                // H7: a busy-skip (AWAITING_HUMAN → pending approval; else busy /
                // not-active). Report the accurate state — never a stale reply.
                if (e.state() == ConversationState.AWAITING_HUMAN) {
                    return pausedForApprovalJson(intent, userId, userConversation.getAgentId(), conversationId);
                }
                return skippedResultJson(conversationId, e.state());
            }

            // Finding 25: this turn itself paused for approval — same structured
            // signal so the MCP client can inform its user and re-invoke later.
            if (snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                return pausedForApprovalJson(intent, userId, userConversation.getAgentId(), conversationId, snapshot);
            }

            // Step 3: Build response
            var result = buildConversationResponse(snapshot, conversationId);
            result.putFirst("intent", intent);
            result.putFirst("userId", userId);
            result.putFirst("agentId", userConversation.getAgentId());
            result.putFirst("conversationId", conversationId);
            result.putFirst("environment", userConversation.getEnvironment().name());
            return jsonSerialization.serialize(result);
        } catch (ForbiddenException e) {
            // Two ways in: naming another user's userId, or a stale intent→conversation
            // mapping pointing at a conversation the caller does not own (the ownership
            // check inside getConversationState). One message covers both without
            // disclosing which.
            LOGGER.infof("chat_managed denied for intent %s as user %s",
                    LogSanitizer.sanitize(intent), LogSanitizer.sanitize(userId));
            meterRegistry.counter("eddi.mcp.conversation.access.denied", "tool", "chat_managed").increment();
            return errorJson("Access denied: you do not own this managed conversation");
        } catch (IConversationService.AgentNotReadyException e) {
            // Not a failure: no version of the trigger's agent is deployed yet (startup,
            // rolling deploy). REST answers 503 with Retry-After for the same case.
            LOGGER.infof("chat_managed: agent for intent %s not ready yet", LogSanitizer.sanitize(intent));
            return errorJson("Agent for intent '" + intent + "' is not ready yet; retry shortly", "UNAVAILABLE", null);
        } catch (Exception e) {
            LOGGER.errorv("MCP chat_managed failed for intent={0}, userId={1}: {2}", intent, userId, e.getMessage());
            return conversationFailure("chat_managed", "Failed to chat via managed agent", e);
        }
    }

    /**
     * {@link McpToolUtils#toolFailure} for the tools that start a conversation or
     * run a turn. An {@link AgentConfigurationRefusal} that arrives unwrapped is an
     * {@code IllegalArgumentException} of EDDI's own, which toolFailure would echo:
     * it names vault references, and a caller who may only talk to the agent must
     * not read them. The server log has the reason.
     */
    private static String conversationFailure(String tool, String what, Exception e) {
        if (e instanceof AgentConfigurationRefusal) {
            LOGGER.warnf("%s refused by the agent's configuration: %s", tool, LogSanitizer.sanitize(e.getMessage()));
            return errorJson(what + ": this agent's configuration cannot run. An administrator can see the reason in the server log.",
                    "AGENT_MISCONFIGURED", null);
        }
        return toolFailure(LOGGER, tool, what, e);
    }

    /**
     * Structured, actionable JSON for a managed conversation awaiting human
     * approval (finding 25). The MCP client should relay this to its user rather
     * than retrying blindly — the pause is intentional and must not be
     * auto-cancelled. Re-invoke {@code chat_managed} with the same intent+userId
     * after a reviewer decides.
     */
    private String pausedForApprovalJson(String intent, String userId, String agentId, String conversationId) {
        return pausedForApprovalJson(intent, userId, agentId, conversationId, null);
    }

    private String pausedForApprovalJson(String intent, String userId, String agentId, String conversationId,
                                         SimpleConversationMemorySnapshot snapshot) {
        var result = new LinkedHashMap<String, Object>();
        result.put("status", "PAUSED_FOR_APPROVAL");
        result.put("intent", intent);
        result.put("userId", userId);
        result.put("agentId", agentId);
        result.put("conversationId", conversationId);
        result.put("conversationState", ConversationState.AWAITING_HUMAN.name());
        // Name the MCP tool that resolves this gate so an LLM client can chain the
        // approval
        // instead of dropping to REST. resume_conversation handles both RULE and
        // TOOL_CALL pauses.
        result.put("suggestNextTool", "resume_conversation");
        // Task 13 (additive): a TOOL_CALL pause surfaces pauseType + tool NAMES.
        addToolPauseFields(result, snapshot);
        result.put("message", "The managed agent's conversation " + conversationId
                + " requires human approval before it can continue. A reviewer must decide via "
                + "POST /agents/" + conversationId + "/resume (APPROVED or REJECTED); "
                + "re-invoke chat_managed with the same intent and userId afterwards to continue.");
        try {
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            return errorJson("Conversation " + conversationId + " is awaiting human approval");
        }
    }

    /**
     * Agent-scoped counterpart of the intent-scoped
     * {@link #pausedForApprovalJson(String, String, String, String)} used by
     * chat_managed. Reports a deliberate HITL pause for the direct
     * agent-conversation tools (talk_to_agent / chat_with_agent) — a PAUSED signal
     * the MCP client should relay to its user, not retry blindly. Re-invoke the
     * same tool with the same conversationId after a reviewer decides.
     */
    private String pausedForApprovalJson(String agentId, String conversationId) {
        return pausedForApprovalJson(agentId, conversationId, null);
    }

    private String pausedForApprovalJson(String agentId, String conversationId, SimpleConversationMemorySnapshot snapshot) {
        var result = new LinkedHashMap<String, Object>();
        result.put("status", "PAUSED_FOR_APPROVAL");
        result.put("agentId", agentId);
        result.put("conversationId", conversationId);
        result.put("conversationState", ConversationState.AWAITING_HUMAN.name());
        // Name the MCP tool that resolves this gate so an LLM client can chain the
        // approval
        // instead of dropping to REST. resume_conversation handles both RULE and
        // TOOL_CALL pauses.
        result.put("suggestNextTool", "resume_conversation");
        // Task 13 (additive): a TOOL_CALL pause surfaces pauseType + tool NAMES.
        addToolPauseFields(result, snapshot);
        result.put("message", "Conversation " + conversationId
                + " requires human approval before it can continue; resolve via POST /agents/"
                + conversationId + "/resume (APPROVED or REJECTED), then resend.");
        try {
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            return errorJson("Conversation " + conversationId + " is awaiting human approval");
        }
    }

    /**
     * Task 13 (additive): when the pause is a TOOL_CALL gate, add {@code pauseType}
     * and {@code tools} (gated tool NAMES only — never arguments, raw or redacted)
     * to the envelope map. A RULE pause (or an absent snapshot) leaves the map
     * unchanged, preserving the existing envelope shape and every existing field
     * (including {@code suggestNextTool}) for backward compatibility.
     */
    private void addToolPauseFields(Map<String, Object> result, SimpleConversationMemorySnapshot snapshot) {
        if (snapshot == null || !"TOOL_CALL".equals(snapshot.getHitlPauseType())) {
            return;
        }
        result.put("pauseType", "TOOL_CALL");
        var batch = snapshot.getHitlPendingToolCalls();
        if (batch != null && batch.getCalls() != null) {
            var toolNames = batch.getCalls().stream()
                    .map(PendingToolCallBatch.PendingToolCall::getToolName)
                    .filter(Objects::nonNull)
                    .toList();
            if (!toolNames.isEmpty()) {
                result.put("tools", toolNames);
            }
        }
    }

    /**
     * Get an existing user conversation for the intent+userId, or create a new one.
     * Claims the mapping the way {@code RestAgentManagement.initUserConversation}
     * does: an ended mapping is deleted only while it still names the ended
     * conversation, and a lost insert adopts the winner
     * ({@link IUserConversationStore#createOrAdopt}). Unlike REST it also re-checks
     * that the trigger still exists before reusing a mapping.
     */
    private UserConversation getOrCreateManagedConversation(String intent, String userId, Deployment.Environment env) throws Exception {

        // A store failure is not "no mapping": creating one would orphan the
        // conversation the user already has. The store answers null when none exists.
        UserConversation existing = userConversationStore.readUserConversation(intent, userId);

        if (existing != null) {
            // Validate that the trigger still exists — if it was deleted,
            // the UserConversation is stale and should be cleaned up.
            // Note: readAgentTrigger throws ResourceNotFoundException via sneakyThrow
            // (bypasses checked exception analysis), so we catch Exception + instanceof.
            try {
                agentTriggerStore.readAgentTrigger(intent);
            } catch (Exception triggerEx) {
                if (triggerEx instanceof IRestAgentTriggerStore.TriggerNotVisibleException) {
                    // The trigger still exists but now routes to an agent this caller may
                    // not use. Refuse, but keep the mapping: it is not stale, and deleting
                    // it would destroy the user's standing conversation over a sharing change.
                    // Caller-facing: a sharing refusal, not an internal error to log as one.
                    throw new CallerFacingException("Agent trigger for intent '" + intent + "' is not available to you");
                }
                if (triggerEx instanceof IResourceStore.ResourceNotFoundException) {
                    userConversationStore.deleteUserConversation(intent, userId);
                    throw new CallerFacingException("Agent trigger for intent '" + intent + "' no longer exists");
                }
                throw triggerEx; // Rethrow transient DB errors
            }

            // Check if conversation has ended or no longer exists in the DB.
            // The UserConversation mapping may reference a conversation that was
            // deleted externally — handle gracefully by creating a fresh one.
            try {
                ConversationState state = restAgentEngine.getConversationState(existing.getConversationId());
                if (!ConversationState.ENDED.equals(state)) {
                    return existing;
                }
            } catch (IConversationService.ConversationNotFoundException | NotFoundException stateEx) {
                // Conversation not found — stale mapping, fall through to create fresh.
                // NotFoundException is the conversation guard's answer for a
                // conversation with no descriptor left (permanently deleted or swept
                // by retention, neither of which removes this mapping); without it a
                // stale mapping failed every chat_managed call for that user forever.
                LOGGER.warnv("Stale UserConversation for intent={0}, userId={1}: conversation {2} not found, recreating",
                        intent, userId, existing.getConversationId());
            }
            // Ended or stale — replace it. Conditioned on the ended id: a concurrent
            // call that replaced it already keeps its fresh mapping, and this one
            // adopts that below.
            userConversationStore.deleteUserConversationIfMatches(intent, userId, existing.getConversationId());
        }

        // Create a new conversation from the Agent trigger
        AgentTriggerConfiguration trigger = agentTriggerStore.readAgentTrigger(intent);
        if (trigger == null || trigger.getAgentDeployments().isEmpty()) {
            throw new CallerFacingException("No Agent trigger configured for intent: " + intent);
        }

        // A random deployment, as RestAgentManagement.selectAgentDeployment picks it:
        // a trigger with several deployments spreads its users across them.
        var deployments = trigger.getAgentDeployments();
        AgentDeployment deployment = deployments.get(ThreadLocalRandom.current().nextInt(deployments.size()));
        String agentId = deployment.getAgentId();
        var usedEnv = deployment.getEnvironment() != null ? deployment.getEnvironment() : env;

        // Start a new conversation — use ConversationService directly to avoid
        // the JAX-RS layer which converts exceptions to HTTP responses that are
        // hard to inspect programmatically.
        resourceAccessGuard.requireAgentUseAccess(agentId);
        // The same boundary the REST trigger path applies (RestAgentManagement goes
        // through RestAgentEngine): engine-reserved keys are never taken from a
        // trigger's initial context — see ClientContextGuard.
        var initialContext = new HashMap<String, Context>(clientContextGuard.strip(deployment.getInitialContext()));
        var convResult = conversationService.startConversation(usedEnv, agentId, userId, initialContext);
        String conversationId = convResult.conversationId();

        // Claim the mapping, or adopt the one a concurrent call stored first.
        UserConversation claimed;
        try {
            claimed = userConversationStore.createOrAdopt(new UserConversation(intent, userId, usedEnv, agentId, conversationId));
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            // Unchecked too: the MongoDB store lets driver failures through as they
            // are. A failed claim does not prove the mapping was not stored, so the
            // conversation is ended only once the mapping is known not to name it.
            endConversationUnlessMapped(intent, userId, conversationId);
            throw e;
        }
        if (!conversationId.equals(claimed.getConversationId())) {
            endUnclaimedConversation(conversationId);
        }
        return claimed;
    }

    /**
     * After a failed claim: ends {@code conversationId} only when the (intent,
     * userId) mapping is absent or names another conversation. A store can commit
     * the insert and still fail afterwards, and a concurrent call may already be
     * talking to the committed mapping, so the conversation is left running when
     * the mapping names it or cannot be read. See
     * {@link IUserConversationStore#createOrAdopt}.
     */
    private void endConversationUnlessMapped(String intent, String userId, String conversationId) {
        UserConversation mapped;
        try {
            mapped = userConversationStore.readUserConversationFromPrimary(intent, userId);
        } catch (IResourceStore.ResourceStoreException | RuntimeException readFailure) {
            LOGGER.warnf(readFailure, "Claim for managed conversation %s failed and the mapping could not be re-read; leaving it running",
                    LogSanitizer.sanitize(conversationId));
            return;
        }
        if (mapped != null && conversationId.equals(mapped.getConversationId())) {
            LOGGER.warnf("Claim for managed conversation %s failed, but the mapping names it; leaving it running",
                    LogSanitizer.sanitize(conversationId));
            return;
        }
        endUnclaimedConversation(conversationId);
    }

    /**
     * Ends a conversation this call started but could not claim the mapping for, so
     * it does not sit as a live conversation nobody can reach. Best effort, like
     * the channel adapters' lost-create-race cleanup: the call already has the
     * conversation it will use, or is failing for another reason.
     */
    private void endUnclaimedConversation(String conversationId) {
        try {
            conversationService.endConversation(conversationId, "system:lost-create-race");
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not end the unclaimed managed conversation %s", LogSanitizer.sanitize(conversationId));
        }
    }

    /**
     * Send a message to a Agent synchronously and wait for the response. Bridges
     * the async callback pattern to a blocking call.
     * <p>
     * Finding H7: a busy-skip ({@code onSkipped}, e.g. IN_PROGRESS) must NOT be
     * reported as a fresh agent response — the default onSkipped→onComplete would
     * return the PREVIOUS turn's output as if it answered this message. On a skip
     * we surface a {@link ConversationSkippedException} carrying the persisted
     * state so callers can report "busy — retry" / "not active" instead of a stale
     * reply.
     */
    private SimpleConversationMemorySnapshot sendMessageAndWait(String conversationId, String message) throws Exception {
        return sendMessageAndWait(conversationId, message, null);
    }

    /**
     * As {@link #sendMessageAndWait(String, String)}, sending {@code files} as the
     * turn's {@code attachment_N} context entries — which the engine resolves as it
     * does for a REST {@code say} (which also keeps their inline payloads out of
     * the step's output, so the result does not echo them).
     */
    private SimpleConversationMemorySnapshot sendMessageAndWait(String conversationId, String message, McpAttachmentArguments.Parsed files)
            throws Exception {

        var inputData = new InputData();
        inputData.setInput(message);
        var context = new LinkedHashMap<String, Context>();
        context.put("mcp", new Context(Context.ContextType.string, "true"));
        if (files != null && !files.isEmpty()) {
            context.putAll(McpAttachmentArguments.toContexts(files.entries()));
        }
        inputData.setContext(context);

        var responseFuture = new CompletableFuture<SimpleConversationMemorySnapshot>();

        conversationService.say(conversationId, false, true, Collections.emptyList(), inputData, false,
                new IConversationService.ConversationResponseHandler() {
                    @Override
                    public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                        if (snapshot != null) {
                            responseFuture.complete(snapshot);
                        } else {
                            responseFuture.completeExceptionally(new CallerFacingException("Agent returned null response"));
                        }
                    }

                    @Override
                    public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                        ConversationState state = snapshot != null ? snapshot.getConversationState() : null;
                        responseFuture.completeExceptionally(new ConversationSkippedException(state));
                    }
                });

        try {
            return ConfigurationDetailAudience.of(identity, resourceAccessGuard)
                    .render(responseFuture.get(CONVERSATION_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } catch (ExecutionException e) {
            // Unwrap the skip signal so callers can catch it directly.
            if (e.getCause() instanceof ConversationSkippedException cse) {
                throw cse;
            }
            if (e.getCause() instanceof CallerFacingException refusal) {
                throw refusal;
            }
            throw e;
        }
    }

    /**
     * Signals that a queued {@code say} was DROPPED without processing the input
     * (paused/busy/ended by the time the turn ran). {@code state} is the persisted
     * conversation state at skip time (may be {@code null}). Distinguishes a
     * dropped turn from a real response so a stale previous-turn reply is never
     * returned.
     */
    private static final class ConversationSkippedException extends RuntimeException {
        private final ConversationState state;

        ConversationSkippedException(ConversationState state) {
            super("Conversation turn was skipped (state=" + state + ")");
            this.state = state;
        }

        ConversationState state() {
            return state;
        }
    }

    /**
     * Build a "turn skipped" result for a busy/paused/not-active conversation
     * (finding H7). AWAITING_HUMAN is handled by the caller's pause branch; here we
     * report busy (IN_PROGRESS) vs no-longer-active (ENDED/EXECUTION_INTERRUPTED).
     */
    private String skippedResultJson(String conversationId, ConversationState state) {
        var result = new LinkedHashMap<String, Object>();
        boolean notActive = state == ConversationState.ENDED || state == ConversationState.EXECUTION_INTERRUPTED;
        result.put("status", notActive ? "CONVERSATION_NOT_ACTIVE" : "BUSY");
        result.put("conversationId", conversationId);
        if (state != null) {
            result.put("conversationState", state.name());
        }
        result.put("message", notActive
                ? "Conversation " + conversationId + " is no longer active (state: " + state
                        + "); your message was not processed."
                : "Conversation " + conversationId + " is processing another turn; your message was "
                        + "not processed — retry shortly.");
        try {
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            return errorJson("Conversation " + conversationId + " could not process the message right now");
        }
    }

    /**
     * Build an AI-agent-friendly response from a conversation snapshot. Extracts
     * top-level fields: agentResponse (text), quickReplies, actions,
     * conversationState — so AI agents don't need to dig into the raw snapshot.
     */
    private LinkedHashMap<String, Object> buildConversationResponse(SimpleConversationMemorySnapshot snapshot, String conversationId) {

        var result = new LinkedHashMap<String, Object>();

        // Extract from the LAST conversationOutput (the current step's output)
        var outputs = snapshot.getConversationOutputs();
        if (outputs != null && !outputs.isEmpty()) {
            var lastOutput = outputs.get(outputs.size() - 1);

            // Agent response text — extract text strings from output items
            var outputItems = lastOutput.get("output");
            if (outputItems instanceof List<?> items) {
                var texts = new ArrayList<String>();
                for (var item : items) {
                    if (item instanceof Map<?, ?> map && map.containsKey("text")) {
                        texts.add(String.valueOf(map.get("text")));
                    }
                }
                if (!texts.isEmpty()) {
                    result.put("agentResponse", String.join(" ", texts));
                    if (texts.size() > 1) {
                        result.put("agentResponseParts", texts);
                    }
                }
            }

            // QuickReplies — extract value strings for easy AI consumption
            var quickReplies = lastOutput.get("quickReplies");
            if (quickReplies instanceof List<?> qrList && !qrList.isEmpty()) {
                var qrValues = new ArrayList<String>();
                for (var qr : qrList) {
                    if (qr instanceof Map<?, ?> map && map.containsKey("value")) {
                        qrValues.add(String.valueOf(map.get("value")));
                    }
                }
                if (!qrValues.isEmpty()) {
                    result.put("quickReplies", qrValues);
                }
            }

            // Actions
            var actions = lastOutput.get("actions");
            if (actions != null) {
                result.put("actions", actions);
            }
        }

        // Conversation state
        if (snapshot.getConversationState() != null) {
            result.put("conversationState", snapshot.getConversationState().name());
        }
        // A failed turn says why — for TURN_NOT_STORED, that its answer is not in the
        // conversation (the snapshot then carries no agentResponse).
        if (snapshot.getError() != null) {
            result.put("error", snapshot.getError());
        }

        // Full snapshot for detailed access
        result.put("response", snapshot);

        return result;
    }
}
