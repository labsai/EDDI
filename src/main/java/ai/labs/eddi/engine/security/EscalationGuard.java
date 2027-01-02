/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The escalation guard of the email channel (email plan v3 §5.3): a turn that a
 * mail started must never widen who can make EDDI act, nor decide its own
 * approvals.
 * <p>
 * This is the authoritative check, at runtime. It is asked in
 * {@code ToolExecutionService} for every tool call (LLM tools of every source,
 * the HITL resume loop, {@code mcpcalls}), and in the two HTTP paths —
 * {@code ApiCallExecutor} for {@code httpcalls} and {@code OutboundHttp} for
 * every redirect hop — for a request to one of EDDI's own control endpoints.
 * The save-time check in {@code EmailAgentToolsInspector} is best effort on top
 * of it, never instead of it.
 * <p>
 * The same lists are asked on the receiving side, for a request that carries
 * the taint in {@link TurnOrigin#HEADER}: {@code TaintedRequestFilter} for REST
 * and {@code McpErrorResultInterceptor} for EDDI's MCP tools. Starting or
 * continuing a conversation, a schedule or a group discussion is not refused:
 * what a tainted turn starts that way is tainted itself ({@link TurnOrigin}).
 * <p>
 * Whether a turn is tainted is {@link TurnOrigin#currentIsEmail()}; outside a
 * tainted turn nothing here refuses anything.
 * <p>
 * Two rules, two pairs of lists:
 * <ul>
 * <li>{@link #GUARDED_TOOLS} and {@link #GUARDED_PATHS} — channel integrations
 * and senders, approvals, shares, secrets, connections, spending limits:
 * <b>never</b>, whoever approves;</li>
 * <li>{@link #CONFIG_TOOLS} and {@link #CONFIG_PATHS} — agent configuration,
 * deployment and the administration of this deployment: only when a person
 * approved that very call through the HITL tool-approval gate. In the engine
 * that is {@link ApprovedCallScope}, bound around exactly the approved
 * execution; across an HTTP hop to EDDI's own API the sender says so in
 * {@link TurnOrigin#APPROVED_HEADER}, which it sets itself and strips from
 * every other request a tainted turn sends.</li>
 * </ul>
 * <b>Extending it:</b> a new control tool goes into {@link #GUARDED_TOOLS}, a
 * new control endpoint into {@link #GUARDED_PATHS}, a new configuration store
 * into {@link #CONFIG_PATHS}. Names of tools that do not exist yet are listed
 * on purpose, so the tool cannot ship unguarded. Neither list has to be
 * remembered: {@code EscalationGuardEndpointCoverageTest} fails for a
 * state-changing endpoint only an admin or editor may call, and
 * {@code EscalationGuardMcpParityTest} for a tool of that tier, that is neither
 * here nor listed there as reachable with a reason.
 */
public final class EscalationGuard {

    /**
     * Tools a tainted turn may never call: everything that changes a channel
     * integration or its senders, and everything that decides an approval. Matched
     * by name, also behind a namespace prefix such as {@code eddi_} or
     * {@code eddi.} that an MCP proxy may add.
     */
    public static final Set<String> GUARDED_TOOLS = Set.of(
            // channel integrations (McpAdminTools)
            "create_channel_integration", "update_channel_integration", "delete_channel_integration",
            // email sender lists (C1)
            "update_email_senders",
            // held-mail decisions (C3): a mail must never release itself or its kin
            "decide_held_email",
            // held-mail reads (C3): other senders' untrusted text, never for a mail turn
            "list_held_email",
            // later phases of the email control plan, guarded before they exist
            "update_email_roles", "update_email_send_out",
            // HITL decisions (McpHitlTools)
            "resume_conversation", "approve_group_phase", "submit_group_human_input",
            // team handoff decisions (McpTeamHandoffTools): "a human decision"
            "accept_team_handoff", "decline_team_handoff",
            // team budget caps (McpTeamBudgetTools): a cap raised from a mail's turn is a
            // spending decision nobody approved, and it applies at once
            "adjust_team_budget", "transfer_team_budget",
            // the other spending controls (McpSpendControlTools): a stricter value applies
            // at once, and a withdrawn proposal is a decision about it
            "update_tenant_quota", "update_model_prices", "withdraw_spend_control_change",
            // channel integrations, the parts that are not the integration document
            "register_discord_commands", "run_email_self_test");

    /**
     * EDDI's own control endpoints a tainted turn may never write to. Segments are
     * literal, {@code *} is one segment, {@code **} any number, also none: at the
     * end whatever follows, in the middle what one parameter with an encoded slash
     * in it ({@code a%2Fb}) decodes to. Matched anywhere in the request path, so a
     * {@code quarkus.http.root-path} or a proxy prefix does not hide one, and only
     * for methods that can change something.
     */
    public static final List<List<String>> GUARDED_PATHS = List.of(
            List.of("channelstore", "channels", "**"),
            // Discord: re-registers an integration's slash commands with its bot token.
            List.of("channelstore", "discord", "**"),
            List.of("agents", "*", "resume", "**"),
            // The admin reset to READY: it drops a pending approval.
            List.of("agents", "*", "state", "$"),
            List.of("groups", "*", "conversations", "*", "approve", "**"),
            List.of("groups", "*", "conversations", "*", "human-input", "**"),
            // Oversight: sample verdicts, earned autonomy, the analytics rebuild and
            // every spend-control decision — the paths AgentOriginatedRequestFilter
            // keeps from any agent's httpcall.
            List.of("hitl", "samples", "**"),
            List.of("hitl", "autonomy", "**"),
            List.of("hitl", "analytics", "rebuild", "**"),
            List.of("administration", "spend-control-changes", "**"),
            // Team handoff decisions.
            List.of("groupstore", "groups", "*", "workspace", "handoffs", "*", "accept", "**"),
            List.of("groupstore", "groups", "*", "workspace", "handoffs", "*", "decline", "**"),
            // Team budget caps: the PUT of this month's cap.
            List.of("groupstore", "groups", "*", "budget", "**"),
            // ... moving money between teams, the tenants' quotas and their counted usage,
            // the prices every cost is computed with, and the per-tool cost and rate-limit
            // counters.
            List.of("administration", "team-budgets", "**"),
            List.of("administration", "quotas", "**"),
            List.of("administration", "model-prices", "**"),
            List.of("llm", "tools", "**"),
            // Who may use a resource: shares, share requests, visibility, space, owner.
            List.of("descriptorstore", "descriptors", "*", "shares", "**"),
            // Report links: each one opens an agent's health report to whoever holds it.
            List.of("agents", "*", "health", "reports", "**"),
            // Secrets: values, grants to agents, rotation, reset — tenant and space.
            List.of("secretstore", "**"),
            List.of("spacestore", "secrets", "**"),
            // Connections: their definitions and settings, and a user's grant of one.
            List.of("connectionstore", "**"),
            List.of("connections", "*", "authorize", "**"),
            List.of("connections", "*", "grant", "**"),
            // A dedicated mailbox's grant: linking starts a flow that creates one,
            // unlinking deletes it (and stops the channels polling that mailbox).
            List.of("connections", "*", "mailbox-grants", "**"),
            // Workspace settings (who may do what in a workspace).
            List.of("workspaces", "settings", "**"));

    /**
     * Tools that write agent configuration or change what is deployed: a tainted
     * turn may call them only when a person approved that very call through the
     * HITL tool-approval gate ({@code ApprovedCallScope}) — see
     * {@link #refuseTool(String, boolean)}. Kept apart from {@link #GUARDED_TOOLS},
     * which no approval unlocks and which the save-time check in
     * {@code EmailAgentToolsInspector} reads.
     * <p>
     * Without this, a mail could rewrite the prompt, the http calls or the rules an
     * untainted conversation later runs, and so get its text run with every tool
     * this guard refuses the mail's own conversation.
     */
    public static final Set<String> CONFIG_TOOLS = Set.of(
            // agents, their documents and their deployment (McpAdminTools, McpSetupTools)
            "create_agent", "update_agent", "delete_agent", "create_api_agent", "setup_agent", "apply_agent_changes",
            "create_resource", "update_resource", "delete_resource", "deploy_agent", "undeploy_agent",
            // triggers: which agent a channel or intent starts
            "create_agent_trigger", "update_agent_trigger", "delete_agent_trigger",
            // group configurations (McpGroupTools)
            "create_group", "update_group", "delete_group", "create_group_from_template",
            // prompt snippets (McpPromptSnippetTools): part of other agents' prompts
            "create_prompt_snippet", "update_prompt_snippet", "delete_prompt_snippet",
            // running conversations moved to another agent version, an agent's health
            // profile, an alert taken off the list, a user's data erased
            "upgrade_conversations", "update_agent_health_profile", "acknowledge_alert_event", "delete_user_data",
            // any named user's data handed over whole, and memories deleted for good
            "export_user_data", "delete_user_memory", "delete_all_user_memories", "delete_group_conversation",
            // dynamic agents (CreateSubAgentTool, TeardownAgentTool): a created agent is
            // deployed, and a retained one outlives the discussion
            "createsubagent", "retainagent");

    /**
     * Configuration and administration endpoints, under the same rule as
     * {@link #CONFIG_TOOLS}: a tainted turn's write is refused unless a person
     * approved the call. The syntax is that of {@link #GUARDED_PATHS}, plus
     * {@code $}: the path ends there. The v5 store names are listed too, because
     * the sending side sees the path before {@code LegacyPathRewriteFilter}
     * rewrites it.
     * <p>
     * A team's workspace (backlog, handoffs, lessons) is not configuration: what a
     * tainted turn writes there is tainted itself ({@code SharedTaskList}), not
     * refused.
     */
    public static final List<List<String>> CONFIG_PATHS = List.of(
            List.of("agentstore", "**"), List.of("botstore", "**"),
            List.of("workflowstore", "**"), List.of("packagestore", "**"),
            List.of("llmstore", "**"), List.of("langchainstore", "**"),
            List.of("apicallstore", "**"), List.of("httpcallsstore", "**"),
            List.of("rulestore", "**"), List.of("behaviorstore", "**"),
            List.of("dictionarystore", "**"), List.of("regulardictionarystore", "**"),
            List.of("agenttriggerstore", "**"), List.of("bottriggerstore", "**"),
            List.of("mcpcallsstore", "**"),
            List.of("ragstore", "**"),
            List.of("outputstore", "**"),
            List.of("propertysetterstore", "**"),
            List.of("snippetstore", "**"),
            List.of("variablestore", "**"),
            List.of("spacestore", "variables", "**"),
            List.of("parserstore", "**"),
            List.of("extensionstore", "**"),
            List.of("deploymentstore", "**"),
            // group configurations and templates, not the workspace below them
            List.of("groupstore", "groups", "$"),
            List.of("groupstore", "groups", "*", "$"),
            List.of("groupstore", "templates", "**"),
            // deployment and the setup wizard
            List.of("administration", "*", "deploy", "**"),
            List.of("administration", "*", "undeploy", "**"),
            List.of("administration", "agents", "**"),
            List.of("administration", "*", "upgradeconversations", "**"),
            // import and sync write every kind of document at once
            List.of("backup", "import", "**"),
            // a resource's name and description (the shares below it are guarded)
            List.of("descriptorstore", "descriptors", "*", "$"),
            List.of("testsuitestore", "**"),
            // what watches the agents: health profiles, alert rules and their events
            List.of("agents", "*", "health", "profile", "**"),
            List.of("alerts", "rules", "**"),
            List.of("alerts", "events", "**"),
            // a team's evidence verdicts and outcomes: stored without the origin taint,
            // and read by later discussions and by the approval analytics
            List.of("groupstore", "groups", "*", "evidence", "**"),
            List.of("groupstore", "groups", "*", "outcomes", "**"),
            // the administration of this deployment
            List.of("administration", "branding", "**"),
            List.of("administration", "cluster", "**"),
            List.of("administration", "coordinator", "**"),
            List.of("administration", "operator", "**"),
            List.of("administration", "orphans", "**"),
            List.of("administration", "update-check", "**"),
            List.of("auditstore", "checkpoints", "**"),
            // users' data and conversations in bulk, and which conversation a user gets
            List.of("admin", "gdpr", "**"),
            List.of("admin", "gdpr-subject", "**"),
            List.of("conversationstore", "conversations", "$"),
            List.of("userconversationstore", "**"),
            List.of("usermemorystore", "memories", "slack", "**"),
            List.of("conversationstore", "conversations", "end", "$"),
            List.of("conversationstore", "conversations", "end-inactive", "$"),
            // a team library's settings, and moving a document into another team's library,
            // which changes who can read it
            List.of("documentlibrary", "teams", "**"),
            List.of("documentlibrary", "documents", "*", "**", "space", "$"));

    /**
     * {@code DELETE}s under the rule of {@link #CONFIG_PATHS}, for paths whose
     * other methods stay reachable: one user's memories, properties, conversation
     * or group discussion deleted for good. They are open to {@code eddi-user} for
     * their own data, but an administrator's credential reaches everybody's. And a
     * team's backlog task, which its own discussions never delete this way.
     */
    public static final List<List<String>> CONFIG_DELETES = List.of(
            List.of("usermemorystore", "**"),
            List.of("propertiesstore", "**"),
            List.of("conversationstore", "**"),
            List.of("groups", "*", "conversations", "*", "$"),
            List.of("groupstore", "groups", "*", "workspace", "backlog", "*", "$"));

    /**
     * Reads under the rule of {@link #CONFIG_PATHS}: the export of everything
     * stored about one user. Every other read is left alone, because it gives the
     * turn what the credential may see anyway, a piece at a time; this one hands a
     * mail's turn a person's whole record in one answer.
     */
    public static final List<List<String>> CONFIG_READS = List.of(
            List.of("admin", "gdpr", "*", "**", "export", "**"));

    /** Methods that cannot change anything; never refused. */
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    /** Separators an MCP proxy or a tool namespace puts in front of a name. */
    private static final String NAMESPACE_SEPARATORS = "_.:/-";

    /** The refusal a tainted turn gets for a guarded tool or endpoint. */
    public static final String REFUSAL = "Refused: this conversation was started by an email, and a turn that an email started may not "
            + "change channel integrations or their sender lists, credentials, sharing or spending limits, nor decide approvals. An administrator can do this in the Manager.";

    /**
     * The refusal a tainted turn gets for an unapproved configuration write
     * ({@link #CONFIG_TOOLS}, {@link #CONFIG_PATHS}).
     */
    public static final String CONFIG_REFUSAL = "Refused: this conversation was started by an email, and a turn that an email started may "
            + "not change agent configuration, prompts, triggers, deployments or administration settings unless a person approves that call. Gate the tool with a "
            + "tool approval (hitlConfig.toolApprovals), or make the change in the Manager.";

    /**
     * The refusal a tainted turn gets for deleting or stopping a schedule that no
     * mail booked ({@link TurnOrigin#mayStopSchedule}).
     */
    public static final String SCHEDULE_REFUSAL = "Refused: this conversation was started by an email, and a turn that an email started "
            + "may not delete or stop a schedule that no email booked, nor change an approval timeout.";

    /**
     * The refusal a tainted turn gets for an unapproved edit of a schedule that no
     * mail booked ({@link #mayEditSchedule}).
     */
    public static final String SCHEDULE_EDIT_REFUSAL = "Refused: this conversation was started by an email, and a turn that an email started "
            + "may not change a schedule that no email booked unless a person approves that call. Gate the tool with a tool approval "
            + "(hitlConfig.toolApprovals), or make the change in the Manager.";

    private EscalationGuard() {
    }

    /**
     * The refusal for calling {@code toolName} in the turn on this thread, if any.
     * A configuration tool is allowed when the call is the execution of a gated
     * call that a person approved ({@link ApprovedCallScope#isApprovedByPerson()});
     * a timeout's automatic approval does not count.
     */
    public static Optional<String> refuseTool(String toolName) {
        return refuseTool(toolName, ApprovedCallScope.isApprovedByPerson());
    }

    /**
     * As {@link #refuseTool(String)}, with whether a person approved this very call
     * given: {@code approved} unlocks {@link #CONFIG_TOOLS}, never
     * {@link #GUARDED_TOOLS}.
     */
    public static Optional<String> refuseTool(String toolName, boolean approved) {
        if (!TurnOrigin.currentIsEmail()) {
            return Optional.empty();
        }
        if (isGuardedTool(toolName)) {
            return Optional.of(REFUSAL);
        }
        return !approved && isConfigTool(toolName) ? Optional.of(CONFIG_REFUSAL) : Optional.empty();
    }

    /**
     * The refusal for sending this request in the turn on this thread, if any. A
     * configuration write is allowed during the execution of a gated call that a
     * person approved.
     */
    public static Optional<String> refuseRequest(String method, URI uri) {
        return refuseRequest(method, uri, ApprovedCallScope.isApprovedByPerson());
    }

    /**
     * As {@link #refuseRequest(String, URI)}, with whether a person approved this
     * very call given.
     */
    public static Optional<String> refuseRequest(String method, URI uri, boolean approved) {
        if (!TurnOrigin.currentIsEmail()) {
            return Optional.empty();
        }
        if (isGuardedRequest(method, uri)) {
            return Optional.of(REFUSAL);
        }
        return !approved && isConfigRequest(method, uri == null ? null : uri.getRawPath())
                ? Optional.of(CONFIG_REFUSAL)
                : Optional.empty();
    }

    /**
     * The refusal for a request that reached EDDI with this method, path and taint,
     * if any: {@code tainted} is what {@link TurnOrigin#HEADER} said, and
     * {@code approved} what {@link TurnOrigin#APPROVED_HEADER} said — which only
     * counts on a tainted request.
     */
    public static Optional<String> refuseInbound(String method, String rawPath, boolean tainted, boolean approved) {
        if (!tainted) {
            return Optional.empty();
        }
        if (isGuardedRequest(method, rawPath)) {
            return Optional.of(REFUSAL);
        }
        return !approved && isConfigRequest(method, rawPath) ? Optional.of(CONFIG_REFUSAL) : Optional.empty();
    }

    /**
     * Whether a person approved the call being served here: the engine's own
     * approved execution ({@link ApprovedCallScope#approvesHere}), or an inbound
     * request whose sender stated it ({@link TurnOrigin#inboundApproved()}). Inside
     * a turn only the first counts: a conversation that an approved call started
     * inline runs its turn on this thread, and the request's approval was given for
     * that call, not for the turn.
     */
    public static boolean approvedHere() {
        if (ApprovedCallScope.approvesHere()) {
            return true;
        }
        boolean inTurn = TurnOrigin.inTurn() || ApprovedCallScope.inToolCall();
        return !inTurn && TurnOrigin.inboundApproved();
    }

    /**
     * Whether the work on this thread may edit a schedule with this stored
     * metadata: always, unless a mail started it — then a schedule that a mail
     * booked, or any other when a person approved the call. An edit can stop a
     * schedule as well as a delete does, with a cron that fires once a year or a
     * message that asks for nothing.
     */
    public static boolean mayEditSchedule(Map<String, Object> stored) {
        return TurnOrigin.mayStopSchedule(stored) || approvedHere();
    }

    /** Whether {@code toolName} is, or ends in a namespaced, guarded tool name. */
    public static boolean isGuardedTool(String toolName) {
        return matchesToolName(toolName, GUARDED_TOOLS);
    }

    /**
     * Whether {@code toolName} is, or ends in a namespaced, configuration tool name
     * ({@link #CONFIG_TOOLS}).
     */
    public static boolean isConfigTool(String toolName) {
        return matchesToolName(toolName, CONFIG_TOOLS);
    }

    /**
     * Whether a request with this method to this raw path writes configuration
     * ({@link #CONFIG_PATHS}), or is one of the {@link #CONFIG_DELETES} or
     * {@link #CONFIG_READS}.
     */
    public static boolean isConfigRequest(String method, String rawPath) {
        return isWrite(method) && matchesAny(CONFIG_PATHS, rawPath)
                || (method == null || "DELETE".equalsIgnoreCase(method.trim())) && matchesAny(CONFIG_DELETES, rawPath)
                || matchesAny(CONFIG_READS, rawPath);
    }

    private static boolean matchesToolName(String toolName, Set<String> names) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        String name = toolName.trim().toLowerCase(Locale.ROOT);
        if (names.contains(name)) {
            return true;
        }
        for (String guarded : names) {
            if (name.endsWith(guarded) && name.length() > guarded.length()
                    && NAMESPACE_SEPARATORS.indexOf(name.charAt(name.length() - guarded.length() - 1)) >= 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a request with this method can change something: every method but
     * {@code GET}, {@code HEAD}, {@code OPTIONS} and {@code TRACE}, a missing one
     * included.
     */
    public static boolean isWrite(String method) {
        return method == null || !SAFE_METHODS.contains(method.trim().toUpperCase(Locale.ROOT));
    }

    /**
     * Whether a request with this method to this URI writes to a guarded endpoint.
     * A missing method counts as a write.
     */
    public static boolean isGuardedRequest(String method, URI uri) {
        if (uri == null) {
            return false;
        }
        return isGuardedRequest(method, uri.getRawPath());
    }

    /** As {@link #isGuardedRequest(String, URI)}, for a raw request path. */
    public static boolean isGuardedRequest(String method, String rawPath) {
        return isWrite(method) && matchesAny(GUARDED_PATHS, rawPath);
    }

    /**
     * Whether {@code rawPath} matches one of {@code patterns} (see
     * {@link #GUARDED_PATHS}).
     */
    public static boolean matchesPaths(List<List<String>> patterns, String rawPath) {
        return matchesAny(patterns, rawPath);
    }

    private static boolean matchesAny(List<List<String>> patterns, String rawPath) {
        List<String> segments = normalisedSegments(rawPath);
        for (List<String> pattern : patterns) {
            for (int start = 0; start < segments.size(); start++) {
                if (matches(pattern, segments, start)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matches(List<String> pattern, List<String> segments, int start) {
        int position = start;
        for (int i = 0; i < pattern.size(); i++) {
            String part = pattern.get(i);
            if ("**".equals(part)) {
                List<String> rest = pattern.subList(i + 1, pattern.size());
                if (rest.isEmpty()) {
                    return true;
                }
                for (int next = position; next <= segments.size(); next++) {
                    if (matches(rest, segments, next)) {
                        return true;
                    }
                }
                return false;
            }
            if ("$".equals(part)) {
                return position == segments.size();
            }
            if (position >= segments.size()) {
                return false;
            }
            if (!"*".equals(part) && !part.equals(segments.get(position))) {
                return false;
            }
            position++;
        }
        return true;
    }

    /**
     * The path's segments as a server would route them: matrix parameters
     * ({@code ;x=y}) cut off before anything is decoded, so a slash encoded inside
     * one starts no segment; then percent-decoded until stable, backslashes read as
     * slashes, empty or {@code .} segments dropped, {@code ..} applied, lower case.
     */
    static List<String> normalisedSegments(String rawPath) {
        List<String> segments = new ArrayList<>();
        if (rawPath == null || rawPath.isEmpty()) {
            return segments;
        }
        StringBuilder cut = new StringBuilder();
        for (String raw : rawPath.replace('\\', '/').split("/")) {
            int matrix = raw.indexOf(';');
            cut.append('/').append(matrix >= 0 ? raw.substring(0, matrix) : raw);
        }
        String path = cut.toString();
        for (int i = 0; i < 3 && path.indexOf('%') >= 0; i++) {
            String decoded;
            try {
                decoded = URLDecoder.decode(path.replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                break;
            }
            if (decoded.equals(path)) {
                break;
            }
            path = decoded;
        }
        for (String raw : path.replace('\\', '/').split("/")) {
            int matrix = raw.indexOf(';');
            String segment = (matrix >= 0 ? raw.substring(0, matrix) : raw).trim().toLowerCase(Locale.ROOT);
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!segments.isEmpty()) {
                    segments.remove(segments.size() - 1);
                }
                continue;
            }
            segments.add(segment);
        }
        return segments;
    }
}
