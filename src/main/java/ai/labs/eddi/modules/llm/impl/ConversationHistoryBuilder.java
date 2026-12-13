/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.memory.ConversationLogGenerator;
import ai.labs.eddi.engine.memory.ConversationOutputExtractor;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.ConversationLog;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ConversationSummaryConfig;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.TokenCountEstimator;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.stream.Collectors;

import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;

/**
 * Converts EDDI conversation memory into a langchain4j ChatMessage list.
 * <p>
 * Handles system message prepending, prompt replacement, log size limits, and
 * multi-modal content types (text, image, pdf, audio, video).
 * <p>
 * Supports two windowing modes:
 * <ul>
 * <li><strong>Step-count</strong> (legacy): include last N conversation steps
 * verbatim</li>
 * <li><strong>Token-aware</strong> (Strategy 1): pack messages into a token
 * budget with anchored opening steps</li>
 * </ul>
 * <p>
 * Stateless — managed so it can be injected into the {@link AgentOrchestrator}
 * bean. Direct construction remains valid and is what the unit tests use.
 */
@ApplicationScoped
class ConversationHistoryBuilder {

    private static final Logger LOGGER = Logger.getLogger(ConversationHistoryBuilder.class);

    /**
     * The user turn sent when a request would otherwise hold no user or assistant
     * message at the opening of a conversation (the greeting step). A default for
     * the task's {@code emptyInputPrompt} parameter, not a switch.
     */
    static final String DEFAULT_EMPTY_INPUT_PROMPT = "(The conversation has just started. Greet the user.)";

    /**
     * The default when the conversation is already under way (for example a task
     * with {@code logSizeLimit: 0} and no {@code prompt}), where greeting would be
     * wrong.
     */
    static final String DEFAULT_CONTINUE_PROMPT = "(Continue the conversation.)";

    /**
     * Whether this is the opening of the conversation: a single step that carries
     * no user input yet. That is the greeting that runs at CONVERSATION_START.
     */
    static boolean isConversationOpening(IConversationMemory memory) {
        var outputs = memory.getConversationOutputs();
        if (outputs == null || outputs.isEmpty()) {
            return true;
        }
        if (outputs.size() > 1) {
            return false;
        }
        return isNullOrEmpty(outputs.getFirst().get("input", String.class));
    }

    /**
     * The turn to add: the configured {@code emptyInputPrompt} when set and not
     * blank, otherwise the opening default at the start of the conversation and the
     * neutral continue default afterwards.
     */
    static String resolveEmptyInputPrompt(String configured, IConversationMemory memory) {
        if (!isNullOrEmpty(configured) && !configured.isBlank()) {
            return configured;
        }
        return isConversationOpening(memory) ? DEFAULT_EMPTY_INPUT_PROMPT : DEFAULT_CONTINUE_PROMPT;
    }

    /**
     * Guarantees the request carries conversational content. Providers reject a
     * request with no user/assistant turn (Gemini:
     * "GenerateContentRequest.contents: contents is not specified", because EDDI
     * sends system messages as the system instruction, not as contents). That is
     * exactly what a greeting at conversation start produces: the opening step has
     * no user input, so history is empty and only the system message remains.
     * <p>
     * When the list holds system messages but no {@link UserMessage} or
     * {@link AiMessage}, a user turn is appended (see
     * {@link #resolveEmptyInputPrompt}). A list that already has content and a
     * completely empty list (the caller skips the call) are left unchanged. The
     * turn exists only in the request: it is never written to conversation memory.
     */
    static void withConversationalContent(List<ChatMessage> messages, IConversationMemory memory, String configuredPrompt) {
        if (messages.isEmpty()) {
            return;
        }
        for (ChatMessage message : messages) {
            if (message instanceof UserMessage || message instanceof AiMessage) {
                return;
            }
        }
        LOGGER.debug("Request has no user or assistant message; adding the empty-input turn (request-only)");
        messages.add(UserMessage.from(resolveEmptyInputPrompt(configuredPrompt, memory)));
    }

