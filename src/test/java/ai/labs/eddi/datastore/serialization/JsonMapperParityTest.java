/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.serialization;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.output.model.OutputConfigurationSet;
import ai.labs.eddi.configs.properties.model.PropertyInstruction;
import ai.labs.eddi.configs.propertysetter.model.PropertySetterConfiguration;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rules.model.RuleSetConfiguration;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.engine.model.ClusterAdminModels.LeaseEpoch;
import ai.labs.eddi.integrations.openai.model.ChatCompletionRequest;
import ai.labs.eddi.integrations.openai.model.ChatMessage;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonFactoryBuilder;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the REST wire format across the Jackson 2 → 3 move.
 * <p>
 * Quarkus 4 serializes REST bodies with Jackson 3; EDDI's own code still uses
 * Jackson 2. Both must produce the JSON EDDI produced on Quarkus 3, so every
 * case here writes (and reads) the same value through
 * <ul>
 * <li>the Jackson 3 mapper as Quarkus 4 builds it for REST: Quarkus' own
 * {@code quarkus.jackson.*} customizer at its 4.0 defaults (the strictest
 * case), then {@link RestJsonMapperCustomizer}, over a factory customized by
 * {@link RestJsonFactoryCustomizer}, in the order {@code JsonMapperProducer}
 * applies them;</li>
 * <li>the Jackson 2 mapper from {@link Jackson2ObjectMapperProducer}, which is
 * the Quarkus 3 CDI mapper rebuilt;</li>
 * </ul>
 * and requires identical bytes. When this fails after a change to
 * {@link SerializationCustomizer} or {@link RestJsonMapperCustomizer}, the two
 * halves of the recipe have drifted apart.
 */
public class JsonMapperParityTest {

    private static final ObjectMapper JACKSON2 = Jackson2ObjectMapperProducer.build(new SerializationCustomizer(false));
    private static final JsonMapper REST = restMapper();

    /** What Quarkus 4's {@code ConfigurationCustomizer} applies at its defaults. */
    private static void quarkusDefaults(JsonMapper.Builder builder) {
        builder.enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
        builder.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        builder.enable(SerializationFeature.FAIL_ON_EMPTY_BEANS);
        builder.enable(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS);
    }

    /**
     * The REST mapper exactly as Quarkus 4 assembles it, for other tests that need
     * it, such as {@code JsonSchemaCreatorTest}.
     */
    public static JsonMapper restMapper() {
        JsonFactoryBuilder factory = JsonFactory.builder();
        new RestJsonFactoryCustomizer().customize(factory);
        JsonMapper.Builder builder = JsonMapper.builder(factory.build());
        quarkusDefaults(builder);
        new RestJsonMapperCustomizer(false).customize(builder);
        return builder.build();
    }

    private static final Map<String, Class<?>> BY_SUFFIX = Map.of(
            ".agent.json", AgentConfiguration.class,
            ".workflow.json", WorkflowConfiguration.class,
            ".behavior.json", RuleSetConfiguration.class,
            ".httpcalls.json", ApiCallsConfiguration.class,
            ".langchain.json", LlmConfiguration.class,
            ".output.json", OutputConfigurationSet.class,
            ".property.json", PropertySetterConfiguration.class,
            ".mcpcalls.json", McpCallsConfiguration.class,
            ".rag.json", RagConfiguration.class);

