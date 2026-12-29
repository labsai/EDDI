/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A client whose build overlapped a cache invalidation — a secret rotated or a
 * variable edited while its secret was being resolved — is handed to the caller
 * that built it and not kept: the next caller resolves the secret again.
 */
@DisplayName("embedding factories do not keep a client built across an invalidation")
@Timeout(30)
class EmbeddingFactoriesInvalidationRaceTest {

    private static final SecretAccess ACCESS = SecretAccess.outsideAgentGrants("test");

    private GlobalVariableResolver variables;
    private SecretResolver secrets;
    private final AtomicInteger resolutions = new AtomicInteger();
    private volatile CountDownLatch entered;
    private volatile CountDownLatch release;

    @BeforeEach
    void setUp() {
        variables = mock(GlobalVariableResolver.class);
        secrets = mock(SecretResolver.class);
        when(variables.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        when(secrets.resolveSecrets(any(), any())).thenAnswer(inv -> {
            Map<String, String> asked = inv.getArgument(0);
            Map<String, String> resolved = new HashMap<>();
            boolean reference = false;
            for (Map.Entry<String, String> entry : asked.entrySet()) {
                boolean vault = entry.getValue() != null && entry.getValue().startsWith("${vault:");
                reference |= vault;
                resolved.put(entry.getKey(), vault ? "resolved-secret-value-" + resolutions.get() : entry.getValue());
            }
            if (reference) {
                resolutions.incrementAndGet();
                CountDownLatch signal = entered;
                CountDownLatch gate = release;
                if (signal != null && gate != null) {
                    signal.countDown();
                    assertTrue(gate.await(20, TimeUnit.SECONDS), "the build was never released");
                }
            }
            return resolved;
        });
    }

    /**
     * Builds through {@code lookup} on another thread, runs {@code meanwhile} while
     * the secret is being resolved, and returns what the build handed out.
     */
    private <T> T buildWhile(Supplier<T> lookup, Runnable meanwhile) throws Exception {
        entered = new CountDownLatch(1);
        release = new CountDownLatch(1);
        CompletableFuture<T> building = CompletableFuture.supplyAsync(lookup);
        assertTrue(entered.await(20, TimeUnit.SECONDS), "the build never asked for its secret");
        meanwhile.run();
        release.countDown();
        T built = building.get(20, TimeUnit.SECONDS);
        entered = null;
        release = null;
        return built;
    }

    private static RagConfiguration model() {
        var config = new RagConfiguration();
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("apiKey", "${vault:embedding-key}", "baseUrl", "https://vectors.example.com/v1"));
        return config;
    }

    private static RagConfiguration store() {
        var config = new RagConfiguration();
        config.setStoreNamespace("id");
        config.setStoreType("elasticsearch");
        config.setStoreParameters(Map.of("serverUrl", "https://vectors.example.com:9200", "apiKey", "${vault:store-key}"));
        return config;
    }

    @Test
    @DisplayName("model: a clear during the build means the next lookup resolves the secret again")
    void modelBuiltAcrossAClearIsNotKept() throws Exception {
        var factory = new EmbeddingModelFactory(variables, secrets);

        var first = buildWhile(() -> factory.getOrCreate(model(), EmbeddingInputType.DOCUMENT, ACCESS), factory::clearCache);
        int afterFirst = resolutions.get();
        var second = factory.getOrCreate(model(), EmbeddingInputType.DOCUMENT, ACCESS);

        assertNotSame(first, second);
        assertTrue(resolutions.get() > afterFirst, "the secret was read again");
    }

    @Test
    @DisplayName("model: without a clear the second lookup is a cache hit")
    void modelWithoutAClearIsAHit() throws Exception {
        var factory = new EmbeddingModelFactory(variables, secrets);

        var first = buildWhile(() -> factory.getOrCreate(model(), EmbeddingInputType.DOCUMENT, ACCESS), () -> {
        });
        int afterFirst = resolutions.get();

        assertSame(first, factory.getOrCreate(model(), EmbeddingInputType.DOCUMENT, ACCESS));
        assertEquals(afterFirst, resolutions.get());
    }

    @Test
    @DisplayName("store: an invalidation during the build means the next lookup resolves the secret again")
    void storeBuiltAcrossAnInvalidationIsNotKept() throws Exception {
        var factory = new EmbeddingStoreFactory(variables, secrets);

        var first = buildWhile(() -> factory.getOrCreate("kb-race", store(), ACCESS), factory::invalidateStores);
        int afterFirst = resolutions.get();
        var second = factory.getOrCreate("kb-race", store(), ACCESS);

        assertNotSame(first, second);
        assertTrue(resolutions.get() > afterFirst, "the secret was read again");
    }

    @Test
    @DisplayName("store: without an invalidation the second lookup is a cache hit")
    void storeWithoutAnInvalidationIsAHit() throws Exception {
        var factory = new EmbeddingStoreFactory(variables, secrets);

        var first = buildWhile(() -> factory.getOrCreate("kb-hit", store(), ACCESS), () -> {
        });
        int afterFirst = resolutions.get();

        assertSame(first, factory.getOrCreate("kb-hit", store(), ACCESS));
        assertEquals(afterFirst, resolutions.get());
    }
}
