/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.modules.llm.impl.CascadeCredentialPolicy;
import ai.labs.eddi.modules.llm.impl.builder.JlamaModelDirectory;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigValue;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Decides which LLM provider settings an author who is not an administrator may
 * store. Three kinds of setting reach further than the agent they configure:
 * <ul>
 * <li><b>Restricted providers</b> ({@value #RESTRICTED_PROVIDERS_PROPERTY},
 * default {@code bedrock,gemini-vertex,oracle-genai,jlama}; for embeddings
 * {@value #RESTRICTED_EMBEDDING_PROVIDERS_PROPERTY}, default
 * {@code bedrock,vertex}) — the cloud providers authenticate with the server's
 * own ambient identity (the AWS default credential chain, Google application
 * default credentials, an OCI config profile), so whoever writes the config
 * spends the operator's cloud account; Jlama downloads any Hugging Face model
 * into the shared JVM.</li>
 * <li><b>Jlama paths</b> — {@code modelCachePath} and {@code workingDirectory}
 * decide where the server writes gigabytes of weights. With
 * {@value JlamaModelDirectory#PROPERTY} set they must lie under it; without it
 * only an administrator may set them.</li>
 * <li><b>Content logging</b> — {@code logRequests}, {@code logResponses},
 * {@code logRequestsAndResponses} write prompts and responses, other users'
 * conversations included, to the server log. Editors may turn them on only with
 * {@value #CONTENT_LOGGING_EDITORS_PROPERTY}{@code =true}.</li>
 * </ul>
 * Checked where the author is known — REST create, update, patch and duplicate,
 * import and upgrade — as {@link CallerTokenAuthorPolicy} is. Never at run
 * time: a document an administrator stored keeps working.
 * <p>
 * <b>Carry-over.</b> A setting the version being replaced already had, exactly,
 * passes: an editor may change the prompt of an administrator's Bedrock agent,
 * but not point it at another model, region or profile, and not add one. For a
 * restricted provider "exactly" means the provider together with every
 * parameter that selects the model, its location or its credentials, as a
 * redacted read shows them: one plaintext credential may take the place of
 * another.
 * <p>
 * <b>A text scan of the document tree</b>, deliberately, like
 * {@link CallerTokenAuthorPolicy}: a provider is named in an LLM task, a
 * cascade step, a judge, a guardrail's {@code provider} parameter, a summary's
 * {@code llmProvider}, a RAG's {@code embeddingProvider}, an agent's Dream
 * settings, a group's consolidation settings and a parser's
 * {@code semanticFallback} (in a parser document or inline in a workflow's
 * parser step), and a field-by-field check would have to be kept in step with
 * all of them. Any object whose {@code type}, {@code provider} or
 * {@code llmProvider} names a restricted provider counts, wherever it sits.
 * <p>
 * Inactive when {@code authorization.enabled=false}: then every caller is an
 * administrator anyway.
 */
@ApplicationScoped
public class LlmProviderAuthorPolicy {

    public static final String RESTRICTED_PROVIDERS_PROPERTY = "eddi.llm.restricted-providers";
    public static final String RESTRICTED_EMBEDDING_PROVIDERS_PROPERTY = "eddi.llm.restricted-embedding-providers";
    public static final String CONTENT_LOGGING_EDITORS_PROPERTY = "eddi.llm.content-logging.editors-allowed";

    static final String DEFAULT_RESTRICTED_PROVIDERS = "bedrock,gemini-vertex,oracle-genai,jlama";
    static final String DEFAULT_RESTRICTED_EMBEDDING_PROVIDERS = "bedrock,vertex";

    /** Fields that name an LLM provider. */
    private static final List<String> PROVIDER_FIELDS = List.of("type", "provider", "llmProvider");
    /** The field that names an embedding provider. */
    private static final String EMBEDDING_PROVIDER_FIELD = "embeddingProvider";
    /** Fields whose non-literal value could select any provider at run time. */
    private static final List<String> INDIRECTION_FIELDS = List.of("type", "provider", "llmProvider", "embeddingProvider");

    /**
     * Whether a provider value is a variable or template rather than a provider
     * name.
     */
    static boolean isIndirect(String value) {
        return value != null && (value.contains("${") || value.contains("{"));
    }

    /** Children holding a provider's parameters. */
    private static final List<String> PARAMETER_FIELDS = List.of("parameters", "embeddingParameters");

    private static final Set<String> LOG_FLAGS = Set.of("logRequests", "logResponses", "logRequestsAndResponses");
    private static final Set<String> JLAMA_PATHS = Set.of("modelCachePath", "workingDirectory");
    private static final String JLAMA = "jlama";

    /**
     * Parameter names that point a restricted provider somewhere: its model, its
     * region or location, its credentials. Matched as substrings of the lower-cased
     * name, so {@code modelId}, {@code llmModel}, {@code region},
     * {@code compartmentId} and {@code modelCachePath} all count while
     * {@code systemMessage}, {@code temperature} and {@code maxTokens} do not.
     * {@code publisher} is Vertex's legacy spelling of {@code location};
     * {@code servingType} switches OCI between on-demand models and a dedicated
     * endpoint; Azure OpenAI's {@code deploymentName} selects the deployment, and
     * with it the model, behind the endpoint. {@code organizationId} selects the
     * account billed. Custom headers and query parameters carry credentials and can
     * name a billing project; custom parameters are merged into the request body,
     * where they can replace the model. A Bedrock guardrail is a control the
     * administrator put on the model: an editor may not swap it, take it off or
     * stop streamed answers from waiting for it.
     */
    private static final List<String> POINTING_HINTS = List.of("model", "region", "profile", "compartment", "project", "location",
            "endpoint", "url", "credential", "path", "directory", "authtoken", "accesstoken", "apikey", "accesskey", "secretkey",
            "servingmode", "servingtype", "publisher", "deployment", "organization", "customheaders", "customqueryparams",
            "customparameters", "guardrail");

    private static final ObjectMapper TREE_MAPPER = new ObjectMapper();

    private final SecurityIdentity identity;
    private final IJsonSerialization jsonSerialization;
    private final boolean authorizationEnabled;
    private final Set<String> restrictedProviders;
    private final Set<String> restrictedEmbeddingProviders;
    private final boolean contentLoggingEditorsAllowed;
    private final Optional<Path> jlamaBase;

    /**
     * The two provider lists are read raw from {@code config}
     * ({@link #configuredProviders}), not injected: an injected list cannot be set
     * empty, since an explicitly empty value counts as missing and fails startup
     * instead of restricting nothing.
     */
    @Inject
    public LlmProviderAuthorPolicy(SecurityIdentity identity, IJsonSerialization jsonSerialization,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authorizationEnabled, Config config,
            @ConfigProperty(name = CONTENT_LOGGING_EDITORS_PROPERTY, defaultValue = "false") boolean contentLoggingEditorsAllowed,
            @ConfigProperty(name = JlamaModelDirectory.PROPERTY) Optional<String> jlamaModelDir) {
        this(identity, jsonSerialization, authorizationEnabled,
                List.copyOf(configuredProviders(() -> config.getConfigValue(RESTRICTED_PROVIDERS_PROPERTY), DEFAULT_RESTRICTED_PROVIDERS)),
                List.copyOf(configuredProviders(() -> config.getConfigValue(RESTRICTED_EMBEDDING_PROVIDERS_PROPERTY),
                        DEFAULT_RESTRICTED_EMBEDDING_PROVIDERS)),
                contentLoggingEditorsAllowed, jlamaModelDir);
    }

    public LlmProviderAuthorPolicy(SecurityIdentity identity, IJsonSerialization jsonSerialization, boolean authorizationEnabled,
            List<String> restrictedProviders, List<String> restrictedEmbeddingProviders, boolean contentLoggingEditorsAllowed,
            Optional<String> jlamaModelDir) {
        this.identity = identity;
        this.jsonSerialization = jsonSerialization;
        this.authorizationEnabled = authorizationEnabled;
        this.restrictedProviders = normalise(restrictedProviders);
        this.restrictedEmbeddingProviders = normalise(restrictedEmbeddingProviders);
        this.contentLoggingEditorsAllowed = contentLoggingEditorsAllowed;
        this.jlamaBase = JlamaModelDirectory.base(jlamaModelDir == null ? null : jlamaModelDir.orElse(null));
    }

    /**
     * A comma-separated provider list from {@code config}: {@code defaults} when
     * {@code property} is not set, and nothing when it is set empty — the
     * documented way to restrict no provider. Read raw because the typed lookups
     * treat an empty value as missing. Shared with the run-time check
     * ({@code ProviderTypes}), so both read the setting the same way.
     */
    public static Set<String> configuredProviders(Config config, String property, String defaults) {
        return configuredProviders(config == null ? () -> null : () -> config.getConfigValue(property), defaults);
    }

    /**
     * {@link #configuredProviders(Config, String, String)} over a raw read the
     * caller writes out, {@code () -> config.getConfigValue(SOME_PROPERTY)}, so the
     * property name stands at the read, where
     * {@code ConfigurationReferenceCoverageTest} looks for it. A read that fails or
     * finds nothing gives {@code defaults}.
     */
    public static Set<String> configuredProviders(Supplier<ConfigValue> rawRead, String defaults) {
        String raw;
        try {
            ConfigValue value = rawRead.get();
            raw = value != null ? value.getRawValue() : null;
        } catch (RuntimeException e) {
            raw = null;
        }
        return normalise(Arrays.asList((raw != null ? raw : defaults).split(",")));
    }

    private static Set<String> normalise(List<String> values) {
        if (values == null) {
            return Set.of();
        }
        return values.stream().filter(v -> v != null && !v.isBlank()).map(v -> v.trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Refuses the write when {@code candidate} carries a setting a
     * non-administrator may not author and {@code stored} — the version it
     * replaces, or null for a new resource — did not already carry exactly that
     * setting.
     * <p>
     * Both are judged as a redacted read shows them: a plaintext credential counts
     * as one whatever its value, so the answer depends only on what the caller can
     * read. A changed reference is still a change.
     *
     * @param kind
     *            what is being stored, for the message
     * @throws ForbiddenException
     *             403 with a JSON {@code error} naming what was refused
     */
    public void requireMayAuthor(Object candidate, Object stored, String kind) {
        if (!authorizationEnabled || candidate == null || callerIsAdmin()) {
            return;
        }
        Facts wanted = facts(candidate, true);
        if (wanted.isEmpty()) {
            return;
        }
        Facts allowed = stored == null ? new Facts() : facts(stored, true);
        if (wanted.ambiguous || allowed.ambiguous) {
            // An element id that occurs twice no longer names one element: nothing is
            // carried over by it, so a privileged setting needs an administrator.
            allowed = new Facts();
        }
        List<String> refused = new ArrayList<>();
        for (String fact : wanted.privileged) {
            if (!wanted.carriedOverBy(allowed, fact)) {
                refused.add(describe(fact));
            }
        }
        if (!refused.isEmpty()) {
            throw forbidden("This " + kind + " configuration sets " + String.join("; ", new TreeSet<>(refused))
                    + ". Only eddi-admin may create or change that — ask an administrator to save it. Other fields of a "
                    + "configuration an administrator stored stay editable.");
        }
    }

    /**
     * Whether {@link #requireMayAuthor} would refuse a <em>new</em> LLM
     * configuration whose task runs on {@code provider}, written by a caller who is
     * or is not an administrator. For code that writes such a configuration for
     * somebody (a sub-agent's setup) and can refuse up front instead of failing
     * half-way through.
     */
    public boolean refusesNewProvider(String provider, boolean callerIsAdmin) {
        if (!authorizationEnabled || callerIsAdmin || provider == null) {
            return false;
        }
        return restrictedProviders.contains(provider.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Whether the caller may not make a new document run on {@code model}, a model
     * of another document that theirs only names: it runs on a restricted provider
     * (or one given as a variable or template), so naming it spends the server's
     * identity just as writing it out would.
     */
    public boolean refusesNamedModel(Object model) {
        if (!authorizationEnabled || model == null || callerIsAdmin()) {
            return false;
        }
        return facts(model, true).privileged.stream().anyMatch(fact -> !fact.startsWith("log|"));
    }

    /**
     * As {@link #refusesNewProvider}, for a new configuration that turns content
     * logging on.
     */
    public boolean refusesNewContentLogging(boolean callerIsAdmin) {
        return authorizationEnabled && !callerIsAdmin && !contentLoggingEditorsAllowed;
    }

    /**
     * What a document asks for that needs an administrator, each bound to the
     * element (task, step) that sets it.
     */
    private static final class Facts {
        private final Set<String> privileged = new TreeSet<>();
        /** How often each was found; see {@link #carriedOverBy}. */
        private final Map<String, Integer> found = new HashMap<>();
        /** Whether some array carries the same element id twice. */
        private boolean ambiguous;
        /** The restricted chat providers, with the parameters that point them. */
        private final List<ProviderPointing> chatPointing = new ArrayList<>();

        void add(String fact) {
            privileged.add(fact);
            found.merge(fact, 1, Integer::sum);
        }

        /**
         * Whether {@code stored} already had {@code fact}. A workflow step has no
         * identity of its own ({@link #stepKey}), so there the same setting must not
         * occur more often than it did: a step that only moved keeps it, a second one
         * is new.
         */
        boolean carriedOverBy(Facts stored, String fact) {
            return stored.privileged.contains(fact)
                    && (!fact.contains(AT + WORKFLOW_STEPS + "[") || found.get(fact) <= stored.found.get(fact));
        }

        void provider(String provider, Map<String, String> pointing, String path, boolean chat) {
            add("provider|" + provider + "|" + encode(pointing) + AT + path);
            if (chat) {
                chatPointing.add(new ProviderPointing(provider, pointing));
            }
        }

        boolean isEmpty() {
            return privileged.isEmpty();
        }
    }

    /**
     * What every refusal of a restricted provider pointed by an editor's variable
     * says. A wrapper that quotes only the message (a cascade listing its failed
     * steps) is recognised by it, so the text is told by audience there too.
     */
    public static final String STEERED = "is read from a global variable that is not reserved for administrators";

    /**
     * A restricted chat provider somewhere in a document, and the parameters that
     * point it, as written.
     */
    public record ProviderPointing(String provider, Map<String, String> parameters) {
    }

    /**
     * Every restricted chat provider {@code document} names, found by the scan the
     * authoring check uses: a cascade step counts with the parameters it merges,
     * and the models that inherit a restricted task's provider count too. Asks
     * nobody's permission; for the startup check.
     */
    public List<ProviderPointing> restrictedChatPointing(Object document) {
        return List.copyOf(facts(document).chatPointing);
    }

    Facts facts(Object document) {
        return facts(document, false);
    }

    private Facts facts(Object document, boolean redacted) {
        JsonNode tree;
        try {
            String json = document instanceof String text ? text : jsonSerialization.serialize(document);
            tree = TREE_MAPPER.readTree(redacted ? ConfigSecretRedactor.redactJson(json, Set.of()) : json);
        } catch (Exception e) {
            // Not inspectable means not provably harmless.
            Facts unknown = new Facts();
            unknown.add("unreadable|");
            return unknown;
        }
        Facts facts = new Facts();
        walk(tree, "", facts);
        return facts;
    }

    private void walk(JsonNode node, String path, Facts facts) {
        if (node == null) {
            return;
        }
        if (node.isArray()) {
            Set<String> ids = new HashSet<>();
            for (JsonNode element : node) {
                JsonNode id = element != null && element.isObject() ? element.get("id") : null;
                if (id != null && id.isTextual() && !id.asText().isBlank() && !ids.add(id.asText().trim())) {
                    facts.ambiguous = true;
                }
            }
            boolean workflowSteps = WORKFLOW_STEPS.equals(path);
            int index = 0;
            for (JsonNode element : node) {
                if (workflowSteps) {
                    walk(element, path + "[" + stepKey(element) + "]", facts);
                    continue;
                }
                // An element keeps its identity in the path — its "id" where it has one
                // (an LLM task), its position otherwise — so a setting approved on one
                // task cannot be moved to another.
                walk(element, path + "[" + elementKey(element, index++) + "]", facts);
            }
            return;
        }
        if (!node.isObject()) {
            return;
        }
        inspect(node, path, facts);
        inspectCascadeSteps(node, path, facts);
        inspectInheritingModels(node, path, facts);
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            walk(field.getValue(), path + "/" + field.getKey(), facts);
        }
    }

    /**
     * An array element's identity in a fact's path: its {@code id} where it has
     * one. Without an id, its position <em>and</em> a digest of its whole content:
     * position alone let an editor remove an approved id-less task and move another
     * into its slot with the approved setting switched on. So an id-less element
     * carries a privileged setting over only while it is unchanged — an unchanged
     * save still passes; any edit to such an element needs an administrator.
     * "Unchanged" is judged on the content, not its spelling: object members are
     * digested in key order ({@link #canonical}), so a client that writes the same
     * object with its keys in another order keeps the approval. Array order and
     * every value still count.
     */
    static String elementKey(JsonNode element, int index) {
        JsonNode id = element != null && element.isObject() ? element.get("id") : null;
        if (id != null && id.isTextual() && !id.asText().isBlank()) {
            // Encoded, so an id cannot spell out the rest of another element's path
            // ("a]/modelCascade/steps[0#…") — URL encoding is injective and leaves no
            // '[', ']', '/', '#' or '|' in it.
            return "id=" + URLEncoder.encode(id.asText().trim(), StandardCharsets.UTF_8);
        }
        return index + "#" + digest(element == null ? "" : canonical(element).toString());
    }

    /** Where a workflow document lists its steps. */
    private static final String WORKFLOW_STEPS = "/workflowSteps";

    /**
     * A workflow step in a fact's path: its type. A step has no {@code id}; its
     * place changes when another step is added before it, and the digest of
     * {@link #elementKey} would count every edit to a parser step (a dictionary
     * moved to its new version by a cascade, say) as a change of the restricted
     * setting in its {@code semanticFallback}. The fact names the provider with
     * everything that points it, and {@link Facts#carriedOverBy} counts how often
     * it occurs, so another step of the type can take it over but not add to it.
     */
    private static String stepKey(JsonNode step) {
        JsonNode type = step != null && step.isObject() ? step.get("type") : null;
        return "step=" + (type != null && type.isTextual() ? URLEncoder.encode(type.asText().trim(), StandardCharsets.UTF_8) : "");
    }

    /**
     * {@code node} with the members of every object, at any depth, in key order;
     * arrays keep their order.
     */
    static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            ObjectNode sorted = TREE_MAPPER.createObjectNode();
            Map<String, JsonNode> members = new TreeMap<>();
            node.fields().forEachRemaining(field -> members.put(field.getKey(), field.getValue()));
            members.forEach((key, value) -> sorted.set(key, canonical(value)));
            return sorted;
        }
        if (node.isArray()) {
            ArrayNode copy = TREE_MAPPER.createArrayNode();
            node.forEach(element -> copy.add(canonical(element)));
            return copy;
        }
        return node;
    }

    private static String digest(String content) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            // Every JVM ships SHA-256; without it, an id-less element carries nothing.
            return "undigested-" + System.identityHashCode(content);
        }
    }

    /**
     * A cascade step runs on its own {@code type}, or on the task's when it names
     * none, with the task's parameters overlaid by its own
     * ({@code CascadingModelExecutor.resolveStepModel}). Judged on that effective
     * provider and those effective parameters: otherwise an untyped step under a
     * Bedrock task could re-point its model, or a Bedrock step could inherit a
     * changed model name from its task, unseen. The same holds for the Jlama paths,
     * judged whenever the effective provider is Jlama, restricted or not.
     * <p>
     * Which task parameters reach the step follows the runtime merge
     * ({@code CascadingModelExecutor.mergeParams}): a step of the task's own
     * provider inherits all of them, a step of another provider only those
     * {@link CascadeCredentialPolicy#mayCrossProviders} lets through (the model
     * name among them, never an endpoint or a credential). While either type is a
     * variable or template, which provider it names is unknown here, so the step is
     * judged on all of them. A step whose provider is a variable or template is
     * judged for the Jlama paths too, since it may resolve to Jlama.
     */
    private void inspectCascadeSteps(JsonNode task, String path, Facts facts) {
        JsonNode cascade = task.get("modelCascade");
        JsonNode steps = cascade != null && cascade.isObject() ? cascade.get("steps") : null;
        if (steps == null || !steps.isArray()) {
            return;
        }
        JsonNode taskType = task.get("type");
        String taskProvider = taskType != null && taskType.isTextual() ? taskType.asText().trim().toLowerCase(Locale.ROOT) : null;
        Map<String, String> taskSettings = settingsOf(task);
        int index = 0;
        for (JsonNode step : steps) {
            // The same path the walk gives the step itself, so its fact is bound to it.
            String stepPath = path + "/modelCascade/steps[" + elementKey(step, index++) + "]";
            if (step == null || !step.isObject()) {
                continue;
            }
            JsonNode stepType = step.get("type");
            String provider = stepType != null && stepType.isTextual() && !stepType.asText().isBlank()
                    ? stepType.asText().trim().toLowerCase(Locale.ROOT)
                    : taskProvider;
            if (provider == null) {
                continue;
            }
            String ownType = stepType != null && stepType.isTextual() && !stepType.asText().isBlank() ? stepType.asText() : null;
            boolean typesKnown = !isIndirect(taskProvider) && !isIndirect(ownType);
            boolean inheritsAll = !typesKnown || CascadeCredentialPolicy.sameProvider(taskProvider, ownType);
            Map<String, String> effective = new TreeMap<>();
            taskSettings.forEach((key, value) -> {
                if (inheritsAll || CascadeCredentialPolicy.mayCrossProviders(key)) {
                    effective.put(key, value);
                }
            });
            JsonNode parameters = step.get("parameters");
            if (parameters != null && parameters.isObject()) {
                scalars(parameters, effective);
            }
            if (JLAMA.equals(provider) || isIndirect(provider)) {
                // Before the restriction filter: Jlama is unrestricted by default, and an
                // untyped step under a Jlama task (or a Jlama step under another task)
                // runs on the paths it merges from both, which inspect() sees on neither.
                jlamaPaths(effective, stepPath, facts);
            }
            if (!restrictedProviders.contains(provider)) {
                continue;
            }
            facts.provider(provider, pointing(effective), stepPath, true);
        }
    }

    /**
     * Two models of an LLM task run on the task's own provider and credentials with
     * only the model swapped: {@code toolResponseLimits.summarizerModel}
     * ({@code ToolResponseTruncator}) and the model of a
     * {@code conversationSummary} that names no provider of its own
     * ({@code LlmTask.resolveEffectiveSummaryConfig}). Neither object names a
     * provider, so the scan above would let an editor add either to an
     * administrator's Bedrock task and run any model on the server's account. On a
     * restricted task each is a fact of its own, bound to the task.
     */
    private void inspectInheritingModels(JsonNode task, String path, Facts facts) {
        JsonNode taskType = task.get("type");
        String provider = taskType != null && taskType.isTextual() ? taskType.asText().trim().toLowerCase(Locale.ROOT) : null;
        if (provider == null || !restrictedProviders.contains(provider)) {
            return;
        }
        JsonNode limits = task.get("toolResponseLimits");
        JsonNode summarizerModel = limits != null && limits.isObject() ? limits.get("summarizerModel") : null;
        if (summarizerModel != null && summarizerModel.isValueNode() && !summarizerModel.isNull()
                && !summarizerModel.asText().isBlank()) {
            facts.provider(provider, Map.of("summarizerModel", summarizerModel.asText()), path + "/toolResponseLimits", true);
        }
        JsonNode summary = task.get("conversationSummary");
        if (summary != null && summary.isObject()) {
            JsonNode own = summary.get("llmProvider");
            boolean inherits = own == null || own.isNull() || (own.isValueNode() && own.asText().isBlank());
            Map<String, String> pointing = pointing(settingsOf(summary));
            if (inherits && !pointing.isEmpty()) {
                facts.provider(provider, pointing, path + "/conversationSummary", true);
            }
        }
    }

    /** Separates a fact's value from the path of the element that sets it. */
    private static final String AT = " @ ";

    /**
     * A fact's settings as one unambiguous string: a JSON object, keys sorted, keys
     * and values escaped. A map's display text ({@code {a=1, b=2}}) is not: a value
     * holding {@code ", b=2"} reads the same as a second entry, so an editor could
     * spell an approved fact with a different setting.
     */
    static String encode(Map<String, String> settings) {
        ObjectNode object = TREE_MAPPER.createObjectNode();
        new TreeMap<>(settings).forEach((key, value) -> object.put(key, value));
        return object.toString();
    }

    /**
     * Whether a parameter of this name points a provider somewhere: its model,
     * region, endpoint, profile, deployment, credential or guardrail.
     */
    public static boolean isPointing(String parameter) {
        String lower = parameter.toLowerCase(Locale.ROOT);
        return POINTING_HINTS.stream().anyMatch(lower::contains);
    }

    private static Map<String, String> pointing(Map<String, String> settings) {
        Map<String, String> pointing = new TreeMap<>();
        settings.forEach((key, value) -> {
            if (isPointing(key)) {
                pointing.put(key, value);
            }
        });
        return pointing;
    }

    /**
     * One object: is it a restricted provider, does it turn on logging, does it set
     * a Jlama path.
     */
    private void inspect(JsonNode node, String path, Facts facts) {
        Map<String, String> settings = settingsOf(node);
        String provider = providerOf(node);

        // A provider field that is not a plain literal: the runtime expands ${vars:...}
        // in an LLM task's, cascade step's and judge's type, so "${vars:p}" could name
        // a restricted provider the scan above never sees. A template ("{...}") is
        // refused the same way — no provider ever needs one.
        boolean indirectProvider = false;
        for (String field : INDIRECTION_FIELDS) {
            JsonNode value = node.get(field);
            // "type" is a generic field name: it counts only on an object that also
            // carries model parameters (an LLM task, a cascade step, a judge), or on
            // a cascade's judge or step, which is a model specification without them.
            boolean modelSpec = !"type".equals(field) || node.has("parameters") || isModelSpecPath(path);
            if (modelSpec && value != null && value.isTextual() && isIndirect(value.asText())) {
                facts.add("indirect|" + field + "|" + value.asText().trim() + AT + path);
                indirectProvider = true;
            }
        }
        if (indirectProvider && !JLAMA.equals(provider)) {
            // The variable may resolve to Jlama (unrestricted where an operator took it
            // off the list), whose paths the indirect fact above does not cover: that
            // fact names the reference, not the path, so a carried-over reference
            // would otherwise let an editor change the path freely.
            jlamaPaths(settings, path, facts);
        }

        if (!contentLoggingEditorsAllowed) {
            for (String flag : LOG_FLAGS) {
                // With its value: "${vars:debug}" resolving to false and "true" are not
                // the same setting, although both count as on.
                for (String value : Arrays.asList(settings.get(flag), settings.get(SHADOWED + flag))) {
                    if (isOn(value)) {
                        facts.add("log|" + flag + "|" + value.trim() + AT + path);
                    }
                }
            }
        }
        if (provider == null) {
            return;
        }
        if (JLAMA.equals(provider)) {
            jlamaPaths(settings, path, facts);
        }
        if (isRestricted(node, provider)) {
            facts.provider(provider, pointing(settings), path, !isEmbedding(node, provider));
        }
    }

    /**
     * Whether {@code path} is a cascade's judge model or one of its steps: the
     * runtime builds a model from its {@code type} whether or not it carries a
     * {@code parameters} map.
     */
    private static boolean isModelSpecPath(String path) {
        return path.endsWith("/modelCascade/judgeModel") || CASCADE_STEP_PATH.matcher(path).matches();
    }

    private static final Pattern CASCADE_STEP_PATH = Pattern.compile(".*/modelCascade/steps\\[[^/]*\\]");

    /**
     * A Jlama model path outside the configured base directory (or any path, when
     * none is configured) needs an administrator, bound to the element that runs on
     * it.
     */
    private void jlamaPaths(Map<String, String> settings, String path, Facts facts) {
        for (String key : JLAMA_PATHS) {
            String value = settings.get(key);
            if (value == null || value.isBlank()) {
                continue;
            }
            boolean inside = jlamaBase.isPresent() && JlamaModelDirectory.confine(value, jlamaBase.get()).isPresent();
            if (!inside) {
                facts.add("jlama-path|" + key + "|" + value.trim() + AT + path);
            }
        }
    }

    private boolean isRestricted(JsonNode node, String provider) {
        return (isEmbedding(node, provider) ? restrictedEmbeddingProviders : restrictedProviders).contains(provider);
    }

    /** Whether {@code provider} is what this object embeds with. */
    private static boolean isEmbedding(JsonNode node, String provider) {
        JsonNode embedding = node.get(EMBEDDING_PROVIDER_FIELD);
        return embedding != null && embedding.isTextual() && provider.equals(embedding.asText().trim().toLowerCase(Locale.ROOT));
    }

    /** The restricted or Jlama provider this object names, lower-cased, or null. */
    private String providerOf(JsonNode node) {
        JsonNode embedding = node.get(EMBEDDING_PROVIDER_FIELD);
        if (embedding != null && embedding.isTextual()) {
            String value = embedding.asText().trim().toLowerCase(Locale.ROOT);
            if (restrictedEmbeddingProviders.contains(value)) {
                return value;
            }
        }
        for (String field : PROVIDER_FIELDS) {
            JsonNode value = node.get(field);
            if (value != null && value.isTextual()) {
                String name = value.asText().trim().toLowerCase(Locale.ROOT);
                if (restrictedProviders.contains(name) || JLAMA.equals(name)) {
                    return name;
                }
            }
        }
        return null;
    }

    /**
     * Prefixes the key of an object's own scalar that a parameter of the same name
     * shadows in {@link #settingsOf}.
     */
    static final String SHADOWED = "^";

    /**
     * The object's own scalar fields plus those of its parameter maps, a parameter
     * winning over an own field of the same name. The own field is kept too, as
     * {@value #SHADOWED}{@code name}, when the two differ: which one the runtime
     * uses depends on the object — an agent's Dream settings and a group's
     * consolidation settings select the model by the top-level {@code llmModel},
     * whatever their {@code parameters} say ({@code SummarizationService}) — so a
     * parameter must not mask a changed top-level selector.
     */
    private static Map<String, String> settingsOf(JsonNode node) {
        Map<String, String> own = new TreeMap<>();
        scalars(node, own);
        Map<String, String> settings = new TreeMap<>(own);
        for (String field : PARAMETER_FIELDS) {
            JsonNode parameters = node.get(field);
            if (parameters != null && parameters.isObject()) {
                scalars(parameters, settings);
            }
        }
        own.forEach((key, value) -> {
            if (!value.equals(settings.get(key))) {
                settings.put(SHADOWED + key, value);
            }
        });
        return settings;
    }

    private static void scalars(JsonNode node, Map<String, String> into) {
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            if (field.getValue().isValueNode() && !field.getValue().isNull()) {
                into.put(escapeKey(field.getKey()), field.getValue().asText());
            }
        }
    }

    /**
     * A document's own key as it goes into a settings map: one that starts with
     * {@value #SHADOWED} or {@value #ESCAPE} gets a leading {@value #ESCAPE}, so
     * only {@link #settingsOf} writes a key starting with {@value #SHADOWED} —
     * otherwise a parameter named {@code ^llmModel} could spell the record of a
     * shadowed top-level model and hide its change.
     */
    static String escapeKey(String key) {
        return key.startsWith(SHADOWED) || key.startsWith(ESCAPE) ? ESCAPE + key : key;
    }

    /** See {@link #escapeKey}. */
    static final String ESCAPE = "~";

    /**
     * Whether a logging flag is on. Anything but an explicit {@code false} counts —
     * a template such as {@code {properties.debug}} can render {@code true}.
     */
    private static boolean isOn(String value) {
        return value != null && !value.isBlank() && !"false".equalsIgnoreCase(value.trim());
    }

    private String describe(String fact) {
        String[] parts = fact.split("\\|", 3);
        return switch (parts[0]) {
            case "log" -> "content logging ('" + parts[1] + "'; " + CONTENT_LOGGING_EDITORS_PROPERTY + ")";
            case "jlama-path" -> "the Jlama path '" + parts[1] + "'" + (jlamaBase.isPresent()
                    ? " outside " + JlamaModelDirectory.PROPERTY
                    : " (set " + JlamaModelDirectory.PROPERTY + " to let editors choose paths under it)");
            case "indirect" -> "a provider '" + parts[1] + "' given as a variable or template ('" + (parts.length > 2 ? parts[2] : "")
                    + "'), which could resolve to a restricted provider — name the provider literally";
            case "provider" -> "the restricted provider '" + parts[1] + "' or its model, location or credentials ("
                    + RESTRICTED_PROVIDERS_PROPERTY + ", " + RESTRICTED_EMBEDDING_PROVIDERS_PROPERTY + ")";
            default -> "a document that could not be inspected";
        };
    }

    private boolean callerIsAdmin() {
        try {
            return identity != null && !identity.isAnonymous() && identity.hasRole("eddi-admin");
        } catch (RuntimeException outsideARequest) {
            // No request context, so no administrator to vouch for the setting.
            return false;
        }
    }

    private static ForbiddenException forbidden(String message) {
        return new ForbiddenException(message, Response.status(Response.Status.FORBIDDEN)
                .entity(Map.of("error", message))
                .type(MediaType.APPLICATION_JSON)
                .build());
    }
}
