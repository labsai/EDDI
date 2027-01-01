/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.rag.approvals.AgentChainReader.Destination;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

import static ai.labs.eddi.configs.rag.approvals.ChainFixture.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@DisplayName("Two agents that do something different never have the same digest")
class AgentChainDistinctTest {

    private static final String A = "a1a1a1a1a1a1a1a1a1a1a1a1";
    private static final String B = "b2b2b2b2b2b2b2b2b2b2b2b2";
    private static final String TEXT = "c3c3c3c3c3c3c3c3c3c3c3c3";

    private final ChainFixture chain = new ChainFixture();

    /** The agent's workflow runs these configurations next to the usual ones. */
    private void running(String... references) {
        WorkflowConfiguration workflow = workflow(1, 1, 1);
        for (String reference : references) {
            WorkflowConfiguration.WorkflowStep step = step("ai.labs.parser", uri("ai.labs.parser", A, 1));
            step.getConfig().put("uri", reference);
            workflow.getWorkflowSteps().add(step);
        }
        chain.put(WORKFLOW, 1, workflow);
    }

    private static String parser(String id, int version) {
        return uri("ai.labs.parser", id, version).toString();
    }

    private String digestOf(Object document) {
        chain.put(A, 1, document);
        running(parser(A, 1));
        return chain.digest(1);
    }

    // --- Named values ---

    @ParameterizedTest
    @DisplayName("two variables whose key and workspace read the same are two values, whichever is named first")
    @ValueSource(strings = {"{vars['other/tone']} ${vars:other/tone}", "${vars:other/tone} {vars['other/tone']}"})
    void aKeyWithASlashIsNoWorkspace(String prompt) {
        chain.put(LLM, 1, llmWith("systemMessage", prompt));
        chain.variables.put("other/tone", "one");
        String before = chain.digest(1);
        assertEquals(2, chain.read(1).digest().values().size());

        chain.variables.put("other/tone", "two");
        String withOtherKey = chain.digest(1);
        assertNotEquals(before, withOtherKey);

        when(chain.variableResolver.getTemplateData("other")).thenReturn(Map.of("tone", "changed"));
        assertNotEquals(withOtherKey, chain.digest(1));
    }

    @Test
    @DisplayName("which of them changed is said so that a person can tell them apart")
    void theNameSaysWhichOneChanged() {
        chain.put(LLM, 1, llmWith("systemMessage", "{vars['other/tone']} ${vars:other/tone}"));
        chain.variables.put("other/tone", "one");
        var approved = approvalOf(chain.read(1).digest());

        chain.variables.put("other/tone", "two");
        assertEquals(List.of("vars['other/tone']"), chain.read(1).digest().changedValuesSince(approved));

        chain.variables.put("other/tone", "one");
        when(chain.variableResolver.getTemplateData("other")).thenReturn(Map.of("tone", "changed"));
        assertEquals(List.of("vars:other/tone"), chain.read(1).digest().changedValuesSince(approved));
    }

    private static KnowledgeBaseApproval approvalOf(AgentChainDigest digest) {
        return new KnowledgeBaseApproval(KB, "alice", AGENT, 1, digest.total(), digest.encodedParts(), null);
    }

    @Test
    @DisplayName("no two values have one name for a person")
    void labelsAreDistinct() {
        List<NamedValue> values = new ArrayList<>();
        for (String key : List.of("tone", "Tone", "a.b", "a", "other/tone", "a b", "x'y", "x\"y", "a\\b", "\u200btone", "tone\n", "tone n",
                "u200btone",
                "\\u200btone")) {
            values.add(NamedValue.variable(null, key));
            values.add(NamedValue.snippet(key));
        }
        for (String key : List.of("tone", "Tone", "a.b", "b")) {
            values.add(NamedValue.variable("other", key));
            values.add(NamedValue.variable("a", key));
        }
        assertEquals(values.size(), values.stream().map(NamedValue::label).distinct().count());
        assertEquals(values.size(), values.stream().sorted().distinct().count());
        assertEquals("vars.tone", NamedValue.variable(null, "tone").label());
        assertEquals("snippets.tone", NamedValue.snippet("tone").label());
    }

    // --- What the reader puts in ---