    /**
     * Build the full list of ChatMessages for an LLM call (step-count mode).
     *
     * @param memory
     *            conversation memory to read history from
     * @param systemMessage
     *            system message (may be null/empty)
     * @param prompt
     *            optional prompt to replace last user message (may be null/empty)
     * @param logSizeLimit
     *            conversation history limit (-1 = unlimited)
     * @param includeFirstAgentMessage
     *            whether to include the initial Agent greeting
     * @return ordered list of ChatMessages (system → history → user/prompt)
     */
    List<ChatMessage> buildMessages(IConversationMemory memory, String systemMessage, String prompt, int logSizeLimit,
                                    boolean includeFirstAgentMessage) {
        return buildMessages(memory, systemMessage, prompt, logSizeLimit, includeFirstAgentMessage, null, 0);
    }

    /**
     * The system message the builders actually emit: the configured prompt with the
     * rolling summary appended. Exposed so the agent (tool-loop) path can hand the
     * loop THIS text rather than the pre-summary prompt — the loop adds its own
     * system message, and giving it the original one silently dropped the summary
     * and every turn it covered.
     */
    static String composeSystemMessage(String systemMessage, String summaryPrefix) {
        if (isNullOrEmpty(summaryPrefix)) {
            return systemMessage;
        }
        return (isNullOrEmpty(systemMessage) ? "" : systemMessage + "\n\n") + summaryPrefix;
    }

    /**
     * The built message list minus the ONE leading system message the builders add
     * — for callers (the tool loop) that add the system message themselves.
     * <p>
     * Only the leading one: the windowing gap marker and system-role log parts are
     * also {@link SystemMessage}s, and stripping every system message (as the agent
     * path used to) removed the only signal that earlier turns were omitted and any
     * system-role entries of the history.
     *
     * @param composedSystemMessage
     *            the text {@link #composeSystemMessage} produced for this build;
     *            the first message is removed only when it is exactly that
     */
    static List<ChatMessage> withoutLeadingSystemMessage(List<ChatMessage> messages, String composedSystemMessage) {
        List<ChatMessage> result = new ArrayList<>(messages);
        if (!isNullOrEmpty(composedSystemMessage) && !result.isEmpty() && result.getFirst() instanceof SystemMessage sm
                && composedSystemMessage.equals(sm.text())) {
            result.removeFirst();
        }
        return result;
    }

    /**
     * Build the full list of ChatMessages with optional summary injection
     * (step-count mode).
     *
     * @param memory
     *            conversation memory to read history from
     * @param systemMessage
     *            system message (may be null/empty)
     * @param prompt
     *            optional prompt to replace last user message (may be null/empty)
     * @param logSizeLimit
     *            conversation history limit (-1 = unlimited)
     * @param includeFirstAgentMessage
     *            whether to include the initial Agent greeting
     * @param summaryPrefix
     *            rolling summary text to prepend to system message (may be null)
     * @param skipSteps
     *            number of earliest conversation outputs to skip (already
     *            summarized)
     * @return ordered list of ChatMessages (system → history → user/prompt)
     */
    List<ChatMessage> buildMessages(IConversationMemory memory, String systemMessage, String prompt, int logSizeLimit,
                                    boolean includeFirstAgentMessage, String summaryPrefix, int skipSteps) {
        return buildMessages(memory, systemMessage, prompt, logSizeLimit, includeFirstAgentMessage, summaryPrefix, skipSteps, false, null);
    }

    /**
     * As above, plus the request-only turn added when the request would otherwise
     * carry no user/assistant message.
     *
     * @param emptyInputPrompt
     *            the task's configured {@code emptyInputPrompt} (null or blank =
     *            the situation-dependent default)
     */
    List<ChatMessage> buildMessages(IConversationMemory memory, String systemMessage, String prompt, int logSizeLimit,
                                    boolean includeFirstAgentMessage, String summaryPrefix, int skipSteps, String emptyInputPrompt) {
        return buildMessages(memory, systemMessage, prompt, logSizeLimit, includeFirstAgentMessage, summaryPrefix, skipSteps, true,
                emptyInputPrompt);
    }

