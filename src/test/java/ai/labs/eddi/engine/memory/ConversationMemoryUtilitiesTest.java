/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot.ConversationStepData;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ConversationMemoryUtilities} static conversion methods.
 * These operate on in-memory snapshot objects — zero mocking needed.
 */
class ConversationMemoryUtilitiesTest {

    // ─── prepareContext ─────────────────────────────────────────

    @Nested
    @DisplayName("prepareContext")
    class PrepareContext {

        @Test
        @DisplayName("should extract string context value")
        void stringContext() {
            var context = new Context(Context.ContextType.string, "hello");
            IData<Context> data = new Data<>("context:greeting", context);

            var result = ConversationMemoryUtilities.prepareContext(List.of(data));
            assertEquals("hello", result.get("greeting"));
        }

        @Test
        @DisplayName("skips an entry without a type instead of throwing, and keeps the others")
        void untypedEntryIsSkipped() {
            IData<Context> untyped = new Data<>("context:context", new Context());
            IData<Context> typed = new Data<>("context:greeting", new Context(Context.ContextType.string, "hello"));

            var result = ConversationMemoryUtilities.prepareContext(List.of(untyped, typed));

            assertEquals(Map.of("greeting", "hello"), result);
        }

        @Test
        @DisplayName("should extract object context value")
        void objectContext() {
            var payload = Map.of("key", "value");
            var context = new Context(Context.ContextType.object, payload);
            IData<Context> data = new Data<>("context:payload", context);

            var result = ConversationMemoryUtilities.prepareContext(List.of(data));
            assertEquals(payload, result.get("payload"));
        }

        @Test
        @DisplayName("should extract array context value")
        void arrayContext() {
            var items = List.of("a", "b", "c");
            var context = new Context(Context.ContextType.array, items);
            IData<Context> data = new Data<>("context:items", context);

            var result = ConversationMemoryUtilities.prepareContext(List.of(data));
            assertEquals(items, result.get("items"));
        }

        @Test
        @DisplayName("should extract expressions context value")
        void expressionsContext() {
            var context = new Context(Context.ContextType.expressions, "intent(greeting)");
            IData<Context> data = new Data<>("context:expr", context);

            var result = ConversationMemoryUtilities.prepareContext(List.of(data));
            assertEquals("intent(greeting)", result.get("expr"));
        }

        @Test
        @DisplayName("should handle null context by putting null value")
        void nullContext() {
            IData<Context> data = new Data<>("context:missing", null);

            var result = ConversationMemoryUtilities.prepareContext(List.of(data));
            assertTrue(result.containsKey("missing"));
            assertNull(result.get("missing"));
        }

        @Test
        @DisplayName("should handle empty list")
        void emptyList() {
            var result = ConversationMemoryUtilities.prepareContext(List.of());
            assertTrue(result.isEmpty());
        }
    }

    // ─── convertConversationMemory → convertConversationMemorySnapshot roundtrip
    // ───

    @Nested
    @DisplayName("convertConversationMemory roundtrip")
    class RoundTrip {

        @Test
        @DisplayName("should preserve metadata through convert→convertBack")
        void preservesMetadata() {
            // Build a ConversationMemory with data
            var memory = new ConversationMemory("conv-id", "agent-1", 5, "user-42");
            memory.setConversationState(ConversationState.ENDED);
            memory.getCurrentStep().storeData(new Data<>("input", "Hello"));
            memory.getCurrentStep().storeData(new Data<>("output", "World"));

            // Convert to snapshot
            var snapshot = ConversationMemoryUtilities.convertConversationMemory(memory);

            assertEquals("conv-id", snapshot.getConversationId());
            assertEquals("agent-1", snapshot.getAgentId());
            assertEquals(5, snapshot.getAgentVersion());
            assertEquals("user-42", snapshot.getUserId());
            assertEquals(ConversationState.ENDED, snapshot.getConversationState());
            assertFalse(snapshot.getConversationSteps().isEmpty());

            // Convert back
            var restored = ConversationMemoryUtilities.convertConversationMemorySnapshot(snapshot);
            assertEquals("conv-id", restored.getConversationId());
            assertEquals("agent-1", restored.getAgentId());
            assertEquals(5, restored.getAgentVersion());
            assertEquals("user-42", restored.getUserId());
        }

        @Test
        @DisplayName("the compatibility generation and a moved agent version survive the round trip")
        void preservesAgentVersionFollowing() {
            var memory = new ConversationMemory("conv-id", "agent-1", 5, "user-42");
            memory.setCompatibilityGeneration(3);
            memory.switchAgentVersion(6);

            var snapshot = ConversationMemoryUtilities.convertConversationMemory(memory);
            assertEquals(6, snapshot.getAgentVersion());
            assertEquals(3, snapshot.getCompatibilityGeneration());

            var restored = ConversationMemoryUtilities.convertConversationMemorySnapshot(snapshot);
            assertEquals(6, restored.getAgentVersion());
            assertEquals(3, restored.getCompatibilityGeneration());
            assertNull(restored.takePreviousAgentVersion(), "the pending change marker is not persisted");
        }

