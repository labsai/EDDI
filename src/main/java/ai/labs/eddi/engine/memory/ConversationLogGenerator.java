/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.memory.model.ConversationLog;
import ai.labs.eddi.engine.memory.model.ConversationLog.ConversationPart;
import ai.labs.eddi.engine.memory.model.ConversationLog.ConversationPart.Content;
import ai.labs.eddi.engine.memory.model.ConversationLog.ConversationPart.ContentType;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.engine.memory.model.ConversationLog.ConversationPart.ContentType.*;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;

public class ConversationLogGenerator {
    private static final String KEY_ROLE_USER = "user";
    private static final String KEY_ROLE_ASSISTANT = "assistant";
    private static final String OUTPUT_KEY_CONTEXT = "context";
    private static final String OUTPUT_KEY_INPUT = "input";
    /**
     * The legacy context key for files sent with a turn. Clients can no longer send
     * it (the REST layer answers {@code 400}; {@code attachment_<n>} entries are
     * the supported way), but conversations stored before that may still carry it
     * in their outputs, so it is still read — leniently, see
     * {@link #legacyInputFiles(ConversationOutput)}.
     */
    public static final String KEY_INPUT_FILES = "inputFiles";
    private static final String KEY_TYPE = "type";
    private static final String KEY_URL = "url";

    /**
     * What a model sees in place of a user message an input guardrail refused
     * ({@link MemoryKeys#LLM_INPUT_WITHHELD_PREFIX}): that something was withheld,
     * not what.
     */
    public static final String WITHHELD_INPUT = "[earlier message withheld by a guardrail]";

    private static final String AUDIT_GUARDRAIL_INPUT_PREFIX = MemoryKeys.AUDIT_GUARDRAIL_PREFIX + "input:";

    private IConversationMemory conversationMemory;
    private ConversationMemorySnapshot memorySnapshot;

    public ConversationLogGenerator(IConversationMemory conversationMemory) {
        this.conversationMemory = conversationMemory;
    }

    public ConversationLogGenerator(ConversationMemorySnapshot memorySnapshot) {
        this.memorySnapshot = memorySnapshot;
    }

    public ConversationLog generate() {
        return generate(-1, true);
    }

    public ConversationLog generate(int logSize) {
        return generate(logSize, true);
    }

    public ConversationLog generate(int logSize, boolean includeFirstAgentMessage) {
        return generate(logSize, includeFirstAgentMessage, false);
    }

    /**
     * @param stitchAttachmentExtracts
     *            when {@code true} and backed by a live
     *            {@link IConversationMemory}, the per-step attachment text extracts
     *            ({@link MemoryKeys#ATTACHMENT_EXTRACTS}) are appended to that
     *            turn's user input. Used only for the LLM-facing message build so
     *            the visible transcript stays clean.
     */
    public ConversationLog generate(int logSize, boolean includeFirstAgentMessage, boolean stitchAttachmentExtracts) {
        return generate(logSize, includeFirstAgentMessage, stitchAttachmentExtracts, false);
    }

    /**
     * @param skipFallbackOutputs
     *            when {@code true} and backed by a live
     *            {@link IConversationMemory}, the assistant message of a step
     *            flagged {@code llm:fallback:<taskId>} is left out, and the user
     *            message of the following turn is merged into the user message
     *            before it so the history keeps strictly alternating roles
     *            (Anthropic rejects two user messages in a row). Used only for the
     *            LLM-facing message build: the transcript shown to people keeps the
     *            fallback.
     */
    public ConversationLog generate(int logSize, boolean includeFirstAgentMessage, boolean stitchAttachmentExtracts,
                                    boolean skipFallbackOutputs) {
        return generate(logSize, includeFirstAgentMessage, stitchAttachmentExtracts, skipFallbackOutputs, true);
    }

