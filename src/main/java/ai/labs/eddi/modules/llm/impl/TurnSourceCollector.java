/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationStep;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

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

    /**
     * Trace entries of a call whose transcript result is not what a tool returned.
     */
    private static final Set<Object> NO_RESULT_ENTRIES = Set.of("tool_error", "hitl_rejected", "hitl_not_executed", "hitl_outcome_unknown",
            "hitl_mandatory_unapproved", "hitl_plan_changed", "hitl_request_changed", "hitl_self_conversation", "hitl_self_ungating");
    /** Trace entries of a call whose result came from the approval journal. */
    private static final Set<Object> REPLAYED_ENTRIES = Set.of("hitl_replayed", "hitl_rejected_after_execution");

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
     *            messages the model was sent, or null: the tool results after the
     *            last user message that the trace does not hold (an escalated
     *            cascade step carries the earlier step's) or holds only shortened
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
        List<ToolExecutionResultMessage> received = resultsOfThisTurn(transcript);
        Set<String> traced = new HashSet<>();
        Set<String> withheld = new HashSet<>();
        Set<String> replayed = new HashSet<>();
        List<String> tracedTexts = new ArrayList<>();
        if (trace != null) {
            for (Map<String, Object> entry : trace) {
                if (entry == null) {
                    continue;
                }
                String callId = entry.get("callId") instanceof String id ? id : null;
                Object type = entry.get("type");
                if (!"tool_result".equals(type) || !(entry.get("result") instanceof String result)) {
                    if (callId == null || type == null) {
                        continue;
                    }
                    // Rejected after an attempt of unknown outcome: the transcript holds the
                    // engine's words, not a result.
                    if (NO_RESULT_ENTRIES.contains(type) || "hitl_rejected_after_execution".equals(type)
                            && !IHitlToolJournalStore.Status.EXECUTED.name().equals(entry.get("journal"))) {
                        withheld.add(callId);
                    } else if (REPLAYED_ENTRIES.contains(type)) {
                        replayed.add(callId);
                    }
                    continue;
                }
                if (callId != null) {
                    traced.add(callId);
                }
                String tool = entry.get("tool") instanceof String t ? t : "";
                if (Boolean.TRUE.equals(entry.get(ToolLoopRunner.TRACE_FAILED))
                        || Boolean.TRUE.equals(entry.get(ToolLoopRunner.TRACE_NOT_EXECUTED)) || DiscoverToolsTool.NAME.equals(tool)) {
                    continue;
                }
                tracedTexts.add(unquoted(result));
                out.add(SourceText.KIND_TOOLS, tool, tracedTexts.getLast());
                // A pause shortens the trace's results; the transcript may hold them whole.
                if (isCapped(result, PendingToolCallBatch.TRACE_ENTRY_MAX_BYTES)) {
                    String kept = tracedTexts.getLast();
                    if (callId == null) {
                        // Known by its tool and its start; the whole copy is added below.
                        if (received.stream().noneMatch(m -> withoutProviderId(m) && tool.equals(m.toolName())
                                && unquoted(m.text()).contains(kept))) {
                            out.cut.add(SourceText.KIND_TOOLS);
                        }
                        continue;
                    }
                    List<String> whole = received.stream().filter(m -> callId.equals(m.id()))
                            .map(m -> unquoted(m.text())).filter(text -> text.length() >= result.length()).toList();
                    if (whole.isEmpty()) {
                        out.cut.add(SourceText.KIND_TOOLS);
                    } else {
                        whole.forEach(text -> out.add(SourceText.KIND_TOOLS, tool, text));
                    }
                }
            }
        }
        // A replayed call is traced without its result: with no transcript to read it
        // from, a source is missing.
        if (!received.stream().map(ToolExecutionResultMessage::id).collect(Collectors.toSet()).containsAll(replayed)) {
            out.cut.add(SourceText.KIND_TOOLS);
        }
        // What only the transcript holds: a step carried to the next model, a call
        // replayed from the approval journal.
        for (ToolExecutionResultMessage message : received) {
            String callId = message.id();
            String text = unquoted(message.text());
            if (traced.contains(callId) || withheld.contains(callId) || DiscoverToolsTool.NAME.equals(message.toolName())
                    || ToolLoopResumer.HANDLED_BEFORE_PAUSE_RESULT.equals(message.text())
                    || ToolOutcomeClassifier.classify(message.text()) != ToolOutcomeClassifier.Outcome.SUCCESS) {
                continue;
            }
            // A call without a provider id is traced without one and gets a stand-in id
            // in the transcript: the same result must not count twice against the caps.
            // One that only contains a traced result has text of its own and is kept.
            if (withoutProviderId(message) && tracedTexts.contains(text)) {
                continue;
            }
            // The journal keeps only the start of a large result.
            if (replayed.contains(callId) && text.getBytes(StandardCharsets.UTF_8).length >= IHitlToolJournalStore.RESULT_CAPPED_MAX_BYTES - 3) {
                out.cut.add(SourceText.KIND_TOOLS);
            }
            out.add(SourceText.KIND_TOOLS, message.toolName(), text);
        }
        return new TurnSources(out.texts, out.cut);
    }

    /** Whether the provider gave the call no id, so that it carries a stand-in. */
    private static boolean withoutProviderId(ToolExecutionResultMessage message) {
        return message.id() == null || message.id().startsWith("gen-");
    }

    /** The tool results after the last user message, in order. */
    private static List<ToolExecutionResultMessage> resultsOfThisTurn(List<ChatMessage> transcript) {
        List<ToolExecutionResultMessage> results = new ArrayList<>();
        if (transcript == null) {
            return results;
        }
        int from = 0;
        for (int i = 0; i < transcript.size(); i++) {
            if (transcript.get(i) instanceof UserMessage) {
                from = i + 1;
            }
        }
        for (ChatMessage message : transcript.subList(from, transcript.size())) {
            if (message instanceof ToolExecutionResultMessage result) {
                results.add(result);
            }
        }
        return results;
    }

    /** Whether a text is as long as cutting it at {@code maxBytes} leaves it. */
    private static boolean isCapped(String text, int maxBytes) {
        // A char is at most 3 bytes in UTF-8, so a short text needs no encoding.
        if (text.length() < (maxBytes - 3) / 3 || text.length() > maxBytes) {
            return false;
        }
        int bytes = text.getBytes(StandardCharsets.UTF_8).length;
        return bytes >= maxBytes - 3 && bytes <= maxBytes;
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