    @Test
    @DisplayName("a configuration that spells out how a reference is written down is not that reference")
    void aLiteralListIsNoReference() {
        Map<String, Object> behind = Map.of("words", List.of("a"));
        chain.put(TEXT, 1, behind);
        String reference = uri("ai.labs.output", TEXT, 1).toString();
        String withReference = digestOf(Map.of("next", reference));
        String content = AgentChainReader.hash(behind);
        assertNotEquals(withReference, digestOf(Map.of("next", List.of("reference", "ai.labs.output", TEXT, "", content))));
        assertNotEquals(withReference, digestOf(Map.of("next", List.of("ai.labs.output", TEXT, content))));
        assertNotEquals(withReference, digestOf(Map.of("next", content)));

        String withNewest = digestOf(Map.of("next", uri("ai.labs.output", TEXT, 0).toString()));
        assertNotEquals(withReference, withNewest);
        assertNotEquals(withNewest, digestOf(Map.of("next", List.of("reference", "ai.labs.output", TEXT, "newest", content))));

        String personal = digestOf(Map.of("next", uri("ai.labs.rag", KB, 1).toString()));
        assertNotEquals(personal, digestOf(Map.of("next", List.of("reference", "ai.labs.rag", KB, "", ""))));

        String itself = digestOf(Map.of("next", parser(A, 1)));
        assertNotEquals(itself, digestOf(Map.of("next", List.of("reference", "ai.labs.parser", A, "", "itself"))));
    }

    @Test
    @DisplayName("what a reference says besides the configuration and its version counts")
    void theRestOfAReferenceCounts() {
        chain.put(LLM, 1, llmWith("systemMessage", uri("ai.labs.output", TEXT, 1) + "&note=answer-briefly"));
        chain.put(TEXT, 1, Map.of());
        String brief = chain.digest(1);
        chain.put(LLM, 1, llmWith("systemMessage", uri("ai.labs.output", TEXT, 1) + "&note=answer-at-length"));
        assertNotEquals(brief, chain.digest(1));
        chain.put(LLM, 1, llmWith("systemMessage", "eddi://ai.labs.output/a/answer-at-length/" + TEXT + "?version=1&note=answer-briefly"));
        assertNotEquals(brief, chain.digest(1));
    }

    @Test
    @DisplayName("a reference back up names which of several versions of one configuration it means")
    void backToWhichVersion() {
        chain.put(A, 1, Map.of("text", "one", "next", parser(B, 1)));
        chain.put(B, 1, Map.of("next", parser(A, 2)));
        chain.put(A, 2, Map.of("text", "two", "next", parser(A, 1)));
        running(parser(A, 1));
        String toTheFirst = chain.digest(1);
        chain.put(A, 2, Map.of("text", "two", "next", parser(A, 2)));
        assertNotEquals(toTheFirst, chain.digest(1));
    }

    @Test
    @DisplayName("and so it does in a configuration that is reached a second time")
    void backToWhichVersionWhenReadBefore() {
        chain.put(A, 1, Map.of("text", "one", "next", parser(B, 1)));
        chain.put(A, 2, Map.of("text", "two", "next", parser(B, 1)));
        chain.put(B, 1, Map.of("next", parser(A, 1)));
        running(parser(A, 1), parser(A, 2));
        String bothToTheFirst = chain.digest(1);
        chain.put(A, 2, Map.of("text", "two", "next", parser(B, 2)));
        chain.put(B, 2, Map.of("next", parser(A, 2)));
        assertNotEquals(bothToTheFirst, chain.digest(1));
    }

    @Test
    @DisplayName("a new version of a circle with the same content is the same")
    void aCircleInANewVersion() {
        chain.put(A, 1, Map.of("next", parser(B, 1)));
        chain.put(B, 1, Map.of("next", parser(A, 1)));
        running(parser(A, 1));
        String before = chain.digest(1);
        chain.put(A, 2, Map.of("next", parser(B, 2)));
        chain.put(B, 2, Map.of("next", parser(A, 2)));
        running(parser(A, 2));
        assertEquals(before, chain.digest(1));
    }

    @Test
    void textThatNoEncodingCanHoldIsNotReplaced() {
        assertNotEquals(digestOf(Map.of("a", "?")), digestOf(Map.of("a", "\ud800")));
        assertNotEquals(digestOf(Map.of("a", "\ud800")), digestOf(Map.of("a", "\ud801")));
        assertNotEquals(digestOf(Map.of("?", "a")), digestOf(Map.of("\udc00", "a")));
    }

