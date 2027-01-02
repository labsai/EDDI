/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.agenttests.ToolMockRegistry;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.modules.apicalls.impl.ApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.StoredReferenceRefusedException;
import ai.labs.eddi.modules.apicalls.impl.ToolArgumentBodyEscaper;
import ai.labs.eddi.modules.llm.capability.ResponseSchemaConverter;
import ai.labs.eddi.modules.llm.guardrails.ToolArgumentSchemaValidator;
import ai.labs.eddi.modules.llm.tools.UnreachableTargetException;
import ai.labs.eddi.modules.llm.tools.spi.ToolArgumentValidator;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolGroup;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.io.JsonStringEncoder;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.ToolExecutor;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.core.JsonParseException;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Discovers httpcall configurations from the agent's workflow and builds a
 * {@link ToolSpecification}/{@link ToolExecutor} pair for each {@link ApiCall}
 * (R2 step 2). Extracted from {@code AgentOrchestrator} as a pure move — no
 * behavior change; {@code AgentOrchestrator.discoverHttpCallTools} is kept as a
 * declared delegator (adapting {@link ToolContribution} back to the legacy
 * {@code HttpCallToolsResult} shape) for the tests that call it by that name;
 * {@code buildToolSetup} itself assembles this provider through
 * {@code ToolSourceRegistry} like every other {@link ToolSourceProvider}.
 * Skipped when the task sets {@code enableHttpCallTools} to {@code false} (null
 * counts as enabled).
 * <p>
 * Lives in {@code ai.labs.eddi.modules.llm.impl} — the same package as
 * {@code AgentOrchestrator} — rather than a new subpackage, deliberately unlike
 * Wave R's {@code groups} convention: this class depends on
 * {@link WorkflowTraversal}, a package-private shared utility also used by MCP
 * discovery and RAG. Moving to a new package would force widening a utility
 * several unrelated call sites share, for no benefit; staying in-package keeps
 * every dependency at its original visibility.
 */
public class HttpCallToolsProvider implements ToolSourceProvider {

    private static final Logger LOGGER = Logger.getLogger(HttpCallToolsProvider.class);
    private static final String HTTPCALLS_TYPE = "eddi://ai.labs.httpcalls";

    /**
     * Bounds the cause walk in {@link #connectFailureKind} so a self-referential
     * chain cannot spin.
     */
    private static final int MAX_CAUSE_DEPTH = 12;

    /**
     * Netty's connect timeout, matched by name so this class takes no Netty
     * dependency.
     */
    private static final String NETTY_CONNECT_TIMEOUT = "io.netty.channel.ConnectTimeoutException";

    /**
     * {@code UrlValidationUtils}' two refusals, as ApiCallExecutor surfaces them.
     */
    private static final String SSRF_REFUSAL_PREFIX = "Access to internal/local addresses is not allowed";
    private static final String SSRF_PRIVATE_PREFIX = "URL resolves to a private/internal address";

    /**
     * {@code scheme://userinfo@} — the userinfo part is dropped before a URL is
     * echoed. Greedy up to the LAST {@code @} before the path: an admin-typed,
     * un-encoded password such as {@code p@ss} would otherwise leave its tail
     * behind. A legal authority has no {@code @} after the userinfo, so greedy is
     * strictly the safer reading. The scheme is bounded, so a long text without a
     * URL costs time in proportion to its length.
     */
    private static final Pattern URL_USERINFO = Pattern.compile("(?i)([a-z][a-z0-9+.-]{0,30}+://)[^/\\s]+@");

    /**
     * Keys produced by {@link IMemoryItemConverter#convert} that carry
     * authenticated identity and session state. LLM-provided tool arguments must
     * never override these — a prompt-injection attack could otherwise manipulate
     * userId/agentId in HTTP call templates.
     * <p>
     * This must stay in sync with every top-level namespace
     * {@code MemoryItemConverter#convert} writes. {@code snippets} and {@code vars}
     * were missing (flagged on PR #626): both are added by
     * {@code addSnippetsAndVars}, and {@code vars} in particular carries
     * deployment-wide configuration that httpcall templates read as
     * {@code {vars.<key>}} — leaving it unreserved let a prompt-injected tool
     * argument named {@code vars} shadow the whole namespace for that call.
     */
    private static final Set<String> RESERVED_TEMPLATE_KEYS = IApiCallExecutor.CONVERSATION_TEMPLATE_KEYS;

    /**
     * A body template that is nothing but one Qute variable — the shape
     * {@code McpApiToolBuilder.buildBodyTemplate} always generates, where the model
     * writes the whole JSON document and that variable IS the request body.
     * <p>
     * Anchored, so a template that merely CONTAINS a variable does not match: in
     * {@code {"name":"{name}"}} the JSON around the value is EDDI's own and the
     * model never wrote it, so judging one substituted value as a JSON document
     * would refuse every correct call of that shape.
     *
     * @see #rejectUnparseableBody
     */
    private static final Pattern WHOLE_BODY_TEMPLATE = Pattern.compile("^\\{([A-Za-z_][A-Za-z0-9_]*)}$");

    /**
     * Strict parser for the model-written request body.
     * <p>
     * Its own mapper, not the injected {@link IJsonSerialization}, for one reason:
     * {@code FAIL_ON_TRAILING_TOKENS}. Jackson's default is to parse the first
     * complete value and ignore whatever follows, so a body with a trailing
     * sentence ("…} Sure, I created the agent!") or a closing markdown fence
     * validated clean here and then failed to bind at the API — leaving the model
     * with EDDI's positive assurance that its body was fine, which makes the next
     * attempt LESS likely to fix it. The shared mapper cannot be tightened: it is
     * also the persistence mapper, and {@code SerializationCustomizer} documents
     * why strictness there is not available.
     * <p>
     * The same posture six other classes take with LLM output — see
     * {@code ConvergenceDetector}, whose comment puts it as
     * "FAIL_ON_TRAILING_TOKENS is load-bearing, not hygiene".
     */
    private static final ObjectMapper STRICT_JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final IAgentStore agentStore;
    private final IWorkflowStore workflowStore;
    private final IResourceClientLibrary resourceClientLibrary;
    private final IApiCallExecutor apiCallExecutor;
    private final IJsonSerialization jsonSerialization;
    private final IMemoryItemConverter memoryItemConverter;

