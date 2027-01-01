/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration.WorkflowStep;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which step of the target a source step takes its credential from. A parser
 * step is written as {@code letter + key}; the letter is its content and picks
 * its parser document. The source is another instance: the same document has
 * another id there.
 */
class WorkflowOnTargetTest {

    private static final String X = "${vault:REDACTED}";

    @Test
    @DisplayName("steps of other types added, removed or moved do not matter for a type that occurs once")
    void singleStepOfItsType() {
        assertKeys(List.of("k1"), workflow(output(), parser("a", X)), workflow(parser("a", "k1")));
        assertKeys(List.of("k1"), workflow(parser("changed", X)), workflow(output(), parser("a", "k1"), output()));
    }

    @Test
    @DisplayName("two parser steps: the same, one edited, moved, one removed, one added")
    void twoSteps() {
        var target = workflow(parser("a", "k1"), parser("b", "k2"));

        assertKeys(List.of("k1", "k2"), workflow(parser("a", X), parser("b", X)), target);
        assertKeys(List.of("k1", "k2"), workflow(parser("a", X), parser("edited", X)), target);
        assertKeys(List.of("k2", "k1"), workflow(parser("b", X), parser("a", X)), target);
        assertKeys(List.of("k2"), workflow(parser("b", X)), target);
        assertKeys(List.of(X, "k1", "k2"), workflow(parser("new", X), parser("a", X), parser("b", X)), target);
    }

    @Test
    @DisplayName("nothing proves which step it is: the placeholder stays")
    void notProvable() {
        var target = workflow(parser("a", "k1"), parser("b", "k2"));

        assertKeys(List.of(X, X), workflow(parser("edited", X), parser("edited too", X)), target);
        assertKeys(List.of("k2", X), workflow(parser("b", X), parser("edited", X)), target);
        assertKeys(List.of(X), workflow(parser("a", X)), workflow(parser("b", "k0"), parser("a", "k1"), parser("a", "k2")));
        assertKeys(List.of(X), workflow(parser("a", X)), workflow(output()));
    }

    @Test
    @DisplayName("two steps that differ in nothing but the credential keep their place while that is all there is to say")
    void sameContentTwice() {
        var target = workflow(parser("a", "k1"), parser("a", "k2"));

        assertKeys(List.of("k1", "k2"), workflow(parser("a", X), output(), parser("a", X)), target);
    }

    @Test
    @DisplayName("a literal does not follow the step to another provider or host, a vault reference of the target does")
    void changedDestination() {
        var source = workflow(parser("a", X));
        fallback(source).put("embeddingProvider", "mistral");

        assertKeys(List.of(X), source, workflow(parser("a", "k1")));
        assertKeys(List.of("${vault:mine}"), source, workflow(parser("a", "${vault:mine}")));
    }

    @Test
    @DisplayName("the source's vault reference gives way to the target's value and travels where there is none")
    void vaultReferenceOfTheSource() {
        assertKeys(List.of("k1"), workflow(parser("a", "${vault:other}")), workflow(parser("a", "k1")));
        assertKeys(List.of("${vault:other}"), workflow(parser("a", "${vault:other}")), workflow(output()));
    }

    @Test
    @DisplayName("references point at the target's resources; the source document is not touched")
    void repointsACopy() {
        var source = workflow(parser("b", X));
        var target = workflow(parser("a", "k1"));

        var result = WorkflowOnTarget.of(source, target);

        assertEquals(uriOf(target), uriOf(result));
        assertEquals(uriOf(workflow(parser("b", X))), uriOf(source));
        assertEquals(X, keyOf(source.getWorkflowSteps().getFirst()));
        assertEquals(X, keyOf(WorkflowOnTarget.of(source, null).getWorkflowSteps().getFirst()));
    }

    @Test
    @DisplayName("which step is which does not depend on a credential the source writes in plain text")
    void literalInTheSourceDecidesNothing() {
        for (String stored : List.of("k1", "k2")) {
            assertKeys(List.of("k1", "rest"), workflow(parser("a", "k1"), parser("b", X)),
                    workflow(parser("a", stored), parser("b", "rest")));
            assertKeys(List.of("rest", "k1"), workflow(parser("edited", X), parser("b", "k1")),
                    workflow(parser("a", "rest"), parser("b", stored)));
        }
    }

    private static void assertKeys(List<String> expected, WorkflowConfiguration source, WorkflowConfiguration target) {
        source.getWorkflowSteps().stream().filter(step -> step.getConfig().containsKey("uri"))
                .forEach(step -> step.getConfig().compute("uri", (key, uri) -> uri.toString().replace("parsers/0", "parsers/f")));
        assertEquals(expected, WorkflowOnTarget.of(source, target).getWorkflowSteps().stream()
                .filter(step -> step.getType().toString().endsWith("parser")).map(WorkflowOnTargetTest::keyOf).toList());
    }

    private static WorkflowConfiguration workflow(WorkflowStep... steps) {
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(steps));
        return workflow;
    }

    private static WorkflowStep output() {
        var step = new WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.output"));
        return step;
    }

    private static WorkflowStep parser(String content, String key) {
        var step = new WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.parser"));
        String id = String.format("%024x", content.hashCode() & 0xffffffffL);
        step.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.parser/parserstore/parsers/" + id + "?version=1",
                "semanticFallback", new HashMap<>(Map.of("embeddingProvider", "openai",
                        "embeddingParameters", new HashMap<>(Map.of("apiKey", key)),
                        "examples", List.of(Map.of("text", content)))))));
        return step;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fallback(WorkflowConfiguration workflow) {
        return (Map<String, Object>) workflow.getWorkflowSteps().getFirst().getConfig().get("semanticFallback");
    }

    private static String keyOf(WorkflowStep step) {
        var fallback = (Map<?, ?>) step.getConfig().get("semanticFallback");
        return (String) ((Map<?, ?>) fallback.get("embeddingParameters")).get("apiKey");
    }

    private static Object uriOf(WorkflowConfiguration workflow) {
        return workflow.getWorkflowSteps().getFirst().getConfig().get("uri");
    }
}