    /**
     * @param includeInputFiles
     *            whether a turn's legacy {@link #KEY_INPUT_FILES} become contents
     *            of its user message, ahead of the text. {@code false} for anything
     *            a model receives: those URLs came from a client and were never
     *            checked, and some model clients fetch a content URL from inside
     *            the EDDI JVM.
     */
    public ConversationLog generate(int logSize, boolean includeFirstAgentMessage, boolean stitchAttachmentExtracts,
                                    boolean skipFallbackOutputs, boolean includeInputFiles) {
        if (conversationMemory == null && memorySnapshot == null) {
            throw new IllegalStateException(
                    "ConversationMemory was null. " + "You need to either set IConversationMemory or ConversationMemorySnapshot");
        }

        var conversationLog = new ConversationLog();
        if (logSize != 0) {
            var conversationOutputs = conversationMemory != null
                    ? conversationMemory.getConversationOutputs()
                    : memorySnapshot.getConversationOutputs();

            var allSteps = ((stitchAttachmentExtracts || skipFallbackOutputs) && conversationMemory != null)
                    ? conversationMemory.getAllSteps()
                    : null;
            var extractSteps = stitchAttachmentExtracts ? allSteps : null;
            boolean mergeNextUser = false;

            var startIndex = 0;
            if (logSize > 0) {
                startIndex = conversationOutputs.size() > logSize ? conversationOutputs.size() - logSize : 0;
            }

            for (var index = startIndex; index < conversationOutputs.size(); index++) {
                var conversationOutput = conversationOutputs.get(index);
                var input = conversationOutput.get(OUTPUT_KEY_INPUT) instanceof String text ? text : null;
                var contentList = new LinkedList<Content>();
                if (includeInputFiles) {
                    contentList.addAll(legacyInputFiles(conversationOutput));
                }

                if (input != null) {
                    var inputText = new Content();
                    inputText.setType(text);
                    if (skipFallbackOutputs && index < conversationOutputs.size() - 1 && isInputWithheldStep(allSteps, index)) {
                        // An input guardrail refused this message: nothing of it — text,
                        // extracts or files — reaches a model on a later turn. The current
                        // turn is not "later": another task of this turn decides it with its
                        // own guardrails.
                        contentList.clear();
                        inputText.setValue(WITHHELD_INPUT);
                    } else {
                        inputText.setValue(withAttachmentExtracts(extractSteps, index, input));
                    }
                    var inputs = new ArrayList<>(contentList);
                    inputs.add(inputText);
                    var previous = conversationLog.getMessages().isEmpty() ? null : conversationLog.getMessages().getLast();
                    if (mergeNextUser && previous != null && KEY_ROLE_USER.equals(previous.getRole())) {
                        // The assistant turn between the two was a fallback and is gone:
                        // fold this input into the one before so roles keep alternating.
                        previous.setContent(joined(previous.getContent(), inputs));
                    } else {
                        conversationLog.getMessages().add(new ConversationPart(KEY_ROLE_USER, inputs));
                    }
                    mergeNextUser = false;
                }

                if (skipFallbackOutputs && isFallbackStep(allSteps, index)) {
                    // Drop only what the fallback wrote when its items are marked, so the
                    // answer of another task in the same step survives; an unmarked
                    // (postResponse) fallback drops the step's whole output.
                    var kept = ConversationOutputExtractor.withoutFallbackItems(conversationOutput);
                    if (kept == conversationOutput || ConversationOutputExtractor.extractText(kept, " ") == null) {
                        mergeNextUser = true;
                        continue;
                    }
                    conversationOutput = kept;
                }

                // Every item is inspected, whatever its type. Deciding the list's shape
                // from element zero dropped the assistant turn entirely whenever the list
                // began with a String — which is what a HITL-gated turn writes via
                // addConversationOutputString, so approved turns went missing from the log.
                var joinedOutput = ConversationOutputExtractor.extractText(conversationOutput, " ");
                if (joinedOutput != null) {
                    var content = new Content();
                    content.setType(text);
                    content.setValue(joinedOutput);
                    var outputContentList = new LinkedList<Content>();
                    outputContentList.add(content);
                    conversationLog.getMessages().add(new ConversationPart(KEY_ROLE_ASSISTANT, outputContentList));
                }
            }

            // Only an AGENT message is dropped, whatever the flag says. The flag's
            // whole purpose is to remove EDDI's opening greeting, and for every agent
            // with an `ai.labs.output` step producing one at CONVERSATION_START the
            // first message genuinely is the agent's -- so this is behaviour-neutral
            // there. An agent with no output step opens on the USER's turn instead,
            // and the unconditional removeFirst() deleted that: a one-turn history
            // went out EMPTY, and Anthropic answered
            // "invalid_request_error: messages: Field required". Ollama accepts an
            // empty message list, so a local smoke test passed on a config that could
            // not work against the real provider.
            if (!includeFirstAgentMessage
                    && !conversationLog.getMessages().isEmpty()
                    && KEY_ROLE_ASSISTANT.equals(conversationLog.getMessages().getFirst().getRole())) {
                conversationLog.getMessages().removeFirst();
            }
        }

        return conversationLog;
    }

