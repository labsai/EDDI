/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

/**
 * What a change of an agent is called when its owner is asked to look at it.
 * Clients translate the names: never rename one.
 */
public enum ChainPart {
    /** The texts sent to the language model. */
    PROMPT,
    /** Which provider and model answer, cascade steps and judge included. */
    MODEL,
    /** Where that model is reached. */
    MODEL_ADDRESS,
    /** Every other setting of the language-model tasks. */
    MODEL_SETTINGS,
    /** API calls, MCP servers, remote agents and built-in tools. */
    TOOLS,
    /** Which steps run, in which order. */
    WORKFLOW_STEPS,
    /** The content of rules, properties, outputs and dictionaries. */
    STEP_CONTENT,
    /** The other, shared knowledge bases. */
    KNOWLEDGE_BASES,
    /** The agent's own settings. */
    AGENT_SETTINGS,
    /**
     * What a prompt snippet or a global variable that the agent names holds. The
     * names are in {@link ApprovalOverview.AgentApproval#changedValues()}.
     */
    SNIPPETS_AND_VARIABLES
}