    private List<ChatMessage> buildMessages(IConversationMemory memory, String systemMessage, String prompt, int logSizeLimit,
                                            boolean includeFirstAgentMessage, String summaryPrefix, int skipSteps, boolean ensureContent,
                                            String emptyInputPrompt) {

        systemMessage = composeSystemMessage(systemMessage, summaryPrefix);

        // Generate conversation history from memory, applying skipSteps
        // When skipSteps > 0, we generate a custom log starting from the skip boundary
        List<ChatMessage> chatMessages;
        if (skipSteps > 0) {
            chatMessages = generateMessagesFromOutputs(memory, skipSteps, logSizeLimit, includeFirstAgentMessage);
        } else {
            chatMessages = new ArrayList<>(new ConversationLogGenerator(memory).generate(logSizeLimit, includeFirstAgentMessage, true, true)
                    .getMessages().stream().map(this::convertMessage).toList());
        }

        // If a custom prompt is defined, replace the last user input with it
        if (!isNullOrEmpty(prompt)) {
            replaceCurrentInput(chatMessages, prompt, memory, skipSteps == 0);
        }

        // Assemble full message list: system + history
        var messages = new LinkedList<ChatMessage>();
        if (!isNullOrEmpty(systemMessage)) {
            messages.add(new SystemMessage(systemMessage));
        }
        messages.addAll(chatMessages);
        if (ensureContent) {
            withConversationalContent(messages, memory, emptyInputPrompt);
        }

        return messages;
    }

    /**
     * Build the full list of ChatMessages with token-aware windowing.
     * <p>
     * Algorithm:
     * <ol>
     * <li>Generate ALL conversation messages (no step-count limit)</li>
     * <li>Reserve token budget for anchored steps (first N, never including the
     * current turn; the newest anchors are dropped first if anchors plus the
     * current turn would exceed the budget)</li>
     * <li>Fill remaining budget from most recent steps backward; the current turn
     * is always included, even over budget</li>
     * <li>If a gap exists between anchored and recent, insert a marker</li>
     * <li>Assemble: system + anchored + gap marker + recent + current</li>
     * </ol>
     * <p>
     * The gap marker text is:
     * {@code [... N earlier messages omitted from context — the full conversation
     * is preserved and can be recalled if needed ...]}, added as a
     * {@link SystemMessage}.
     *
     * @param memory
     *            conversation memory to read history from
     * @param systemMessage
     *            system message (may be null/empty)
     * @param prompt
     *            optional prompt to replace last user message (may be null/empty)
     * @param maxContextTokens
     *            maximum token budget for conversation history (excluding system
     *            prompt)
     * @param anchorFirstSteps
     *            number of opening conversation steps to always include
     * @param includeFirstAgentMessage
     *            whether to include the initial Agent greeting
     * @param estimator
     *            token count estimator to use for counting tokens
     * @return ordered list of ChatMessages fitting within the token budget
     */
    List<ChatMessage> buildTokenAwareMessages(IConversationMemory memory, String systemMessage, String prompt, int maxContextTokens,
                                              int anchorFirstSteps, boolean includeFirstAgentMessage, TokenCountEstimator estimator) {
        return buildTokenAwareMessages(memory, systemMessage, prompt, maxContextTokens, anchorFirstSteps, includeFirstAgentMessage, estimator, null,
                0);
    }

    /**
     * Build the full list of ChatMessages with token-aware windowing and optional
     * summary injection.
     *
     * @param memory
     *            conversation memory to read history from
     * @param systemMessage
     *            system message (may be null/empty)
     * @param prompt
     *            optional prompt to replace last user message (may be null/empty)
     * @param maxContextTokens
     *            maximum token budget for conversation history (excluding system
     *            prompt)
     * @param anchorFirstSteps
     *            number of opening conversation steps to always include
     * @param includeFirstAgentMessage
     *            whether to include the initial Agent greeting
     * @param estimator
     *            token count estimator to use for counting tokens
     * @param summaryPrefix
     *            rolling summary text to prepend to system message (may be null)
     * @param skipSteps
     *            number of earliest conversation outputs to skip (already
     *            summarized)
     * @return ordered list of ChatMessages fitting within the token budget
     */
    List<ChatMessage> buildTokenAwareMessages(IConversationMemory memory, String systemMessage, String prompt, int maxContextTokens,
                                              int anchorFirstSteps, boolean includeFirstAgentMessage, TokenCountEstimator estimator,
                                              String summaryPrefix, int skipSteps) {
        return buildTokenAwareMessages(memory, systemMessage, prompt, maxContextTokens, anchorFirstSteps, includeFirstAgentMessage, estimator,
                summaryPrefix, skipSteps, false, null);
    }

