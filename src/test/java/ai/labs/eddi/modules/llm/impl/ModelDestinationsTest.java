/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.modules.llm.bootstrap.RealModelBuilders;
import ai.labs.eddi.modules.llm.impl.ModelDestinations.Target;
import ai.labs.eddi.modules.llm.impl.builder.VertexGeminiLanguageModelBuilder;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.vertexai.gemini.VertexAiGeminiChatModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.net.URI;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelDestinationsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final ModelDestinations destinations = new ModelDestinations(RealModelBuilders.all());

    /** Every spelling an address is written with somewhere. */
    private static final List<String> ADDRESSES = List.of("baseUrl", "endpoint", "apiEndpoint", "url", "uri", "host", "hostname", "apiBase",
            "api_base", "serverUrl");
    private static final Pattern MARKED = Pattern.compile("([a-z_]+)\\.marker\\.example");
    /**
     * Need a file or a download to be built; what they read is checked by hand
     * below.
     */
    private static final Set<String> NOT_BUILT = Set.of("oracle-genai", "jlama");

    private static Map<String, String> everyAddress() {
        Map<String, String> parameters = new HashMap<>(Map.of("apiKey", "key", "accessToken", "key", "modelName", "m", "model", "m", "modelId", "m",
                "deploymentName", "m", "projectId", "p", "location", "us-central1", "region", ""));
        ADDRESSES.forEach(key -> parameters.put(key, "https://" + key.toLowerCase() + ".marker.example/v1"));
        return parameters;
    }

    @Test
    @DisplayName("for every provider, the address shown is the one the built client holds, and no other")
    void theAddressIsTheOneInUse() {
        Set<String> checked = new TreeSet<>();
        RealModelBuilders.all().forEach((provider, builder) -> {
            Map<String, String> parameters = everyAddress();
            Target target = destinations.targetOf(provider, parameters);
            if (NOT_BUILT.contains(provider)) {
                assertNull(target.address(), provider);
                assertEquals(new TreeSet<>(ADDRESSES), ignoredAddresses(target), provider);
                return;
            }
            Set<String> held = markersIn("gemini-vertex".equals(provider) ? vertex(parameters) : builder.get().build(parameters));
            String host = URI.create(target.address()).getHost();
            Matcher shown = MARKED.matcher(host);
            assertEquals(shown.matches() ? Set.of(shown.group(1)) : Set.of(), held, provider + " shows " + host);
            assertEquals(ADDRESSES.stream().filter(key -> !held.contains(key.toLowerCase())).collect(TreeSet::new, Set::add, Set::addAll),
                    ignoredAddresses(target), provider);
            checked.add(provider);
        });
        assertEquals(RealModelBuilders.all().size() - NOT_BUILT.size(), checked.size());
    }

    @Test
    @DisplayName("without an address the one shown is in the built client too, so the provider's own")
    void theProvidersOwnAddress() {
        Set<String> notInClient = new TreeSet<>();
        Set<String> needsOne = new TreeSet<>();
        RealModelBuilders.all().forEach((provider, builder) -> {
            if (NOT_BUILT.contains(provider)) {
                return;
            }
            Map<String, String> parameters = everyAddress();
            parameters.keySet().removeAll(ADDRESSES);
            if ("bedrock".equals(provider)) {
                parameters.put("region", "eu-west-1");
            }
            String address = destinations.targetOf(provider, parameters).address();
            Object client;
            try {
                client = "gemini-vertex".equals(provider) ? vertex(parameters) : builder.get().build(parameters);
            } catch (IllegalArgumentException e) {
                needsOne.add(provider);
                return;
            }
            // Vertex is not built here: its settings hold the location the host is made of.
            String host = address == null ? null : URI.create(address).getHost().replace("us-central1-aiplatform.googleapis.com", "us-central1");
            if (host == null || !holds(client, host)) {
                notInClient.add(provider + " " + address);
            }
        });
        assertEquals(Set.of(), notInClient);
        assertEquals(new TreeSet<>(Set.of("azure-openai", "ollama", "openai-compatible")), needsOne, "not called without an address");

        Map<String, String> direct = Map.of("endpoint", "https://never-used-endpoint.example", "nonAzureApiKey", "key", "deploymentName", "d");
        Object client = RealModelBuilders.all().get("azure-openai").get().build(direct);
        // That class of the SDK has OpenAI's address as a constant.
        assertTrue(holds(client, "NonAzureOpenAIClientImpl"));
        assertEquals("https://api.openai.com/v1", destinations.targetOf("azure-openai", direct).address());
        assertFalse(holds(client, "never-used-endpoint.example"));
    }

    /** Building the client needs credentials; its settings do not. */
    private static Object vertex(Map<String, String> parameters) {
        try {
            var builder = VertexAiGeminiChatModel.builder();
            var applyTo = VertexGeminiLanguageModelBuilder.class.getDeclaredMethod("applyTo", builder.getClass(), Map.class);
            applyTo.setAccessible(true);
            return applyTo.invoke(null, builder, parameters);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Set<String> ignoredAddresses(Target target) {
        Set<String> ignored = new TreeSet<>(target.ignored());
        ignored.retainAll(ADDRESSES);
        return ignored;
    }

    /** The marked hosts in everything the model refers to. */
    private static Set<String> markersIn(Object model) {
        Set<String> found = new TreeSet<>();
        eachText(model, text -> {
            Matcher matcher = MARKED.matcher(text);
            while (matcher.find()) {
                found.add(matcher.group(1));
            }
        });
        return found;
    }

    private static boolean holds(Object model, String host) {
        AtomicBoolean found = new AtomicBoolean();
        eachText(model, text -> found.compareAndSet(false, text.contains(host)));
        return found.get();
    }

    private static void eachText(Object model, Consumer<String> texts) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Object> open = new ArrayDeque<>(List.of(model));
        while (!open.isEmpty() && seen.size() < 200_000) {
            Object next = open.pop();
            if (!seen.add(next)) {
                continue;
            }
            if (next instanceof CharSequence || next instanceof URI || next instanceof URL) {
                texts.accept(next.toString());
            } else if (next instanceof Map<?, ?> map) {
                map.forEach((key, value) -> Arrays.asList(key, value).forEach(e -> push(open, e)));
            } else if (next instanceof Collection<?> all) {
                all.forEach(e -> push(open, e));
            } else if (next.getClass().isArray()) {
                for (int i = 0; !next.getClass().getComponentType().isPrimitive() && i < Array.getLength(next); i++) {
                    push(open, Array.get(next, i));
                }
            } else if (!next.getClass().getName().startsWith("java.")) {
                texts.accept(next.getClass().getName());
                for (Class<?> type = next.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                    for (Field field : type.getDeclaredFields()) {
                        if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                            continue;
                        }
                        try {
                            field.setAccessible(true);
                            push(open, field.get(next));
                        } catch (InaccessibleObjectException | IllegalAccessException e) {
                            // Inside the JDK.
                        }
                    }
                }
            }
        }
    }

    private static void push(Deque<Object> open, Object value) {
        if (value != null && !(value instanceof Class<?>) && !(value instanceof ClassLoader) && !(value instanceof Thread)) {
            open.push(value);
        }
    }

    @Test
    void anAddressAnotherParameterReplaces() {
        Map<String, String> parameters = Map.of("endpoint", "https://a.example.com", "baseUrl", "https://b.example.com", "deploymentName", "d");
        assertEquals(new Target("azure-openai", "d", "https://a.example.com", List.of(), List.of("baseUrl")),
                destinations.targetOf("azure-openai", parameters));

        Map<String, String> direct = new HashMap<>(parameters);
        direct.put("nonAzureApiKey", "${vault:key}");
        Target target = destinations.targetOf("azure-openai", direct);
        assertEquals("https://api.openai.com/v1", target.address());
        assertEquals(List.of("baseUrl", "endpoint"), target.ignored());
    }

    @Test
    void theModelIsTheOneTheProviderReads() {
        assertEquals("a", destinations.targetOf("ollama", Map.of("model", "a", "modelName", "b")).model());
        assertEquals(List.of("modelName"), destinations.targetOf("ollama", Map.of("model", "a", "modelName", "b")).ignored());
        assertNull(destinations.targetOf("openai", Map.of("model", "a")).model());
        assertEquals("old", destinations.targetOf("gemini-vertex", Map.of("modelID", "old", "location", "x")).model());
        // A named provider has a default of its own.
        assertFalse(destinations.targetOf("groq", Map.of()).model().isBlank());
    }

    @Test
    @DisplayName("a region or a project is shown, a header by its name only")
    void whatElseDecidesWhere() {
        Target bedrock = destinations.targetOf("bedrock", Map.of("modelId", "m", "region", "eu-west-1"));
        assertEquals("https://bedrock-runtime.eu-west-1.amazonaws.com", bedrock.address());
        assertEquals(List.of("region: eu-west-1"), bedrock.settings());
        assertEquals(List.of("projectId: p", "customHeaders: X-Route, X-Trace"), destinations.targetOf("openai",
                Map.of("projectId", "p", "customHeaders", "{\"X-Trace\":\"secret\",\"X-Route\":\"secret\"}")).settings());
        assertEquals(List.of("customHeaders"), destinations.targetOf("openai", Map.of("customHeaders", "${vault:headers}")).settings());
        assertEquals(List.of("providerOnly: a,b"), destinations.targetOf("openrouter", Map.of("providerOnly", "a,b")).settings());
        assertEquals(List.of("compartmentId: c", "region: eu-frankfurt-1"),
                destinations.targetOf("oracle-genai", Map.of("compartmentId", "c", "region", "eu-frankfurt-1")).settings());
    }

    @Test
    void whatDoesNotRunShowsNoAddress() {
        assertNull(destinations.targetOf("no-such", Map.of("baseUrl", "https://a.example.com")).address());
        assertNull(destinations.targetOf("qwen", Map.of("region", "no-such")).address());
    }

    @Test
    @DisplayName("every model a task calls, with the parameters that call gets")
    void theModelsOfATask() throws Exception {
        var configuration = JSON.readValue("""
                {"tasks": [{"type": "openai", "parameters": {"modelName": "main", "baseUrl": "https://main.example.com"},
                  "modelCascade": {"enabled": true, "steps": [
                      {"type": "openai", "parameters": {"modelName": "step"}},
                      {"type": "anthropic", "parameters": {"modelName": "other"}}],
                    "judgeModel": {"type": "mistral", "parameters": {"modelName": "judge"}}},
                  "conversationSummary": {"enabled": true, "llmProvider": "anthropic", "llmModel": "summary"},
                  "toolResponseLimits": {"truncationStrategy": "summarize", "summarizerModel": "short"},
                  "inputGuardrails": [{"type": "regex", "parameters": {"expr": "x"}}],
                  "outputGuardrails": [{"type": "judge", "parameters": {"provider": "ollama", "model": "guard", "baseUrl": "http://guard:11434"}}],
                  "toolCallGuardrails": [{"type": "classifier", "parameters": {"provider": "mistral", "modelName": "calls"}}],
                  "documents": {"bridge": {"images": {"type": "gemini", "parameters": {"modelName": "images"}},
                                           "audio": {"type": "openai", "parameters": {"modelName": "audio"}}}}}]}
                """, LlmConfiguration.class);
        assertEquals(List.of("openai main main.example.com", "openai step main.example.com", "anthropic other api.anthropic.com",
                "mistral judge api.mistral.ai", "anthropic summary api.anthropic.com", "openai short main.example.com", "ollama guard guard",
                "mistral calls api.mistral.ai",
                "gemini images generativelanguage.googleapis.com", "openai audio api.openai.com"), shown(destinations.of(configuration)));

        // Without a provider of its own the summary runs on the task's, credentials
        // included.
        var inherits = JSON.readValue("""
                {"tasks": [{"type": "openai", "parameters": {"modelName": "main", "baseUrl": "https://main.example.com"},
                  "modelCascade": {"enabled": false, "steps": [{"type": "anthropic"}]},
                  "toolResponseLimits": {"summarizerModel": "not used"},
                  "conversationSummary": {"enabled": true, "llmModel": "summary"}}]}
                """, LlmConfiguration.class);
        assertEquals(List.of("openai main main.example.com", "openai summary main.example.com"), shown(destinations.of(inherits)));
    }

    @Test
    void theModelsOfTheAgent() throws Exception {
        var agent = JSON.readValue(
                """
                        {"titleGeneration": {"enabled": true, "llmProvider": "openai", "llmModel": "titles", "parameters": {"baseUrl": "https://t.example.com"}},
                         "userMemoryConfig": {"dream": {"enabled": true, "summarizeInteractions": true}}}
                        """,
                AgentConfiguration.class);
        assertEquals(List.of("openai titles t.example.com", "anthropic claude-sonnet-4-6 api.anthropic.com"), shown(destinations.of(agent)));

        agent.getTitleGeneration().setEnabled(false);
        agent.getUserMemoryConfig().getDream().setSummarizeInteractions(false);
        assertEquals(List.of(), shown(destinations.of(agent)));
        assertEquals(List.of(), shown(destinations.of(new AgentConfiguration())));
    }

    private static List<String> shown(List<Target> targets) {
        return targets.stream().map(target -> target.provider() + " " + target.model() + " " + URI.create(target.address()).getHost()).toList();
    }

    @Test
    @DisplayName("no configuration has a field for a model that is not listed here")
    void everyFieldThatNamesAModel() {
        Set<String> found = new TreeSet<>();
        for (Class<?> type : modelClasses(LlmConfiguration.class, AgentConfiguration.class)) {
            Set<String> names = fieldNames(type);
            for (String name : names) {
                if (name.toLowerCase().matches(".*(model|provider|llm)$") || "type".equals(name) && names.contains("parameters")) {
                    found.add(type.getSimpleName() + "." + name);
                }
            }
        }
        assertEquals(new TreeSet<>(Set.of("Task.type", "ModelCascadeConfig.judgeModel", "CascadeStep.type", "JudgeModelConfig.type",
                "ConversationSummaryConfig.llmProvider", "ConversationSummaryConfig.llmModel", "ToolResponseLimits.summarizerModel",
                "GuardrailConfig.type", "Summary.llm", "Model.type", "TitleGeneration.llmProvider", "TitleGeneration.llmModel",
                "DreamConfig.llmProvider",
                "DreamConfig.llmModel")), found, "Read a new one in ModelDestinations, then name it here");
    }

    @Test
    @DisplayName("no configuration holds one of the classes that name a model in a field that is not listed here")
    void everyFieldThatHoldsAModel() {
        Set<Class<?>> all = modelClasses(LlmConfiguration.class, AgentConfiguration.class);
        List<Class<?>> naming = all.stream().filter(ModelDestinationsTest::namesAModel).toList();
        Set<String> found = new TreeSet<>();
        for (Class<?> type : all) {
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && classesIn(field.getGenericType()).stream()
                        .anyMatch(held -> naming.stream().anyMatch(model -> model.isAssignableFrom(held) || held.isAssignableFrom(model)))) {
                    found.add(type.getSimpleName() + "." + field.getName());
                }
            }
        }
        assertEquals(new TreeSet<>(Set.of("AgentConfiguration.titleGeneration", "Bridge.audio", "Bridge.images", "LlmConfiguration.tasks",
                "ModelCascadeConfig.judgeModel", "ModelCascadeConfig.steps", "Task.conversationSummary", "Task.inputGuardrails", "Task.modelCascade",
                "Task.outputGuardrails", "Task.toolCallGuardrails", "Task.toolResponseLimits", "UserMemoryConfig.dream",
                // Names a language-model configuration, which is read as one of its own.
                "Large.summary")), found, "Read a new one in ModelDestinations, then name it here");
    }

    private static boolean namesAModel(Class<?> type) {
        Set<String> names = fieldNames(type);
        return names.contains("type") && names.contains("parameters")
                || names.stream().anyMatch(name -> name.toLowerCase().matches(".*(model|provider|llm)$"));
    }

    /** Those a type is made of: the elements of a list, the values of a map. */
    private static Set<Class<?>> classesIn(Type type) {
        Set<Class<?>> found = new HashSet<>();
        switch (type) {
            case ParameterizedType generic -> List.of(generic.getActualTypeArguments()).forEach(one -> found.addAll(classesIn(one)));
            case WildcardType wildcard -> List.of(wildcard.getUpperBounds()).forEach(one -> found.addAll(classesIn(one)));
            case Class<?> one when one.isArray() -> found.addAll(classesIn(one.getComponentType()));
            case Class<?> one when one.getName().startsWith("ai.labs.eddi.") -> found.add(one);
            default -> {
                // Not one of ours.
            }
        }
        return found;
    }

    /** The configuration classes these are made of. */
    static Set<Class<?>> modelClasses(Class<?>... roots) {
        Set<Class<?>> seen = new HashSet<>();
        Deque<Type> open = new ArrayDeque<>(List.of(roots));
        while (!open.isEmpty()) {
            switch (open.pop()) {
                case ParameterizedType generic -> open.addAll(List.of(generic.getActualTypeArguments()));
                case WildcardType wildcard -> open.addAll(List.of(wildcard.getUpperBounds()));
                case Class<?> type when type.getName().startsWith("ai.labs.eddi.") && !type.isEnum() && seen.add(type) -> {
                    for (Field field : type.getDeclaredFields()) {
                        if (!Modifier.isStatic(field.getModifiers())) {
                            open.add(field.getGenericType());
                        }
                    }
                    if (type.getSuperclass() != null) {
                        open.add(type.getSuperclass());
                    }
                }
                default -> {
                    // Not one of ours.
                }
            }
        }
        return seen;
    }

    static Set<String> fieldNames(Class<?> type) {
        Set<String> names = new TreeSet<>();
        if (type.isRecord()) {
            Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).forEach(names::add);
        }
        Arrays.stream(type.getDeclaredFields()).filter(field -> !Modifier.isStatic(field.getModifiers())).map(Field::getName).forEach(names::add);
        return names;
    }
}
