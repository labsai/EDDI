/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.secrets.SecretAccess;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.lifecycle.internal.LifecycleManager;
import ai.labs.eddi.modules.llm.impl.builder.ILanguageModelBuilder;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import jakarta.inject.Provider;
import org.jboss.logging.MDC;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Review follow-up to the 2026-11 vault findings: a provider error that echoes
 * a credential without a recognisable prefix (a gateway's query key, a custom
 * header) is scrubbed by value before it reaches {@code taskErrors} or
 * {@code llm:error:<taskId>}. The registry captures each plaintext where it
 * substitutes the reference, so several references in one value are captured as
 * the separate secrets they are.
 */
@DisplayName("Chat error paths — credentials scrubbed by value")
class ChatErrorCredentialScrubbingTest {

    /**
     * A prefix-less value, built at runtime so no key-shaped literal is in the
     * source.
     */
    private static final String GATEWAY_VALUE = "gateway" + "q".repeat(12);

    private final AtomicReference<Map<String, String>> built = new AtomicReference<>();

    /**
     * A registry over a vault holding {@code secrets} by reference text, resolved
     * one reference at a time like the real resolver.
     */
    private ChatModelRegistry registry(SecretResolver secretResolver, Map<String, String> secrets) {
        Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
        builders.put("openai", () -> new ILanguageModelBuilder() {
            @Override
            public ChatModel build(Map<String, String> parameters) {
                built.set(parameters);
                return mock(ChatModel.class);
            }

            @Override
            public Set<String> secretParameters() {
                return Set.of("apiKey", "customQueryParams", "customHeaders");
            }
        });
        when(secretResolver.resolveSecrets(any(), any())).thenAnswer(inv -> {
            Map<String, String> resolved = new HashMap<>(inv.getArgument(0));
            resolved.replaceAll((k, v) -> {
                String out = v;
                for (var secret : secrets.entrySet()) {
                    out = out.replace(secret.getKey(), secret.getValue());
                }
                return out;
            });
            return resolved;
        });
        GlobalVariableResolver globalVariableResolver = mock(GlobalVariableResolver.class);
        when(globalVariableResolver.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        var registry = new ChatModelRegistry(builders, globalVariableResolver, secretResolver, null, mock(VaultHostAllowlist.class));
        registry.resolvedCredentials = new ResolvedCredentials();
        return registry;
    }

    @Test
    @DisplayName("the registry records what it resolved into a client, and only that")
    void registryRecordsResolvedCredentials() throws Exception {
        SecretResolver secretResolver = mock(SecretResolver.class);
        // A second resolution would see a rotated value: the scrubber must record what
        // the build itself substituted, so it must not ask again.
        when(secretResolver.resolveValue(anyString(), any())).thenReturn("rotated" + "r".repeat(12));
        var registry = registry(secretResolver, Map.of("${vault:gateway-key}", GATEWAY_VALUE));

        registry.getOrCreate("openai", Map.of("apiKey", "literal", "customQueryParams", "{\"api-key\":\"${vault:gateway-key}\"}"),
                SecretAccess.outsideAgentGrants("test"));

        assertEquals("{\"api-key\":\"" + GATEWAY_VALUE + "\"}", built.get().get("customQueryParams"));
        String scrubbed = registry.resolvedCredentials.scrub("401: " + GATEWAY_VALUE + " is not valid for this deployment");
        assertFalse(scrubbed.contains(GATEWAY_VALUE), scrubbed);
        assertTrue(scrubbed.contains("is not valid"), scrubbed);
        // Only what replaced the reference: the JSON around it is not a secret.
        assertEquals("{\"api-key\":", registry.resolvedCredentials.scrub("{\"api-key\":"));
        verify(secretResolver, never()).resolveValue(anyString(), any());
    }

    @Test
    @DisplayName("a user's own key stays with the model and the conversation using it, never in the process-wide set")
    void usersOwnKeyIsNotRecordedProcessWide() throws Exception {
        String key = "Exception" + "u".repeat(3) + "7";
        String reference = "${vault:" + AutoVaultedSecrets.newSlotName("agent1", "alice", "headers") + "}";
        var registry = registry(mock(SecretResolver.class), Map.of(reference, "{\"x-key\":\"" + key + "\"}"));
        var credentials = registry.resolvedCredentials;
        Map<String, String> params = Map.of("apiKey", "literal", "customHeaders", reference);
        String line = "rejected " + key;

        var model = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));