    /**
     * As above, plus the request-only turn added when the request would otherwise
     * carry no user/assistant message ({@code emptyInputPrompt}: the configured
     * text, null or blank = the situation-dependent default).
     */
    List<ChatMessage> buildTokenAwareMessages(IConversationMemory memory, String systemMessage, String prompt, int maxContextTokens,
                                              int anchorFirstSteps, boolean includeFirstAgentMessage, TokenCountEstimator estimator,
                                              String summaryPrefix, int skipSteps, String emptyInputPrompt) {
        return buildTokenAwareMessages(memory, systemMessage, prompt, maxContextTokens, anchorFirstSteps, includeFirstAgentMessage, estimator,
                summaryPrefix, skipSteps, true, emptyInputPrompt);
    }

    private List<ChatMessage> buildTokenAwareMessages(IConversationMemory memory, String systemMessage, String prompt, int maxContextTokens,
                                                      int anchorFirstSteps, boolean includeFirstAgentMessage, TokenCountEstimator estimator,
                                                      String summaryPrefix, int skipSteps, boolean ensureContent, String emptyInputPrompt) {

        systemMessage = composeSystemMessage(systemMessage, summaryPrefix);

        // Generate conversation messages, skipping already-summarized turns
        List<ChatMessage> allMessages;
        if (skipSteps > 0) {
            allMessages = generateMessagesFromOutputs(memory, skipSteps, -1, includeFirstAgentMessage);
        } else {
            allMessages = new ArrayList<>(new ConversationLogGenerator(memory).generate(-1, includeFirstAgentMessage, true, true).getMessages()
                    .stream().map(this::convertMessage).toList());
        }

        // If a custom prompt is defined, replace the last user input with it
        if (!isNullOrEmpty(prompt)) {
            replaceCurrentInput(allMessages, prompt, memory, skipSteps == 0);
        }

        // If conversation is short enough, try to fit everything
        int totalTokens = estimateTokens(estimator, allMessages);
        if (totalTokens <= maxContextTokens) {
            // Everything fits — no windowing needed
            var messages = new LinkedList<ChatMessage>();
            if (!isNullOrEmpty(systemMessage)) {
                messages.add(new SystemMessage(systemMessage));
            }
            messages.addAll(allMessages);
            if (ensureContent) {
                withConversationalContent(messages, memory, emptyInputPrompt);
            }
            return messages;
        }

        // === Token-aware windowing with anchored opening ===

        // Step 1: Reserve budget for anchored steps.
        //
        // The current turn is never an anchor. If it were, anchorFirstSteps >= size
        // would
        // make effectiveAnchor == size, so lastIsAnchored below turned true — which
        // both
        // zeroes currentTurnTokens and disables the trim loop (guarded on
        // !lastIsAnchored).
        // Every message then became an untrimmable anchor and the builder returned an
        // over-budget prompt from inside the windowing path, the one place whose whole
        // job
        // is to stay under budget. Capping the anchor range one short of the end keeps
        // the
        // G13 "current turn is non-negotiable" guarantee — it is force-included in step
        // 2
        // instead — while leaving the anchors trimmable.
        //
        // Math.max(0, ...) matters for the empty case: with no messages lastIndex is -1
        // and lastIsAnchored must stay true, or the currentTurnTokens estimate below
        // would
        // index allMessages.get(-1).
        int anchorCeiling = Math.max(0, allMessages.size() - 1);
        int effectiveAnchor = Math.min(anchorFirstSteps, anchorCeiling);
        var anchoredMessages = new ArrayList<ChatMessage>();
        int anchoredTokens = 0;

        for (int i = 0; i < effectiveAnchor; i++) {
            ChatMessage msg = allMessages.get(i);
            int msgTokens = estimator.estimateTokenCountInMessage(msg);
            anchoredTokens += msgTokens;
            anchoredMessages.add(msg);
        }

        // Step 1b: the CURRENT turn is non-negotiable (finding G13).
        //
        // The backward fill below breaks on the first message that does not fit. When
        // the anchored messages alone already consume the budget, remainingBudget
        // clamps to 0 and the fill produces nothing — the model then received
        // system + anchors + an omission marker and had to answer a question it was
        // never shown. Reserve the final message first and, if it does not fit
        // alongside the anchors, drop ANCHORS (the newest anchor first, so the very
        // opening of the conversation is the last thing surrendered) rather than the
        // question being asked right now.
        int lastIndex = allMessages.size() - 1;
        boolean lastIsAnchored = lastIndex < effectiveAnchor;
        int currentTurnTokens = lastIsAnchored ? 0 : estimator.estimateTokenCountInMessage(allMessages.get(lastIndex));

        while (!lastIsAnchored && !anchoredMessages.isEmpty() && anchoredTokens + currentTurnTokens > maxContextTokens) {
            ChatMessage dropped = anchoredMessages.removeLast();
            anchoredTokens -= estimator.estimateTokenCountInMessage(dropped);
            effectiveAnchor--;
        }
        anchoredTokens = Math.max(0, anchoredTokens);

        // Warn if what remains still exceeds the token budget
        if (anchoredTokens + currentTurnTokens > maxContextTokens) {
            LOGGER.warnf(
                    "Anchored steps (%d) plus the current turn consume %d tokens, exceeding maxContextTokens=%d. "
                            + "The current turn is included regardless — consider reducing anchorFirstSteps or increasing maxContextTokens.",
                    effectiveAnchor, anchoredTokens + currentTurnTokens, maxContextTokens);
        }

        // Step 2: Fill remaining budget from most recent steps backward
        int remainingBudget = Math.max(0, maxContextTokens - anchoredTokens);
        var recentMessages = new ArrayList<ChatMessage>();
        int recentTokens = 0;
        int recentStartIndex = allMessages.size(); // exclusive — will be decremented

        // The final message is force-included: it is the question this turn must
        // answer, so it is never subject to the budget break below.
        if (!lastIsAnchored) {
            recentTokens = currentTurnTokens;
            recentMessages.addFirst(allMessages.get(lastIndex));
            recentStartIndex = lastIndex;
        }

        for (int i = recentStartIndex - 1; i >= effectiveAnchor; i--) {
            ChatMessage msg = allMessages.get(i);
            int msgTokens = estimator.estimateTokenCountInMessage(msg);
            if (recentTokens + msgTokens > remainingBudget) {
                break; // budget exhausted
            }
            recentTokens += msgTokens;
            recentMessages.addFirst(msg);
            recentStartIndex = i;
        }

        // Step 3: Assemble result
        var messages = new LinkedList<ChatMessage>();
        if (!isNullOrEmpty(systemMessage)) {
            messages.add(new SystemMessage(systemMessage));
        }

        messages.addAll(anchoredMessages);

        // Insert gap marker if there are omitted messages between anchor and recent
        if (recentStartIndex > effectiveAnchor) {
            int omittedCount = recentStartIndex - effectiveAnchor;
            String gapMarker = String.format(
                    "[... %d earlier messages omitted from context — the full conversation is preserved and can be recalled if needed ...]",
                    omittedCount);
            messages.add(new SystemMessage(gapMarker));
        }

        messages.addAll(recentMessages);
        if (ensureContent) {
            withConversationalContent(messages, memory, emptyInputPrompt);
        }

        return messages;
    }

