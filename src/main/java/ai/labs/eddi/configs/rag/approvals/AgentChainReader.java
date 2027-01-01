/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.rag.model.ChangeableReferences;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.rag.approvals.Marked.Mark;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.PersistenceMapper;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.modules.apicalls.impl.ApiCallExecutor;
import ai.labs.eddi.modules.llm.impl.ModelDestinations;
import ai.labs.eddi.modules.llm.impl.builder.ModelParameterCatalog;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.utils.EndpointParameters;
import ai.labs.eddi.utils.RestUtilities;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.introspect.Annotated;
import com.fasterxml.jackson.databind.introspect.AnnotatedClass;
import com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;

import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Reads everything one agent version runs: its digest, what in it could change
 * without a new version, which prompt snippets and global variables it names,
 * and which servers.
 *
 * <p>
 * <b>What counts.</b> The agent, its workflows, and every configuration any of
 * them names by a versioned reference, whichever field holds it. A reference is
 * replaced by the type and id it names, the rest of its text without the
 * version, and the content behind it, so a new version with the same content is
 * the same. Left out is what the stores write themselves and what only
 * describes the agent. A knowledge base with audience {@code OWNER} counts by
 * its id: only its owner can change it. An agent or a group counts by its
 * reference: it runs what it runs in a conversation of its own, in which no
 * personal knowledge base answers.
 *
 * <p>
 * Read below the REST layer, as the engine reads it, and never partly: what
 * cannot be read is a {@link ChainUnreadableException}.
 */
@ApplicationScoped
public class AgentChainReader {

    /**
     * Changed together with what the digest covers or how it is written. Every
     * approval then has to be given once more.
     */
    static final String SCHEME = "v1:";

    /** More than any real agent has; ends a reference that leads nowhere. */
    private static final int MAX_CONFIGURATIONS = 2_000;

    /**
     * Configurations that name one the next, the workflow included; a real agent
     * has two or three. With {@link #MAX_LEVELS} it bounds every recursion here to
     * a small part of a thread's stack.
     */
    private static final int MAX_IN_A_ROW = 10;
    /** Objects and lists inside one another, in one configuration. */
    private static final int MAX_LEVELS = 100;

    private static final String AGENT = "ai.labs.agent";
    private static final String WORKFLOW = "ai.labs.workflow";
    private static final String LLM = "ai.labs.llm";
    private static final String RAG = "ai.labs.rag";
    private static final String API_CALLS = "ai.labs.httpcalls";
    private static final String MCP_CALLS = "ai.labs.mcpcalls";

    /** The types the engine loads by reference, by every name they go by. */
    private static final Map<String, String> TYPES = Map.ofEntries(Map.entry(WORKFLOW, WORKFLOW), Map.entry("ai.labs.parser", "ai.labs.parser"),
            Map.entry("ai.labs.regulardictionary", "ai.labs.dictionary"), Map.entry("ai.labs.dictionary", "ai.labs.dictionary"),
            Map.entry("ai.labs.behavior", "ai.labs.rules"), Map.entry("ai.labs.rules", "ai.labs.rules"), Map.entry(API_CALLS, API_CALLS),
            Map.entry("ai.labs.apicalls", API_CALLS), Map.entry(LLM, LLM), Map.entry("ai.labs.output", "ai.labs.output"),
            Map.entry("ai.labs.property", "ai.labs.property"), Map.entry(MCP_CALLS, MCP_CALLS), Map.entry(RAG, RAG));

    /** Written by the store, or shown to people and read by nothing that runs. */
    private static final Set<String> NOT_RUN = Set.of("identity", "compatibilityGeneration", "callerTokenAuthor", "savedBy", "description",
            "listed", "appearance");
    private static final Set<String> WRITER_FIELDS = Set.of("callerTokenAuthor", "savedBy");

    private static final String PARAMETERS = "parameters";
    /** {@code LlmTask}'s prompt parameters: templates that go to the model. */
    private static final Set<String> PROMPT_PARAMETERS = Set.of("systemMessage", "prompt", "emptyInputPrompt");
    private static final Set<String> ADDRESS_PARAMETERS = Set.of("region", "location", "serverName", "projectId",
            "organizationId", "publisher", "compartmentId", "customHeaders", "customQueryParams", "api");
    private static final Set<String> TOOL_FIELDS = Set.of("tools", "enableBuiltInTools", "enableHttpCallTools", "enableMcpCallTools",
            "builtInToolsWhitelist", "mcpServers", "a2aAgents", "agentOps", "teamHandoff", "toolApprovals");
    /** Fields that hold a server's address, in any configuration. */
    private static final Set<String> ADDRESS_FIELDS = Set.of("targetServerUrl", "mcpServerUrl", "url");

    private final Provider<IAgentStore> agentStore;
    private final Provider<IWorkflowStore> workflowStore;
    private final Provider<IResourceClientLibrary> resourceClientLibrary;
    private final Provider<ModelDestinations> models;
    private final ObjectMapper mapper;

