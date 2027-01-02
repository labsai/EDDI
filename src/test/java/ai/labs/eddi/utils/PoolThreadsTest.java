/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.utils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.jboss.logging.MDC;
import org.jboss.logmanager.ExtLogRecord;

import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A pool's threads do not keep the logging context of the conversation that
 * happened to start them.
 */
class PoolThreadsTest {

    /** Stands in for Quarkus' MDC, which keeps its map in one of these. */
    private static final InheritableThreadLocal<String> INHERITED = new InheritableThreadLocal<>();

    @AfterEach
    void tearDown() {
        MDC.clear();
        INHERITED.remove();
    }

    @Test
    @DisplayName("a pool started inside a turn logs without that turn's ids, and sees the application's classes")
    void inheritsNoContext() throws Exception {
        MDC.put("conversationId", "conv-a");
        INHERITED.set("conv-a");
        for (ThreadFactory factory : List.of(PoolThreads.named("pool"), PoolThreads.numbered("pool-"), PoolThreads.virtual("pool-"))) {
            try (var pool = Executors.newSingleThreadExecutor(factory)) {
                pool.submit(() -> {
                    assertNull(INHERITED.get());
                    assertNull(new ExtLogRecord(Level.INFO, "work", getClass().getName()).getMdc("conversationId"));
                }).get();
                assertSame(Thread.currentThread().getContextClassLoader(),
                        pool.submit(() -> Thread.currentThread().getContextClassLoader()).get());
            }
        }
    }

    @Test
    @DisplayName("names and daemon flag")
    void namesAndDaemon() {
        Thread named = PoolThreads.named("writer").newThread(() -> {
        });
        ThreadFactory numbered = PoolThreads.numbered("worker-");
        numbered.newThread(() -> {
        });

        assertEquals("writer", named.getName());
        assertTrue(named.isDaemon());
        assertEquals("worker-2", numbered.newThread(() -> {
        }).getName());
    }

    /**
     * A platform thread, or a pool that keeps its threads, up to the statement's
     * end.
     */
    private static final Pattern THREADS = Pattern.compile("new Thread\\(|Thread\\.ofPlatform\\(|"
            + "(?:Executors\\.new(?:Single|Fixed|Cached|Scheduled|WorkStealing)\\w*|new (?:Scheduled)?ThreadPoolExecutor)\\([^;]*;");

    /**
     * Not a thread (an e-mail thread's headers); a pool of virtual threads that
     * lives as long as the one call whose context it should have.
     */
    private static final Set<String> ALLOWED = Set.of("PoolThreads.java", "EmailReplyComposer.java", "BoundedFanOut.java");

    @Test
    @DisplayName("every pool and platform thread in src/main is made through PoolThreads")
    void everyPoolUsesTheFactory() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java") && !ALLOWED.contains(path.getFileName().toString())).toList()) {
                String code = Files.readString(file).replaceAll("(?m)^\\s*(?:\\*|//|/\\*).*$", "");
                Matcher matcher = THREADS.matcher(code);
                while (matcher.find()) {
                    if (!matcher.group().contains("PoolThreads.")) {
                        offenders.add(file + ": " + matcher.group().lines().findFirst().orElse(""));
                    }
                }
            }
        }
        assertEquals(List.of(), offenders,
                "use a PoolThreads factory: any other thread keeps the logging context of the conversation that started it");
    }
}