    /**
     * Estimate total token count for a list of messages.
     */
    private int estimateTokens(TokenCountEstimator estimator, List<ChatMessage> messages) {
        int total = 0;
        for (ChatMessage msg : messages) {
            total += estimator.estimateTokenCountInMessage(msg);
        }
        return total;
    }

    /**
     * Generate ChatMessages from conversation outputs, starting from a given step.
     * Used when the rolling summary has consumed earlier turns and we only need the
     * recent unsummarized section.
     *
     * @param memory
     *            the conversation memory
     * @param skipSteps
     *            number of earliest conversation outputs to skip
     * @param logSizeLimit
     *            maximum number of steps to include (-1 = unlimited)
     * @param includeFirstAgentMessage
     *            whether to include an initial agent message (only relevant when
     *            skipSteps == 0)
     * @return mutable list of ChatMessages from the non-skipped section
     */
    private ArrayList<ChatMessage> generateMessagesFromOutputs(IConversationMemory memory, int skipSteps, int logSizeLimit,
                                                               boolean includeFirstAgentMessage) {

        var outputs = memory.getConversationOutputs();
        int startIndex = Math.min(skipSteps, outputs.size());

        // Apply logSize limit to the remaining (non-skipped) window
        if (logSizeLimit > 0) {
            int windowStart = outputs.size() > (startIndex + logSizeLimit) ? outputs.size() - logSizeLimit : startIndex;
            startIndex = Math.max(startIndex, windowStart);
        }

        var allSteps = memory.getAllSteps();
        var result = new ArrayList<ChatMessage>();
        int summaryBoundary = Math.min(skipSteps, outputs.size());
        if (skipSteps > 0 && startIndex > summaryBoundary) {
            // The step limit cut turns the summary does not cover yet (it is behind:
            // failing, falling back, or skipped). Said rather than silent: the summary
            // header claims everything before these turns is condensed.
            result.add(SystemMessage.from(String.format(
                    "[... %d turns between the conversation summary and the turns below are omitted from context; they are "
                            + "not in the summary yet ...]",
                    startIndex - summaryBoundary)));
        }
        boolean mergeNextUser = false;
        for (int i = startIndex; i < outputs.size(); i++) {
            var output = outputs.get(i);
            var input = output.get("input", String.class);
            if (input != null) {
                // A message an input guardrail refused is withheld whole — whatever the
                // guardrail type, and whether or not it re-screens history. Not the
                // current turn: another task of this turn decides it with its own
                // guardrails.
                var user = UserMessage.from(i < outputs.size() - 1 && ConversationLogGenerator.isInputWithheldStep(allSteps, i)
                        ? ConversationLogGenerator.WITHHELD_INPUT
                        : ConversationLogGenerator.withAttachmentExtracts(allSteps, i, input));
                if (mergeNextUser && !result.isEmpty() && result.getLast() instanceof UserMessage previous) {
                    // The assistant turn between them was a fallback and is gone: fold
                    // the inputs together so roles keep alternating.
                    var contents = new ArrayList<>(previous.contents());
                    contents.addAll(user.contents());
                    result.set(result.size() - 1, UserMessage.from(contents));
                } else {
                    result.add(user);
                }
                mergeNextUser = false;
            }

            // A turn answered by an LLM task's fallback ("Sorry, I could not answer")
            // keeps the user's question but not the apology: the model must not learn
            // from text it never wrote.
            if (ConversationLogGenerator.isFallbackStep(allSteps, i)) {
                // Only what the fallback wrote when its items are marked: another task's
                // answer in the same step stays. An unmarked (postResponse) fallback
                // drops the step's whole output.
                var kept = ConversationOutputExtractor.withoutFallbackItems(output);
                if (kept == output || ConversationOutputUtils.extractOutputText(kept) == null) {
                    mergeNextUser = true;
                    continue;
                }
                output = kept;
            }

            // No pre-check on the shape of "output": deciding here that a turn is only
            // renderable when that value is a non-empty List is the same mistake the
            // extractor was just fixed for, one level up. A turn whose output was
            // written with addConversationOutputString("output", …) holds a plain
            // String, and this guard dropped it from the model's own history while the
            // rolling summary and the recall tool — which call the extractor directly —
            // kept it. The extractor already returns null when there is nothing to say.
            String text = ConversationOutputUtils.extractOutputText(output);
            if (text != null && !text.isEmpty()) {
                result.add(AiMessage.from(text));
            }
        }

        // When at conversation start (skipSteps == 0) and includeFirstAgentMessage is
        // false,
        // drop the opening agent greeting. This does NOT apply when skipSteps > 0
        // because
        // after step-skipping the first message is mid-conversation, not the opening
        // greeting.
        //
        // The AiMessage check carries the same rule as ConversationLogGenerator: only
        // an AGENT message is ever dropped, because an agent with no
        // `ai.labs.output` step opens on the USER's turn and deleting that emptied a
        // one-turn history. Both callers pass skipSteps > 0 today, so this branch is
        // currently unreachable and has no behavioural test of its own — the assertions
        // live on the ConversationLogGenerator path both callers take at skipSteps 0.
        // It is written correctly rather than left as a trap for the next caller.
        if (skipSteps == 0 && !includeFirstAgentMessage && !result.isEmpty()
                && result.getFirst() instanceof AiMessage) {
            result.removeFirst();
        }

        return result;
    }

