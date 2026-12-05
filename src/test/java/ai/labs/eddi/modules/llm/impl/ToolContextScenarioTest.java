/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.ToolContextConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The defect this feature exists for, replayed from a sanitized trace in the
 * shape of a real conversation: turn 4 creates an item (a HITL-approved POST
 * whose trace predates source/endpoint recording), turn 5 fails to read it
 * back, and turns 6 to 10 only list items. At turn 11 the created id is six
 * turns old — outside the default window — and the model must still be able to
 * see it.
 */
@DisplayName("Tool context — create, then act on it six turns later (sanitized trace)")
class ToolContextScenarioTest {

    private ToolContextFixtures.Fixture fixture;
    private LlmConfiguration.Task task;

    @BeforeEach
    void setUp() throws Exception {
        fixture = ToolContextFixtures.load(ToolContextFixtures.CREATE_THEN_LOOKUP);
        task = new LlmConfiguration.Task();
        task.setId(fixture.taskId());
        task.setType(fixture.taskType());
        task.setToolContext(new ToolContextConfig());
    }

    private ToolContextBuilder.Block build() {
        return ToolContextBuilder.build(ToolContextFixtures.memoryOf(fixture, "aabbccddeeff112233445566"), task, () -> null);
    }

    @Test
    @DisplayName("with the defaults the turn-11 block carries the created id, the failed read and no catalog noise")
    void defaultsKeepTheCreatedId() {
        var block = build();
        String text = block.text();

        assertTrue(text.contains(fixture.createdId()), text);
        assertTrue(text.contains("turn 4 · 2026-11-24T20:04Z · post_api_items {\"requestBody\":{\"title\":\"Onboarding\""), text);
        assertTrue(text.contains("get_api_items_itemId {\"itemId\":\"" + fixture.createdId()
                + "\"} → failed 400 \"Invalid request\""), text);
        assertFalse(text.contains("discover_tools"), "excluded by default: " + text);
        assertFalse(text.contains("imageUrl") || text.contains("description"), "dropFields: " + text);
        assertFalse(text.contains("turn 1 ") || text.contains("turn 2 ") || text.contains("turn 3 "),
                "unpinned reads older than maxTurns (6) are left out: " + text);
        assertTrue(text.contains("turn 10 "), text);
        assertTrue(block.tokens() <= ToolContextConfig.DEFAULT_MAX_TOKENS, "tokens " + block.tokens());
        assertEquals(ToolContextProbe.withoutEnvelopeIds(text), ToolContextProbe.withoutEnvelopeIds(build().text()),
                "deterministic apart from the envelope's per-build random id");
    }

    @Test
    @DisplayName("without the pin the created id is gone again — the bug the pin fixes")
    void withoutPinTheIdIsLost() {
        task.getToolContext().setPin(List.of());
        task.getToolContext().setMaxTurns(5);

        String text = build().text();
        assertFalse(text.contains("post_api_items"), text);
        assertFalse(text.contains(fixture.createdId()), text);
    }
}