        assertEquals(line, credentials.scrub(line), "not in anybody else's error digest");
        assertEquals(line, credentials.scrubberForOutput(null, "conv-b").apply(line), "nor in anybody else's log");
        assertTrue(credentials.heldBy(model).contains(key));
        var failure = new IllegalStateException(line);
        credentials.pin(failure, credentials.heldBy(model));
        assertEquals("rejected <REDACTED>", credentials.scrubFailure(failure, line), "the model's own failures are still scrubbed");

        // The model is cached now: a later turn resolves nothing.
        MDC.put("conversationId", "conv-a");
        try {
            assertSame(model, registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test")));
        } finally {
            MDC.clear();
        }
        assertEquals("rejected <REDACTED>", credentials.scrubberForOutput(null, "conv-a").apply(line));
        assertEquals(line, credentials.scrubberForOutput(null, "conv-b").apply(line));
    }

    @Test
    @DisplayName("a whole-value reference to a vaulted header or query map captures each value the client sends")
    void vaultedMapCapturesEachValue() throws Exception {
        // Low-entropy and prefix-less, so only the by-value capture can scrub them.
        String headerValue = "header" + "k".repeat(12);
        String queryValue = "query" + "m".repeat(12);
        var registry = registry(mock(SecretResolver.class), Map.of("${vault:headers}", "{\"X-Gateway-Key\":\"" + headerValue + "\"}",
                "${vault:query}", "{\"api-key\":\"" + queryValue + "\"}"));

        registry.getOrCreate("openai", Map.of("apiKey", "literal", "customHeaders", "${vault:headers}", "customQueryParams", " ${vault:query} "),
                SecretAccess.outsideAgentGrants("test"));

        for (String value : List.of(headerValue, queryValue)) {
            String scrubbed = registry.resolvedCredentials.scrub("401: " + value + " is not valid for this deployment");
            assertFalse(scrubbed.contains(value), scrubbed);
            assertTrue(scrubbed.contains("is not valid"), scrubbed);
        }
        // The key names are not secrets.
        assertEquals("missing X-Gateway-Key", registry.resolvedCredentials.scrub("missing X-Gateway-Key"));
    }

    @Test
    @DisplayName("a vaulted header map's short entries are not captured: they would withhold unrelated errors of every agent")
    void vaultedMapSkipsShortValues() throws Exception {
        String authorization = "bearer" + "q".repeat(14);
        var registry = registry(mock(SecretResolver.class),
                Map.of("${vault:headers}", "{\"Authorization\":\"" + authorization + "\",\"X-Env\":\"prod\"}"));

        registry.getOrCreate("openai", Map.of("apiKey", "literal", "customHeaders", "${vault:headers}"), SecretAccess.outsideAgentGrants("test"));

        assertEquals("production database unreachable", registry.resolvedCredentials.scrub("production database unreachable"));
        String scrubbed = registry.resolvedCredentials.scrub("401: " + authorization + " rejected");
        assertFalse(scrubbed.contains(authorization), scrubbed);
    }

