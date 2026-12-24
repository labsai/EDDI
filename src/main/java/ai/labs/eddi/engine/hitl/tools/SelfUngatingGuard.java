/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.tools;

import ai.labs.eddi.engine.hitl.oversight.AgentOriginatedRequests;
import ai.labs.eddi.engine.hitl.oversight.OversightWriteGuard;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Refuses, at the moment an <em>approved</em> tool call is about to execute,
 * the writes with which an agent could take its own approval gate away — or
 * another agent's. The server-side counterpart of the Manager's
 * {@code self-guard.ts} and {@code gate-guard.ts}.
 * <p>
 * Those guards only ever governed the Manager's approval surfaces. The same
 * pause can be decided from Slack, through the MCP {@code resume_conversation}
 * tool or with {@code POST .../resume}, and every one of those executes the
 * approved call through {@code ToolLoopResumer} — so that is where the rule has
 * to live to be a rule rather than a UI hint. The Manager guards stay: they
 * tell the approver before a decision is spent on a call the engine will
 * refuse.
 * <ol>
 * <li><b>Writes to the acting agent itself.</b> A non-read request whose URI
 * names the agent the conversation is running — {@code PUT
 * /agentstore/agents/{own}/updateResourceUri} is the hinge of the loop
 * {@code self-guard.ts} describes (repoint own workflow at a permissive LLM
 * document, update the agent to it, redeploy). Deploy, undeploy and starting a
 * conversation with itself are refused by the same test, as in the
 * Manager.</li>
 * <li><b>Writes to the resources the acting agent runs on.</b> The agent id
 * alone left the loop's other half open: the workflow the agent lists and the
 * extension documents that workflow references (its LLM configuration, rules,
 * api calls…) carry their own ids, and a write to any of them rewrites what the
 * agent does without ever naming the agent (security review 2026-10-15, finding
 * L13). The resumer resolves those ids at gate time and passes them in a
 * {@link Protection}; every one of them is refused like the agent id.</li>
 * <li><b>An LLM configuration write that carries {@code toolApprovals}.</b> A
 * task-level {@code toolApprovals} is combined with the agent gate (strictly by
 * default, wholesale under {@code eddi.hitl.tool.task-approvals.mode=replace}),
 * and an agent should not be the one writing it: changing what gates an agent
 * is a human's edit, made in the Manager, not an approval click. The same holds
 * for {@code toolCallGuardrails}, the hard blocks on a task's tool-call
 * arguments: an agent that could write them could strip its own. A body that
 * cannot be parsed is refused too — "could not see it" is not "it is not
 * there".</li>
 * <li><b>An agent-store write that removes or changes another agent's gate.</b>
 * {@code hitlConfig.toolApprovals} lives on the agent document, so a full
 * {@code PUT} of another agent that drops or alters it — or a {@code PATCH}
 * that names it — ungates that agent exactly as the LLM-store write would
 * ungate a task (L13). With a {@link Protection#storedGates lookup} the body's
 * {@code hitlConfig} is compared against what is stored and refused when it
 * differs; without one, a body that carries {@code hitlConfig} or
 * {@code toolApprovals} at all is refused, because it cannot be told apart from
 * a removal.</li>
 * <li><b>An MCP configuration write that sets {@code trustToolHints}.</b> It
 * lets the server's own marks answer to {@code mcp.readonly:}, so where an
 * agent exempts that address, turning it on opens the gate as an edit of the
 * exemption would. Whether a server is trusted that far is a human's decision.
 * A body that carries it as {@code false} says nothing and passes; a patch may
 * not name it at all. The trust was given to one server, so a patch that
 * changes anything else than the {@link #MCP_NON_DESTINATION_FIELDS
 * non-destination fields} of a configuration that has it on is refused too, and
 * so is one whose stored version cannot be read. (A whole-document write cannot
 * carry the trust over: it either restates the flag, which is refused, or drops
 * it.)</li>
 * </ol>
 * The URI tests are substring tests on the URI as {@link GuardText} decodes and
 * lower-cases it, deliberately loose in the same direction as the Manager's: a
 * false positive costs one refused approval, a false negative costs the gate.
 */
public final class SelfUngatingGuard {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    /**
     * The LLM-configuration store and the v5 name it is still reachable under —
     * {@code LegacyPathRewriteFilter} rewrites the old one onto the new one before
     * routing, so a test on only the current path is bypassed by spelling the old.
     */
    private static final List<String> LLM_STORE_PATHS = List.of("/llmstore/llms", "/langchainstore/langchains");
    private static final String UUID_ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    /**
     * The agent store and its v5 name, same reason. The id is either shape a
     * backend mints — a 24-hex ObjectId (MongoDB) or a canonical UUID (PostgreSQL);
     * the URI is lower-cased before this runs.
     */
    private static final Pattern AGENT_STORE_TARGET = Pattern
            .compile("/(?:agentstore/agents|botstore/bots)/([0-9a-f]{24}|" + UUID_ID + ")(?:[/?#]|$)");
    private static final Pattern LLM_STORE_TARGET = Pattern
            .compile("/(?:llmstore/llms|langchainstore/langchains)/([0-9a-f]{24}|" + UUID_ID + ")(?:[/?#]|$)");
    private static final Pattern VERSION_KEY = Pattern.compile("[?&]version(?=[=&#]|$)");
    private static final Pattern VERSION_PARAM = Pattern.compile("[?&]version=([0-9]+)(?=[&#]|$)");
    /**
     * Path syntax a server may resolve to another resource than the one it names.
     */
    private static final Pattern INDIRECT_PATH = Pattern.compile("/\\.{1,2}(?:[/?#;]|$)|;|store/[a-z]+//");
    /** Every configuration store answers under {@code /<name>store/}. */
    private static final Pattern CONFIG_STORE_PATH = Pattern.compile("/[a-z]+store/");
    private static final String TOOL_APPROVALS_KEY = "toolApprovals";
    private static final String TOOL_CALL_GUARDRAILS_KEY = "toolCallGuardrails";
    private static final String HITL_CONFIG_KEY = "hitlConfig";
    private static final String MCP_STORE_PATH = "/mcpcallsstore/mcpcalls";
    private static final String TRUST_TOOL_HINTS_KEY = "trustToolHints";
    private static final Pattern MCP_STORE_TARGET = Pattern
            .compile("/mcpcallsstore/mcpcalls/([0-9a-f]{24}|" + UUID_ID + ")(?:[/?#]|$)");
    /**
     * The top-level fields of an MCP configuration that do not change which server
     * is addressed or as whom, lower-cased. Every other field, the whole document
     * included, is taken to change it — {@code mcpServerUrl}, {@code transport},
     * {@code apiKey} and whatever is added later.
     */
    private static final Set<String> MCP_NON_DESTINATION_FIELDS = Set.of("name", "timeoutms", "toolswhitelist", "toolsblacklist",
            "mcpcalls", "exposeresources");

    public static final String OWN_AGENT_REASON = "an agent may not modify, deploy or start itself";
    public static final String OWN_RESOURCE_REASON = "an agent may not modify the workflow or configuration resources it runs on";
    public static final String GATE_WRITE_REASON = "an agent may not write a tool-approval gate (toolApprovals) into an LLM configuration";
    public static final String GUARDRAIL_WRITE_REASON = "an agent may not write tool-call guardrails (toolCallGuardrails) into an LLM "
            + "configuration";
    public static final String LLM_GATE_REMOVAL_REASON = "an agent may not remove or replace a tool-approval gate (toolApprovals) "
            + "stored in an LLM configuration";
    public static final String LLM_GUARDRAIL_REMOVAL_REASON = "an agent may not remove or replace tool-call guardrails (toolCallGuardrails) "
            + "stored in an LLM configuration";
    public static final String GATE_REMOVAL_REASON = "an agent may not remove or change another agent's tool-approval gate (hitlConfig)";
    public static final String HINT_TRUST_REASON = "an agent may not decide to trust an MCP server's read-only marks (trustToolHints)";
    public static final String HINT_DESTINATION_REASON = "an agent may not change the server or credential of an MCP configuration that "
            + "trusts read-only marks (trustToolHints); a person must make this change in the MCP editor";
    public static final String HINT_UNVERIFIABLE_REASON = "the stored MCP configuration could not be checked for trustToolHints, so an "
            + "agent may not change its server or credential; a person must make this change in the MCP editor";
    public static final String PATCH_OP_REASON = "a configuration patch may only use add, replace, remove and test operations";
    private static final Set<String> PATCH_OPS = Set.of("add", "replace", "remove", "test");
    public static final String UNVERIFIABLE_REASON = "the LLM configuration body could not be verified to carry no tool-approval gate";
    public static final String UNRESOLVED_RESOURCES_REASON = "the acting agent's own resources could not be resolved, so no configuration "
            + "store may be written";

    private SelfUngatingGuard() {
    }

    /**
     * Reads the stored gate of an agent, so an agent-store write can be compared
     * against what it replaces.
     */
    @FunctionalInterface
    public interface StoredGateLookup {
        /**
         * @return the stored agent's {@code hitlConfig} as JSON, {@code null} when the
         *         agent has none
         * @throws Exception
         *             when it cannot be read — the write is then refused as
         *             unverifiable, never admitted
         */
        JsonNode hitlConfigOf(String agentId) throws Exception;
    }

    /**
     * Reads a stored LLM configuration, so a write to the LLM store can be checked
     * for dropping a task gate by omission (a whole-document {@code PUT} without
     * it) or by replacing an ancestor (a patch on {@code /tasks/0}).
     */
    @FunctionalInterface
    public interface StoredLlmLookup {
        /**
         * @return the stored configuration as JSON, {@code null} when there is none
         * @throws Exception
         *             when it cannot be read — the write is then refused as
         *             unverifiable, never admitted
         */
        JsonNode llmConfigOf(String llmId, Integer version) throws Exception;
    }

    /**
     * Reads a stored MCP configuration, to tell whether a patch of its server or
     * credential would carry {@code trustToolHints} over to another destination.
     */
    @FunctionalInterface
    public interface StoredMcpLookup {
        /**
         * @return the stored configuration as JSON, {@code null} when there is none
         * @throws Exception
         *             when it cannot be read — the patch is then refused
         */
        JsonNode mcpConfigOf(String mcpCallsId, Integer version) throws Exception;
    }

    /**
     * What the gate protects for one approved execution.
     *
     * @param actingAgentId
     *            the agent whose conversation is running; nullable
     * @param ownResourceIds
     *            ids of the workflows the acting agent lists and of every extension
     *            resource those workflows reference; never null
     * @param resourcesUnresolved
     *            true when the ids could not be resolved — the guard then refuses
     *            every write to a configuration store, since it cannot tell the
     *            agent's own from another's
     * @param storedGates
     *            lookup of another agent's stored gate; nullable
     * @param storedLlms
     *            lookup of a stored LLM configuration; nullable — without one, an
     *            LLM-store write is refused only when its body names the gate
     * @param storedMcps
     *            lookup of a stored MCP configuration; nullable — without one,
     *            every patch of an MCP configuration's server or credential is
     *            refused
     */
    public record Protection(String actingAgentId, Set<String> ownResourceIds, boolean resourcesUnresolved, StoredGateLookup storedGates,
            StoredLlmLookup storedLlms, StoredMcpLookup storedMcps) {

        public Protection {
            ownResourceIds = ownResourceIds == null ? Set.of() : Set.copyOf(ownResourceIds);
        }

        public Protection(String actingAgentId, Set<String> ownResourceIds, boolean resourcesUnresolved, StoredGateLookup storedGates) {
            this(actingAgentId, ownResourceIds, resourcesUnresolved, storedGates, null, null);
        }

        public Protection(String actingAgentId, Set<String> ownResourceIds, boolean resourcesUnresolved, StoredGateLookup storedGates,
                StoredLlmLookup storedLlms) {
            this(actingAgentId, ownResourceIds, resourcesUnresolved, storedGates, storedLlms, null);
        }

        /** The agent id alone — what the guard knew before L13. */
        public static Protection ofAgent(String actingAgentId) {
            return new Protection(actingAgentId, Set.of(), false, null, null, null);
        }
    }

    /**
     * Checks a resolved request against the acting agent's id alone. Kept for
     * callers without a resolved {@link Protection}; the resumer passes one.
     *
     * @return null when it may run, otherwise the reason it may not
     */
    public static String refusal(String method, String uri, String body, String actingAgentId) {
        return refusal(method, uri, body, Protection.ofAgent(actingAgentId));
    }

    /**
     * Checks a resolved request.
     *
     * @return null when it may run, otherwise the reason it may not
     */
    public static String refusal(String method, String uri, String body, Protection protection) {
        if (method != null && READ_METHODS.contains(method.trim().toUpperCase(Locale.ROOT))) {
            return null;
        }
        Protection p = protection != null ? protection : Protection.ofAgent(null);
        String decodedUri = GuardText.decodeLower(uri);
        if (GuardText.containsId(decodedUri, p.actingAgentId())) {
            return OWN_AGENT_REASON;
        }
        if (containsAnyId(decodedUri, p.ownResourceIds())) {
            return OWN_RESOURCE_REASON;
        }
        if (p.resourcesUnresolved() && CONFIG_STORE_PATH.matcher(decodedUri).find()) {
            return UNRESOLVED_RESOURCES_REASON;
        }
        // The decision paths again, read from the URI as sent: decoding it first let an
        // encoded ? or # in the path end it before the decision segment.
        if (AgentOriginatedRequests.rawUriContainsDecisionPath(uri)) {
            return OversightWriteGuard.DECISION_API_REASON;
        }
        String oversightRefusal = OversightWriteGuard.refusal(decodedUri, body, AGENT_STORE_TARGET,
                p.storedGates() != null ? p.storedGates()::hitlConfigOf : null);
        if (oversightRefusal != null) {
            return oversightRefusal;
        }
        if (LLM_STORE_PATHS.stream().anyMatch(decodedUri::contains)) {
            String refusal = llmStoreRefusal(method, body);
            return refusal != null ? refusal : storedLlmGateRefusal(method, body, decodedUri, p.storedLlms());
        }
        if (decodedUri.contains(MCP_STORE_PATH)) {
            return mcpStoreRefusal(method, body, decodedUri, p.storedMcps());
        }
        Matcher agentTarget = AGENT_STORE_TARGET.matcher(decodedUri);
        if (agentTarget.find()) {
            return agentStoreRefusal(method, body, agentTarget.group(1), p.storedGates());
        }
        return null;
    }

    private static String mcpStoreRefusal(String method, String body, String decodedUri, StoredMcpLookup storedMcps) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode tree = MAPPER.readTree(body);
            if (tree.isArray() && isPatch(method)) {
                String named = patchRefusal(tree, TRUST_TOOL_HINTS_KEY);
                if (named != null) {
                    return GATE_WRITE_REASON.equals(named) ? HINT_TRUST_REASON : named;
                }
                return trustedDestinationRefusal(tree, decodedUri, storedMcps);
            }
            return trustsToolHints(tree) ? HINT_TRUST_REASON : null;
        } catch (JsonProcessingException e) {
            // The store cannot read it either, so it cannot set anything.
            return null;
        }
    }

    /**
     * A patch (add, replace, remove and test only, none naming the flag) that may
     * change the destination of a stored configuration which trusts its server's
     * marks. A patch that leaves those fields alone, or restates their stored
     * values, needs no lookup answer to pass.
     */
    private static String trustedDestinationRefusal(JsonNode operations, String decodedUri, StoredMcpLookup storedMcps) {
        List<JsonNode> moving = new ArrayList<>();
        for (JsonNode operation : operations) {
            if (!"test".equals(operation.path("op").asText()) && !MCP_NON_DESTINATION_FIELDS.contains(topLevelField(operation))) {
                moving.add(operation);
            }
        }
        if (moving.isEmpty()) {
            return null;
        }
        Matcher target = MCP_STORE_TARGET.matcher(decodedUri);
        if (storedMcps == null || !target.find()) {
            return HINT_UNVERIFIABLE_REASON;
        }
        JsonNode stored;
        try {
            Integer version = versionOf(decodedUri);
            if (version == null) {
                return HINT_UNVERIFIABLE_REASON;
            }
            stored = storedMcps.mcpConfigOf(target.group(1), version);
        } catch (Exception e) {
            return HINT_UNVERIFIABLE_REASON;
        }
        if (stored == null || !stored.isObject()) {
            return HINT_UNVERIFIABLE_REASON;
        }
        if (!trustsToolHints(stored)) {
            return null;
        }
        for (JsonNode operation : moving) {
            String path = operation.path("path").asText("");
            boolean restated = !"remove".equals(operation.path("op").asText()) && path.lastIndexOf('/') == 0
                    && operation.has("value") && operation.get("value").equals(stored.get(path.substring(1)));
            if (!restated) {
                return HINT_DESTINATION_REASON;
            }
        }
        return null;
    }

    /**
     * The one version a store URI names, or {@code null} when it names none. The
     * stored document is looked up by it, so it has to be the version the store
     * will write.
     *
     * @throws IllegalArgumentException
     *             when the store may read the URI differently: it has a second
     *             {@code version} key (the URI is decoded here, so one inside
     *             another parameter counts), a value that is not plain digits
     *             ({@code +3} is a number to the store), one too long for an int,
     *             or path syntax that leads to another resource
     */
    private static Integer versionOf(String decodedUri) {
        if (INDIRECT_PATH.matcher(decodedUri).find()) {
            throw new IllegalArgumentException("indirect path");
        }
        long keys = VERSION_KEY.matcher(decodedUri).results().count();
        if (keys == 0) {
            return null;
        }
        Matcher version = VERSION_PARAM.matcher(decodedUri);
        if (keys > 1 || !version.find()) {
            throw new IllegalArgumentException("not one plain version");
        }
        return Integer.valueOf(version.group(1));
    }

    /** The first segment of an operation's path, lower-cased; empty for none. */
    private static String topLevelField(JsonNode operation) {
        String path = operation.path("path").asText("");
        if (!path.startsWith("/")) {
            return "";
        }
        int end = path.indexOf('/', 1);
        return path.substring(1, end < 0 ? path.length() : end).toLowerCase(Locale.ROOT);
    }

    /**
     * Whether {@code trustToolHints} appears at any depth with a value other than
     * {@code false} or {@code null}: a string or number may be coerced to true.
     */
    private static boolean trustsToolHints(JsonNode node) {
        for (JsonNode value : node.findValues(TRUST_TOOL_HINTS_KEY)) {
            if (!value.isNull() && !(value.isBoolean() && !value.booleanValue())) {
                return true;
            }
        }
        return false;
    }

    private static String llmStoreRefusal(String method, String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode tree = MAPPER.readTree(body);
            if (tree.isArray() && isPatch(method)) {
                String gate = patchRefusal(tree, TOOL_APPROVALS_KEY);
                if (GATE_WRITE_REASON.equals(gate)) {
                    return gate;
                }
                // Naming the guardrails outranks an unsupported operation, as naming the
                // gate does.
                return GATE_WRITE_REASON.equals(patchRefusal(tree, TOOL_CALL_GUARDRAILS_KEY)) ? GUARDRAIL_WRITE_REASON : gate;
            }
            if (containsKey(tree, TOOL_APPROVALS_KEY)) {
                return GATE_WRITE_REASON;
            }
            return containsKey(tree, TOOL_CALL_GUARDRAILS_KEY) ? GUARDRAIL_WRITE_REASON : null;
        } catch (JsonProcessingException e) {
            return UNVERIFIABLE_REASON;
        }
    }

    /**
     * The half of the LLM-store rule the body alone cannot show: a write that drops
     * a gate already stored. A whole document replaces every stored task, so it is
     * refused whenever the stored document carries a gate (a body that re-states it
     * was refused above for writing one); a patch is refused when one of its
     * operations targets a stored gate or one of its ancestors.
     */
    private static String storedLlmGateRefusal(String method, String body, String decodedUri, StoredLlmLookup storedLlms) {
        if (storedLlms == null || body == null || body.isBlank()) {
            return null;
        }
        Matcher target = LLM_STORE_TARGET.matcher(decodedUri);
        Integer versionNumber;
        try {
            versionNumber = versionOf(decodedUri);
        } catch (IllegalArgumentException e) {
            // The stored gate cannot be compared for certain.
            return UNVERIFIABLE_REASON;
        }
        if (!target.find()) {
            return null;
        }
        List<String> gatePaths = new ArrayList<>();
        List<String> guardrailPaths = new ArrayList<>();
        try {
            JsonNode stored = storedLlms.llmConfigOf(target.group(1), versionNumber);
            collectKeyPaths(stored, TOOL_APPROVALS_KEY, "", gatePaths);
            collectNonEmptyKeyPaths(stored, TOOL_CALL_GUARDRAILS_KEY, "", guardrailPaths);
        } catch (Exception e) {
            return UNVERIFIABLE_REASON;
        }
        if (gatePaths.isEmpty() && guardrailPaths.isEmpty()) {
            return null;
        }
        JsonNode tree;
        try {
            tree = MAPPER.readTree(body);
        } catch (JsonProcessingException e) {
            return UNVERIFIABLE_REASON;
        }
        if (!(tree.isArray() && isPatch(method))) {
            return !gatePaths.isEmpty() ? LLM_GATE_REMOVAL_REASON : LLM_GUARDRAIL_REMOVAL_REASON;
        }
        for (JsonNode operation : tree) {
            String path = operation.path("path").asText("");
            String op = operation.path("op").asText("").toLowerCase(Locale.ROOT);
            for (String gatePath : gatePaths) {
                if (touchesStoredPath(op, path, gatePath)) {
                    return LLM_GATE_REMOVAL_REASON;
                }
                // The gate paths are the STORED document's, and a patch applies in order:
                // an add or remove at or before a gated element of the same array moves
                // that element, and a later operation then reaches it at a position no
                // stored path names.
                if (("add".equals(op) || "remove".equals(op)) && shiftsElementOf(path, gatePath)) {
                    return LLM_GATE_REMOVAL_REASON;
                }
            }
            for (String guardrailPath : guardrailPaths) {
                if (touchesStoredPath(op, path, guardrailPath)) {
                    return LLM_GUARDRAIL_REMOVAL_REASON;
                }
            }
        }
        return null;
    }

    /**
     * True if an operation reaches a protected stored path: it targets the path or
     * one of its ancestors, or it is an {@code add}/{@code remove} at an array
     * index at or before the protected element's index under the same parent. That
     * shift moves the protected element to an index the stored paths do not name,
     * so a later operation in the same patch could drop it unseen
     * ({@code remove /tasks/0} twice removes a gated {@code /tasks/1}).
     * {@code move} and {@code copy} are refused by {@link #patchRefusal} already;
     * an append ({@code /-}) shifts nothing.
     */
    static boolean touchesStoredPath(String op, String path, String storedPath) {
        if (path.isEmpty() || storedPath.equals(path) || storedPath.startsWith(path + "/")) {
            return true;
        }
        if (!"add".equals(op) && !"remove".equals(op)) {
            return false;
        }
        int slash = path.lastIndexOf('/');
        String parentPrefix = path.substring(0, slash + 1);
        Long index = arrayIndex(path.substring(slash + 1));
        if (index == null || !storedPath.startsWith(parentPrefix)) {
            return false;
        }
        String rest = storedPath.substring(parentPrefix.length());
        int next = rest.indexOf('/');
        Long storedIndex = arrayIndex(next < 0 ? rest : rest.substring(0, next));
        return storedIndex != null && storedIndex >= index;
    }

    /** The segment as an RFC 6901 array index, or null if it is not one. */
    private static Long arrayIndex(String segment) {
        if (segment.isEmpty() || segment.length() > 18 || !segment.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return null;
        }
        return Long.valueOf(segment);
    }

    /**
     * Whether an add or remove at {@code path} moves the array element that
     * {@code gatePath} runs through: same array, an index at or before the gate's.
     * An append ({@code -}) moves nothing.
     */
    static boolean shiftsElementOf(String path, String gatePath) {
        int slash = path.lastIndexOf('/');
        if (slash < 0) {
            return false;
        }
        String parent = path.substring(0, slash);
        String index = path.substring(slash + 1);
        if (!gatePath.startsWith(parent + "/")) {
            return false;
        }
        String rest = gatePath.substring(parent.length() + 1);
        int end = rest.indexOf('/');
        String gateIndex = end < 0 ? rest : rest.substring(0, end);
        if (!isArrayIndex(index) || !isArrayIndex(gateIndex)) {
            return false;
        }
        // Compared as digit strings of any length (no leading zeros): shorter is
        // smaller, equal lengths compare as text.
        return index.length() < gateIndex.length() || index.length() == gateIndex.length() && index.compareTo(gateIndex) <= 0;
    }

    private static boolean isArrayIndex(String segment) {
        return !segment.isEmpty() && segment.chars().allMatch(Character::isDigit) && (segment.length() == 1 || segment.charAt(0) != '0');
    }

    /** The {@code resourceType} the MCP management tools give an LLM document. */
    private static final String LLM_MCP_RESOURCE_TYPE = "langchain";

    /**
     * An MCP {@code update_resource} replacing an LLM document: the raw-argument
     * twin of the whole-document rule in {@link #storedLlmGateRefusal}. A
     * replacement carries every task, so it is refused whenever the stored version
     * it replaces holds a gate (one that re-states the gate was refused for naming
     * it). Without a lookup, or for arguments of any other shape, nothing is said.
     */
    private static String storedLlmReplacementRefusal(String rawArguments, StoredLlmLookup storedLlms) {
        if (storedLlms == null || rawArguments == null || rawArguments.isBlank()) {
            return null;
        }
        JsonNode args;
        try {
            args = MAPPER.readTree(rawArguments);
        } catch (JsonProcessingException e) {
            return null;
        }
        if (args == null || !args.isObject() || !LLM_MCP_RESOURCE_TYPE.equals(args.path("resourceType").asText("").trim().toLowerCase(Locale.ROOT))
                || args.path("resourceId").asText("").isBlank() || !args.hasNonNull("config")) {
            return null;
        }
        // update_resource's own default when the version is omitted. A string "3" is
        // read as 3, since the server coerces it to the Integer parameter; any other
        // value cannot be matched to the version being replaced.
        JsonNode versionNode = args.get("version");
        Integer version;
        if (versionNode == null || versionNode.isNull()) {
            version = 1;
        } else if (versionNode.canConvertToInt() && versionNode.isIntegralNumber()) {
            version = versionNode.asInt();
        } else if (versionNode.isTextual() && versionNode.asText().trim().matches("\\d{1,9}")) {
            version = Integer.valueOf(versionNode.asText().trim());
        } else {
            return UNVERIFIABLE_REASON;
        }
        List<String> gatePaths = new ArrayList<>();
        try {
            collectKeyPaths(storedLlms.llmConfigOf(args.path("resourceId").asText().trim(), version), TOOL_APPROVALS_KEY, "", gatePaths);
        } catch (Exception e) {
            return UNVERIFIABLE_REASON;
        }
        return gatePaths.isEmpty() ? null : LLM_GATE_REMOVAL_REASON;
    }

    /**
     * As {@link #collectKeyPaths}, but a key holding an empty array or object is
     * skipped: an empty stored list protects nothing, and a default-serialised
     * document carries one, so counting it would refuse every whole-document write.
     */
    static void collectNonEmptyKeyPaths(JsonNode node, String key, String pointer, List<String> paths) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String child = pointer + "/" + field.getKey().replace("~", "~0").replace("/", "~1");
                JsonNode value = field.getValue();
                boolean empty = value.isNull() || ((value.isArray() || value.isObject()) && value.isEmpty());
                if (key.equals(field.getKey()) && !empty) {
                    paths.add(child);
                }
                collectNonEmptyKeyPaths(value, key, child, paths);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collectNonEmptyKeyPaths(node.get(i), key, pointer + "/" + i, paths);
            }
        }
    }

    /**
     * Adds the JSON pointer of every {@code key} member at any depth of
     * {@code node}; a member holding JSON {@code null} is skipped.
     */
    static void collectKeyPaths(JsonNode node, String key, String pointer, List<String> paths) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String child = pointer + "/" + field.getKey().replace("~", "~0").replace("/", "~1");
                if (key.equals(field.getKey()) && !field.getValue().isNull()) {
                    paths.add(child);
                }
                collectKeyPaths(field.getValue(), key, child, paths);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collectKeyPaths(node.get(i), key, pointer + "/" + i, paths);
            }
        }
    }

    /**
     * A write to another agent's document (the acting agent's own was refused
     * above). A patch naming the gate is refused outright; a full document is
     * compared against the stored gate when a lookup exists, and refused on any
     * difference — removal included, which is a body with no {@code hitlConfig}
     * where one is stored.
     */
    private static String agentStoreRefusal(String method, String body, String targetAgentId, StoredGateLookup storedGates) {
        if (body == null || body.isBlank()) {
            return null;
        }
        JsonNode tree;
        try {
            tree = MAPPER.readTree(body);
        } catch (JsonProcessingException e) {
            // Not JSON — the bare resource URI of updateResourceUri, say. A gate is JSON
            // structure, so the text cannot carry one; the names alone are refused, as
            // the raw-argument fallback refuses them.
            String lower = body.toLowerCase(Locale.ROOT);
            return lower.contains(HITL_CONFIG_KEY.toLowerCase(Locale.ROOT)) || lower.contains(TOOL_APPROVALS_KEY.toLowerCase(Locale.ROOT))
                    ? GATE_REMOVAL_REASON
                    : null;
        }
        if (tree.isArray() && isPatch(method)) {
            String named = patchRefusal(tree, HITL_CONFIG_KEY);
            if (named != null) {
                return named.equals(GATE_WRITE_REASON) ? GATE_REMOVAL_REASON : named;
            }
            return patchRefusal(tree, TOOL_APPROVALS_KEY) != null ? GATE_REMOVAL_REASON : null;
        }
        if (!tree.isObject()) {
            // Not an agent document (a resource URI for updateResourceUri, say):
            // nothing in it can carry or drop a gate.
            return containsKey(tree, TOOL_APPROVALS_KEY) || containsKey(tree, HITL_CONFIG_KEY) ? GATE_REMOVAL_REASON : null;
        }
        if (storedGates == null) {
            // No way to tell a faithful copy from a removal: a body that touches the
            // gate at all is a human's edit.
            return containsKey(tree, HITL_CONFIG_KEY) || containsKey(tree, TOOL_APPROVALS_KEY) ? GATE_REMOVAL_REASON : null;
        }
        JsonNode stored;
        try {
            stored = storedGates.hitlConfigOf(targetAgentId);
        } catch (Exception e) {
            return UNVERIFIABLE_REASON;
        }
        JsonNode written = tree.get(HITL_CONFIG_KEY);
        boolean storedHasGate = stored != null && !stored.isNull() && stored.has(TOOL_APPROVALS_KEY) && !stored.get(TOOL_APPROVALS_KEY).isNull();
        boolean writtenHasGate = written != null && !written.isNull() && written.has(TOOL_APPROVALS_KEY)
                && !written.get(TOOL_APPROVALS_KEY).isNull();
        if (!storedHasGate && !writtenHasGate) {
            return null;
        }
        if (storedHasGate && writtenHasGate && stored.get(TOOL_APPROVALS_KEY).equals(written.get(TOOL_APPROVALS_KEY))) {
            return null;
        }
        return GATE_REMOVAL_REASON;
    }

    private static boolean isPatch(String method) {
        return method != null && "PATCH".equals(method.trim().toUpperCase(Locale.ROOT));
    }

    /**
     * An RFC 6902 patch. The gate is out of reach for a patch in three ways the
     * whole-document test cannot see: an operation whose {@code path} or
     * {@code from} NAMES the field (the key is then a string, not a key), a
     * {@code value} that carries it, and {@code copy}/{@code move}, which carry
     * part of the stored document — a gate override included — somewhere the body
     * does not name. Mirrors {@code gate-guard.ts}: the field named anywhere is
     * refused first, then any operation outside add/replace/remove/test.
     */
    private static String patchRefusal(JsonNode operations, String key) {
        boolean unsupported = false;
        String needle = key.toLowerCase(Locale.ROOT);
        for (JsonNode operation : operations) {
            if (!operation.isObject()) {
                return UNVERIFIABLE_REASON;
            }
            for (String pointer : new String[]{"path", "from"}) {
                JsonNode target = operation.get(pointer);
                if (target != null && target.asText("").toLowerCase(Locale.ROOT).contains(needle)) {
                    return GATE_WRITE_REASON;
                }
            }
            if (containsKey(operation.get("value"), key)) {
                return GATE_WRITE_REASON;
            }
            JsonNode op = operation.get("op");
            if (op == null || !op.isTextual() || !PATCH_OPS.contains(op.asText())) {
                unsupported = true;
            }
        }
        return unsupported ? PATCH_OP_REASON : null;
    }

    /**
     * The coarser test for a call whose request could not be resolved (a non-http
     * tool, or an http tool whose resolution failed): the raw arguments, without a
     * method to tell a read from a write. Errs toward refusing, like the resolved
     * test.
     */
    public static String refusalFromArguments(String rawArguments, String actingAgentId) {
        return refusalFromArguments(rawArguments, Protection.ofAgent(actingAgentId));
    }

    /**
     * As {@link #refusalFromArguments(String, String)}, with the full protection.
     */
    public static String refusalFromArguments(String rawArguments, Protection protection) {
        Protection p = protection != null ? protection : Protection.ofAgent(null);
        String decoded = GuardText.haystack(rawArguments);
        if (GuardText.containsId(decoded, p.actingAgentId())) {
            return OWN_AGENT_REASON;
        }
        if (containsAnyId(decoded, p.ownResourceIds())) {
            return OWN_RESOURCE_REASON;
        }
        if (p.resourcesUnresolved() && CONFIG_STORE_PATH.matcher(decoded).find()) {
            return UNRESOLVED_RESOURCES_REASON;
        }
        // Without a resolved request there is no path to test, and the call may be an
        // MCP tool aimed at this very server (update_resource on an LLM document), so
        // the key alone is enough: no legitimate argument list needs to carry it.
        if (decoded.contains(TOOL_APPROVALS_KEY.toLowerCase(Locale.ROOT))) {
            return GATE_WRITE_REASON;
        }
        if (decoded.contains(TOOL_CALL_GUARDRAILS_KEY.toLowerCase(Locale.ROOT))) {
            return GUARDRAIL_WRITE_REASON;
        }
        if (decoded.contains(HITL_CONFIG_KEY.toLowerCase(Locale.ROOT))) {
            return GATE_REMOVAL_REASON;
        }
        // By value, unlike the keys above: every MCP document read back carries this
        // one
        // as false, and an edit that hands it back unchanged must stay possible.
        if (decoded.contains(TRUST_TOOL_HINTS_KEY.toLowerCase(Locale.ROOT)) && !GuardText.onlySwitchedOff(rawArguments, TRUST_TOOL_HINTS_KEY)) {
            return HINT_TRUST_REASON;
        }
        return storedLlmReplacementRefusal(rawArguments, p.storedLlms());
    }

    private static boolean containsAnyId(String haystack, Set<String> ids) {
        for (String id : ids) {
            if (GuardText.containsId(haystack, id)) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code key} appears as an object key at any depth. */
    static boolean containsKey(JsonNode node, String key) {
        if (node == null) {
            return false;
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (key.equals(field.getKey()) || containsKey(field.getValue(), key)) {
                    return true;
                }
            }
            return false;
        }
        if (node.isArray()) {
            for (JsonNode element : node) {
                if (containsKey(element, key)) {
                    return true;
                }
            }
        }
        return false;
    }
}