    /**
     * Append the step's attachment text extracts (if any) to a turn's user input.
     * Returns {@code input} unchanged when there is no step stack (snapshot mode),
     * the index is out of range, or the step carries no extracts.
     *
     * @param allSteps
     *            the memory's step stack aligned 1:1 with conversation outputs (may
     *            be null)
     * @param stepIndex
     *            the output/step index for this turn
     * @param input
     *            the raw user input text
     * @return the input, with extracts appended when present
     */
    public static String withAttachmentExtracts(IConversationMemory.IConversationStepStack allSteps,
                                                int stepIndex, String input) {
        if (allSteps == null || input == null || stepIndex < 0 || stepIndex >= allSteps.size()) {
            return input;
        }
        // conversationOutputs is forward-ordered (0 = oldest) but
        // IConversationStepStack.get()
        // is reverse-ordered (get(0) = newest), so convert the forward output index to
        // the
        // reverse step index to land on the SAME turn (not its mirror).
        IConversationMemory.IConversationStep step = allSteps.get(allSteps.size() - 1 - stepIndex);
        IData<List<String>> data = step.getLatestData(MemoryKeys.ATTACHMENT_EXTRACTS);
        if (data == null || data.getResult() == null || data.getResult().isEmpty()) {
            return input;
        }
        return input + "\n\n" + String.join("\n\n", data.getResult());
    }

    /**
     * Whether the turn at {@code stepIndex} (a forward index into the conversation
     * outputs) was answered with an LLM task's fallback rather than by the model.
     * Reads the {@code llm:fallback:<taskId>} flag off the aligned step; false when
     * there is no step stack or the index is out of range.
     */
    public static boolean isFallbackStep(IConversationMemory.IConversationStepStack allSteps, int stepIndex) {
        if (allSteps == null || stepIndex < 0 || stepIndex >= allSteps.size()) {
            return false;
        }
        IConversationMemory.IConversationStep step = allSteps.get(allSteps.size() - 1 - stepIndex);
        List<IData<Object>> flags = step.getAllData(MemoryKeys.LLM_FALLBACK_PREFIX);
        return flags != null && flags.stream().anyMatch(flag -> Boolean.TRUE.equals(flag.getResult()));
    }

    /**
     * Whether the user message of the turn at {@code stepIndex} (a forward index
     * into the conversation outputs) must be withheld from every model: an input
     * guardrail blocked it, or redacted it with a guardrail that does not re-screen
     * history. Reads the {@code llm:input_withheld:<taskId>} flag off the aligned
     * step; a step written before that flag existed counts when it carries an input
     * guardrail audit record with action {@code block}. False when there is no step
     * stack or the index is out of range.
     */
    public static boolean isInputWithheldStep(IConversationMemory.IConversationStepStack allSteps, int stepIndex) {
        if (allSteps == null || stepIndex < 0 || stepIndex >= allSteps.size()) {
            return false;
        }
        return isInputWithheld(allSteps.get(allSteps.size() - 1 - stepIndex));
    }

    /** {@link #isInputWithheldStep} for a step at hand. */
    public static boolean isInputWithheld(IConversationMemory.IConversationStep step) {
        if (step == null) {
            return false;
        }
        List<IData<Object>> flags = step.getAllData(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX);
        if (flags != null && flags.stream().anyMatch(flag -> Boolean.TRUE.equals(flag.getResult()))) {
            return true;
        }
        return isInputBlocked(step);
    }

    /**
     * Whether an input guardrail <b>blocked</b> this step's input (an input
     * guardrail audit record with action {@code block}) — narrower than
     * {@link #isInputWithheld}, which is also true for a turn whose input was only
     * rewritten and is then withheld from later turns' history.
     */
    public static boolean isInputBlocked(IConversationMemory.IConversationStep step) {
        if (step == null) {
            return false;
        }
        List<IData<Object>> records = step.getAllData(AUDIT_GUARDRAIL_INPUT_PREFIX);
        return records != null && records.stream().anyMatch(ConversationLogGenerator::recordsInputBlock);
    }

    private static boolean recordsInputBlock(IData<Object> data) {
        if (data == null || !(data.getResult() instanceof List<?> records)) {
            return false;
        }
        return records.stream().anyMatch(record -> record instanceof Map<?, ?> map && "block".equals(map.get("action")));
    }

    /** The task id a flag or an audit record carries when its task has none. */
    private static final String NO_TASK_ID = "default";

    /**
     * Whether this step's input, and so its files, is withheld from whatever runs
     * later in the same turn: an input guardrail blocked it
     * ({@link #isInputBlocked}), or the step carries an
     * {@code llm:input_withheld:<taskId>} flag that no redaction by that task
     * accounts for — an input that was never screened because the task's spend was
     * refused, a turn the email approval gate rejected. Only a flag set by a
     * redaction leaves the files usable within the turn, since that task's model
     * was given them: such a flag has an input guardrail audit record with action
     * {@code redact} and the same task id beside it. A flag that cannot be matched
     * to one withholds.
     */
    public static boolean isInputWithheldWithinTurn(IConversationMemory.IConversationStep step) {
        if (step == null) {
            return false;
        }
        if (isInputBlocked(step)) {
            return true;
        }
        List<IData<Object>> flags = step.getAllData(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX);
        if (flags == null || flags.isEmpty()) {
            return false;
        }
        Set<String> redactingTasks = redactingTasks(step);
        for (IData<Object> flag : flags) {
            if (flag == null || !Boolean.TRUE.equals(flag.getResult())) {
                continue;
            }
            String key = flag.getKey();
            String taskId = key != null && key.startsWith(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX)
                    ? key.substring(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX.length())
                    : null;
            if (taskId == null || !redactingTasks.contains(taskId.isEmpty() ? NO_TASK_ID : taskId)) {
                return true;
            }
        }
        return false;
    }

