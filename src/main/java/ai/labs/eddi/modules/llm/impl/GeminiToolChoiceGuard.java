/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import static ai.labs.eddi.modules.llm.bootstrap.LlmModule.LLM_TYPE_GEMINI;
import static ai.labs.eddi.modules.llm.bootstrap.LlmModule.LLM_TYPE_GEMINI_VERTEX;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Keeps a forced tool call ({@code answerToolChoice: "required"}) from failing
 * a Gemini request whose tool surface is too large for it.
 * <p>
 * In function-calling mode {@code ANY} Gemini compiles every declared function
 * into one constrained-decoding grammar and refuses one that is too large with
 * a 400: "The specified schema produces a constraint that has too many states
 * for serving". The same surface passes in mode {@code AUTO}. So:
 * <ul>
 * <li><b>Proactive:</b> a request is sent with {@link ToolChoice#REQUIRED} only
 * while {@link ToolGrammarEstimator} puts its surface under the task's
 * {@code toolChoiceGrammarBudget} (default {@value #DEFAULT_BUDGET}); above it,
 * with {@link ToolChoice#AUTO}. Logged at DEBUG and counted once per run. The
 * estimate is a heuristic, which is why the reactive step exists.</li>
 * <li><b>Reactive:</b> a Gemini request sent with {@code REQUIRED} that fails
 * with that 400 is sent once more with {@code AUTO}, before the failure reaches
 * the retry or cascade machinery — a cascade fallback would run the turn's
 * tools again. The rest of the run then stays on {@code AUTO} — including a
 * request the outer retry sends again after a transient failure, which goes out
 * as {@code AUTO} directly, so the refused request is sent at most once per
 * run. Any other failure is rethrown untouched, and the second request is never
 * retried here.</li>
 * </ul>
 * With {@code AUTO} the model may answer in plain text; that reply goes through
 * {@code responseValidation.onInvalidJson}, exactly as with
 * {@code answerToolChoice: "auto"}.
 * <p>
 * Other providers are untouched. Vertex Gemini ({@code gemini-vertex}) never
 * receives {@code REQUIRED} per request (see {@link AnswerTool}) and is listed
 * only so that it is covered if it ever does.
 * <p>
 * The guard itself is stateless; {@link #forRun} returns a stack-local
 * {@link Run} that holds the one-run flags.
 */
final class GeminiToolChoiceGuard {

    private static final Logger LOGGER = Logger.getLogger(GeminiToolChoiceGuard.class);

    /**
     * The budget when {@code toolChoiceGrammarBudget} is null. A heuristic: on the
     * one deployment measured, a surface passed up to about 6,350 and failed from
     * about 7,240, so this keeps a margin; the reactive retry backstops it.
     */
    static final int DEFAULT_BUDGET = 5000;

    /** Proactively sent with {@code auto}: the surface was over the budget. */
    static final String OUTCOME_DOWNGRADED = "choice_downgraded";
    /** Sent again with {@code auto} after Gemini refused the forced call. */
    static final String OUTCOME_DOWNGRADE_RETRY = "choice_downgrade_retry";

    private static final String TOO_MANY_STATES = "too many states";
    private static final Set<String> GEMINI = Set.of(LLM_TYPE_GEMINI, LLM_TYPE_GEMINI_VERTEX);

    private GeminiToolChoiceGuard() {
    }

    /** A guard for one run of the tool loop (or one re-ask). */
    static Run forRun(LlmConfiguration.Task task, String provider) {
        return new Run(task, isGemini(provider));
    }

    static boolean isGemini(String provider) {
        return provider != null && GEMINI.contains(provider.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * The effective budget: {@code toolChoiceGrammarBudget}, or
     * {@value #DEFAULT_BUDGET} when null; not positive means "never downgrade".
     */
    static int budget(LlmConfiguration.Task task) {
        Integer configured = task != null ? task.getToolChoiceGrammarBudget() : null;
        return configured != null ? configured : DEFAULT_BUDGET;
    }

    /**
     * Whether {@code failure} (or a cause) is Gemini's 400 for a grammar with too
     * many states. Narrow on purpose: any other 400 is not this.
     */
    static boolean isTooManyStates(Throwable failure) {
        int depth = 0;
        for (Throwable t = failure; t != null && depth < 10; t = t.getCause(), depth++) {
            String message = t.getMessage();
            if (message == null || !message.toLowerCase(Locale.ROOT).contains(TOO_MANY_STATES)) {
                continue;
            }
            if (t instanceof HttpException http) {
                if (http.statusCode() == 400) {
                    return true;
                }
                continue;
            }
            if (t instanceof InvalidRequestException || message.contains("400") || message.contains("INVALID_ARGUMENT")) {
                return true;
            }
        }
        return false;
    }

    /** The per-run state: whether the run has been downgraded and logged. */
    static final class Run {
        private final LlmConfiguration.Task task;
        private final boolean gemini;
        private boolean downgraded;
        private boolean logged;

        private Run(LlmConfiguration.Task task, boolean gemini) {
            this.task = task;
            this.gemini = gemini;
        }

        /**
         * The tool choice for one request: {@code requested} unchanged unless it is
         * {@link ToolChoice#REQUIRED} on Gemini and the run was downgraded or
         * {@code specs} is over the budget.
         */
        ToolChoice choose(ToolChoice requested, List<ToolSpecification> specs) {
            if (requested != ToolChoice.REQUIRED || !gemini) {
                return requested;
            }
            if (downgraded) {
                return ToolChoice.AUTO;
            }
            int budget = budget(task);
            if (budget <= 0) {
                return requested;
            }
            int estimate = ToolGrammarEstimator.estimate(specs, budget);
            if (estimate <= budget) {
                return requested;
            }
            if (!logged) {
                logged = true;
                AnswerTool.count(OUTCOME_DOWNGRADED);
                LOGGER.debugf("LLM task '%s': the tool surface (%d tools, grammar estimate %d) is over toolChoiceGrammarBudget %d; "
                        + "Gemini is sent tool choice \"auto\" instead of \"required\"", sanitize(String.valueOf(task.getId())),
                        specs != null ? specs.size() : 0, estimate, budget);
            }
            return ToolChoice.AUTO;
        }

        /**
         * Sends {@code request}; on Gemini's "too many states" 400 for a forced call,
         * sends it once more with {@link ToolChoice#AUTO}.
         */
        ChatResponse chat(ChatModel model, ChatRequest request) {
            // Already refused once in this run: a resend by the outer retry (a 429 or
            // a 5xx on the auto request) must not try the forced call again.
            if (downgraded && gemini && request.toolChoice() == ToolChoice.REQUIRED) {
                return model.chat(request.toBuilder().toolChoice(ToolChoice.AUTO).build());
            }
            try {
                return model.chat(request);
            } catch (RuntimeException failure) {
                if (!gemini || request.toolChoice() != ToolChoice.REQUIRED || !isTooManyStates(failure)) {
                    throw failure;
                }
                downgraded = true;
                AnswerTool.count(OUTCOME_DOWNGRADE_RETRY);
                LOGGER.infof("LLM task '%s': Gemini refused the forced tool call over %d tools (\"too many states\"); sending the request "
                        + "again with tool choice \"auto\" and keeping \"auto\" for the rest of this run. Lower maxToolsInContext or "
                        + "toolChoiceGrammarBudget to avoid the extra request.", sanitize(String.valueOf(task.getId())),
                        request.toolSpecifications() != null ? request.toolSpecifications().size() : 0);
                return model.chat(request.toBuilder().toolChoice(ToolChoice.AUTO).build());
            }
        }
    }
}