    @Test
    @DisplayName("a vaulted header map's short entry withholds the failures of the model that holds it, and of no other model")
    void vaultedMapShortValueIsHeldByItsClientOnly() throws Exception {
        // Six characters: under MIN_LENGTH, so never recorded process-wide. Built at
        // runtime, low-entropy.
        String shortKey = "m4P" + "7s9";
        var credentials = new ResolvedCredentials();
        Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
        builders.put("openai", () -> new ILanguageModelBuilder() {
            @Override
            public ChatModel build(Map<String, String> parameters) {
                return new ChatModel() {
                    @Override
                    public ChatResponse doChat(ChatRequest request) {
                        throw new IllegalStateException("401: gateway key " + shortKey + " rejected");
                    }
                };
            }

            @Override
            public Set<String> secretParameters() {
                return Set.of("apiKey", "customHeaders");
            }
        });
        SecretResolver secretResolver = mock(SecretResolver.class);
        when(secretResolver.resolveSecrets(any(), any())).thenAnswer(inv -> {
            Map<String, String> resolved = new HashMap<>(inv.getArgument(0));
            resolved.replaceAll((k, v) -> v.replace("${vault:headers}", "{\"X-Gateway-Key\":\"" + shortKey + "\"}"));
            return resolved;
        });
        GlobalVariableResolver globalVariableResolver = mock(GlobalVariableResolver.class);
        when(globalVariableResolver.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        var registry = new ChatModelRegistry(builders, globalVariableResolver, secretResolver, null, mock(VaultHostAllowlist.class));
        registry.resolvedCredentials = credentials;

        ChatModel holder = registry.getOrCreate("openai", Map.of("apiKey", "literal", "customHeaders", "${vault:headers}"),
                SecretAccess.outsideAgentGrants("test"));
        ChatModel other = registry.getOrCreate("openai", Map.of("apiKey", "another-literal"), SecretAccess.outsideAgentGrants("test"));

        RuntimeException failure = assertThrows(RuntimeException.class, () -> holder.chat(REQUEST));
        var wrapped = new RuntimeException("task failed", failure);
        assertEquals(ResolvedCredentials.WITHHELD, credentials.scrubFailure(wrapped, failure.getMessage()));
        assertTrue(credentials.heldBy(holder).contains(shortKey), "recorded against the client that holds it");

        // Not process-wide: the same text from another model, or with no failure,
        // stays as it is.
        RuntimeException otherFailure = assertThrows(RuntimeException.class, () -> other.chat(REQUEST));
        assertEquals(otherFailure.getMessage(), credentials.scrubFailure(otherFailure, otherFailure.getMessage()));
        assertEquals("401: gateway key " + shortKey + " rejected", credentials.scrub("401: gateway key " + shortKey + " rejected"));
        assertFalse(credentials.heldBy(other).contains(shortKey));
    }

    @Test
    @DisplayName("recordHeld remembers values against their holder only, never in the process-wide set")
    void recordHeldIsNotProcessWide() {
        var credentials = new ResolvedCredentials();
        Object holder = new Object();
        String shortValue = "k" + "9x2";
        String longValue = "held" + "h".repeat(12);

        credentials.recordHeld(holder, List.of(shortValue, longValue));

        assertEquals(Set.of(shortValue, longValue), credentials.heldBy(holder));
        assertEquals("echo " + shortValue + " " + longValue, credentials.scrub("echo " + shortValue + " " + longValue));
    }

    @Test
    @DisplayName("only customHeaders and customQueryParams have their entries captured one by one")
    void onlyMapParametersCaptureEachValue() throws Exception {
        // A vaulted JSON object in some other parameter: its fields are not sent one
        // by one, so they are not captured (the whole value still is).
        String field = "project" + "p".repeat(12);
        var registry = registry(mock(SecretResolver.class), Map.of("${vault:account}", "{\"project_id\":\"" + field + "\"}"));

        registry.getOrCreate("openai", Map.of("apiKey", "${vault:account}"), SecretAccess.outsideAgentGrants("test"));

        assertEquals("quota exceeded for " + field, registry.resolvedCredentials.scrub("quota exceeded for " + field));
    }

    @Test
    @DisplayName("two references with a separator that also occurs inside the first secret: each secret is captured in full")
    void separatorInsideASecretIsCapturedInFull() throws Exception {
        // The reviewer's cases: ${vault:a}0${vault:b} and ${vault:a}:${vault:b}, where
        // secret a itself contains the separator. Built at runtime, low-entropy.
        String withZero = "a".repeat(8) + "0" + "b".repeat(8);
        String withColon = "d".repeat(8) + ":" + "e".repeat(8);
        String second = "c".repeat(10);
        var registry = registry(mock(SecretResolver.class),
                Map.of("${vault:a}", withZero, "${vault:b}", second, "${vault:c}", withColon));

        registry.getOrCreate("openai", Map.of("apiKey", "${vault:a}0${vault:b}", "customHeaders", "${vault:c}:${vault:b}"),
                SecretAccess.outsideAgentGrants("test"));

        for (String secret : List.of(withZero, withColon)) {
            String scrubbed = registry.resolvedCredentials.scrub("provider rejected " + secret + " for this deployment");
            assertFalse(scrubbed.contains(secret.substring(0, 8)), scrubbed);
            assertFalse(scrubbed.contains(secret.substring(9)), scrubbed);
            assertTrue(scrubbed.contains("for this deployment"), scrubbed);
        }
        assertFalse(registry.resolvedCredentials.scrub("echo " + second).contains(second));
    }

    @Test
    @DisplayName("adjacent references with no separator are captured as two secrets")
    void adjacentReferencesAreCapturedSeparately() throws Exception {
        String one = "f".repeat(9);
        String two = "g".repeat(9);
        var registry = registry(mock(SecretResolver.class), Map.of("${vault:one}", one, "${vault:two}", two));

        registry.getOrCreate("openai", Map.of("apiKey", "${vault:one}${vault:two}"), SecretAccess.outsideAgentGrants("test"));

        assertEquals(one + two, built.get().get("apiKey"));
        assertFalse(registry.resolvedCredentials.scrub("rejected " + one + " only").contains(one));
        assertFalse(registry.resolvedCredentials.scrub("rejected " + two + " only").contains(two));
    }

    @Test
    @DisplayName("a short credential is not replaced everywhere, but a text that carries it anywhere is withheld whole")
    void shortCredentialWithholdsTheText() {
        var credentials = new ResolvedCredentials();
        String shortValue = "h".repeat(6);
        credentials.record(List.of(shortValue, "abc"));

        assertEquals(ResolvedCredentials.WITHHELD, credentials.scrub("rejected key " + shortValue + " for gateway"));
        // Joined to other letters or digits too.
        assertEquals(ResolvedCredentials.WITHHELD, credentials.scrub("prefix" + shortValue + "42"));
        assertEquals("connection refused", credentials.scrub("connection refused"));
        // Under four characters it cannot be covered on this process-wide path.
        assertEquals("abc is fine", credentials.scrub("abc is fine"));
        assertEquals("x", ResolvedCredentials.scrub(null, "x"));
    }

    @Test
    @DisplayName("a value pinned to a failure is scrubbed from it, and from a wrapper, after 20,000 other values have been recorded")
    void pinnedValueOutlivesTheBoundedSet() {
        var credentials = new ResolvedCredentials();
        var failure = new IllegalStateException("401: " + GATEWAY_VALUE + " rejected");
        credentials.pin(failure, List.of(GATEWAY_VALUE));
        List<String> churn = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            churn.add("churn-" + i + "-" + "c".repeat(8));
        }
        credentials.record(churn);
        var wrapped = new RuntimeException("task failed", failure);

        assertFalse(credentials.scrubFailure(failure, failure.getMessage()).contains(GATEWAY_VALUE));
        assertFalse(credentials.scrubFailure(wrapped, failure.getMessage()).contains(GATEWAY_VALUE));
        // A pinned value is the failing client's own: a short one withholds the text.
        var shortFailure = new IllegalStateException("rejected abc");
        credentials.pin(shortFailure, List.of("abc"));
        assertEquals(ResolvedCredentials.WITHHELD, credentials.scrubFailure(shortFailure, shortFailure.getMessage()));
    }