    /** The ids of the tasks whose input guardrails redacted this step's input. */
    private static Set<String> redactingTasks(IConversationMemory.IConversationStep step) {
        Set<String> tasks = new HashSet<>();
        List<IData<Object>> entries = step.getAllData(AUDIT_GUARDRAIL_INPUT_PREFIX);
        if (entries == null) {
            return tasks;
        }
        for (IData<Object> entry : entries) {
            if (entry == null || !(entry.getResult() instanceof List<?> records)) {
                continue;
            }
            for (Object record : records) {
                if (record instanceof Map<?, ?> map && "redact".equals(map.get("action")) && map.get("taskId") instanceof String taskId) {
                    tasks.add(taskId.isEmpty() ? NO_TASK_ID : taskId);
                }
            }
        }
        return tasks;
    }

    /**
     * The conversation outputs as a model may see them: a copy in which the input
     * of every withheld turn ({@link #isInputWithheldStep}) is
     * {@link #WITHHELD_INPUT} and its input files are gone. Every other output is
     * the stored one, unchanged. For the model-facing renderings that read the
     * outputs directly — the rolling summary and the recall tool.
     */
    public static List<ConversationOutput> modelFacingOutputs(IConversationMemory memory) {
        List<ConversationOutput> outputs = memory.getConversationOutputs();
        var allSteps = memory.getAllSteps();
        if (outputs == null || allSteps == null) {
            return outputs;
        }
        List<ConversationOutput> view = null;
        for (int i = 0; i < outputs.size(); i++) {
            ConversationOutput output = outputs.get(i);
            if (output == null || output.get(OUTPUT_KEY_INPUT) == null || !isInputWithheldStep(allSteps, i)) {
                continue;
            }
            if (view == null) {
                view = new ArrayList<>(outputs);
            }
            var withheld = new ConversationOutput();
            withheld.putAll(output);
            withheld.put(OUTPUT_KEY_INPUT, WITHHELD_INPUT);
            if (withheld.get(OUTPUT_KEY_CONTEXT) instanceof Map<?, ?> context && context.containsKey(KEY_INPUT_FILES)) {
                var withoutFiles = new LinkedHashMap<Object, Object>(context);
                withoutFiles.remove(KEY_INPUT_FILES);
                withheld.put(OUTPUT_KEY_CONTEXT, withoutFiles);
            }
            view.set(i, withheld);
        }
        return view != null ? view : outputs;
    }

    /**
     * The legacy {@link #KEY_INPUT_FILES} of one turn's output, as contents. Stored
     * data, so read without trusting its shape: anything that is not a list of maps
     * with a known {@code type} and a {@code url} of the form
     * {@code http(s)://host/…} is left out — an empty list, a {@code null} or
     * unknown type, a non-string value, a {@code file:} URL — and nothing here
     * throws. Every content is built from these, so the transcript and any count of
     * them agree.
     */
    public static List<Content> legacyInputFiles(ConversationOutput conversationOutput) {
        if (conversationOutput == null || !(conversationOutput.get(OUTPUT_KEY_CONTEXT) instanceof Map<?, ?> context)
                || !(context.get(KEY_INPUT_FILES) instanceof List<?> files) || files.isEmpty()) {
            return List.of();
        }
        var contents = new ArrayList<Content>(files.size());
        for (Object file : files) {
            if (file instanceof Map<?, ?> entry && entry.get(KEY_URL) instanceof String url && isHttpUrl(url)) {
                ContentType contentType = contentTypeOf(entry.get(KEY_TYPE));
                if (contentType != null) {
                    contents.add(new Content(contentType, url));
                }
            }
        }
        return contents;
    }

    private static boolean isHttpUrl(String url) {
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) && !isNullOrEmpty(uri.getHost());
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static List<Content> joined(List<Content> first, List<Content> second) {
        var merged = new LinkedList<Content>(first);
        merged.addAll(second);
        return merged;
    }

    /** {@code null} for anything but the five known type names. */
    private static ContentType contentTypeOf(Object type) {
        if (!(type instanceof String name)) {
            return null;
        }
        return switch (name) {
            case "pdf" -> pdf;
            case "image" -> image;
            case "video" -> video;
            case "audio" -> audio;
            case "text" -> text;
            default -> null;
        };
    }
}