    @Inject
    public AgentChainReader(Provider<IAgentStore> agentStore, Provider<IWorkflowStore> workflowStore,
            Provider<IResourceClientLibrary> resourceClientLibrary, Provider<ModelDestinations> models, @PersistenceMapper ObjectMapper mapper) {
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.resourceClientLibrary = resourceClientLibrary;
        this.models = models;
        this.mapper = mapper.copy();
        this.mapper.getFactory().setStreamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(MAX_LEVELS).build());
        // A null in a map counts; for the properties of a class OnlyWhatWasSet decides.
        this.mapper.setDefaultPropertyInclusion(JsonInclude.Include.ALWAYS);
        this.mapper.setAnnotationIntrospector(new OnlyWhatWasSet());
    }

    /**
     * Leaves out a property that holds its class's default, so that a setting a
     * later release adds changes no digest until somebody uses it. An explicit
     * value other than the default is kept, null, zero and empty included.
     */
    private static final class OnlyWhatWasSet extends JacksonAnnotationIntrospector {

        private static final long serialVersionUID = 1L;

        @Override
        public JsonInclude.Value findPropertyInclusion(Annotated annotated) {
            if (annotated instanceof AnnotatedClass type) {
                JsonInclude.Include include = hasDefaults(type.getRawType()) ? JsonInclude.Include.NON_DEFAULT : JsonInclude.Include.NON_NULL;
                return JsonInclude.Value.construct(include, JsonInclude.Include.ALWAYS);
            }
            return super.findPropertyInclusion(annotated);
        }

        private static boolean hasDefaults(Class<?> type) {
            if (type.isRecord() || type.isInterface() || Modifier.isAbstract(type.getModifiers())) {
                return false;
            }
            try {
                type.getDeclaredConstructor();
                return true;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    }

    /** One configuration of the chain, as it was read. */
    record Document(String type, String id, int version, Object tree, boolean byId) {

        Document withTree(Object other) {
            return new Document(type, id, version, other, byId);
        }

        Part part() {
            return new Part(type, id, version);
        }
    }

    /**
     * One configuration of the chain, for a message to a person.
     *
     * @param type
     *            as in its reference, {@code ai.labs.llm} for example
     */
    public record Part(String type, String id, int version) {
    }

    /** Why a chain could do something else later without a new version. */
    public enum Changeable {
        /** It reads global variables or prompt snippets without saying which. */
        UNNAMED_VALUE,
        /** A model setting or an address names one that does not exist. */
        MISSING_VALUE,
        /** A model setting or an address is filled in from the conversation. */
        FILLED_IN,
        /** It names a configuration without a version, and so its newest one. */
        NEWEST_VERSION
    }

    /**
     * What stands in the way of an approval.
     *
     * @param setting
     *            the setting that is filled in, the address of the configuration
     *            named without a version, the snippet or variable that is missing,
     *            or the expression that does not say which it reads
     */
    public record Obstacle(Part where, Changeable why, String setting) {
    }

    /**
     * A server or model the agent names.
     *
     * @param kind
     *            {@code MODEL}, {@code API}, {@code MCP}, {@code AGENT} or
     *            {@code BUILT_IN_TOOLS}
     * @param name
     *            for a model its provider and name; for built-in tools which ones,
     *            null for all of them; else null
     * @param address
     *            the host, or null when it cannot be told or there is none
     * @param settings
     *            for a model, what else decides where the text is processed
     * @param ignored
     *            for a model, the parameters that name an address or a model and
     *            that its provider does not use
     */
    public record Destination(String kind, String name, String address, List<String> settings, List<String> ignored) {

        Destination(String kind, String name, String address) {
            this(kind, name, address, List.of(), List.of());
        }
    }

    /**
     * What one agent version amounts to, with what the prompt snippets and global
     * variables it names hold.
     *
     * @param obstacle
     *            the first thing that keeps it from being approved, or null
     * @param personalKnowledgeBases
     *            the ids of the knowledge bases with audience {@code OWNER} it
     *            names
     */
    public record AgentChain(AgentChainDigest digest, Obstacle obstacle, List<Destination> destinations, Set<String> personalKnowledgeBases) {
    }

    /**
     * @throws ChainUnreadableException
     *             when any part cannot be read
     */
    AgentContent read(String agentId, int version) {
        ReadBudget budget = new ReadBudget();
        Walk walk = new Walk(budget);
        Document document = walk.agent(agentId, version);
        Object agent = document.tree();
        String content = walk.contentOf(agent);
        List<Document> all = new ArrayList<>();
        all.add(document);
        all.addAll(walk.documents.values());
        Obstacle obstacle = null;
        Set<NamedValue> names = new LinkedHashSet<>();
        List<Document> written = new ArrayList<>();
        List<AgentContent.Settings> settings = new ArrayList<>();
        for (Document part : all) {
            if (RAG.equals(part.type())) {
                // A shared knowledge base is asked the user's question, not told what this one
                // answered; a personal one has its own rule (KnowledgeBaseAudience).
                continue;
            }
            NamedValueReferences references = NamedValueReferences.in(part.tree(), budget);
            names.addAll(references.names());
            if (LLM.equals(part.type())) {
                addPresets(part.tree(), names);
            }
            // Its prompts can be long and name no server, so only the rest is kept.
            Document rest = references.names().isEmpty() ? part : part.withTree(withoutPrompts(part.tree()));
            Set<NamedValue> inSettings = rest.tree().equals(part.tree())
                    ? references.names()
                    : NamedValueReferences.in(rest.tree(), budget).names();
            boolean variable = !inSettings.isEmpty();
            if (variable) {
                settings.add(new AgentContent.Settings(rest, inSettings));
            } else {
                written.add(rest);
            }
            if (obstacle == null) {
                obstacle = obstacleIn(part, references, all, !variable);
            }
        }
        return new AgentContent(content, walk.parts(agent), names, obstacle, destinationsIn(written), settings, personalKnowledgeBasesIn(all),
                this::destinationsIn);
    }

    /**
     * Whether a workflow of this agent version has a personal knowledge base as a
     * step: only then can one be searched. Reads the agent, its workflows and the
     * knowledge bases, not the rest.
     *
     * @throws ChainUnreadableException
     *             when one of those cannot be read
     */
    boolean searchesPersonalKnowledgeBase(String agentId, int version) {
        Walk walk = new Walk(new ReadBudget());
        for (Reference workflow : referencesIn(walk.agent(agentId, version).tree())) {
            if (!WORKFLOW.equals(workflow.type())) {
                continue;
            }
            for (Reference step : referencesIn(walk.documentAt(workflow).tree())) {
                if (RAG.equals(step.type()) && walk.documentAt(step).byId()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The snippets that take the place of a built-in counterweight text when they
     * exist, by both spellings ({@code CounterweightService}). A strict one is
     * cautious in a scheduled conversation.
     */
    private static void addPresets(Object node, Set<NamedValue> names) {
        if (node instanceof List<?> list) {
            list.forEach(element -> addPresets(element, names));
        } else if (node instanceof Map<?, ?> map) {
            if (map.get("counterweight") instanceof Map<?, ?> counterweight && Boolean.TRUE.equals(counterweight.get("enabled"))
                    && !(counterweight.get("customInstructions") instanceof List<?> own && !own.isEmpty())) {
                String level = String.valueOf(counterweight.get("level")).toLowerCase(Locale.ROOT);
                if ("strict".equals(level)) {
                    names.add(NamedValue.snippet("counterweight_strict"));
                    names.add(NamedValue.snippet("counterweight-strict"));
                }
                if ("strict".equals(level) || "cautious".equals(level)) {
                    names.add(NamedValue.snippet("counterweight_cautious"));
                    names.add(NamedValue.snippet("counterweight-cautious"));
                }
            }
            map.values().forEach(value -> addPresets(value, names));
        }
    }

    private static Object withoutPrompts(Object node) {
        return switch (node) {
            case Map<?, ?> map -> {
                Map<Object, Object> copy = new LinkedHashMap<>();
                map.forEach((key, value) -> {
                    if (PARAMETERS.equals(key) && value instanceof Map<?, ?> parameters) {
                        Map<Object, Object> kept = new LinkedHashMap<>(parameters);
                        kept.keySet().removeAll(PROMPT_PARAMETERS);
                        copy.put(key, kept);
                    } else {
                        copy.put(key, withoutPrompts(value));
                    }
                });
                yield copy;
            }
            case List<?> list -> {
                List<Object> copy = new ArrayList<>();
                list.forEach(element -> copy.add(withoutPrompts(element)));
                yield copy;
            }
            case null, default -> node;
        };
    }

    /** Follows the references of one chain; used once. */
    private final class Walk {

        /** In the order they were met. */
        private final Map<Part, Document> documents = new LinkedHashMap<>();
        private final Map<Part, String> digests = new HashMap<>();
        private final Set<Part> open = new LinkedHashSet<>();
        /** Which configuration each reference led to, by the order they were met. */
        private final List<Object> ledTo = new ArrayList<>();
        private final Map<Part, Integer> numbers = new HashMap<>();
        private final ReadBudget budget;
        /** Everything named so far, read or not. */
        private final Set<Part> named = new HashSet<>();
        private boolean circle;

        private Walk(ReadBudget budget) {
            this.budget = budget;
        }

        private Document agent(String agentId, int version) {
            Object tree;
            try {
                tree = tree(agentStore.get().read(agentId, version), NOT_RUN, new Part(AGENT, agentId, version), budget);
            } catch (ChainUnreadableException e) {
                throw e;
            } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException | RuntimeException e) {
                throw unreadable(new Part(AGENT, agentId, version), e);
            }
            Document document = new Document(AGENT, agentId, version, tree, false);
            requireWorkflows(document);
            requireClearReferences(document);
            count(document);
            return document;
        }

        /** Before any of them is read. */
        private void count(Document document) {
            for (Reference reference : referencesIn(document.tree())) {
                named.add(new Part(reference.type(), reference.id(), reference.version()));
                if (named.size() > MAX_CONFIGURATIONS) {
                    throw new ChainUnreadableException("it names more than " + MAX_CONFIGURATIONS + " configurations", null);
                }
            }
        }

        /** Digest over everything the agent runs. */
        private String contentOf(Object agent) {
            String content = digestOf(agent);
            // Without a circle the content says it all, and equal configurations count as
            // equal whatever their versions.
            return circle ? hash(Marked.of(Mark.CIRCLE, content, ledTo)) : content;
        }

        /**
         * Whether a reference means whatever version is the newest. A personal
         * knowledge base counts by its id alone, so there it makes no difference.
         */
        private boolean follows(Reference reference) {
            return reference.version() <= 0 && !documentAt(reference).byId();
        }

        /** The tree with every reference replaced by what is behind it. */
        private Object resolved(Object node) {
            return switch (node) {
                case Map<?, ?> map -> {
                    // By key before anything is followed: the order in a document is the
                    // database's.
                    Map<String, Object> sorted = new TreeMap<>();
                    map.forEach((key, value) -> sorted.put(String.valueOf(key), value));
                    for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                        entry.setValue(resolved(entry.getValue()));
                    }
                    yield sorted;
                }
                case List<?> list -> {
                    List<Object> copy = new ArrayList<>();
                    for (Object element : list) {
                        copy.add(resolved(element));
                    }
                    yield copy;
                }
                case String text -> {
                    Reference reference = referenceIn(text);
                    if (reference == null) {
                        yield text;
                    }
                    Object behind = behind(reference);
                    // Told apart from one with a version: what it runs can change at any time.
                    yield Marked.of(Mark.REFERENCE, reference.type(), reference.id(), reference.rest(), follows(reference), behind);
                }
                case null, default -> node;
            };
        }

        private String digestOf(Object tree) {
            return hash(resolved(tree));
        }

        /** The digest of what a reference names, or what is said instead. */
        private Object behind(Reference reference) {
            Document document = documentAt(reference);
            if (document.byId()) {
                return Marked.of(Mark.BY_ID);
            }
            Part key = document.part();
            numbers.putIfAbsent(key, numbers.size());
            ledTo.add(numbers.get(key));
            String known = digests.get(key);
            if (known != null) {
                return known;
            }
            if (open.contains(key)) {
                circle = true;
                return Marked.of(Mark.OPEN);
            }
            if (open.size() >= MAX_IN_A_ROW) {
                throw new ChainUnreadableException("more than " + MAX_IN_A_ROW + " configurations name one the next. Let the agent's workflows name "
                        + "them directly", null);
            }
            open.add(key);
            String digest = digestOf(document.tree());
            open.remove(key);
            digests.put(key, digest);
            return digest;
        }

        private Document documentAt(Reference reference) {
            int version = reference.version() > 0 ? reference.version() : currentVersionOf(reference);
            Part key = new Part(reference.type(), reference.id(), version);
            Document known = documents.get(key);
            if (known != null) {
                return known;
            }
            Document document = load(reference, version, budget);
            if (!document.byId()) {
                count(document);
            }
            documents.put(key, document);
            return document;
        }

        /** Per part, a digest over what it covers. */
        private Map<ChainPart, String> parts(Object agent) {
            Map<ChainPart, List<Object>> content = new EnumMap<>(ChainPart.class);
            for (ChainPart part : ChainPart.values()) {
                content.put(part, new ArrayList<>());
            }
            if (agent instanceof Map<?, ?> map) {
                Map<Object, Object> settings = new HashMap<>(map);
                settings.remove("workflows");
                content.get(ChainPart.AGENT_SETTINGS).add(settings);
                content.get(ChainPart.WORKFLOW_STEPS).add(withoutVersions(map.get("workflows")));
            }
            for (Document document : documents.values()) {
                switch (document.type()) {
                    case WORKFLOW -> content.get(ChainPart.WORKFLOW_STEPS).add(withoutVersions(document.tree()));
                    case LLM -> addTasks(document.tree(), content);
                    case API_CALLS, MCP_CALLS -> content.get(ChainPart.TOOLS).add(withoutVersions(document.tree()));
                    case RAG -> content.get(ChainPart.KNOWLEDGE_BASES).add(document.byId() ? Marked.of(Mark.BY_ID, document.id()) : document.tree());
                    default -> content.get(ChainPart.STEP_CONTENT).add(withoutVersions(document.tree()));
                }
            }
            Map<ChainPart, String> digests = new EnumMap<>(ChainPart.class);
            content.forEach((part, value) -> digests.put(part, hash(value)));
            return digests;
        }
    }

    private static void addTasks(Object llm, Map<ChainPart, List<Object>> content) {
        if (!(llm instanceof Map<?, ?> map) || !(map.get("tasks") instanceof List<?> tasks)) {
            return;
        }
        for (Object entry : tasks) {
            if (!(entry instanceof Map<?, ?> task)) {
                continue;
            }
            Map<Object, Object> rest = new HashMap<>(task);
            Map<Object, Object> tools = new HashMap<>();
            for (String field : TOOL_FIELDS) {
                tools.put(field, rest.remove(field));
            }
            Map<Object, Object> prompt = new HashMap<>();
            Map<Object, Object> address = new HashMap<>();
            Map<Object, Object> model = new HashMap<>();
            model.put("type", rest.remove("type"));
            model.put("modelCascade", rest.remove("modelCascade"));
            if (rest.remove(PARAMETERS) instanceof Map<?, ?> parameters) {
                Map<Object, Object> others = new HashMap<>();
                parameters.forEach((name, value) -> {
                    Map<Object, Object> target = PROMPT_PARAMETERS.contains(name)
                            ? prompt
                            : ModelParameterCatalog.MODEL_KEYS.contains(name)
                                    ? model
                                    : ADDRESS_PARAMETERS.contains(name) || EndpointParameters.isEndpointKey(String.valueOf(name)) ? address : others;
                    target.put(name, value);
                });
                rest.put(PARAMETERS, others);
            }
            content.get(ChainPart.PROMPT).add(prompt);
            content.get(ChainPart.MODEL).add(model);
            content.get(ChainPart.MODEL_ADDRESS).add(address);
            content.get(ChainPart.TOOLS).add(tools);
            content.get(ChainPart.MODEL_SETTINGS).add(rest);
        }
    }

    /** References by type and id alone, so that a new version is no change. */
    private static Object withoutVersions(Object node) {
        return switch (node) {
            case Map<?, ?> map -> {
                Map<Object, Object> copy = new HashMap<>();
                map.forEach((key, value) -> copy.put(key, withoutVersions(value)));
                yield copy;
            }
            case List<?> list -> {
                List<Object> copy = new ArrayList<>();
                list.forEach(element -> copy.add(withoutVersions(element)));
                yield copy;
            }
            case String text -> {
                Reference reference = referenceIn(text);
                yield reference == null ? text : Marked.of(Mark.REFERENCE, reference.type(), reference.id(), reference.rest());
            }
            case null, default -> node;
        };
    }

    /**
     * A reference the engine follows.
     *
     * @param rest
     *            all it says besides the type and the version: in a prompt, it is
     *            text like any other
     */
    private record Reference(String type, String host, String path, String id, int version, List<Object> rest) {
    }

    private static List<Reference> referencesIn(Object node) {
        List<Reference> found = new ArrayList<>();
        addReferences(node, found);
        return found;
    }

    private static void addReferences(Object node, List<Reference> found) {
        switch (node) {
            case Map<?, ?> map -> map.values().forEach(value -> addReferences(value, found));
            case List<?> list -> list.forEach(value -> addReferences(value, found));
            case String text -> {
                Reference reference = referenceIn(text);
                if (reference != null) {
                    found.add(reference);
                }
            }
            case null, default -> {
                // Names nothing.
            }
        }
    }

    /**
     * The configuration a text names, or null. As the engine decides it: by host
     * and id, whatever the scheme and the length.
     *
     * @throws IllegalArgumentException
     *             when it names one, but not clearly which. Does not happen in a
     *             document that {@link #requireClearReferences} has passed
     */
    private static Reference referenceIn(String text) {
        String trimmed = text.trim();
        if (!trimmed.contains("//") || !trimmed.toLowerCase(Locale.ROOT).contains("ai.labs.")) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String host = uri.getHost() == null ? null : uri.getHost().toLowerCase(Locale.ROOT);
        String type = host == null ? null : TYPES.get(host);
        if (type == null) {
            return null;
        }
        IResourceStore.IResourceId named = RestUtilities.extractResourceId(uri);
        String id = named == null ? null : named.getId();
        // The engine takes the id and the version from the whole text in one place
        // (RestUtilities) and from the path and the query in others (WorkflowTraversal,
        // RagContextProvider). A reference counts only when all of them read the same.
        String inPath = lastSegmentOf(uri.getPath());
        if (id == null && !RestUtilities.isValidId(inPath)) {
            return null;
        }
        if (!inPath.equals(id) || versionsIn(uri.getQuery()) > 1) {
            throw new IllegalArgumentException("more than one id or version");
        }
        return new Reference(type, host, uri.getRawPath(), id, named.getVersion() == null ? 0 : named.getVersion(), restOf(uri));
    }

    private static List<Object> restOf(URI uri) {
        List<String> parameters = uri.getRawQuery() == null
                ? List.of()
                : Arrays.stream(uri.getRawQuery().split("&", -1)).filter(parameter -> !parameter.startsWith("version=")).toList();
        return Arrays.asList(uri.getScheme(), uri.getRawUserInfo(), uri.getPort(), uri.getRawPath(), parameters, uri.getRawFragment());
    }

    private static String lastSegmentOf(String path) {
        String text = path == null ? "" : path;
        String trimmed = text.endsWith("/") ? text.substring(0, text.length() - 1) : text;
        return trimmed.substring(trimmed.lastIndexOf('/') + 1);
    }

    private static long versionsIn(String query) {
        return query == null ? 0 : Arrays.stream(query.split("&")).filter(parameter -> parameter.startsWith("version=")).count();
    }

    /**
     * The engine runs whatever an agent lists as a workflow by its id alone; here
     * it has to say that it is one.
     */
    private static void requireWorkflows(Document agent) {
        if (!(agent.tree() instanceof Map<?, ?> map) || !(map.get("workflows") instanceof List<?> workflows)) {
            return;
        }
        for (Object workflow : workflows) {
            try {
                Reference reference = workflow instanceof String text ? referenceIn(text) : null;
                if (reference == null || !WORKFLOW.equals(reference.type())) {
                    throw unclear(agent, null);
                }
            } catch (IllegalArgumentException e) {
                throw unclear(agent, e);
            }
        }
    }

    private static void requireClearReferences(Document document) {
        try {
            withoutVersions(document.tree());
        } catch (IllegalArgumentException e) {
            throw unclear(document, e);
        }
    }

    /** Without quoting it: an address can carry a credential. */
    private static ChainUnreadableException unclear(Document document, Exception cause) {
        return new ChainUnreadableException(document.type() + " " + document.id() + " version " + document.version()
                + " names a configuration in another form than eddi://<type>/<store>/<kind>/<id>?version=<version>", cause);
    }

    private int currentVersionOf(Reference reference) {
        Part part = new Part(reference.type(), reference.id(), 0);
        try {
            IResourceStore.IResourceId current = WORKFLOW.equals(reference.type())
                    ? workflowStore.get().getCurrentResourceId(reference.id())
                    : resourceClientLibrary.get().getCurrentResourceId(uriOf(reference, 0));
            if (current == null || current.getVersion() == null) {
                throw unreadable(part, new IResourceStore.ResourceNotFoundException("it has no current version"));
            }
            return current.getVersion();
        } catch (ChainUnreadableException e) {
            throw e;
        } catch (Exception e) {
            throw unreadable(part, e);
        }
    }

    private Document load(Reference reference, int version, ReadBudget budget) {
        Document document;
        try {
            Object content = WORKFLOW.equals(reference.type())
                    ? workflowStore.get().read(reference.id(), version)
                    : resourceClientLibrary.get().getResource(uriOf(reference, version), Object.class);
            boolean byId = content instanceof RagConfiguration knowledgeBase && KnowledgeBaseAudience.isOwnerOnly(knowledgeBase);
            Object tree = tree(content, WORKFLOW.equals(reference.type()) ? WRITER_FIELDS : Set.of(),
                    new Part(reference.type(), reference.id(), version), budget);
            if (LLM.equals(reference.type())) {
                BareReferences.writeOut(tree);
            }
            document = new Document(reference.type(), reference.id(), version, tree, byId);
        } catch (ChainUnreadableException e) {
            throw e;
        } catch (Exception e) {
            // Exception, not the declared ones: the library rethrows the stores' checked
            // exceptions undeclared.
            throw unreadable(new Part(reference.type(), reference.id(), version), e);
        }
        if (!document.byId()) {
            requireClearReferences(document);
        }
        return document;
    }

    private static URI uriOf(Reference reference, int version) {
        return URI.create("eddi://" + reference.host() + "/store/configurations/" + reference.id() + (version > 0 ? "?version=" + version : ""));
    }

    private Object tree(Object content, Set<String> leftOut, Part part, ReadBudget budget) {
        if (content == null) {
            throw new IllegalStateException("there is no such version");
        }
        Object tree;
        try {
            String json = mapper.writeValueAsString(content);
            budget.load(json.length());
            tree = mapper.readValue(json, Object.class);
        } catch (JsonProcessingException e) {
            if (isTooDeep(e)) {
                throw new ChainUnreadableException(part.type() + " " + part.id() + " version " + part.version() + " has more than " + MAX_LEVELS
                        + " objects and lists inside one another. Split it up or write it flatter", null);
            }
            // Its message can quote the document.
            throw new IllegalStateException("it cannot be written as JSON (" + e.getClass().getSimpleName() + ")");
        }
        if (tree instanceof Map<?, ?> map) {
            Map<Object, Object> kept = new LinkedHashMap<>(map);
            kept.keySet().removeAll(leftOut);
            return kept;
        }
        return tree;
    }

    private static boolean isTooDeep(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof StreamConstraintsException) {
                return true;
            }
        }
        return false;
    }

    private static ChainUnreadableException unreadable(Part part, Exception cause) {
        return new ChainUnreadableException(part.type() + " " + part.id() + (part.version() > 0 ? " version " + part.version() : "")
                + " could not be read", cause);
    }

    /**
     * SHA-256 over an unambiguous form of the tree: map entries by key, every
     * container with its size, every text with its length, what the reader put in
     * with its {@linkplain Mark kind}. Over the characters as they are: an encoding
     * would replace half a surrogate pair by a question mark.
     */
    static String hash(Object tree) {
        try {
            StringBuilder canonical = new StringBuilder();
            write(tree, canonical);
            ByteBuffer characters = ByteBuffer.allocate(canonical.length() * Character.BYTES);
            characters.asCharBuffer().put(canonical.toString());
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(characters.array()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void write(Object node, StringBuilder out) {
        switch (node) {
            case null -> out.append('n');
            case Map<?, ?> map -> {
                Map<String, Object> sorted = new TreeMap<>();
                map.forEach((key, value) -> sorted.put(String.valueOf(key), value));
                out.append('m').append(sorted.size()).append(':');
                sorted.forEach((key, value) -> {
                    write(key, out);
                    write(value, out);
                });
            }
            case Collection<?> list -> {
                out.append('l').append(list.size()).append(':');
                list.forEach(element -> write(element, out));
            }
            case Marked marked -> {
                writeText('x', marked.mark().name(), out);
                write(marked.holds(), out);
            }
            case Number number -> writeText('d', plain(number), out);
            case Boolean flag -> out.append(flag ? 't' : 'f');
            default -> writeText('s', node.toString(), out);
        }
    }

    private static void writeText(char kind, String text, StringBuilder out) {
        out.append(kind).append(text.length()).append(':').append(text);
    }

    /** One number, one spelling: PostgreSQL may give back 1 for 1.0. */
    private static String plain(Number number) {
        String text = number.toString();
        try {
            BigDecimal value = new BigDecimal(text);
            return value.signum() == 0 ? "0" : value.stripTrailingZeros().toString();
        } catch (NumberFormatException e) {
            return text;
        }
    }

    // --- What could change without a new version ---

    /**
     * @param written
     *            whether its settings name no snippet and no variable, so that they
     *            can be judged without the values
     */
    private static Obstacle obstacleIn(Document document, NamedValueReferences references, List<Document> documents, boolean written) {
        if (references.unnamed()) {
            return new Obstacle(document.part(), Changeable.UNNAMED_VALUE, references.unnamedIn());
        }
        Reference newest = referenceToTheNewest(document.tree(), documents);
        if (newest != null) {
            return new Obstacle(document.part(), Changeable.NEWEST_VERSION,
                    NamedValue.shown("eddi://" + newest.host() + newest.path()));
        }
        return written ? filledInObstacle(document) : null;
    }

    static Obstacle filledInObstacle(Document document) {
        String setting = filledInSetting(document.tree(), LLM.equals(document.type()) || AGENT.equals(document.type()));
        return setting == null ? null : new Obstacle(document.part(), Changeable.FILLED_IN, setting);
    }

    /** A reference without a version, to anything but a personal knowledge base. */
    private static Reference referenceToTheNewest(Object node, List<Document> documents) {
        return switch (node) {
            case Map<?, ?> map -> map.values().stream().map(value -> referenceToTheNewest(value, documents)).filter(Objects::nonNull).findFirst()
                    .orElse(null);
            case List<?> list -> list.stream().map(value -> referenceToTheNewest(value, documents)).filter(Objects::nonNull).findFirst()
                    .orElse(null);
            case String text -> {
                Reference reference = referenceIn(text);
                yield reference == null || reference.version() > 0
                        || RAG.equals(reference.type())
                                && documents.stream().anyMatch(document -> document.byId() && document.id().equals(reference.id()))
                                        ? null
                                        : reference;
            }
            case null, default -> null;
        };
    }

    /**
     * The first model setting or address that is filled in from the conversation.
     *
     * @param models
     *            whether {@code parameters} are a model's, as in an agent and in a
     *            language-model configuration; elsewhere they describe a tool's
     *            arguments
     */
    private static String filledInSetting(Object node, boolean models) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (entry.getValue() instanceof String text) {
                    if (ADDRESS_FIELDS.contains(key) && ChangeableReferences.isFilledIn(text) || "path".equals(key) && pathNamesServer(text)) {
                        return key;
                    }
                    continue;
                }
                if (models && PARAMETERS.equals(key) && entry.getValue() instanceof Map<?, ?> parameters) {
                    for (Map.Entry<?, ?> parameter : parameters.entrySet()) {
                        String name = String.valueOf(parameter.getKey());
                        if (!PROMPT_PARAMETERS.contains(name) && parameter.getValue() instanceof String text
                                && ChangeableReferences.isFilledIn(text)) {
                            return name;
                        }
                    }
                }
                // A guardrail's parameters are used as they are written, a brace in a regular
                // expression included.
                String nested = filledInSetting(entry.getValue(), models && !key.endsWith("Guardrails"));
                if (nested != null) {
                    return nested;
                }
            }
        } else if (node instanceof List<?> list) {
            return list.stream().map(element -> filledInSetting(element, models)).filter(Objects::nonNull).findFirst().orElse(null);
        }
        return null;
    }

    /**
     * Whether what is filled in into the path of an API call can decide its server:
     * one written with {@code http} at its start is called as it is, any other
     * below the configuration's server ({@link ApiCallExecutor#targetDestination}).
     */
    private static boolean pathNamesServer(String path) {
        String text = path.trim();
        if (!text.startsWith("http") || !ChangeableReferences.isFilledIn(text)) {
            return false;
        }
        String written = text.substring(0, text.indexOf('{'));
        int host = written.indexOf("://");
        return host < 0 || !written.substring(host + 3).matches("[^/?#]+[/?#].*");
    }

    // --- What it names ---

    private static Set<String> personalKnowledgeBasesIn(List<Document> documents) {
        Set<String> ids = new LinkedHashSet<>();
        documents.stream().filter(Document::byId).forEach(document -> ids.add(document.id()));
        return ids;
    }

    private List<Destination> destinationsIn(List<Document> documents) {
        Set<Destination> found = new LinkedHashSet<>();
        for (Document document : documents) {
            if (!(document.tree() instanceof Map<?, ?> tree)) {
                continue;
            }
            switch (document.type()) {
                case AGENT -> addModels(models.get().of(typed(document, AgentConfiguration.class)), found);
                case LLM -> {
                    addModels(models.get().of(typed(document, LlmConfiguration.class)), found);
                    addTools(tree, found);
                }
                case API_CALLS -> {
                    addAddress("API", tree.get("targetServerUrl"), found);
                    addFullPaths(tree.get("httpCalls"), found);
                }
                case MCP_CALLS -> addAddress("MCP", tree.get("mcpServerUrl"), found);
                default -> {
                    // Names no server.
                }
            }
        }
        return List.copyOf(found);
    }

    /** The API calls that name their server themselves. */
    private static void addFullPaths(Object calls, Set<Destination> found) {
        if (!(calls instanceof List<?> list)) {
            return;
        }
        for (Object call : list) {
            if (call instanceof Map<?, ?> map && map.get("request") instanceof Map<?, ?> request && request.get("path") instanceof String path
                    && path.trim().startsWith("http")) {
                addAddress("API", path.split("\\{", 2)[0], found);
            }
        }
    }

    private static void addAddress(String kind, Object url, Set<Destination> found) {
        String host = hostOf(url);
        if (host != null) {
            found.add(new Destination(kind, null, host));
        }
    }

    private <T> T typed(Document document, Class<T> type) {
        try {
            return mapper.convertValue(document.tree(), type);
        } catch (IllegalArgumentException e) {
            // Its message can quote the document.
            throw unreadable(document.part(), null);
        }
    }

    /** As they are shown: nothing in a name may pass for something else. */
    private static void addModels(List<ModelDestinations.Target> targets, Set<Destination> found) {
        for (ModelDestinations.Target target : targets) {
            String provider = NamedValue.shown(target.provider());
            found.add(new Destination("MODEL", target.model() == null ? provider : provider + " / " + NamedValue.shown(target.model()),
                    hostOf(target.address()), target.settings().stream().map(NamedValue::shown).toList(),
                    target.ignored().stream().map(NamedValue::shown).toList()));
        }
    }

    /** The tools and agents of a language-model configuration's tasks. */
    private static void addTools(Object node, Set<Destination> found) {
        if (node instanceof List<?> list) {
            list.forEach(element -> addTools(element, found));
            return;
        }
        if (!(node instanceof Map<?, ?> map)) {
            return;
        }
        if (Boolean.TRUE.equals(map.get("enableBuiltInTools"))) {
            // Without a list it may use all of them.
            String tools = map.get("builtInToolsWhitelist") instanceof List<?> list && !list.isEmpty()
                    ? list.stream().map(tool -> toolName(String.valueOf(tool))).distinct().sorted().collect(Collectors.joining(", "))
                    : null;
            found.add(new Destination("BUILT_IN_TOOLS", tools, null));
        }
        map.forEach((key, value) -> {
            if ("mcpServers".equals(key) && value instanceof List<?> servers) {
                servers.forEach(server -> addAddress("MCP", server instanceof Map<?, ?> entry ? entry.get("url") : null, found));
            } else if ("a2aAgents".equals(key) && value instanceof List<?> agents) {
                agents.forEach(agent -> addAddress("AGENT", agent instanceof Map<?, ?> entry ? entry.get("url") : null, found));
            } else {
                addTools(value, found);
            }
        });
    }

    /**
     * One that is not a plain name in quotes, so that a comma in it separates
     * nothing.
     */
    private static String toolName(String name) {
        return name.matches("[\\w.-]+") ? name : "'" + NamedValue.shown(name).replace("'", "\\'") + "'";
    }

    /** The host only: an address can carry a credential. */
    private static String hostOf(Object url) {
        if (!(url instanceof String text) || text.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(text.trim());
            if (uri.getHost() != null) {
                String host = NamedValue.shown(uri.getHost());
                return uri.getPort() > 0 ? host + ":" + uri.getPort() : host;
            }
        } catch (IllegalArgumentException e) {
            // Said without quoting it.
        }
        return "?";
    }
}