        @Test
        @DisplayName("a stored conversation without a generation loads without one")
        void legacyLoadsWithoutGeneration() {
            var snapshot = ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory("conv-id", "agent-1", 5, "user-42"));

            assertNull(ConversationMemoryUtilities.convertConversationMemorySnapshot(snapshot).getCompatibilityGeneration());
        }

        /**
         * F6/N3: the snapshot field initialiser is the LEGACY sentinel so key-less
         * stored documents read as legacy — a snapshot built from live memory is
         * current-shaped by definition and must be stamped so explicitly here.
         */
        @Test
        @DisplayName("a snapshot built from live memory is stamped with the current schema version")
        void stampsCurrentSchemaVersion() {
            var memory = new ConversationMemory("conv-id", "agent-1", 5, "user-42");

            var snapshot = ConversationMemoryUtilities.convertConversationMemory(memory);

            assertEquals(ConversationMemorySnapshot.CURRENT_SCHEMA_VERSION, snapshot.getSchemaVersion(),
                    "a freshly built snapshot must claim current — the initialiser deliberately claims legacy");
        }
    }

    // ─── convertSimpleConversationMemory ─────────────────────────

    @Nested
    @DisplayName("convertSimpleConversationMemory")
    class ConvertSimple {

        @Test
        @DisplayName("returnDetailed=true should include all output keys")
        void detailedIncludesAll() {
            var snapshot = buildSnapshotWithOutputs("input:initial", "actions", "output", "internal:debug");

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false);

            // Detailed mode returns all outputs
            assertFalse(simple.getConversationOutputs().isEmpty());
            var output = simple.getConversationOutputs().getFirst();
            assertTrue(output.containsKey("input:initial"));
            assertTrue(output.containsKey("actions"));
            assertTrue(output.containsKey("output"));
            assertTrue(output.containsKey("internal:debug"));
        }

        /**
         * m08-2, read side: a request record stored before the runtime redactor knew
         * the "ends in key" rule holds the value in full; the detailed view masks it.
         */
        @Test
        @DisplayName("returnDetailed masks a stored header whose name ends in Key")
        void detailedMasksKeyHeadersInStoredRequests() {
            var snapshot = buildSnapshotWithOutputs("input:initial");
            String shapeless = "fixturefixturefixturefixture";
            var request = new LinkedHashMap<String, Object>();
            request.put("uri", "https://api.example.com/v1/items");
            request.put("headers", new LinkedHashMap<>(Map.of("Ocp-Apim-Subscription-Key", shapeless, "Idempotency-Key", "order-42")));
            snapshot.getConversationOutputs().getFirst().put("httpCalls:itemsRequest", request);

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false);

            String shown = String.valueOf(simple.getConversationOutputs().getFirst().get("httpCalls:itemsRequest"));
            assertFalse(shown.contains(shapeless), shown);
            assertTrue(shown.contains("order-42"), "a benign key header stays visible: " + shown);
        }

        /**
         * The floor that keeps short values legible under a credential-named key is for
         * free text. A request record's header value is replaced whatever its length,
         * as the request redactor does when it records one.
         */
        @Test
        @DisplayName("returnDetailed replaces a short value under a credential header name, keeps a vault reference, and leaves other keys alone")
        void detailedReplacesShortCredentialHeaderValues() {
            var snapshot = buildSnapshotWithOutputs("input:initial");
            var headers = new LinkedHashMap<String, Object>();
            headers.put("X-Functions-Key", "fixture");
            headers.put("Cookie", "s=fix");
            headers.put("Authorization", "fix");
            headers.put("Ocp-Apim-Subscription-Key", "${vault:fixture-entry}");
            headers.put("Idempotency-Key", "order-7");
            headers.put("Accept", "text/x");
            var request = new LinkedHashMap<String, Object>();
            request.put("headers", headers);
            // Not a header: the 8-character floor still applies under a credential-named
            // key.
            request.put("body", new LinkedHashMap<>(Map.of("apiKey", "fix")));
            snapshot.getConversationOutputs().getFirst().put("httpCalls:itemsRequest", request);

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false);

            Map<?, ?> shown = (Map<?, ?>) simple.getConversationOutputs().getFirst().get("httpCalls:itemsRequest");
            Map<?, ?> shownHeaders = (Map<?, ?>) shown.get("headers");
            assertEquals(SecretRedactionFilter.REDACTED, shownHeaders.get("X-Functions-Key"), "seven characters are still a credential");
            assertEquals(SecretRedactionFilter.REDACTED, shownHeaders.get("Cookie"));
            assertEquals(SecretRedactionFilter.REDACTED, shownHeaders.get("Authorization"));
            assertEquals("${vault:fixture-entry}", shownHeaders.get("Ocp-Apim-Subscription-Key"),
                    "a reference names a vault entry, it holds no secret");
            assertEquals("order-7", shownHeaders.get("Idempotency-Key"), "a benign key header stays visible");
            assertEquals("text/x", shownHeaders.get("Accept"));
            assertEquals("fix", ((Map<?, ?>) shown.get("body")).get("apiKey"), "outside a header map the masking is unchanged");
        }

        @Test
        @DisplayName("the end reason reaches the client-facing snapshot")
        void endReasonIsCarried() {
            var snapshot = buildSnapshotWithOutputs("input:initial");
            snapshot.setConversationState(ConversationState.ENDED);
            snapshot.setEndReason("agent-version-retired");

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, false, false);

            assertEquals("agent-version-retired", simple.getEndReason());
        }

        @Test
        @DisplayName("returnDetailed=false should filter to input/actions/output")
        void nonDetailedFiltersKeys() {
            var snapshot = buildSnapshotWithOutputs("input:initial", "actions", "output", "internal:debug");

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, false, false);

            var output = simple.getConversationOutputs().getFirst();
            assertTrue(output.containsKey("input:initial"));
            assertTrue(output.containsKey("actions"));
            assertTrue(output.containsKey("output"));
            assertFalse(output.containsKey("internal:debug"));
        }

        /**
         * A secret turn stored before Conversation scrubbed at turn end: raw
         * input:initial, the parser's normalized copy in input / input:normalized, and
         * the secretInput flag in both the step's context datum and the output.
         */
        private ConversationMemorySnapshot oldShapeSecretTurn(Object stepFlag) {
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationId("conv-1");
            snapshot.setAgentId("agent-1");
            snapshot.setAgentVersion(1);

            var greeting = new ConversationOutput();
            greeting.put("input", "hello there");
            greeting.put("output", List.of("hi"));
            snapshot.getConversationOutputs().add(greeting);
            var greetingStep = new ConversationStepSnapshot();
            var greetingRun = new WorkflowRunSnapshot();
            greetingRun.getLifecycleTasks().add(new ResultSnapshot("input:initial", "hello there", null, new Date(), null, true));
            greetingStep.getWorkflows().add(greetingRun);
            snapshot.getConversationSteps().add(greetingStep);

            var secret = new ConversationOutput();
            secret.put("context", Map.of("secretInput", "true"));
            secret.put("input", "tok-aaaa-bbbb-1111");
            secret.put("output", List.of("saved"));
            snapshot.getConversationOutputs().add(secret);
            var step = new ConversationStepSnapshot();
            var run = new WorkflowRunSnapshot();
            run.getLifecycleTasks().add(new ResultSnapshot("context:secretInput", stepFlag, null, new Date(), null, false));
            run.getLifecycleTasks().add(new ResultSnapshot("input:initial", "Tok-Aaaa-Bbbb-1111", null, new Date(), null, true));
            run.getLifecycleTasks().add(new ResultSnapshot("input:normalized", "tok-aaaa-bbbb-1111", null, new Date(), null, false));
            run.getLifecycleTasks().add(new ResultSnapshot("expressions:parsed", "unknown(tok-aaaa-bbbb-1111)", null, new Date(), null, false));
            step.getWorkflows().add(run);
            snapshot.getConversationSteps().add(step);
            return snapshot;
        }

        @Test
        @DisplayName("a secret turn stored before the turn-end scrub is masked on read, in both detail levels")
        void oldStoredSecretTurnIsMaskedOnRead() throws Exception {
            var mapper = new ObjectMapper();
            for (Object stepFlag : List.of(new Context(Context.ContextType.string, "true"), Map.of("type", "string", "value", "true"))) {
                var snapshot = oldShapeSecretTurn(stepFlag);
                for (boolean detailed : List.of(false, true)) {
                    var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, detailed, false);
                    String json = mapper.writeValueAsString(simple.getConversationOutputs())
                            + mapper.writeValueAsString(simple.getConversationSteps());
                    assertFalse(json.toLowerCase().contains("tok-aaaa-bbbb-1111"), "detailed=" + detailed + " leaks: " + json);
                    assertEquals(MemoryKeys.SECRET_INPUT_PLACEHOLDER, simple.getConversationOutputs().get(1).get("input"));
                    assertEquals("hello there", simple.getConversationOutputs().get(0).get("input"), "an ordinary turn is untouched");
                    assertTrue(json.contains("hello there"));
                }
                // returnCurrentStepOnly — what the streaming done frame and most reads use.
                var last = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, false, true);
                assertEquals(MemoryKeys.SECRET_INPUT_PLACEHOLDER, last.getConversationOutputs().getFirst().get("input"));
                // The stored document is read, never rewritten.
                assertEquals("tok-aaaa-bbbb-1111", snapshot.getConversationOutputs().get(1).get("input"));
            }
        }

        @Test
        @DisplayName("an old secret turn's echoes in outputs and other step results are scrubbed on read; properties are not")
        void oldStoredSecretTurnEchoesAreScrubbedOnRead() throws Exception {
            var mapper = new ObjectMapper();
            var snapshot = oldShapeSecretTurn(new Context(Context.ContextType.string, "true"));
            var secretOutput = snapshot.getConversationOutputs().get(1);
            secretOutput.put("output", List.of(Map.of("type", "text", "text", "Stored Tok-Aaaa-Bbbb-1111")));
            secretOutput.put("quickReplies", List.of(Map.of("value", "use tok-aaaa-bbbb-1111", "expressions", "ok")));
            secretOutput.put("properties", Map.of("apiKey", "Tok-Aaaa-Bbbb-1111"));
            var run = snapshot.getConversationSteps().get(1).getWorkflows().getFirst();
            run.getLifecycleTasks().add(new ResultSnapshot("output:text:saved", "Stored Tok-Aaaa-Bbbb-1111", null, new Date(), null, true));
            run.getLifecycleTasks()
                    .add(new ResultSnapshot("httpCalls:create", Map.of("request", Map.of("key", "tok-aaaa-bbbb-1111")), null, new Date(), null,
                            false));
            run.getLifecycleTasks().add(new ResultSnapshot("properties:apiKey", "Tok-Aaaa-Bbbb-1111", null, new Date(), null, false));
            snapshot.getConversationProperties().put("apiKey", new Property("apiKey", "Tok-Aaaa-Bbbb-1111", Property.Scope.conversation));

            for (boolean detailed : List.of(false, true)) {
                for (boolean currentOnly : List.of(false, true)) {
                    var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, detailed, currentOnly);
                    var outputs = simple.getConversationOutputs().stream().map(output -> {
                        Map<String, Object> copy = new LinkedHashMap<>(output);
                        copy.remove("properties");
                        return copy;
                    }).toList();
                    var steps = simple.getConversationSteps().stream()
                            .flatMap(step -> step.getConversationStep().stream())
                            .filter(data -> !data.getKey().equals("properties:apiKey"))
                            .toList();
                    String json = mapper.writeValueAsString(outputs) + mapper.writeValueAsString(steps);
                    String where = "detailed=" + detailed + " currentOnly=" + currentOnly + ": ";
                    assertFalse(json.toLowerCase().contains("tok-aaaa-bbbb-1111"), where + json);
                    assertTrue(json.contains("Stored " + MemoryKeys.SECRET_INPUT_PLACEHOLDER), where + json);
                    if (detailed) {
                        assertTrue(json.contains("\"key\":\"" + MemoryKeys.SECRET_INPUT_PLACEHOLDER + "\""), where + json);
                        // Properties and their step mirrors are not masked as part of the
                        // secret turn (no placeholder); returnDetailed still masks a
                        // credential-named key such as apiKey, as it does for every turn.
                        assertEquals(Map.of("apiKey", SecretRedactionFilter.REDACTED), simple.getConversationOutputs().getLast().get("properties"));
                        assertTrue(simple.getConversationSteps().getLast().getConversationStep().stream()
                                .anyMatch(
                                        data -> data.getKey().equals("properties:apiKey") && SecretRedactionFilter.REDACTED.equals(data.getValue())));
                    }
                    assertEquals("Tok-Aaaa-Bbbb-1111", simple.getConversationProperties().get("apiKey").getValueString());
                }
            }
            // The stored document is read, never rewritten.
            assertEquals("Stored Tok-Aaaa-Bbbb-1111", ((Map<?, ?>) ((List<?>) secretOutput.get("output")).getFirst()).get("text"));
        }

        @Test
        @DisplayName("an old secret turn's short secret is masked on read where it stands as a whole token, never in map keys")
        void oldStoredShortSecretIsMaskedAsWholeTokenOnRead() throws Exception {
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationId("conv-1");
            snapshot.setAgentId("agent-1");
            snapshot.setAgentVersion(1);
            var output = new ConversationOutput();
            output.put("context", Map.of("secretInput", "true"));
            output.put("input", "739");
            output.put("output", List.of(Map.of("type", "text", "text", "PIN 739 saved, order 17391")));
            snapshot.getConversationOutputs().add(output);
            var step = new ConversationStepSnapshot();
            var run = new WorkflowRunSnapshot();
            run.getLifecycleTasks().add(new ResultSnapshot("context:secretInput", new Context(Context.ContextType.string, "true"), null,
                    new Date(), null, false));
            run.getLifecycleTasks().add(new ResultSnapshot("input:initial", "739", null, new Date(), null, true));
            run.getLifecycleTasks().add(new ResultSnapshot("httpCalls:save", Map.of("739", "PIN 739"), null, new Date(), null, false));
            step.getWorkflows().add(run);
            snapshot.getConversationSteps().add(step);

            for (boolean detailed : List.of(false, true)) {
                var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, detailed, false);
                var item = (Map<?, ?>) ((List<?>) simple.getConversationOutputs().getFirst().get("output")).getFirst();
                assertEquals("PIN " + MemoryKeys.SECRET_INPUT_PLACEHOLDER + " saved, order 17391", item.get("text"),
                        "detailed=" + detailed);
                if (detailed) {
                    var saved = simple.getConversationSteps().getFirst().getConversationStep().stream()
                            .filter(data -> data.getKey().equals("httpCalls:save"))
                            .findFirst().orElseThrow().getValue();
                    assertEquals(Map.of("739", "PIN " + MemoryKeys.SECRET_INPUT_PLACEHOLDER), saved,
                            "the value is masked, the map key is not renamed");
                }
            }
            // The stored document is read, never rewritten.
            assertEquals("PIN 739 saved, order 17391",
                    ((Map<?, ?>) ((List<?>) output.get("output")).getFirst()).get("text"));
        }

        @Test
        @DisplayName("an old secret turn's parser results are cleared on read, even when they hold the secret tokenized")
        void oldStoredSecretTurnParserResultsAreClearedOnRead() throws Exception {
            var mapper = new ObjectMapper();
            var snapshot = oldShapeSecretTurn(new Context(Context.ContextType.string, "true"));
            // The parser split the secret: no stored value carries it whole, so no needle
            // matches.
            var run = snapshot.getConversationSteps().get(1).getWorkflows().getFirst();
            run.getLifecycleTasks().add(new ResultSnapshot("expressions:matches", List.of("unknown(tok-aaaa)", "unknown(bbbb-1111)"), null,
                    new Date(), null, false));
            run.getLifecycleTasks().add(new ResultSnapshot("intents", List.of("tok-aaaa", "bbbb-1111"), null, new Date(), null, true));
            run.getLifecycleTasks().add(new ResultSnapshot("properties:extracted", List.of(Map.of("name", "bbbb-1111")), null, new Date(), null,
                    true));
            var secretOutput = snapshot.getConversationOutputs().get(1);
            secretOutput.put("expressions", "unknown(tok-aaaa),unknown(bbbb-1111)");
            secretOutput.put("intents", List.of("tok-aaaa", "bbbb-1111"));

            for (boolean detailed : List.of(false, true)) {
                for (boolean currentOnly : List.of(false, true)) {
                    var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, detailed, currentOnly);
                    String json = mapper.writeValueAsString(simple.getConversationOutputs())
                            + mapper.writeValueAsString(simple.getConversationSteps());
                    String where = "detailed=" + detailed + " currentOnly=" + currentOnly + ": ";
                    assertFalse(json.contains("tok-aaaa"), where + json);
                    assertFalse(json.contains("bbbb-1111"), where + json);
                    var output = simple.getConversationOutputs().getLast();
                    assertFalse(output.containsKey("expressions"), where + output);
                    assertFalse(output.containsKey("intents"), where + output);
                }
            }
            // The stored document is read, never rewritten.
            assertEquals(List.of("tok-aaaa", "bbbb-1111"), secretOutput.get("intents"));
        }

        @Test
        @DisplayName("returnDetailed=false keeps the display input, which masks a secret turn")
        void nonDetailedKeepsDisplayInput() {
            // Conversation writes the placeholder under "input" for a secretInput turn
            // while input:initial stays raw; a client rebuilding the transcript needs
            // the masked copy or it can only print the plaintext.
            var snapshot = buildSnapshotWithOutputs("input:initial", "input", "inputDebug", "output");
            snapshot.getConversationOutputs().getFirst().put("input", MemoryKeys.SECRET_INPUT_PLACEHOLDER);

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, false, false);

            var output = simple.getConversationOutputs().getFirst();
            assertEquals(MemoryKeys.SECRET_INPUT_PLACEHOLDER, output.get("input"));
            assertFalse(output.containsKey("inputDebug"), "only the exact display key passes, not every input* key");
        }

        @Test
        @DisplayName("returnDetailed=true must drop sensitive internal keys (audit:*, *:trace:*, *Error)")
        void detailedDropsSensitiveKeys() {
            var snapshot = buildSnapshotWithOutputs("output", "audit:compiled_prompt", "langchain:trace:1", "httpCallError", "internal:debug");

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false);

            var output = simple.getConversationOutputs().getFirst();
            assertTrue(output.containsKey("output"), "ordinary output must survive");
            assertTrue(output.containsKey("internal:debug"), "non-sensitive detail must survive");
            assertFalse(output.containsKey("audit:compiled_prompt"), "audit:* must be withheld");
            assertFalse(output.containsKey("langchain:trace:1"), "*:trace:* must be withheld");
            assertFalse(output.containsKey("httpCallError"), "*Error must be withheld");

            var stepKeys = simple.getConversationSteps().getFirst().getConversationStep().stream()
                    .map(ConversationStepData::getKey).toList();
            assertTrue(stepKeys.contains("output"));
            assertFalse(stepKeys.contains("audit:compiled_prompt"), "audit:* must be withheld from step data");
            assertFalse(stepKeys.contains("langchain:trace:1"), "*:trace:* must be withheld from step data");
            assertFalse(stepKeys.contains("httpCallError"), "*Error must be withheld from step data");
        }

        @Test
        @DisplayName("returnDetailed=true keeps audit:token_usage, the one audit entry /v1 builds its usage block from")
        void detailedKeepsTokenUsage() {
            Map<String, Object> usage = Map.of("inputTokens", 10, "outputTokens", 5, "totalTokens", 15);
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationId("conv-usage");
            snapshot.setAgentId("agent-1");
            snapshot.setAgentVersion(1);
            var output = new ConversationOutput();
            output.put(MemoryKeys.AUDIT_TOKEN_USAGE, usage);
            output.put("audit:compiled_prompt", "system prompt text");
            snapshot.getConversationOutputs().add(output);
            var step = new ConversationStepSnapshot();
            var workflow = new WorkflowRunSnapshot();
            workflow.getLifecycleTasks().add(new ResultSnapshot(MemoryKeys.AUDIT_TOKEN_USAGE, usage, null, new Date(), null, true));
            workflow.getLifecycleTasks().add(new ResultSnapshot("audit:compiled_prompt", "system prompt text", null, new Date(), null, true));
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false);

            var stepData = simple.getConversationSteps().getFirst().getConversationStep();
            var kept = stepData.stream().filter(d -> MemoryKeys.AUDIT_TOKEN_USAGE.equals(d.getKey())).findFirst().orElseThrow();
            assertEquals(usage, kept.getValue(), "the counts must arrive unmasked");
            assertTrue(stepData.stream().noneMatch(d -> "audit:compiled_prompt".equals(d.getKey())), "the rest of audit:* stays withheld");
            assertFalse(simple.getConversationOutputs().getFirst().containsKey("audit:compiled_prompt"));
        }

        @Test
        @DisplayName("returnDetailed=true must redact secrets nested inside a structured (Map/List) value")
        void detailedRedactsStructuredValues() {
            // A secret embedded in a deserialized httpCall response body (a Map/List under
            // an agent-chosen, non-denylisted key) must not reach the detailed view raw.
            String secret = "sk-ant-abcdefghijklmnopqrstuvwxyz012345";
            Object body = Map.of("token", secret, "nested", List.of(Map.of("apiKey", secret)));

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationId("conv-struct");
            snapshot.setAgentId("agent-1");
            snapshot.setAgentVersion(1);
            var output = new ConversationOutput();
            output.put("httpCall:myApi", body);
            snapshot.getConversationOutputs().add(output);
            var step = new ConversationStepSnapshot();
            var workflow = new WorkflowRunSnapshot();
            workflow.getLifecycleTasks().add(new ResultSnapshot("httpCall:myApi", body, null, new Date(), null, true));
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false);

            String outStr = String.valueOf(simple.getConversationOutputs().getFirst().get("httpCall:myApi"));
            assertFalse(outStr.contains(secret), "the raw secret must not survive in a structured output value");
            assertTrue(outStr.contains("<REDACTED>"), "the nested secret must be masked");

            var stepData = simple.getConversationSteps().getFirst().getConversationStep().stream()
                    .filter(d -> "httpCall:myApi".equals(d.getKey())).findFirst().orElseThrow();
            String stepStr = String.valueOf(stepData.getValue());
            assertFalse(stepStr.contains(secret), "the raw secret must not survive in a structured step value");
            assertTrue(stepStr.contains("<REDACTED>"), "the nested secret must be masked in step data");
        }

        @Test
        @DisplayName("returnDetailed=true masks a shapeless credential under a credential-named key")
        void detailedMasksValueUnderCredentialNamedKey() {
            // "mytenantsecret12345" has no credential SHAPE (no sk-/Bearer prefix), so
            // only the key says what it is — and walking the Map separates key from
            // value. The key must be judged before the value is recursed into.
            String shapeless = "mytenantsecret12345";
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("apiKey", shapeless);
            body.put("auth", Map.of("password", shapeless, "clientSecret", List.of(shapeless)));
            // a non-credential key nested under a credential key inherits the masking
            body.put("authorization", Map.of("value", "tenant-credential-9876"));
            body.put("accessToken", 1234567890123L);
            body.put("vaultToken", "${vault:tenant-key}");
            body.put("maxTokens", 4096);
            body.put("name", "ordinary-value-kept");

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationId("conv-shapeless");
            snapshot.setAgentId("agent-1");
            snapshot.setAgentVersion(1);
            var output = new ConversationOutput();
            output.put("httpCall:myApi", body);
            output.put("token", shapeless);
            snapshot.getConversationOutputs().add(output);
            var step = new ConversationStepSnapshot();
            var workflow = new WorkflowRunSnapshot();
            workflow.getLifecycleTasks().add(new ResultSnapshot("httpCall:myApi", body, null, new Date(), null, true));
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false);

            var out = simple.getConversationOutputs().getFirst();
            String outStr = String.valueOf(out.get("httpCall:myApi"));
            assertFalse(outStr.contains(shapeless), "a shapeless credential under a credential key must be masked: " + outStr);
            assertFalse(outStr.contains("1234567890123"), "a numeric credential under a credential key must be masked");
            assertFalse(outStr.contains("tenant-credential-9876"), "everything under a credential key is masked, at any depth");
            assertTrue(outStr.contains("${vault:tenant-key}"), "a vault reference is a pointer, not a secret");
            assertTrue(outStr.contains("4096"), "a short value under the 8-character floor is kept");
            assertTrue(outStr.contains("ordinary-value-kept"), "a non-credential key is not masked");
            assertFalse(String.valueOf(out.get("token")).contains(shapeless), "a top-level credential key is masked too");

            var stepData = simple.getConversationSteps().getFirst().getConversationStep().stream()
                    .filter(d -> "httpCall:myApi".equals(d.getKey())).findFirst().orElseThrow();
            assertFalse(String.valueOf(stepData.getValue()).contains(shapeless),
                    "a shapeless credential under a credential key must be masked in step data");
        }

        @Test
        @DisplayName("returnDetailed=true masks a credential used as a map KEY beneath a credential-named key")
        void detailedMasksKeysBeneathCredentialNamedKey() {
            String shapelessKey = "mytenantcredential123";
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("authorization", Map.of(shapelessKey, "value"));
            body.put("secrets", List.of(Map.of(shapelessKey + "b", "x")));
            body.put("name", "ordinary-value-kept");

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationId("conv-keys");
            snapshot.setAgentId("agent-1");
            snapshot.setAgentVersion(1);
            var output = new ConversationOutput();
            output.put("httpCall:myApi", body);
            snapshot.getConversationOutputs().add(output);
            var step = new ConversationStepSnapshot();
            var workflow = new WorkflowRunSnapshot();
            workflow.getLifecycleTasks().add(new ResultSnapshot("httpCall:myApi", body, null, new Date(), null, true));
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false);

            String outStr = String.valueOf(simple.getConversationOutputs().getFirst().get("httpCall:myApi"));
            assertFalse(outStr.contains(shapelessKey), "a credential used as a key under a credential key must be masked: " + outStr);
            assertTrue(outStr.contains("ordinary-value-kept"), "a non-credential key is not masked");
            var stepData = simple.getConversationSteps().getFirst().getConversationStep().stream()
                    .filter(d -> "httpCall:myApi".equals(d.getKey())).findFirst().orElseThrow();
            assertFalse(String.valueOf(stepData.getValue()).contains(shapelessKey),
                    "the same key must be masked in step data");
        }

        @Test
        @DisplayName("returnDetailed=true must redact secrets in map KEYS and in Object[] elements")
        void detailedRedactsMapKeysAndArrays() {
            // A credential can sit in a map key (a token-keyed lookup) or in a String[]
            // — neither may pass through the detailed projection raw.
            String secret = "sk-ant-abcdefghijklmnopqrstuvwxyz012345";
            Object body = Map.of(secret, "value", "list", new String[]{secret});

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationId("conv-keys");
            snapshot.setAgentId("agent-1");
            snapshot.setAgentVersion(1);
            var output = new ConversationOutput();
            output.put("httpCall:myApi", body);
            output.put("httpCall:array", new Object[]{secret, List.of(secret)});
            snapshot.getConversationOutputs().add(output);
            var step = new ConversationStepSnapshot();
            var workflow = new WorkflowRunSnapshot();
            workflow.getLifecycleTasks().add(new ResultSnapshot("httpCall:myApi", body, null, new Date(), null, true));
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);

            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false);

            var out = simple.getConversationOutputs().getFirst();
            var map = (Map<?, ?>) out.get("httpCall:myApi");
            assertFalse(map.keySet().stream().anyMatch(k -> String.valueOf(k).contains(secret)),
                    "a secret map key must be redacted");
            assertFalse(Arrays.deepToString((Object[]) map.get("list")).contains(secret),
                    "a secret inside a String[] must be redacted");
            assertFalse(Arrays.deepToString((Object[]) out.get("httpCall:array")).contains(secret),
                    "a secret inside an Object[] output value must be redacted");

            var stepData = simple.getConversationSteps().getFirst().getConversationStep().stream()
                    .filter(d -> "httpCall:myApi".equals(d.getKey())).findFirst().orElseThrow();
            var stepMap = (Map<?, ?>) stepData.getValue();
            assertFalse(stepMap.keySet().stream().anyMatch(k -> String.valueOf(k).contains(secret)),
                    "a secret map key must be redacted in step data");
            assertFalse(Arrays.deepToString((Object[]) stepMap.get("list")).contains(secret),
                    "a secret inside a String[] must be redacted in step data");
        }

        @Test
        @DisplayName("should set undoAvailable=true when >1 steps")
        void undoAvailable() {
            var snapshot = buildMultiStepSnapshot(3);
            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false);
            assertTrue(simple.isUndoAvailable());
        }

        @Test
        @DisplayName("should set undoAvailable=false for single step")
        void undoNotAvailable() {
            var snapshot = buildMultiStepSnapshot(1);
            var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false);
            assertFalse(simple.isUndoAvailable());
        }
    }

    // ─── convertSimpleConversationMemorySnapshot with returningFields ───

    @Nested
    @DisplayName("convertSimpleConversationMemorySnapshot with returningFields")
    class ReturningFields {

        @Test
        @DisplayName("should null out steps when not in returningFields")
        void excludeSteps() {
            var snapshot = buildMultiStepSnapshot(2);
            var simple = ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(
                    snapshot, true, true, List.of("conversationOutputs"));
            assertNull(simple.getConversationSteps());
        }

        @Test
        @DisplayName("should null out properties when not in returningFields")
        void excludeProperties() {
            var snapshot = buildMultiStepSnapshot(2);
            var simple = ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(
                    snapshot, true, true, List.of("conversationSteps"));
            assertNull(simple.getConversationProperties());
        }

        @Test
        @DisplayName("should include everything when returningFields is null")
        void nullReturningFields() {
            var snapshot = buildMultiStepSnapshot(2);
            var simple = ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(
                    snapshot, true, true, null);
            assertNotNull(simple.getConversationSteps());
            assertNotNull(simple.getConversationOutputs());
            assertNotNull(simple.getConversationProperties());
        }

        /**
         * A present-but-empty query parameter ({@code ?returningFields=}) binds as
         * {@code [""]}, and LLM-generated tools make that shape routine: every
         * generated parameter is required, so a model with no filter to express sends
         * the empty string. Treating {@code [""]} as a selection nulled steps, outputs
         * AND properties — the operator's test-drive read-back returned a snapshot with
         * nothing to quote, so a working agent looked broken. Blank entries mean NO
         * filter.
         */
        @Test
        @DisplayName("a blank entry means NO filter, not 'select nothing'")
        void blankEntryMeansNoFilter() {
            var snapshot = buildMultiStepSnapshot(2);
            var simple = ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(
                    snapshot, true, true, List.of(""));
            assertNotNull(simple.getConversationSteps(), "[\"\"] must behave like no filter");
            assertNotNull(simple.getConversationOutputs());
            assertNotNull(simple.getConversationProperties());
        }

        @Test
        @DisplayName("blank entries are dropped, real entries still filter")
        void blankBesideRealEntryStillFilters() {
            var snapshot = buildMultiStepSnapshot(2);
            var simple = ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(
                    snapshot, true, true, List.of("", "conversationOutputs", "  "));
            assertNull(simple.getConversationSteps(), "the real entry keeps filtering");
            assertNotNull(simple.getConversationOutputs());
        }
    }

    // ─── Test Helpers ────────────────────────────────────────────

    // =================================================================
    // conversationCost — the in-process running total of audit:cost
    // =================================================================

    private static ConversationMemorySnapshot snapshotWithStepCosts(Object... perStepCosts) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId("conv-cost");
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(1);
        for (Object cost : perStepCosts) {
            snapshot.getConversationOutputs().add(new ConversationOutput());
            var workflow = new WorkflowRunSnapshot();
            if (cost != null) {
                workflow.getLifecycleTasks().add(new ResultSnapshot(MemoryKeys.AUDIT_COST, cost, null, new Date(), null, false));
            }
            var step = new ConversationStepSnapshot();
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);
        }
        return snapshot;
    }

    @Test
    @DisplayName("conversationCost sums audit:cost over every step, even when only the current step is returned")
    void conversationCostSumsEveryStep() {
        var simple = ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(snapshotWithStepCosts(0.05, null, 0.07), true, true,
                null);

        assertEquals(1, simple.getConversationSteps().size(), "only the current step is projected");
        assertEquals(0.12, simple.getConversationCost(), 1e-9, "audit:cost is per step, so the conversation's spend is the sum");
    }

    @Test
    @DisplayName("conversationCost is null when no step carried a cost, and skips non-finite or negative values")
    void conversationCostAbsentOrPoisoned() {
        assertNull(ConversationMemoryUtilities.convertSimpleConversationMemory(snapshotWithStepCosts(null, null), true, true)
                .getConversationCost());
        assertEquals(0.05, ConversationMemoryUtilities.convertSimpleConversationMemory(
                snapshotWithStepCosts(Double.NaN, 0.05, Double.POSITIVE_INFINITY, -1.0, "x"), false, false).getConversationCost(), 1e-9);
    }

    @Test
    @DisplayName("conversationCost never reaches the wire")
    void conversationCostIsNotSerialized() throws Exception {
        var simple = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshotWithStepCosts(0.05), true, false);
        assertNotNull(simple.getConversationCost());

        String json = new ObjectMapper().findAndRegisterModules().writeValueAsString(simple);

        assertFalse(json.contains("conversationCost"), json);
        assertFalse(json.contains("audit:cost"), json);
    }

    private ConversationMemorySnapshot buildSnapshotWithOutputs(String... keys) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId("conv-1");
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(1);

        var output = new ConversationOutput();
        for (String key : keys) {
            output.put(key, "value-of-" + key);
        }
        snapshot.getConversationOutputs().add(output);

        // Need at least one step with matching data
        var step = new ConversationStepSnapshot();
        var workflow = new WorkflowRunSnapshot();
        for (String key : keys) {
            workflow.getLifecycleTasks().add(
                    new ResultSnapshot(key, "value-of-" + key, null, new Date(), null, true));
        }
        step.getWorkflows().add(workflow);
        snapshot.getConversationSteps().add(step);

        return snapshot;
    }

    private ConversationMemorySnapshot buildMultiStepSnapshot(int stepCount) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId("conv-multi");
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(1);
        snapshot.setConversationState(ConversationState.ENDED);

        for (int i = 0; i < stepCount; i++) {
            var output = new ConversationOutput();
            output.put("input:initial", "input-" + i);
            output.put("output", "output-" + i);
            snapshot.getConversationOutputs().add(output);

            var step = new ConversationStepSnapshot();
            var workflow = new WorkflowRunSnapshot();
            workflow.getLifecycleTasks().add(
                    new ResultSnapshot("input:initial", "input-" + i, null, new Date(), null, true));
            workflow.getLifecycleTasks().add(
                    new ResultSnapshot("output", "output-" + i, null, new Date(), null, true));
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);
        }

        return snapshot;
    }
}