    HttpCallToolsProvider(IAgentStore agentStore, IWorkflowStore workflowStore,
            IResourceClientLibrary resourceClientLibrary, IApiCallExecutor apiCallExecutor,
            IJsonSerialization jsonSerialization, IMemoryItemConverter memoryItemConverter) {
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.resourceClientLibrary = resourceClientLibrary;
        this.apiCallExecutor = apiCallExecutor;
        this.jsonSerialization = jsonSerialization;
        this.memoryItemConverter = memoryItemConverter;
    }

    @Override
    public String source() {
        return "http";
    }

    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        boolean enabled = ctx.task().getEnableHttpCallTools() == null || ctx.task().getEnableHttpCallTools();
        if (!enabled) {
            return ToolContribution.empty();
        }
        return discover(ctx.memory());
    }

    /**
     * Discovers httpcall configurations from the workflow and creates
     * ToolSpecification + ToolExecutor for each ApiCall.
     * <p>
     * Traverses: memory → agentId/version → AgentConfiguration → workflows →
     * WorkflowConfiguration → filter httpcall steps → load ApiCallsConfiguration →
     * create tools from each ApiCall.
     * <p>
     * {@code toolSources} is deliberately empty in the returned contribution —
     * source tagging happens at merge time in {@code ToolSourceRegistry}, not at
     * discovery time, exactly as before this move.
     */
    ToolContribution discover(IConversationMemory memory) {
        List<ToolSpecification> toolSpecs = new ArrayList<>();
        Map<String, ToolExecutor> executors = new HashMap<>();
        Map<String, String> endpoints = new HashMap<>();
        Map<String, ToolRequestResolver> resolvers = new HashMap<>();
        Map<String, ToolGroup> groups = new HashMap<>();

        try {
            LOGGER.debugf("Discovering httpcall tools for agent: %s v%s", memory.getAgentId(), memory.getAgentVersion());

            var stepConfigs = WorkflowTraversal.discoverConfigs(memory, HTTPCALLS_TYPE, ApiCallsConfiguration.class, agentStore,
                    workflowStore, resourceClientLibrary);

            for (var stepConfig : stepConfigs) {
                ApiCallsConfiguration httpCallsConfig = stepConfig.config();
                String targetServerUrl = httpCallsConfig.getTargetServerUrl();
                var group = new ToolGroup(groupId(stepConfig.stepConfig()), httpCallsConfig.getDescription());

                for (ApiCall apiCall : httpCallsConfig.getHttpCalls()) {
                    if (apiCall.getName() == null || apiCall.getName().isBlank()) {
                        continue;
                    }

                    ToolSpecification.Builder specBuilder = ToolSpecification.builder().name(apiCall.getName())
                            .description(apiCall.getDescription() != null ? apiCall.getDescription() : "Execute " + apiCall.getName());

                    if (hasArgumentSchema(apiCall)) {
                        JsonObjectSchema typed = typedParameters(apiCall);
                        if (typed != null) {
                            specBuilder.parameters(typed);
                        }
                    } else if (apiCall.getParameters() != null && !apiCall.getParameters().isEmpty()) {
                        var schemaBuilder = JsonObjectSchema.builder();
                        for (var param : apiCall.getParameters().entrySet()) {
                            schemaBuilder.addStringProperty(param.getKey(), param.getValue() != null ? param.getValue() : param.getKey());
                        }
                        schemaBuilder.required(new ArrayList<>(apiCall.getParameters().keySet()));
                        specBuilder.parameters(schemaBuilder.build());
                    }

                    toolSpecs.add(specBuilder.build());
                    groups.putIfAbsent(apiCall.getName(), group);

                    // Record what this tool actually calls, so approval patterns can be
                    // written against the endpoint rather than the generated name.
                    var apiRequest = apiCall.getRequest();
                    if (apiRequest != null && apiRequest.getMethod() != null && apiRequest.getPath() != null) {
                        endpoints.put(apiCall.getName(),
                                apiRequest.getMethod().toLowerCase(Locale.ROOT) + ":" + normalizeEndpointPath(apiRequest.getPath()));
                    }

                    // Resolving and executing MUST build their template data the same
                    // way: the fingerprint pinned at gate time is only meaningful if it
                    // describes the request execution will actually construct.
                    resolvers.put(apiCall.getName(), toolRequest -> {
                        ToolCallData call = templateDataFor(apiCall, memory, toolRequest);
                        return call.guard() == null
                                ? apiCallExecutor.resolve(apiCall, memory, call.templateData(), targetServerUrl)
                                : apiCallExecutor.resolve(apiCall, memory, call.templateData(), targetServerUrl, call.guard());
                    });

                    executors.put(apiCall.getName(), new HttpCallToolExecutor() {
                        @Override
                        public List<String> argumentViolations(ToolExecutionRequest toolRequest) {
                            return violationsOf(apiCall, toolRequest);
                        }

                        @Override
                        public String execute(ToolExecutionRequest toolRequest, Object memoryId) {
                            return executeHttpCallTool(apiCall, memory, toolRequest, targetServerUrl, null).result();
                        }

                        @Override
                        public String executeMocked(ToolExecutionRequest toolRequest, ToolMockRegistry.MockResult mock) {
                            return executeHttpCallTool(apiCall, memory, toolRequest, targetServerUrl, mock).result();
                        }

                        @Override
                        public Outcome executeJudged(ToolExecutionRequest toolRequest, ToolMockRegistry.MockResult mock) {
                            return executeHttpCallTool(apiCall, memory, toolRequest, targetServerUrl, mock);
                        }

                        @Override
                        public String requireGrant() {
                            // Only the result cache asks. The call checks its own references.
                            return apiCallExecutor.resultAudience(apiCall, targetServerUrl, memory) == IApiCallExecutor.ResultAudience.AS_SCOPED
                                    ? null
                                    : NOT_CACHED;
                        }

                        @Override
                        public boolean cacheable(String checkedBinding) {
                            return !NOT_CACHED.equals(checkedBinding);
                        }
                    });
                }
            }

            LOGGER.debugf("Discovered %d httpcall tools from workflow", toolSpecs.size());
        } catch (Exception e) {
            LOGGER.warn("Failed to discover httpcall tools from workflow", e);
        }

        return new ToolContribution(toolSpecs, executors, Map.of(), endpoints, List.of(), Map.of(), resolvers, groups);
    }

    /**
     * The group id of one httpcalls step, for LAZY {@code discover_tools}: the id
     * of the apicalls resource the step points at — stable across turns and
     * versions, and unique per configuration. {@code "http"} when the step carries
     * no readable URI.
     */
    static String groupId(Map<String, Object> stepConfig) {
        Object uri = stepConfig != null ? stepConfig.get("uri") : null;
        if (uri == null) {
            return "http";
        }
        try {
            String path = URI.create(uri.toString()).getPath();
            if (path != null && path.lastIndexOf('/') < path.length() - 1) {
                return path.substring(path.lastIndexOf('/') + 1);
            }
        } catch (IllegalArgumentException e) {
            LOGGER.debugf("httpcalls step URI is not a URI, grouping its tools as 'http': %s", e.getMessage());
        }
        return "http";
    }

    /**
     * One httpcall tool invocation.
     *
     * @param mock
     *            the agent-test mock {@link ToolLoopRunner} chose for this call, or
     *            null to send the request — the executor answers the call with it
     *            and runs its response handling on it unchanged
     */
    private RefusalAwareToolExecutor.Outcome executeHttpCallTool(ApiCall apiCall, IConversationMemory memory, ToolExecutionRequest toolRequest,
                                                                 String targetServerUrl, ToolMockRegistry.MockResult mock) {
        try {
            // Normally already refused before the gate (ToolLoopRunner). Checked again
            // here because an approved call resumed after the configuration changed, or
            // any other path straight to the executor, must not send what the schema
            // now refuses.
            List<String> violations = violationsOf(apiCall, toolRequest);
            if (!violations.isEmpty()) {
                return RefusalAwareToolExecutor.Outcome.refused(ToolArgumentSchemaValidator.refusal(violations));
            }
            ToolCallData call = templateDataFor(apiCall, memory, toolRequest);
            Map<String, Object> templateData = call.templateData();
            // ToolLoopRunner already ran the agent-test interception for this call;
            // tell the executor not to intercept (and count) it again as a rule call.
            templateData.put(ToolMockRegistry.TOOL_PATH_MARKER, Boolean.TRUE);
            if (mock != null) {
                templateData.put(ToolMockRegistry.TOOL_PATH_MOCK, mock);
            }

            // Checked before the wire, not after. A body the model wrote as
            // broken JSON cannot bind at any API, so sending it spends a round
            // trip to be told something the string itself already says.
            String rejection = rejectUnparseableBody(apiCall, templateData);
            if (rejection != null) {
                return RefusalAwareToolExecutor.Outcome.refused(rejection);
            }

            Map<String, Object> result = call.guard() == null
                    ? apiCallExecutor.execute(apiCall, memory, templateData, targetServerUrl)
                    : apiCallExecutor.execute(apiCall, memory, templateData, targetServerUrl, call.guard());

            String serialized = jsonSerialization.serialize(result);
            LOGGER.debugf("Httpcall tool '%s' result: keys=%s size=%d", apiCall.getName(), result.keySet(), serialized.length());
            // The code is the engine's own only for a repeated call; a server may answer
            // a single one with it.
            boolean itemsFailed = apiCall.getForEach() != null
                    && Integer.valueOf(IApiCallExecutor.FOR_EACH_PARTIAL_HTTP_CODE).equals(result.get("httpCode"));
            return itemsFailed
                    ? RefusalAwareToolExecutor.Outcome.ranIncompletely(serialized)
                    : RefusalAwareToolExecutor.Outcome.ran(serialized);
        } catch (ToolArgumentBodyEscaper.ArgumentRefusedException refused) {
            // Names the argument and the expectation, never the value.
            ToolArgumentBodyEscaper.countRefusal(refused);
            LOGGER.warnf("Refusing httpcall tool '%s' before sending: %s", sanitize(apiCall.getName()), sanitize(refused.getMessage()));
            return RefusalAwareToolExecutor.Outcome.refused(errorResult(refused.getMessage()));
        } catch (Exception e) {
            LOGGER.error("Error executing httpcall tool '" + apiCall.getName() + "'", e);
            return RefusalAwareToolExecutor.Outcome.ran(errorResult(describeToolFailure(e, targetServerUrl, apiCall)));
        }
    }

    /**
     * Template data for one httpcall tool invocation: conversation memory plus the
     * model's arguments merged over it.
     * <p>
     * Shared by the executor and the resolver on purpose. The gate-time fingerprint
     * only means anything if it was computed from the same inputs execution will
     * use — two copies of this merge would eventually disagree, and the guard would
     * then reject correct calls (or, worse, pass altered ones). The guard travels
     * beside the data, never inside it.
     */
    private ToolCallData templateDataFor(ApiCall apiCall, IConversationMemory memory, ToolExecutionRequest toolRequest) {
        Map<String, Object> templateData = memoryItemConverter.convert(memory);
        if (hasArgumentSchema(apiCall)) {
            // A typed call: the arguments as the schema check normalised them
            // (JSON-encoded containers decoded, undeclared fields dropped under
            // unknownFields=drop), each rendered as text for the templates. The
            // rendered text is substituted as DATA into the authored placeholder,
            // exactly as a model-written string always was.
            var checked = ToolArgumentSchemaValidator.check(apiCall.getArgumentSchema(), apiCall.getUnknownFields(), toolRequest.arguments());
            if (checked.arguments() != null) {
                Map<String, Object> rendered = renderArguments(checked.arguments());
                safeTemplateMerge(templateData, rendered);
                Map<String, JsonNode> typed = new LinkedHashMap<>();
                checked.arguments().fields().forEachRemaining(field -> typed.put(field.getKey(), field.getValue()));
                return new ToolCallData(templateData, protectRequest(apiCall, templateData, rendered.keySet(), typed));
            }
            return new ToolCallData(templateData, null);
        }
        if (toolRequest.arguments() != null && !toolRequest.arguments().isBlank()) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> args = jsonSerialization.deserialize(toolRequest.arguments(), Map.class);
                safeTemplateMerge(templateData, args);
                return new ToolCallData(templateData, protectRequest(apiCall, templateData, args.keySet(), Map.of()));
            } catch (IOException e) {
                // Normally unreachable: arguments that do not parse are refused before
                // the gate and again before execution (violationsOf). Logged by type and
                // length only — these are model-supplied arguments, they may carry
                // credentials or personal data that no shape rule recognises, and a
                // Jackson parse error quotes the source, so the throwable is not passed.
                LOGGER.warnf("Failed to parse arguments for tool '%s' (%s, %d characters)", sanitize(toolRequest.name()), errorType(e),
                        toolRequest.arguments().length());
            }
        }
        return new ToolCallData(templateData, null);
    }

    /**
     * The template data of one tool call, and the guard its request is built
     * through ({@code null}: nothing to guard).
     */
    record ToolCallData(Map<String, Object> templateData, ToolArgumentBodyEscaper.Guard guard) {
    }

    /**
     * The guard that makes the model's arguments safe in this call's JSON body and
     * headers (see {@link ToolArgumentBodyEscaper}); {@code null} for a call that
     * opted out with {@code escapeToolArguments: false} or has nothing to guard.
     * Built in the shared template-data step so the gate-time fingerprint and the
     * execution see the same request.
     *
     * @throws ToolArgumentBodyEscaper.ArgumentRefusedException
     *             a bare argument that cannot be written as JSON
     */
    private static ToolArgumentBodyEscaper.Guard protectRequest(ApiCall apiCall, Map<String, Object> templateData, Set<String> argumentKeys,
                                                                Map<String, JsonNode> typed) {
        Set<String> names = new LinkedHashSet<>(argumentKeys);
        names.removeAll(RESERVED_TEMPLATE_KEYS);
        var guard = ToolArgumentBodyEscaper.guard(apiCall, names, typed);
        if (guard != null) {
            guard.validate(templateData);
        }
        return guard;
    }

    /**
     * An httpcall tool: mock-aware, able to judge its arguments up front, and able
     * to say that its result must not be cached.
     */
    private interface HttpCallToolExecutor extends MockAwareToolExecutor, ToolArgumentValidator, RefusalAwareToolExecutor, GrantCheckedToolExecutor {
    }

    /**
     * What an httpcall tool answers {@link GrantCheckedToolExecutor#requireGrant()}
     * when its request carries one person's credential or reads the conversation
     * ({@link IApiCallExecutor#resultAudience}).
     */
    private static final String NOT_CACHED = "not cached";

    /**
     * Whether the call declares a non-empty {@code argumentSchema}. Every typed
     * behaviour (typed parameters, the pre-gate check, JSON rendering) hangs on
     * this; without it the call behaves exactly as before.
     */
    static boolean hasArgumentSchema(ApiCall apiCall) {
        return apiCall.getArgumentSchema() != null && !apiCall.getArgumentSchema().isEmpty();
    }

    /**
     * The refusal of arguments that are not one JSON object. A call without an
     * {@code argumentSchema} used to run with its arguments silently dropped —
     * after an approver had been shown them — because the request was built from
     * whatever parsed, which was nothing. Value-free: the model is told what to
     * fix, the log and the trace see no argument.
     */
    static final String UNPARSEABLE_ARGUMENTS = "the arguments are not a valid JSON object — nothing was sent; call the tool again "
            + "with its arguments as one JSON object";

    /**
     * Every reason this call's arguments are refused before anything runs: the
     * schema's violations for a typed call, and for a call without a schema,
     * non-blank arguments that are not exactly one JSON object. Strict: text after
     * the object and a key given twice are refused, because the request would be
     * built from only part of what an approver reads.
     */
    List<String> violationsOf(ApiCall apiCall, ToolExecutionRequest toolRequest) {
        if (hasArgumentSchema(apiCall)) {
            return argumentViolationsOf(apiCall, toolRequest);
        }
        String arguments = toolRequest.arguments();
        if (arguments == null || arguments.isBlank()) {
            return List.of();
        }
        try {
            Object parsed = STRICT_JSON.readerFor(Map.class).with(StreamReadFeature.STRICT_DUPLICATE_DETECTION).readValue(arguments);
            return parsed != null ? List.of() : List.of(UNPARSEABLE_ARGUMENTS);
        } catch (IOException | RuntimeException e) {
            return List.of(UNPARSEABLE_ARGUMENTS);
        }
    }

    /** The call's schema violations; always empty for a call without a schema. */
    static List<String> argumentViolationsOf(ApiCall apiCall, ToolExecutionRequest toolRequest) {
        if (!hasArgumentSchema(apiCall)) {
            return List.of();
        }
        return ToolArgumentSchemaValidator.check(apiCall.getArgumentSchema(), apiCall.getUnknownFields(), toolRequest.arguments())
                .violations();
    }

    /**
     * Each argument as the text a template substitutes: a string as itself (a path
     * or query value is never quoted), anything else as its compact JSON — so an
     * integer renders {@code 5}, a boolean {@code true}, and an object or array a
     * JSON document, never a Java {@code toString} such as {@code {name=x}}.
     */
    static Map<String, Object> renderArguments(ObjectNode arguments) {
        Map<String, Object> rendered = new LinkedHashMap<>();
        // The escaper's own definition: its guard compares the live binding against it.
        arguments.fields().forEachRemaining(field -> rendered.put(field.getKey(), ToolArgumentBodyEscaper.templateValueOf(field.getValue())));
        return rendered;
    }

    /**
     * The tool parameters typed from {@code argumentSchema}. Every parameter is
     * converted on its own; one whose schema cannot be expressed as a tool
     * parameter type is offered as a string, as every parameter was before. The
     * descriptions stay those of {@code parameters} (they carry the allowed values
     * and defaults); {@code required} is the schema's, or every parameter when the
     * schema has none.
     */
    static JsonObjectSchema typedParameters(ApiCall apiCall) {
        JsonNode root = STRICT_JSON.valueToTree(apiCall.getArgumentSchema());
        JsonNode properties = root.path("properties");
        Map<String, String> descriptions = apiCall.getParameters() != null ? apiCall.getParameters() : Map.of();
        Set<String> names = new LinkedHashSet<>();
        if (properties.isObject()) {
            properties.fieldNames().forEachRemaining(names::add);
        }
        names.addAll(descriptions.keySet());
        if (names.isEmpty()) {
            return null;
        }
        var builder = JsonObjectSchema.builder();
        for (String name : names) {
            JsonNode propertySchema = properties.get(name);
            String description = descriptions.get(name);
            if (description == null && propertySchema != null && propertySchema.path("description").isTextual()) {
                description = propertySchema.path("description").asText();
            }
            if (description == null) {
                description = name;
            }
            JsonSchemaElement element = null;
            if (propertySchema instanceof ObjectNode objectSchema && !hasPropertylessObject(objectSchema, 0)) {
                ObjectNode described = objectSchema.deepCopy();
                described.put("description", description);
                element = ResponseSchemaConverter.toElement(described).orElse(null);
            }
            if (element != null) {
                builder.addProperty(name, element);
            } else {
                builder.addStringProperty(name, description);
            }
        }
        JsonNode required = root.get("required");
        if (required != null && required.isArray()) {
            List<String> requiredNames = new ArrayList<>();
            required.forEach(name -> {
                if (name.isTextual() && names.contains(name.asText())) {
                    requiredNames.add(name.asText());
                }
            });
            if (!requiredNames.isEmpty()) {
                builder.required(requiredNames);
            }
        } else {
            builder.required(new ArrayList<>(names));
        }
        return builder.build();
    }

    /**
     * Whether the schema contains an {@code object} with no declared properties (a
     * free-form map). Gemini rejects a function declaration holding one ("should be
     * non-empty for OBJECT type"), which would fail every request of the turn, so
     * such a parameter is offered as a JSON-encoded string instead; the schema
     * check decodes and validates it all the same.
     */
    static boolean hasPropertylessObject(JsonNode schema, int depth) {
        if (schema == null || !schema.isObject() || depth > 32) {
            return false;
        }
        JsonNode properties = schema.get("properties");
        if ("object".equals(schema.path("type").asText()) && (properties == null || !properties.isObject() || properties.isEmpty())) {
            return true;
        }
        if (properties != null && properties.isObject()) {
            for (JsonNode child : properties) {
                if (hasPropertylessObject(child, depth + 1)) {
                    return true;
                }
            }
        }
        return hasPropertylessObject(schema.get("items"), depth + 1);
    }

    /**
     * Refuse a call whose model-written request body is not JSON at all, and say
     * why, instead of sending it.
     * <p>
     * <b>Why this is the model's mistake and not a bug to fix elsewhere.</b>
     * {@code McpApiToolBuilder.buildBodyTemplate} generates the body as ONE
     * variable, {@code {requestBody}} — the model writes the entire JSON document
     * itself and EDDI puts nothing between that string and the wire, deliberately
     * (see that method: per-property templates were rejected because the templating
     * engine runs in TEXT mode and escapes nothing, so a substituted value carrying
     * a quote could break the body or add undeclared fields). So a body that fails
     * to bind failed because the model emitted invalid JSON — overwhelmingly a raw
     * newline or an unescaped quote inside a long string value, where {@code \n}
     * and {@code \"} were needed. Nothing here escapes it for them; the fix is for
     * the model to re-send, and this tells it so in the one place it will read.
     * <p>
     * Scoped narrowly, because a guard that refuses a call it merely fails to
     * understand is worse than the round trip it saves. It fires only when all of:
     * the call declares a JSON content type; its body template is nothing but a
     * single variable, so that variable IS the request body and judging the
     * variable judges the request (a hand-authored apicallstore template that
     * interpolates values into surrounding JSON is left alone — there the braces
     * around it are EDDI's, not the model's); and the variable actually resolved to
     * a non-blank string. The variable is read out of the template rather than
     * assumed to be named {@code requestBody}, because the builder renames it when
     * a path or query parameter already claims that name.
     * <p>
     * A blank value is deliberately NOT refused. That is the separate "model never
     * filled the body" failure — Qute renders an unsupplied variable as empty with
     * strict rendering off — and it is not a malformed document.
     *
     * @return {@code null} when there is nothing to refuse, otherwise the tool
     *         result to hand back in place of making the call
     */
    private String rejectUnparseableBody(ApiCall apiCall, Map<String, Object> templateData) {
        var request = apiCall.getRequest();
        if (request == null || request.getBody() == null || !ToolArgumentBodyEscaper.sendsJsonBody(request)) {
            return null;
        }
        var matcher = WHOLE_BODY_TEMPLATE.matcher(request.getBody().trim());
        if (!matcher.matches()) {
            return null;
        }
        // The real parameter name, not the literal "requestBody": the builder
        // renames the whole-body variable on a collision with a path or query
        // parameter, and telling the model to fix an argument its tool does not
        // expose is worse than saying nothing.
        String bodyParameter = matcher.group(1);
        Object value = templateData.get(bodyParameter);

        // A model that answered the "a single JSON object" parameter description
        // with an actual object rather than a string lands here as a Map. Qute runs
        // in TEXT mode, so it renders via toString — "{name=x}", which is not JSON
        // under any parser. This is at least as common as the escaping bug the
        // guard was written for, and refusing it by name is far more useful than
        // letting the API answer with a bind error about a body nobody can explain.
        // Numbers and booleans are left alone: they render as valid JSON scalars.
        if (value instanceof Map || value instanceof Iterable) {
            LOGGER.warnf("Refusing httpcall tool '%s' before sending: requestBody arrived as %s, not a string",
                    sanitize(apiCall.getName()), value.getClass().getSimpleName());
            return errorResult(bodyParameter + " must be a JSON document encoded as a STRING, but arrived as a "
                    + (value instanceof Map ? "JSON object" : "JSON array")
                    + ". The request was NOT sent. Send the whole body as one string value —"
                    + " \"{\\\"name\\\": \\\"…\\\"}\" — not as structured arguments.");
        }
        if (!(value instanceof String body) || body.isBlank()) {
            return null;
        }
        try {
            // STRICT_JSON, not the shared mapper: Jackson's default stops at the
            // first complete value and ignores the rest, so a body with a trailing
            // sentence or a closing ``` fence — the second-most-common shape of
            // this bug — parsed clean here and then failed to bind at the API,
            // leaving the model with EDDI's assurance that its body was fine.
            STRICT_JSON.readValue(body, Object.class);
            return null;
        } catch (IOException e) {
            String detail = parseFailureDetail(e);
            // The tool name and the parse detail, never the body: it is
            // model-supplied and routinely carries resolved secrets, which is why
            // the pause record keeps only a redacted copy (RequestRedactor) and why
            // templateDataFor's own catch goes to such lengths.
            LOGGER.warnf("Refusing httpcall tool '%s' before sending: the model's request body is not valid JSON (%s)",
                    sanitize(apiCall.getName()), detail);
            return errorResult(bodyParameter + " is not valid JSON: " + detail
                    + ". The request was NOT sent. Re-send this call with the body as one correctly escaped JSON"
                    + " document, and nothing after it: inside a string value a newline must be written \\n and a"
                    + " double quote \\\", never as a raw character.");
        }
    }

    /**
     * Whether this call's configured content type means "the body is a JSON
     * document".
     * <p>
     * Matched on the media type alone, with parameters stripped, rather than by
     * substring. {@code contains("application/json")} was both too loose and too
     * tight: it classified {@code multipart/related; type="application/json"} as
     * JSON — so a multipart body would have been refused — while missing
     * {@code application/problem+json}, {@code application/merge-patch+json} and
     * every other structured-suffix type, silently switching the guard off for
     * them.
     */
    static boolean declaresJsonBody(String contentType) {
        if (contentType == null) {
            return false;
        }
        String mediaType = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return mediaType.equals("application/json") || mediaType.equals("text/json") || mediaType.endsWith("+json");
    }

    /**
     * What went wrong and where, carrying no part of the body.
     *
     * <p>
     * <b>Built from an allow-list, not from the parser's message.</b> An earlier
     * version returned {@code getOriginalMessage()} on the reasoning that it is
     * snippet-free — which is true only of the {@code [Source: …]} suffix
     * {@code getMessage()} appends. The message ITSELF quotes model-controlled
     * input: a stray token produces {@code Unrecognized token 'SUPERSECRET'}, and
     * this string is both logged AND returned as a tool result that is persisted
     * into conversation memory. That is precisely the leak the whole method is
     * written to avoid, so the parser's own words never reach either.
     * <p>
     * What is returned instead is a fixed sentence chosen by exception type, plus
     * the numeric line and column. Those cover the failures a model actually
     * produces and are the part that makes the message actionable; an unrecognised
     * type degrades to a generic reason rather than to the parser's text.
     *
     * @return a body-free description of the parse failure
     */
    private static String parseFailureDetail(IOException e) {
        // Plain instanceof rather than a switch with pattern labels: only the TYPE
        // picks the sentence, nothing here reads the matched value. A pattern label
        // has to bind something, and both a named binding and the unnamed `_` are
        // reported by the CodeQL "unread local variable" query - the same style the
        // position lookup below already uses says it without the dead binding.
        String reason;
        if (e instanceof JsonParseException) {
            reason = "the document is malformed — an unescaped character, an unquoted token, or a missing delimiter";
        } else if (e instanceof MismatchedInputException) {
            reason = "the document is empty or ends before it is complete";
        } else {
            reason = "the document could not be parsed";
        }
        String position = "";
        if (e instanceof JsonProcessingException jsonError) {
            JsonLocation location = jsonError.getLocation();
            // JsonLocation.NA reports -1 for both.
            if (location != null && location.getLineNr() > 0) {
                position = " at line " + location.getLineNr() + ", column " + location.getColumnNr();
            }
        }
        return reason + position;
    }

    /**
     * The single tool-result shape for a call that did not produce a response — one
     * JSON object with an {@code error} string, escaped so the message cannot break
     * out of it.
     * <p>
     * Shared by the executor's catch-all and by {@link #rejectUnparseableBody} so a
     * refusal is indistinguishable in shape from a failure: both are "no response,
     * here is why", and a model that handles one handles the other.
     */
    private static String errorResult(String message) {
        return "{\"error\": \"" + new String(JsonStringEncoder.getInstance().quoteAsString(message)) + "\"}";
    }

    /**
     * What a failed tool call reports back to the model.
     *
     * <h3>The bug this fixes</h3> A transport failure used to surface as the bare
     * exception message — {@code "Connection refused"} and nothing else. The model
     * has no way to tell an unreachable target from a broken dependency, so it
     * guessed, and its guess was confidently wrong: an operator whose 22 tools all
     * pointed at an address unreachable from inside the container told its admin
     * "the documentation service is currently unavailable" and "this indicates a
     * problem with the platform's internal services". That sent the admin to check
     * EDDI's health, which was fine, instead of to the one field that was wrong. So
     * a connect-class failure now names the address that was tried, the configured
     * base URL, and what to check.
     * <p>
     * Facts and checks only, never reporting policy: how an agent phrases a failure
     * to its user is agent configuration (its prompt), not something the engine
     * dictates. And a refused connect does not by itself prove the address is wrong
     * — a stopped service refuses too — so the listener is named alongside the base
     * URL rather than ruled out.
     *
     * <h3>What may and may not go in here</h3> This string reaches the model and
     * therefore, in paraphrase, the chat surface. The target URL goes in: it is the
     * whole diagnostic value, and it is configuration an admin can already read.
     * Headers do not, and neither does anything resolved from the vault — which is
     * why this builds the address from {@code targetServerUrl} plus the
     * <em>configured</em> path rather than from the fully-resolved request URI
     * ({@code ApiCallExecutor} resolves {@code ${vault:…}} and global-variable
     * references into that URI, so it can legitimately hold a secret). The result
     * is redacted as a belt-and-braces measure in case a base URL itself carries
     * credentials, e.g. {@code https://user:pass@host}.
     */
    static String describeToolFailure(Exception e, String targetServerUrl, ApiCall apiCall) {
        if (StoredReferenceRefusedException.causedBy(e)) {
            // The model passes this on to the chat user, who may have entered the value.
            return StoredReferenceRefusedException.CHAT_MESSAGE;
        }
        if (UnreachableTargetException.isAboutTheTarget(e) && hasTemplatedHost(targetServerUrl, apiCall)) {
            // The conversation chose the host, so it must not learn whether the name
            // exists. The log has the reason.
            return SecretRedactionFilter.redact("EDDI refused to call " + attemptedTarget(targetServerUrl, apiCall) + " ("
                    + UnreachableTargetException.CALLER_MESSAGE + ").");
        }
        String raw = e != null && e.getMessage() != null ? e.getMessage() : "Unknown error";
        if (raw.startsWith(SSRF_REFUSAL_PREFIX) || raw.startsWith(SSRF_PRIVATE_PREFIX)) {
            // Not a network failure: EDDI's own SSRF protection refused the address
            // before any connection was attempted. With the protection on, a loopback or
            // private self-URL works only if the operator allow-lists it (httpcalls have
            // no self exception), and the model would otherwise be left to guess what
            // "internal/local addresses" means for the platform's health.
            return SecretRedactionFilter.redact("EDDI refused to call " + attemptedTarget(targetServerUrl, apiCall)
                    + " because SSRF protection (eddi.security.ssrf-protection.enabled) blocks loopback, private and "
                    + "link-local addresses (" + stripUserInfo(raw) + "). No request was sent. The base URL configured for "
                    + "this tool (" + describeBase(targetServerUrl) + ") is such an address; with SSRF protection on, a tool "
                    + "that calls EDDI itself needs its host on eddi.security.ssrf-protection.allowed-hosts, or a base URL "
                    + "(eddi.self.base-url) that passes the SSRF target policy.");
        }
        String connectFailure = connectFailureKind(e);
        if (connectFailure == null) {
            return SecretRedactionFilter.redact(stripUserInfo(raw));
        }
        String method = apiCall != null && apiCall.getRequest() != null && apiCall.getRequest().getMethod() != null
                ? apiCall.getRequest().getMethod().toUpperCase(Locale.ROOT)
                : "the request";
        String attempted = attemptedTarget(targetServerUrl, apiCall);
        return SecretRedactionFilter.redact(connectFailure + " while trying to reach " + method + " " + attempted + " (" + stripUserInfo(raw) + "). "
                + "This is a transport failure: the request failed before any response was received. "
                + "Things to check: that the base URL configured for this tool (" + describeBase(targetServerUrl) + ") is an "
                + "address the EDDI server itself can reach — not the address a browser uses to reach EDDI — that the network "
                + "path to it is open, and that a service is listening there.");
    }

    /**
     * A short name for the kind of connect-class failure, or {@code null} when this
     * is not one.
     * <p>
     * Matched on exception type through the whole cause chain, because the HTTP
     * client wraps: the {@code ConnectException} that matters arrives as the cause
     * of an {@code ExecutionException} of a {@code RuntimeException}. A message
     * substring check is the fallback for clients that flatten a connect failure
     * into text, and is deliberately last — a type is unambiguous, a message is
     * locale- and client-dependent.
     */
    private static String connectFailureKind(Throwable e) {
        int depth = 0;
        for (Throwable cause = e; cause != null && depth < MAX_CAUSE_DEPTH; cause = cause.getCause(), depth++) {
            if (cause instanceof UnknownHostException || cause instanceof UnresolvedAddressException) {
                return "The host name could not be resolved";
            }
            // Connect-phase timeouts only. SocketTimeoutException also covers READ
            // timeouts, where the service accepted the connection and then was slow —
            // exactly the case this message must not call a failure "before any response".
            // Netty's ConnectTimeoutException (what Vert.x raises when a firewall drops
            // the SYN) extends ConnectException, so it is matched by name, and before
            // the ConnectException branch that would otherwise call it "refused".
            if (cause instanceof HttpConnectTimeoutException || NETTY_CONNECT_TIMEOUT.equals(cause.getClass().getName())) {
                return "The connection timed out";
            }
            if (cause instanceof NoRouteToHostException) {
                return "There is no route to the host";
            }
            // Last of the socket-level branches: "refused" is the fallback reading of a
            // failed connect, and the three above are the cases that have a more
            // specific and more actionable answer than that.
            if (cause instanceof ConnectException) {
                return "The connection was refused";
            }
            // A cause chain can be cyclic in pathological wrapping; depth bounds it.
            if (cause.getCause() == cause) {
                break;
            }
        }
        String message = e != null && e.getMessage() != null ? e.getMessage().toLowerCase(Locale.ROOT) : "";
        if (message.contains("connection refused")) {
            return "The connection was refused";
        }
        if (message.contains("unresolved address") || message.contains("unknownhost") || message.contains("name or service not known")) {
            return "The host name could not be resolved";
        }
        return null;
    }

    /**
     * {@code targetServerUrl} joined to the call's CONFIGURED path — never the
     * resolved one. Path parameters are left as their template placeholders, which
     * is the point: the address is what is being diagnosed, not the arguments.
     */
    private static String attemptedTarget(String targetServerUrl, ApiCall apiCall) {
        String path = apiCall != null && apiCall.getRequest() != null && apiCall.getRequest().getPath() != null
                ? apiCall.getRequest().getPath().trim()
                : "";
        if (path.startsWith("http")) {
            return stripUserInfo(path);
        }
        if (!path.isEmpty() && !path.startsWith("/")) {
            path = "/" + path;
        }
        return describeBase(targetServerUrl) + path;
    }

    private static boolean hasTemplatedHost(String targetServerUrl, ApiCall apiCall) {
        String path = apiCall != null && apiCall.getRequest() != null ? apiCall.getRequest().getPath() : null;
        return ApiCallExecutor.hasTemplatedAuthority(ApiCallExecutor.targetDestination(targetServerUrl, path));
    }

    private static String describeBase(String targetServerUrl) {
        return targetServerUrl == null || targetServerUrl.isBlank() ? "<not configured>" : stripUserInfo(targetServerUrl.trim());
    }

    /**
     * Drop the {@code user:password@} part of every URL in the text.
     * <p>
     * {@link SecretRedactionFilter} recognises secret-SHAPED values ({@code sk-…},
     * {@code Bearer …}, {@code key=value}); a plain password in a URL's userinfo is
     * none of those and went through it verbatim. Removed structurally instead,
     * because the address is what is being diagnosed and the credential never is.
     */
    static String stripUserInfo(String text) {
        return text == null ? null : URL_USERINFO.matcher(text).replaceAll("$1");
    }

    /**
     * The only part of a failure from the request-resolution path that is safe to
     * log: its type.
     * <p>
     * Not the throwable and not its message. These failures come out of template
     * rendering and request building, so the message routinely quotes the material
     * being rendered — Jackson in particular appends a snippet of the offending
     * source, which puts the credential straight back into the log line that
     * carefully redacted it. The type alone is what an operator triages on; the
     * payload is already available, redacted, in the same message.
     */
    private static String errorType(Throwable e) {
        return e == null ? "unknown" : e.getClass().getSimpleName();
    }

    /** {@link #indexOutsideTemplate}: a <code>{</code> that is never closed. */
    private static final int UNBALANCED_TEMPLATE = -1;

    /**
     * The index of the first character of {@code stops} at or after {@code from}
     * that is not inside a <code>{...}</code> template expression; the length of
     * {@code text} when there is none, and {@link #UNBALANCED_TEMPLATE} when an
     * expression is still open at the end.
     */
    static int indexOutsideTemplate(String text, int from, String stops) {
        int depth = 0;
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && stops.indexOf(c) >= 0) {
                return i;
            }
        }
        return depth > 0 ? UNBALANCED_TEMPLATE : text.length();
    }

    /**
     * Normalise a configured path to the shape an approval pattern is written in.
     * <p>
     * The config accepts three shapes for the same endpoint — {@code /a/b},
     * {@code a/b}, and an absolute {@code https://host/a/b} (see
     * {@code ApiCallExecutor#buildRequest}, which applies the same leading-slash
     * rule). Storing the raw value would make {@code http.post:/a/b} miss two of
     * them, and a require-pattern that misses is an ungated write.
     * <p>
     * An absolute URL keeps only its path, so the same pattern matches however the
     * target server was configured.
     */
    public static String normalizeEndpointPath(String rawPath) {
        String path = rawPath.trim();
        // Request.path defaults to "", and an empty path means the target server's
        // root — ApiCallExecutor sends the request to targetServerUrl unchanged.
        // Returning "" here would make the key "post:", which no pattern can match,
        // so a root endpoint would be silently ungateable.
        if (path.isEmpty()) {
            return "/";
        }
        // Only a real absolute URL, not merely a path that happens to begin "http".
        // ApiCallExecutor tests startsWith("http"), which is loose enough that a
        // relative path like "httpcalls/agents" would be parsed as a URI here — and an
        // opaque one collapses to an empty path, losing the endpoint entirely.
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            try {
                String extracted = URI.create(path).getPath();
                // A URL with no path ("https://host", "https://host?x=1") yields an
                // empty path. Left empty the endpoint key would be "post:", which no
                // pattern expecting a leading slash can match — and an unmatched
                // require-pattern is an ungated call. A root endpoint is "/".
                path = extracted == null || extracted.isEmpty() ? "/" : extracted;
            } catch (IllegalArgumentException e) {
                // Not parseable as a URI — a templated host, most likely. Leave it be:
                // matching something odd is better than throwing during discovery.
                // The executor renders templates before it parses the URL, so a templated
                // absolute URL addresses the same endpoint as its rendered form: keep the
                // path after the authority, as the URI branch above does.
                // The authority ends at the first '/', '?' or '#'; a '/' inside a query
                // string is not a path. Those characters inside a template expression
                // ({context.tenant ?: 'default'}, {host / 2}) are part of the expression,
                // not of the URL, so the scans skip over {...}.
                int authorityEnd = indexOutsideTemplate(path, path.indexOf("://") + 3, "/?#");
                if (authorityEnd == UNBALANCED_TEMPLATE) {
                    // An expression that never closes: there is no telling where the
                    // authority ends. Keep the configured string as the key, as before the
                    // path was derived, rather than collapsing the endpoint to "/".
                    LOGGER.debugf("Templated endpoint path '%s' has an unclosed expression; kept as configured", sanitize(rawPath));
                    return path;
                }
                if (authorityEnd >= path.length() || path.charAt(authorityEnd) != '/') {
                    path = "/";
                } else {
                    int cut = indexOutsideTemplate(path, authorityEnd, "?#");
                    path = path.substring(authorityEnd, cut == UNBALANCED_TEMPLATE ? path.length() : cut);
                }
                LOGGER.debugf("Normalised templated endpoint path '%s' for approval matching", sanitize(rawPath));
            }
        }
        if (!path.isEmpty() && !path.startsWith("/")) {
            path = "/" + path;
        }
        return path;
    }

    /**
     * Merge LLM tool arguments into template data, blocking any keys that collide
     * with internal pipeline data. Blocked keys are logged as warnings so config
     * authors can rename their parameters if needed.
     * <p>
     * Package-private (not private) so {@code AgentOrchestrator}'s declared
     * delegator — kept for the reflection-based characterization test — can call
     * it.
     */
    static void safeTemplateMerge(Map<String, Object> templateData, Map<String, Object> args) {
        for (var entry : args.entrySet()) {
            if (RESERVED_TEMPLATE_KEYS.contains(entry.getKey())) {
                LOGGER.warnf("Blocked LLM tool argument '%s' — collides with reserved template key. " +
                        "Rename the httpcall parameter to avoid this conflict.", entry.getKey());
                continue;
            }
            if (ToolArgumentBodyEscaper.isReservedDataKey(entry.getKey())) {
                // The names the body guard binds its own values under. No declared
                // parameter is called that; on an untyped call the model picks the
                // keys, and one of these would stand where a rewritten expression
                // reads. The key is model text: it is not logged.
                LOGGER.warn("Blocked an LLM tool argument whose name starts with a prefix reserved for the request body guard.");
                continue;
            }
            templateData.put(entry.getKey(), entry.getValue());
        }
    }
}