    @Test
    @DisplayName("every shipped agent configuration is written and read identically by both mappers")
    void shippedConfigurationsRoundTripIdentically() throws IOException {
        List<Executable> checks = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("docs", "agent-configs"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                BY_SUFFIX.entrySet().stream().filter(e -> name.endsWith(e.getKey())).findFirst().ifPresent(e -> {
                    String json = read(file);
                    checks.add(() -> assertParity(file + " (write)", JACKSON2.readValue(json, e.getValue())));
                    // Reading with Jackson 3 must yield the object Jackson 2 reads.
                    checks.add(() -> assertEquals(JACKSON2.writeValueAsString(JACKSON2.readValue(json, e.getValue())),
                            JACKSON2.writeValueAsString(REST.readValue(json, e.getValue())), file + " (read)"));
                });
            }
        }
        assertFalse(checks.isEmpty(), "no fixtures found under docs/agent-configs");
        assertAll(checks);
    }

    @Test
    @DisplayName("Jackson 3's changed defaults do not reach the wire")
    void changedDefaultsDoNotReachTheWire() throws Exception {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("zeta", 1);
        nested.put("alpha", List.of("a", "b"));
        nested.put("none", null);
        Sample sample = new Sample();
        sample.nested = nested;

        assertParity("sample", sample);
        // The parts of that comparison a reader would look for:
        String json = REST.writeValueAsString(sample);
        assertTrue(json.startsWith("{\"zeta\":"), "declaration order, not alphabetical: " + json);
        assertTrue(json.contains("\"url\":\"https://example.com/a/b\""), "no \\/ escaping: " + json);
        assertTrue(json.contains("\"kind\":\"FIRST_KIND\""), "enum by name: " + json);
        assertTrue(json.contains("\"at\":\"2026-12-01T10:15:30Z\""), "Instant as ISO-8601 string: " + json);
        assertTrue(json.contains("\"when\":1796120130000"), "Date as epoch millis: " + json);
        assertTrue(json.contains("\"amount\":1.50"), "BigDecimal scale kept: " + json);
        assertFalse(json.contains("missing"), "nulls omitted: " + json);
        assertFalse(json.contains("\"none\""), "null map values omitted, as Jackson 2's NON_NULL did: " + json);
    }

    @Test
    @DisplayName("input Jackson 2 accepted is still accepted")
    void lenientInputStillAccepted() throws Exception {
        String nullForPrimitive = "{\"count\":null,\"unknownField\":1}";
        assertEquals(JACKSON2.readValue(nullForPrimitive, Sample.class).count, REST.readValue(nullForPrimitive, Sample.class).count);
        // Trailing content after the JSON value was ignored by Jackson 2; rejecting it
        // is an API change to make deliberately, not as a side effect of an upgrade.
        String trailing = "{\"count\":3} trailing";
        assertEquals(JACKSON2.readValue(trailing, Sample.class).count, REST.readValue(trailing, Sample.class).count);
    }

    @Test
    @DisplayName("a class with a no-arg and an all-fields constructor is bound through its setters, keeping field defaults")
    void defaultConstructorWinsOverAnImplicitOne() throws Exception {
        String json = "{\"name\":\"n\",\"valueString\":\"v\"}";
        var instruction = REST.readValue(json, PropertyInstruction.class);
        assertEquals("", instruction.getFromObjectPath());
        assertEquals(Boolean.FALSE, instruction.getConvertToObject());
        assertEquals(Boolean.TRUE, instruction.getOverride());
    }

    @Test
    @DisplayName("deeply nested documents keep Jackson 2's nesting limit of 1000")
    void nestingLimitIsJackson2s() throws Exception {
        String deep = "[".repeat(800) + "]".repeat(800);
        REST.readTree(deep);
        JACKSON2.readTree(deep);
    }

    @Test
    @DisplayName("an OpenAI-compatible chat request, whose message content is a Jackson 2 tree, binds as it did")
    void openAiChatRequestBinds() throws Exception {
        for (String body : List.of(
                "{\"model\":\"eddi\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "{\"model\":\"eddi\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"a/b\"}]}],"
                        + "\"stream\":true,\"user\":{\"id\":\"u-1\"},\"metadata\":{\"chat_id\":\"c-1\",\"n\":1.50}}",
                "{\"model\":\"eddi\",\"messages\":[{\"role\":\"user\",\"content\":null}],\"user\":\"plain\"}")) {
            ChatCompletionRequest viaRest = REST.readValue(body, ChatCompletionRequest.class);
            ChatCompletionRequest viaJackson2 = JACKSON2.readValue(body, ChatCompletionRequest.class);
            assertEquals(JACKSON2.writeValueAsString(viaJackson2), JACKSON2.writeValueAsString(viaRest), body);
            assertEquals(JACKSON2.writeValueAsString(viaJackson2), REST.writeValueAsString(viaRest), body + " (written by REST)");
        }
    }

    @Test
    @DisplayName("a Jackson 2 tree nested deeper than Jackson 3's write limit (500) binds, up to the read limit of 1000")
    void deepTreeBindsWithinTheReadLimit() throws Exception {
        String deep = "[".repeat(600) + "1" + "]".repeat(600);
        String body = "{\"model\":\"eddi\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"metadata\":{\"deep\":" + deep + "}}";

        ChatCompletionRequest viaRest = REST.readValue(body, ChatCompletionRequest.class);
        ChatCompletionRequest viaJackson2 = JACKSON2.readValue(body, ChatCompletionRequest.class);

        assertEquals(viaJackson2.metadata(), viaRest.metadata());
    }

    @Test
    @DisplayName("a Jackson 2 tree in a REST entity is written as the JSON it holds, not as a bean")
    void jackson2TreeIsWrittenAsJson() throws Exception {
        JsonNode config = JACKSON2.readTree("{\"name\":\"team\",\"members\":[{\"agentId\":\"a\"}],\"url\":\"http://x/y\"}");
        Map<String, Object> entity = new LinkedHashMap<>();
        entity.put("manifest", Map.of("id", "t"));
        entity.put("config", config);

        assertEquals(JACKSON2.writeValueAsString(entity), REST.writeValueAsString(entity));
        // An emoji is a surrogate pair, which Jackson 2 escaped on the wire; a tree
        // must not bypass that. Built from code points so the source stays ASCII.
        String reply = "What next? " + new String(Character.toChars(0x1F4DD)) + " 1.50";
        // Compared as bytes: REST writes to the response stream, the UTF-8 path that
        // escapes surrogates; a String writer does not.
        assertEquals(new String(JACKSON2.writeValueAsBytes(ChatMessage.assistant(reply, JACKSON2)), StandardCharsets.UTF_8),
                new String(REST.writeValueAsBytes(ChatMessage.assistant(reply, JACKSON2)), StandardCharsets.UTF_8));
        JsonNode numbers = JACKSON2.readTree("{\"i\":1,\"l\":9007199254740993,\"d\":1.5,\"b\":true,\"n\":null,\"a\":[]}");
        assertEquals(JACKSON2.writeValueAsString(numbers), REST.writeValueAsString(numbers));
    }

    @Test
    @DisplayName("an e-mail integration's smime.sign binds on REST as Jackson 2 bound it: true, false, \"required\"")
    void emailSignModeBindsOnRest() throws Exception {
        for (String sign : List.of("true", "false", "\"required\"", "\"REQUIRED\"", "\"true\"")) {
            String body = "{\"sign\":" + sign + ",\"connection\":\"c\"}";
            EmailControl.Smime viaJackson2 = JACKSON2.readValue(body, EmailControl.Smime.class);
            EmailControl.Smime viaRest = REST.readValue(body, EmailControl.Smime.class);
            assertEquals(viaJackson2.getSign(), viaRest.getSign(), body);
            assertEquals(JACKSON2.writeValueAsString(viaJackson2), REST.writeValueAsString(viaRest), body);
        }
    }

    @Test
    @DisplayName("cluster lease revisions go out as strings, which only the Jackson 3 annotations achieve on REST")
    void leaseRevisionsAreStrings() throws Exception {
        String json = REST.writeValueAsString(new LeaseEpoch(9007199254740993L, null, 9007199254740995L));
        assertTrue(json.contains("\"firstRevision\":\"9007199254740993\""), json);
        assertTrue(json.contains("\"lastRevision\":\"9007199254740995\""), json);
    }

    @Test
    @DisplayName("the REST mapper keeps the features RestJsonMapperCustomizer restores")
    void restMapperFeatures() {
        assertFalse(REST.isEnabled(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY));
        assertTrue(REST.isEnabled(MapperFeature.DETECT_PARAMETER_NAMES));
        assertFalse(REST.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES));
        assertFalse(REST.isEnabled(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES));
        assertFalse(REST.isEnabled(DeserializationFeature.FAIL_ON_TRAILING_TOKENS));
        assertFalse(REST.isEnabled(SerializationFeature.FAIL_ON_EMPTY_BEANS));
    }

    private static void assertParity(String label, Object value) throws Exception {
        assertEquals(JACKSON2.writeValueAsString(value), REST.writeValueAsString(value), label);
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    enum Kind {
        FIRST_KIND;

        @Override
        public String toString() {
            return "first kind";
        }
    }

    /** Declared out of alphabetical order on purpose. */
    @SuppressWarnings("unused")
    static class Sample {
        public String zeta = "z";
        public String alpha = "a";
        public String missing;
        public int count = 7;
        public long big = 9007199254740993L;
        public String url = "https://example.com/a/b";
        public String emoji = "ok 😀";
        public Kind kind = Kind.FIRST_KIND;
        public Instant at = Instant.parse("2026-12-01T10:15:30Z");
        public Date when = Date.from(Instant.parse("2026-12-01T10:15:30Z"));
        public Duration timeout = Duration.ofSeconds(90);
        public BigDecimal amount = new BigDecimal("1.50");
        public Optional<String> maybe = Optional.of("x");
        public Optional<String> nothing = Optional.empty();
        public Map<String, Object> nested;
    }
}