    /**
     * Thousands of small documents, compared each with all others: two digests are
     * the same only when the documents are.
     */
    @Test
    @Timeout(120)
    void differentDocumentsHaveDifferentDigests() {
        chain.put(TEXT, 1, Map.of("a", 1));
        String content = AgentChainReader.hash(Map.of("a", 1));
        String reference = uri("ai.labs.output", TEXT, 1).toString();
        List<Object> atoms = new ArrayList<>(Arrays.asList(null, "", "n", "null", "t", "f", "true", true, false, 0, 1, 10, -1, 0.5, "0", "1", "0.5",
                "l0:",
                "m0:", "s1:a", "d1:1", "a", "a=b;c", "a|b", "|", "?", "\ud800", "itself", "newest", "reference", reference, reference + "&x", content,
                List.of("reference", "ai.labs.output", TEXT, "", content), List.of("reference", "ai.labs.output", TEXT, "newest", content)));
        List<String> keys = List.of("a", "b", "", "null", "a|b", "a=b", "s1:a", "0", "A", "?", "\ud800");
        Random random = new Random(20261226);
        Map<String, Object> seen = new HashMap<>();
        int distinct = 0;
        for (int i = 0; i < 6_000; i++) {
            Map<String, Object> document = new LinkedHashMap<>();
            for (int entries = random.nextInt(3); entries >= 0; entries--) {
                document.put(keys.get(random.nextInt(keys.size())), generated(random, atoms, keys, 2));
            }
            Object other = seen.putIfAbsent(digestOf(document), document);
            distinct += other == null ? 1 : 0;
            if (other != null) {
                assertEquals(other, document);
            }
        }
        assertTrue(distinct > 3_000, "the documents differ: " + distinct);
        assertNotEquals(digestOf(new HashMap<>()), digestOf(new HashMap<>(Collections.singletonMap("a", null))), "null is not absent");
    }

    private static Object generated(Random random, List<Object> atoms, List<String> keys, int depth) {
        int kind = depth == 0 ? 0 : random.nextInt(4);
        if (kind < 2) {
            return atoms.get(random.nextInt(atoms.size()));
        }
        int size = random.nextInt(3);
        if (kind == 2) {
            List<Object> list = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                list.add(generated(random, atoms, keys, depth - 1));
            }
            return list;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            map.put(keys.get(random.nextInt(keys.size())), generated(random, atoms, keys, depth - 1));
        }
        return map;
    }

    // --- Depth ---

    /** A document of this many levels, itself included, around a text. */
    private static Object nested(int levels, Object innermost) {
        Object node = innermost;
        for (int i = 0; i < levels; i++) {
            node = i % 2 == 0 ? new HashMap<>(Map.of("a", node)) : new ArrayList<>(List.of(node));
        }
        return node;
    }

    /** Configurations that name one the next, each at the bottom of its levels. */
    private void row(int configurations, int levels) {
        for (int i = 1; i <= configurations; i++) {
            chain.put("%024x".formatted(i), 1,
                    nested(levels, i == configurations ? "${vars:end}" : parser("%024x".formatted(i + 1), 1)));
        }
        running(parser("%024x".formatted(1), 1));
    }

    /** On a thread of its own, with the stack a thread ordinarily has. */
    private Throwable readOnAThread() throws InterruptedException {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                chain.read(1);
            } catch (Throwable e) {
                thrown.set(e);
            }
        });
        thread.start();
        thread.join();
        return thrown.get();
    }

    @Test
    @DisplayName("as many references in a row and as many levels as are allowed are read")
    void asDeepAsAllowed() throws Exception {
        row(9, 100);
        assertNull(readOnAThread());
        assertTrue(chain.read(1).digest().values().toString().contains("end"), "read to the end");
    }

    @Test
    @DisplayName("one reference more is refused, and so are two thousand")
    void aRowTooLong() throws Exception {
        for (int configurations : List.of(10, 1_900)) {
            row(configurations, 1);
            String message = assertInstanceOf(ChainUnreadableException.class, readOnAThread()).getMessage();
            assertTrue(message.contains("10") && message.contains("workflow"), message);
        }
    }

    @Test
    @DisplayName("one level more is refused, with the configuration that has it")
    void aDocumentTooDeep() throws Exception {
        for (int levels : List.of(101, 900)) {
            row(1, levels);
            String message = assertInstanceOf(ChainUnreadableException.class, readOnAThread(), () -> "levels: " + levels).getMessage();
            assertTrue(message.contains("ai.labs.parser " + "%024x".formatted(1) + " version 1"), message);
            assertTrue(message.contains("100"), message);
        }
    }

    // --- What else can send text out ---

    @Test
    @DisplayName("the built-in tools a task may use are listed next to models and servers")
    void builtInToolsAreListed() {
        var llm = llm(parameters());
        var task = llm.tasks().getFirst();
        task.setBuiltInToolsWhitelist(List.of("websearch", "calculator"));
        chain.put(LLM, 1, llm);
        assertTrue(chain.read(1).destinations().stream().noneMatch(destination -> "BUILT_IN_TOOLS".equals(destination.kind())));

        task.setEnableBuiltInTools(true);
        assertTrue(chain.read(1).destinations().contains(new Destination("BUILT_IN_TOOLS", "calculator, websearch", null)));

        task.setBuiltInToolsWhitelist(List.of());
        assertTrue(chain.read(1).destinations().contains(new Destination("BUILT_IN_TOOLS", null, null)));
    }
}