    /**
     * A registry whose models block inside the provider call until released, then
     * fail echoing the key they were built with — sync and streaming — over a vault
     * whose value the test rotates while the request is blocked.
     */
    private ChatModelRegistry blockingRegistry(Map<String, String> vault, ResolvedCredentials credentials, CountDownLatch entered,
                                               CountDownLatch release) {
        Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
        builders.put("openai", () -> new ILanguageModelBuilder() {
            @Override
            public ChatModel build(Map<String, String> parameters) {
                String key = parameters.get("apiKey");
                return new ChatModel() {
                    @Override
                    public ChatResponse doChat(ChatRequest request) {
                        blockUntilReleased(entered, release);
                        throw new IllegalStateException("provider rejected key " + key);
                    }
                };
            }

            @Override
            public StreamingChatModel buildStreaming(Map<String, String> parameters) {
                String key = parameters.get("apiKey");
                return new StreamingChatModel() {
                    @Override
                    public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
                        blockUntilReleased(entered, release);
                        handler.onError(new IllegalStateException("provider rejected key " + key));
                    }
                };
            }

            @Override
            public Set<String> secretParameters() {
                return Set.of("apiKey");
            }
        });
        SecretResolver secretResolver = mock(SecretResolver.class);
        when(secretResolver.resolveSecrets(any(), any())).thenAnswer(inv -> {
            Map<String, String> resolved = new HashMap<>(inv.getArgument(0));
            resolved.replaceAll((k, v) -> vault.getOrDefault(v, v));
            return resolved;
        });
        GlobalVariableResolver globalVariableResolver = mock(GlobalVariableResolver.class);
        when(globalVariableResolver.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        var registry = new ChatModelRegistry(builders, globalVariableResolver, secretResolver, null, mock(VaultHostAllowlist.class));
        registry.resolvedCredentials = credentials;
        return registry;
    }

