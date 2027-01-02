/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.guardrails;

/**
 * One text of a turn that the answer may have copied from: retrieved context, a
 * tool result, or something a {@link TurnSourceContributor} added.
 *
 * @param kind
 *            {@link #KIND_RETRIEVED}, {@link #KIND_TOOLS} or
 *            {@link #KIND_CONTRIBUTED}
 * @param name
 *            the tool's or contributor's name, or empty
 * @param text
 *            the source text; never recorded or sent to a model by a guardrail
 */
public record SourceText(String kind, String name, String text) {

    /** RAG and {@code httpCallRag} context retrieved for the turn. */
    public static final String KIND_RETRIEVED = "retrieved";

    /** A result of a tool the turn called. */
    public static final String KIND_TOOLS = "tools";

    /** Added by a {@link TurnSourceContributor}. */
    public static final String KIND_CONTRIBUTED = "contributed";

    public SourceText {
        name = name != null ? name : "";
        text = text != null ? text : "";
    }
}
