/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.model.ForEachInstruction;
import ai.labs.eddi.configs.apicalls.model.HttpPostResponse;
import ai.labs.eddi.configs.apicalls.model.RetryApiCallInstruction;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.engine.api.IRestAgentAdministration;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.CascadeStep;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ModelCascadeConfig;
import ai.labs.eddi.secrets.ISecretProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@DisplayName("TurnResilienceWarnings (deploy-time, warning-only)")
class TurnResilienceWarningsTest {

    private static LlmConfiguration.Task task(Map<String, String> params) {
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setType("gemini");
        task.setParameters(new HashMap<>(params));
        return task;
    }

    private static CascadeStep step(long timeoutMs, Map<String, String> params) {
        var step = new CascadeStep();
        step.setType("gemini");
        step.setTimeoutMs(timeoutMs);
        step.setParameters(new HashMap<>(params));
        return step;
    }

    private static void cascade(LlmConfiguration.Task task, Long maxTotal, CascadeStep... steps) {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setMaxTotalDurationMs(maxTotal);
        cascade.setSteps(List.of(steps));
        task.setModelCascade(cascade);
    }

    // ─── model timeout vs step timeout ──────────────────────────────

    @Test
    @DisplayName("warns when the model timeout is longer than the cascade step's timeoutMs")
    void modelTimeoutLongerThanStep() {
        var task = task(Map.of("timeout", "60000"));
        cascade(task, null, step(25_000, Map.of()));

        var warnings = TurnResilienceWarnings.taskWarnings(task);

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("60000") && warnings.get(0).contains("25000"), warnings.get(0));
    }

    @Test
    @DisplayName("a step-level timeout parameter overrides the task's when comparing")
    void stepParameterOverrides() {
        var task = task(Map.of("timeout", "60000"));
        cascade(task, null, step(25_000, Map.of("timeout", "20000")));

        assertTrue(TurnResilienceWarnings.taskWarnings(task).isEmpty());
    }

    @Test
    @DisplayName("equal timeouts, an absent timeout and a templated timeout produce no warning")
    void noWarningWhenConsistentOrUnknown() {
        var equal = task(Map.of("timeout", "25000"));
        cascade(equal, null, step(25_000, Map.of()));
        assertTrue(TurnResilienceWarnings.taskWarnings(equal).isEmpty());

        var absent = task(Map.of());
        cascade(absent, null, step(25_000, Map.of()));
        assertTrue(TurnResilienceWarnings.taskWarnings(absent).isEmpty());

        var templated = task(Map.of("timeout", "${vars:model-timeout}"));
        cascade(templated, null, step(25_000, Map.of()));
        assertTrue(TurnResilienceWarnings.taskWarnings(templated).isEmpty());
    }

    // ─── convertToObject without a fallback ─────────────────────────

    @Test
    @DisplayName("warns when convertToObject has no validation fallback and no onError fallback")
    void convertToObjectWithoutFallback() {
        var warnings = TurnResilienceWarnings.taskWarnings(task(Map.of("convertToObject", "true")));
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("convertToObject"), warnings.get(0));
    }

    @Test
    @DisplayName("responseValidation with a fallback action counts as a fallback path")
    void validationFallbackSilencesIt() {
        var task = task(Map.of("convertToObject", "true"));
        var validation = new LlmConfiguration.ResponseValidation();
        validation.setEnabled(true);
        validation.setOnEmpty("fallback");
        task.setResponseValidation(validation);

        assertTrue(TurnResilienceWarnings.taskWarnings(task).isEmpty());
    }

    @Test
    @DisplayName("responseValidation that only warns is not a fallback path")
    void validationThatOnlyWarnsDoesNotCount() {
        var task = task(Map.of("convertToObject", "true"));
        var validation = new LlmConfiguration.ResponseValidation();
        validation.setEnabled(true);
        task.setResponseValidation(validation);

        assertEquals(1, TurnResilienceWarnings.taskWarnings(task).size());
    }

    @Test
    @DisplayName("tasks without convertToObject are not warned about")
    void noConvertToObject() {
        assertTrue(TurnResilienceWarnings.taskWarnings(task(Map.of())).isEmpty());
    }

    // ─── worst case ─────────────────────────────────────────────────

    @Test
    @DisplayName("a plain model's worst case is attempts x timeout plus the backoffs")
    void plainWorstCase() {
        var task = task(Map.of("timeout", "10000"));
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(3);
        retry.setBackoffDelayMs(1_000L);
        retry.setBackoffMultiplier(2.0);
        retry.setMaxBackoffDelayMs(10_000L);
        retry.setHonorRetryAfter(false);
        task.setRetry(retry);

        // 3 x 10 s + backoffs of 1 s and 2 s
        assertEquals(33_000, TurnResilienceWarnings.worstCaseLlmMs(task));
    }

    @Test
    @DisplayName("a backoff multiplier below 1 is treated as 1, so the backoffs are not estimated as zero")
    void multiplierBelowOneIsNormalised() {
        var task = task(Map.of("timeout", "10000"));
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(3);
        retry.setBackoffDelayMs(1_000L);
        retry.setBackoffMultiplier(0.0);
        retry.setMaxBackoffDelayMs(10_000L);
        retry.setHonorRetryAfter(false);
        task.setRetry(retry);

        // 3 x 10 s + two 1 s backoffs (multiplier 1.0), not 31 s
        assertEquals(32_000, TurnResilienceWarnings.worstCaseLlmMs(task));
    }

    @Test
    @DisplayName("an honoured provider Retry-After counts at its cap, replacing a smaller configured backoff")
    void providerRetryAfterIsInTheEstimate() {
        var task = task(Map.of("timeout", "10000"));
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(3);
        retry.setBackoffDelayMs(1_000L);
        retry.setBackoffMultiplier(1.0);
        retry.setMaxBackoffDelayMs(1_000L);
        retry.setMaxRetryAfterMs(8_000L);
        task.setRetry(retry);

        // 3 x 10 s + two waits of up to 8 s each
        assertEquals(46_000, TurnResilienceWarnings.worstCaseLlmMs(task));

        retry.setHonorRetryAfter(false);
        assertEquals(32_000, TurnResilienceWarnings.worstCaseLlmMs(task), "ignored hints cost nothing extra");
    }

    @Test
    @DisplayName("a cascade's worst case is the sum of its steps, each bounded by its timeoutMs, and by maxTotalDurationMs")
    void cascadeWorstCase() {
        var task = task(Map.of("timeout", "25000"));
        cascade(task, null, step(25_000, Map.of()), step(20_000, Map.of()));
        assertEquals(45_000, TurnResilienceWarnings.worstCaseLlmMs(task), "each step is capped by its own timeoutMs");

        cascade(task, 35_000L, step(25_000, Map.of()), step(20_000, Map.of()));
        assertEquals(35_000, TurnResilienceWarnings.worstCaseLlmMs(task), "and the whole by maxTotalDurationMs");
    }

    @Test
    @DisplayName("an httpcall's worst case includes its retries; fire-and-forget calls cost the turn nothing")
    void httpWorstCase() {
        var slow = new ApiCall();
        slow.setName("slow");
        slow.setTimeoutInMillis(10_000);
        var retry = new RetryApiCallInstruction();
        retry.setMaxRetries(1);
        retry.setExponentialBackoffDelayInMillis(1_000);
        var post = new HttpPostResponse();
        post.setRetryApiCallInstruction(retry);
        slow.setPostResponse(post);

        var tracking = new ApiCall();
        tracking.setName("tracking");
        tracking.setFireAndForget(true);
        tracking.setTimeoutInMillis(60_000);

        var config = new ApiCallsConfiguration();
        config.setHttpCalls(List.of(slow, tracking));

        // 10 s + 1 retry x 10 s + 1 s backoff
        assertEquals(21_000, TurnResilienceWarnings.worstCaseApiCallMs(config));
    }

    @Test
    @DisplayName("a forEach call counts once per round: its item limit over its concurrency, rounded up")
    void forEachWorstCase() {
        var loop = new ApiCall();
        loop.setName("loop");
        loop.setTimeoutInMillis(1_000);
        var forEach = new ForEachInstruction();
        forEach.setPathToTargetArray("properties.items");
        forEach.setMaxItems(10);
        forEach.setMaxConcurrency(4);
        loop.setForEach(forEach);
        var config = new ApiCallsConfiguration();
        config.setHttpCalls(List.of(loop));

        // ceil(10 / 4) = 3 rounds of 1 s
        assertEquals(3_000, TurnResilienceWarnings.worstCaseApiCallMs(config));
        assertEquals(1, TurnResilienceWarnings.forEachWaves(null));
        forEach.setMaxItems(null);
        forEach.setMaxConcurrency(null);
        assertEquals(100, TurnResilienceWarnings.forEachWaves(forEach), "unset: the engine default, one at a time");
    }

    @Test
    @DisplayName("an agent the setup wizard creates deploys without warnings")
    void setupWizardAgentHasNoWarnings() {
        var wizard = new AgentSetupService(mock(IRestInterfaceFactory.class), mock(IRestAgentAdministration.class),
                mock(ISecretProvider.class), "http://localhost:11434");
        for (boolean quickReplies : new boolean[]{true, false}) {
            for (boolean sentiment : new boolean[]{true, false}) {
                var config = wizard.createLlmConfig("anthropic", "claude-sonnet-4-6", "${vault:llm-key}", "prompt", false, null, null,
                        AgentSetupService.buildPromptResponseJson(quickReplies, sentiment), quickReplies, sentiment, null);

                assertEquals(List.of(), TurnResilienceWarnings.taskWarnings(config.tasks().getFirst()),
                        "quickReplies=" + quickReplies + ", sentiment=" + sentiment);
            }
        }
    }

    // ─── the budget rule ────────────────────────────────────────────

    @Test
    @DisplayName("warns when the worst case exceeds turnDeadlineMs minus the reserve, and not otherwise")
    void budgetWarning() {
        assertNull(TurnResilienceWarnings.budgetWarning(55_000, 1_500, 40_000, 10_000));
        assertNull(TurnResilienceWarnings.budgetWarning(55_000, 1_500, 43_500, 10_000), "exactly at the limit still fits");

        String warning = TurnResilienceWarnings.budgetWarning(55_000, 1_500, 45_000, 10_000);
        assertNotNull(warning);
        assertTrue(warning.contains("turnDeadlineMs 55000ms"), warning);
    }
}
