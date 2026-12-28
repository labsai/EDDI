/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.guardrails;

import ai.labs.eddi.engine.memory.IConversationMemory;

import java.util.List;

/**
 * A component that adds source texts to a turn for guardrails that compare the
 * answer with its sources ({@code near-copy}). Implement it as an
 * {@code @ApplicationScoped} CDI bean; it is asked only when the task
 * configures such a guardrail. The texts are reported as kind
 * {@link SourceText#KIND_CONTRIBUTED}.
 * <p>
 * Read only: it must not write to the memory (it may run on a tool-loop thread)
 * and should be cheap. A contributor that throws counts as sources that could
 * not be read, so the check is not a clean pass.
 */
public interface TurnSourceContributor {

    /** The source texts of the current turn of {@code memory}; may be empty. */
    List<SourceText> sourcesFor(IConversationMemory memory, String llmTaskId);
}