    private static void blockUntilReleased(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("never released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static final ChatRequest REQUEST = ChatRequest.builder().messages(UserMessage.from("hello")).build();

    /**
     * While the request is blocked in the provider: the key is rotated, the model
     * evicted from the registry, and the process-wide set churned past its cap. The
     * global path is then shown not to hold the old key, so the outputs can only be
     * clean through the credentials pinned to the failure.
     */
    private static void rotateEvictAndChurn(Map<String, String> vault, ChatModelRegistry registry, ResolvedCredentials credentials) {
        vault.put("${vault:gateway-key}", "rotated" + "r".repeat(12));
        registry.invalidateForSecret(null);
        List<String> churn = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            churn.add("churn-" + i + "-" + "c".repeat(8));
        }
        credentials.record(churn);
        assertTrue(credentials.scrub("echo " + GATEWAY_VALUE).contains(GATEWAY_VALUE),
                "the process-wide set no longer holds the old key, so it cannot be what scrubs it");
    }

    private static void assertNoPartOfTheOldKey(String text) {
        assertFalse(text.contains(GATEWAY_VALUE), text);
        assertFalse(text.contains("qqqq"), text);
    }

    @Test
    @DisplayName("a sync request in flight while its key is rotated, its model evicted and the set churned fails scrubbed of the old key")
    void inFlightSyncFailureIsScrubbed() throws Exception {
        var credentials = new ResolvedCredentials(0);
        Map<String, String> vault = new ConcurrentHashMap<>(Map.of("${vault:gateway-key}", GATEWAY_VALUE));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var registry = blockingRegistry(vault, credentials, entered, release);
        ChatModel model = registry.getOrCreate("openai", Map.of("apiKey", "${vault:gateway-key}"), SecretAccess.outsideAgentGrants("test"));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> request = executor.submit(() -> model.chat(REQUEST));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the request reached the provider");

            rotateEvictAndChurn(vault, registry, credentials);
            release.countDown();
            ExecutionException thrown = assertThrows(ExecutionException.class, () -> request.get(10, TimeUnit.SECONDS));

            var failure = new RuntimeException("task failed", thrown.getCause());
            UnaryOperator<String> scrubber = text -> ResolvedCredentials.scrubFailure(credentials, failure, text);
            String fallback = String.valueOf(LlmFallbackHandler.describe(failure, scrubber).get("message"));
            String lifecycle = LifecycleManager.summarizeForAudit(failure, scrubber);
            assertNoPartOfTheOldKey(fallback);
            assertNoPartOfTheOldKey(lifecycle);
            assertTrue(fallback.contains("provider rejected key"), fallback);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("a streaming request in flight while its key is rotated, its model evicted and the set churned fails scrubbed of the old key")
    void inFlightStreamingFailureIsScrubbed() throws Exception {
        var credentials = new ResolvedCredentials(0);
        Map<String, String> vault = new ConcurrentHashMap<>(Map.of("${vault:gateway-key}", GATEWAY_VALUE));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var registry = blockingRegistry(vault, credentials, entered, release);
        StreamingChatModel model = registry.getOrCreateStreaming("openai", Map.of("apiKey", "${vault:gateway-key}"),
                SecretAccess.outsideAgentGrants("test"));
        AtomicReference<Throwable> error = new AtomicReference<>();
        var done = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> model.chat(REQUEST, new StreamingChatResponseHandler() {
                @Override
                public void onCompleteResponse(ChatResponse response) {
                    done.countDown();
                }

                @Override
                public void onError(Throwable e) {
                    error.set(e);
                    done.countDown();
                }
            }));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the request reached the provider");

            rotateEvictAndChurn(vault, registry, credentials);
            release.countDown();
            assertTrue(done.await(10, TimeUnit.SECONDS), "the request finished");

            Throwable failure = error.get();
            assertNotNull(failure);
            UnaryOperator<String> scrubber = text -> ResolvedCredentials.scrubFailure(credentials, failure, text);
            assertNoPartOfTheOldKey(String.valueOf(LlmFallbackHandler.describe(failure, scrubber).get("message")));
            assertNoPartOfTheOldKey(LifecycleManager.summarizeForAudit(failure, scrubber));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }
    @Test
    @DisplayName("the registry ties a built model's credentials to that model")
    void registryRecordsAgainstTheModel() throws Exception {
        var registry = registry(mock(SecretResolver.class), Map.of("${vault:gateway-key}", GATEWAY_VALUE));
        var credentials = mock(ResolvedCredentials.class);
        registry.resolvedCredentials = credentials;

        var model = registry.getOrCreate("openai", Map.of("apiKey", "${vault:gateway-key}"), SecretAccess.outsideAgentGrants("test"));

        verify(credentials).record(same(model), eq(List.of(GATEWAY_VALUE)));
    }

    @Test
    @DisplayName("llm:error:<taskId> carries the scrubbed message")
    void fallbackDescriptionIsScrubbed() {
        var credentials = new ResolvedCredentials();
        credentials.record(List.of(GATEWAY_VALUE));

        var described = LlmFallbackHandler.describe(new IllegalStateException("rejected " + GATEWAY_VALUE), credentials::scrub);

        assertFalse(String.valueOf(described.get("message")).contains(GATEWAY_VALUE), String.valueOf(described.get("message")));
    }
}