    /**
     * Replaces the current turn's input with the configured prompt. When the turn
     * before was a fallback its unanswered question was merged into the same user
     * message (to keep roles alternating); that earlier question stays, and only
     * the current input's contents are replaced.
     *
     * @param inputFilesAreContents
     *            whether the history was built by {@link ConversationLogGenerator}
     *            (input files are separate contents ahead of the text) rather than
     *            from the plain outputs
     */
    private static void replaceCurrentInput(List<ChatMessage> messages, String prompt, IConversationMemory memory,
                                            boolean inputFilesAreContents) {
        ChatMessage last = messages.isEmpty() ? null : messages.removeLast();
        if (last != null && !isCurrentInput(last, memory)) {
            // The history does not end on this turn's input: the turn already has output
            // (an earlier LLM task or an output step ran first), or it has no input at
            // all. Removing the last message deleted that answer, or the previous turn's,
            // and left the real input in place. Nothing is replaced; the prompt follows.
            messages.add(last);
            messages.add(UserMessage.from(prompt));
            return;
        }
        var outputs = memory.getConversationOutputs();
        if (last instanceof UserMessage user && outputs != null && outputs.size() >= 2
                && ConversationLogGenerator.isFallbackStep(memory.getAllSteps(), outputs.size() - 2)) {
            int current = 1 + (inputFilesAreContents ? ConversationLogGenerator.inputFileCount(outputs.getLast()) : 0);
            var contents = user.contents();
            if (contents.size() > current) {
                var merged = new ArrayList<>(contents.subList(0, contents.size() - current));
                merged.add(TextContent.from(prompt));
                messages.add(UserMessage.from(merged));
                return;
            }
        }
        messages.add(UserMessage.from(prompt));
    }

