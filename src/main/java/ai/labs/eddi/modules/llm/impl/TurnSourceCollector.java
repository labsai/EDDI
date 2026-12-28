/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.modules.llm.guardrails.SourceText;
import ai.labs.eddi.modules.llm.guardrails.TurnSourceContributor;
import ai.labs.eddi.modules.llm.guardrails.TurnSources;
import ai.labs.eddi.modules.llm.guardrails.impl.NearCopyGuardrail;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.GuardrailConfig;
import ai.labs.eddi.modules.llm.tools.impl.DiscoverToolsTool;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Collects the source texts of a turn for a task that configures a
 * {@code near-copy} guardrail: contributed texts, the retrieved context and the
 * results of the tools the turn called (read from the turn's tool trace, which
 * survives a human-in-the-loop pause). For any other task it returns
 * {@link TurnSources#EMPTY} without looking at anything.
 */
@ApplicationScoped
public class TurnSourceCollector {

    private static final Logger LOGGER = Logger.getLogger(TurnSourceCollector.class);

    /**
     * Step data key prefix of the turn's retrieved context, followed by the task
     * id. Stored only for a task that has a {@code near-copy} guardrail, so that
     * the tool-call check and a resumed turn can compare with it.
     */
    static final String RETRIEVED_KEY_PREFIX = "guardrail:sources:retrieved:";

    static final int MAX_SOURCES = 128;
    static final int MAX_TOTAL_CHARS = 1_000_000;
    /**
     * What is kept of the retrieved context in step data. Stored text of this
     * length counts as cut.
     */
    static final int MAX_RETRIEVED_CHARS = 200_000;

    private final List<TurnSourceContributor> contributors;

    @Inject
    public TurnSourceCollector(@Any Instance<TurnSourceContributor> contributors) {
        this(contributors.stream().toList());
    }

    TurnSourceCollector(List<TurnSourceContributor> contributors) {
        this.contributors = List.copyOf(contributors);
    }

    /** Whether this task compares text with the turn's sources. */
    static boolean configured(LlmConfiguration.Task task) {
        return task != null && (hasNearCopy(task.getOutputGuardrails()) || hasNearCopy(task.getToolCallGuardrails()));
    }

    private static boolean hasNearCopy(List<? extends GuardrailConfig> configs) {
        return configs != null && configs.stream().anyMatch(c -> c != null && NearCopyGuardrail.TYPE.equals(c.getType()));
    }

    /** The step data key of a task's retrieved context. */
    static String retrievedKey(LlmConfiguration.Task task) {
        return RETRIEVED_KEY_PREFIX + task.getId();
    }

    /** The retrieved context as far as it is kept in step data. */
    static String keptRetrieved(String context) {
        return context.length() > MAX_RETRIEVED_CHARS ? context.substring(0, MAX_RETRIEVED_CHARS) : context;
    }

    /**
     * @param trace
     *            the turn's tool trace, or null
     * @param transcript
     *            messages of the running tool loop, or null: the tool results after
     *            the last user message that the trace does not hold (an escalated
     *            cascade step carries the earlier step's)
     */
    TurnSources collect(IConversationMemory memory, LlmConfiguration.Task task, List<Map<String, Object>> trace, List<ChatMessage> transcript) {
        if (!configured(task)) {
            return TurnSources.EMPTY;
        }
        Bounded out = new Bounded();
        for (TurnSourceContributor contributor : contributors) {
            try {
                List<SourceText> added = contributor.sourcesFor(memory, task.getId());
                if (added != null) {
                    added.forEach(s -> {
                        if (s != null) {
                            out.add(SourceText.KIND_CONTRIBUTED, s.name(), s.text());
                        }
                    });
                }
            } catch (RuntimeException e) {
                LOGGER.warnf("A turn source contributor failed for task '%s' (%s)", task.getId(), e.getClass().getSimpleName());
                out.cut.add(SourceText.KIND_CONTRIBUTED);
            }
        }
        String retrieved = retrieved(memory.getCurrentStep(), task);
        if (retrieved != null) {
            out.add(SourceText.KIND_RETRIEVED, "", retrieved);
            if (retrieved.length() >= MAX_RETRIEVED_CHARS) {
                out.cut.add(SourceText.KIND_RETRIEVED);
            }
        }
        Set<String> callIds = new HashSet<>();
        if (trace != null) {
            for (Map<String, Object> entry : trace) {
                if (entry == null || !"tool_result".equals(entry.get("type")) || !(entry.get("result") instanceof String result)) {
                    continue;
                }
                if (entry.get("callId") instanceof String id) {
                    callIds.add(id);
                }
                String tool = entry.get("tool") instanceof String t ? t : "";
                if (Boolean.TRUE.equals(entry.get(ToolLoopRunner.TRACE_FAILED))
                        || Boolean.TRUE.equals(entry.get(ToolLoopRunner.TRACE_NOT_EXECUTED)) || DiscoverToolsTool.NAME.equals(tool)) {
                    continue;
                }
                out.add(SourceText.KIND_TOOLS, tool, unquoted(result));
            }
        }
        if (transcript != null) {
            int from = 0;
            for (int i = 0; i < transcript.size(); i++) {
                if (transcript.get(i) instanceof UserMessage) {
                    from = i + 1;
                }
            }
            for (ChatMessage message : transcript.subList(from, transcript.size())) {
                if (message instanceof ToolExecutionResultMessage result && !callIds.contains(result.id())
                        && !DiscoverToolsTool.NAME.equals(result.toolName())) {
                    out.add(SourceText.KIND_TOOLS, result.toolName(), unquoted(result.text()));
                }
            }
        }
        return new TurnSources(out.texts, out.cut);
    }

    private static String retrieved(IConversationStep step, LlmConfiguration.Task task) {
        if (step == null) {
            return null;
        }
        IData<Object> data = step.getData(retrievedKey(task));
        return data != null && data.getResult() instanceof String text && !text.isEmpty() ? text : null;
    }

    /**
     * Undoes the rewrite of delimiter-shaped text in a tool result, whose added
     * word would otherwise break a run of copied words.
     */
    private static String unquoted(String text) {
        return text == null ? "" : text.replace("[quoted: ", "[");
    }

    private static final class Bounded {
        private final List<SourceText> texts = new ArrayList<>();
        private final Set<String> cut = new HashSet<>();
        private int chars;

        void add(String kind, String name, String text) {
            if (text == null || text.isEmpty()) {
                return;
            }
            int room = MAX_TOTAL_CHARS - chars;
            if (texts.size() >= MAX_SOURCES || room <= 0) {
                cut.add(kind);
                return;
            }
            if (text.length() > room) {
                cut.add(kind);
                text = text.substring(0, room);
            }
            chars += text.length();
            texts.add(new SourceText(kind, name, text));
        }
    }
}
