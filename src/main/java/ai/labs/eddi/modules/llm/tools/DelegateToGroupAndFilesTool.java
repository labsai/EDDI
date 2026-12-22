/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;

import java.util.List;
import java.util.Objects;

/**
 * {@code delegateToGroup} with a third, optional argument: names of files of
 * this conversation to hand to the group discussion.
 * <p>
 * A second class with the same tool name, for the reason
 * {@link ConverseWithAgentAndFilesTool} gives: langchain4j reflects one
 * specification per {@code @Tool} method. {@code DynamicAgentToolsProvider}
 * assembles exactly one of the two — this one only when the agent's
 * {@code documents.sharing.delegation} is on and the conversation's memory
 * shows a stored file (I8). Every guardrail is the wrapped
 * {@link DelegateToGroupTool}'s.
 *
 * @since 6.7.0
 */
@Vetoed // Instantiated per tool assembly by DynamicAgentToolsProvider — not a CDI bean
public class DelegateToGroupAndFilesTool {

    private final DelegateToGroupTool core;

    /**
     * @param core
     *            the tool this one extends, built with an
     *            {@link AttachmentShareBinding}
     */
    public DelegateToGroupAndFilesTool(DelegateToGroupTool core) {
        this.core = Objects.requireNonNull(core, "core");
    }

    @Tool("Start a discussion of another agent group on a question and receive its synthesized answer. Only the groups this "
            + "agent is allowed to delegate to can be used. If the discussion takes longer than the wait limit, you receive its "
            + "groupConversationId and status instead; it keeps running. "
            + "Files of this conversation can be handed to the group by name; every member receives them.")
    public String delegateToGroup(@P("The ID of the group to start a discussion with") String groupId,
                                  @P("The question or instruction for the group") String instruction,
                                  @P(value = "Optional: files from this conversation to hand to the group, each by its exact name as "
                                          + "listAttachments shows it (not its ref). When two files share a name, the reply numbers "
                                          + "them with their type and size; pass that number instead.",
                                     required = false) List<String> attachments) {
        return core.delegate(groupId, instruction, attachments);
    }
}