    /**
     * The step limit for a history that starts at a rolling summary's boundary.
     * <p>
     * The turns past the summary are its verbatim window. A step limit no larger
     * than {@code recentWindowSteps} cut into that window on every turn, so a turn
     * left the window before the summary reached it and the model saw it in
     * neither. Such a limit is raised to what a working summary leaves past its
     * boundary: {@code recentWindowSteps} plus the current turn. A larger limit, or
     * none ({@code <= 0}), is kept.
     */
    static int stepLimitWithSummary(int logSizeLimit, int recentWindowSteps) {
        // The window the summarizer uses: it raises a value below 1 to the default
        // (validate() on its own copy; the task's configuration is shared).
        int window = recentWindowSteps < 1 ? ConversationSummaryConfig.DEFAULT_RECENT_WINDOW_STEPS : recentWindowSteps;
        return logSizeLimit > 0 && logSizeLimit <= window ? window + 1 : logSizeLimit;
    }

    /**
     * Whether {@code last}, the last message of a built history, is this turn's
     * input: a user message while the current step has an input. A step with output
     * ends on an assistant message, and a step without input contributes no user
     * message, so the last user message is then an earlier turn's.
     */
    private static boolean isCurrentInput(ChatMessage last, IConversationMemory memory) {
        if (!(last instanceof UserMessage)) {
            return false;
        }
        var outputs = memory.getConversationOutputs();
        return outputs != null && !outputs.isEmpty() && outputs.getLast().get("input", String.class) != null;
    }

    /**
     * Convert an EDDI ConversationPart into a langchain4j ChatMessage. Supports
     * multi-modal content (text, image, pdf, audio, video) for user messages.
     */
    ChatMessage convertMessage(ConversationLog.ConversationPart eddiMessage) {
        return switch (eddiMessage.getRole().toLowerCase()) {
            case "user" -> {
                var contentList = new LinkedList<Content>();
                for (var content : eddiMessage.getContent()) {
                    switch (content.getType()) {
                        case text -> contentList.add(TextContent.from(content.getValue()));
                        case pdf -> contentList.add(PdfFileContent.from(content.getValue()));
                        case audio -> contentList.add(AudioContent.from(content.getValue()));
                        case video -> contentList.add(VideoContent.from(content.getValue()));
                        case image -> contentList.add(ImageContent.from(content.getValue()));
                        default -> {
                        }
                    }
                }
                yield UserMessage.from(contentList);
            }
            case "assistant" -> AiMessage.from(joinMessages(eddiMessage));
            default -> SystemMessage.from(joinMessages(eddiMessage));
        };
    }

    private static String joinMessages(ConversationLog.ConversationPart eddiMessage) {
        return eddiMessage.getContent().stream().map(ConversationLog.ConversationPart.Content::getValue).collect(Collectors.joining(" "));
    }
}
