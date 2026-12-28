/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.backup.IResourceSource.WorkflowSourceData;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.httpclient.outbound.JdkClientEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A source agent that names one workflow, extension or failing document over
 * and over must not multiply that one document into as many parses, copies or
 * requests (agent-findings review, backup batch).
 */
@DisplayName("Source readers — repeated references")
@SuppressWarnings("unchecked")
class SourceRepeatedReferencesTest {

    private static final String AGENT_ID = "aabbccddeeff112233445566";
    private static final String WORKFLOW_ID = "bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String LLM_ID = "cccccccccccccccccccccccc";
    private static final String MISSING_ID = "dddddddddddddddddddddddd";

    private final JsonSerialization jsonSerialization = new JsonSerialization(new ObjectMapper());

    private static String workflowRefs(int times) {
        return IntStream.range(0, times)
                .mapToObj(i -> "\"eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1\"")
                .collect(Collectors.joining(",", "{\"workflows\":[", "]}"));
    }

    private static String llmSteps(String llmId, int times) {
        return IntStream.range(0, times)
                .mapToObj(i -> "{\"type\":\"eddi://ai.labs.llm\",\"config\":{\"uri\":\"eddi://ai.labs.llm/llmstore/llms/" + llmId
                        + "?version=1\"}}")
                .collect(Collectors.joining(",", "{\"workflowSteps\":[", "]}"));
    }

    @Nested
    @DisplayName("remote instance")
    class Remote {

        private final Map<String, String> bodyByPath = new LinkedHashMap<>();
        private final Map<String, Integer> requestsByPath = new ConcurrentHashMap<>();
        /**
         * Status a path prefix answers with instead of 200, its body served all the
         * same.
         */
        private final Map<String, Integer> statusByPath = new LinkedHashMap<>();
        private HttpClient httpClient;

        @BeforeEach
        void setUp() throws Exception {
            httpClient = mock(HttpClient.class);
            doAnswer(invocation -> {
                HttpRequest request = invocation.getArgument(0);
                String path = request.uri().getPath() + (request.uri().getQuery() == null ? "" : "?" + request.uri().getQuery());
                requestsByPath.merge(request.uri().getPath(), 1, Integer::sum);
                String body = bodyByPath.entrySet().stream()
                        .filter(entry -> path.startsWith(entry.getKey()))
                        .max(Comparator.comparingInt(entry -> entry.getKey().length()))
                        .map(Map.Entry::getValue)
                        .orElse(null);
                HttpResponse<String> response = mock(HttpResponse.class);
                int status = statusByPath.entrySet().stream()
                        .filter(entry -> path.startsWith(entry.getKey()))
                        .map(Map.Entry::getValue)
                        .findFirst()
                        .orElse(body == null ? 404 : 200);
                when(response.statusCode()).thenReturn(status);
                when(response.body()).thenReturn(body == null ? "" : body);
                return response;
            }).when(httpClient).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        }

        private RemoteApiResourceSource source() {
            return new RemoteApiResourceSource("http://remote.invalid:7070", AGENT_ID, 1, null, jsonSerialization,
                    UnaryOperator.identity(), JdkClientEngine.facade(httpClient));
        }

        @Test
        @DisplayName("a workflow named at every position is parsed once and shared, each copy at its own position")
        void repeatedWorkflowIsParsedOnce() {
            bodyByPath.put("/agentstore/agents/" + AGENT_ID, workflowRefs(5));
            bodyByPath.put("/workflowstore/workflows/" + WORKFLOW_ID, llmSteps(LLM_ID, 1));
            bodyByPath.put("/llmstore/llms/" + LLM_ID, "{\"tasks\":[]}");

            List<WorkflowSourceData> workflows = source().readWorkflows();

            assertEquals(5, workflows.size());
            for (int i = 0; i < workflows.size(); i++) {
                assertEquals(i, workflows.get(i).positionIndex());
                assertSame(workflows.getFirst().config(), workflows.get(i).config(), "one parsed config for every position");
                assertSame(workflows.getFirst().extensions(), workflows.get(i).extensions());
            }
        }

        @Test
        @DisplayName("a document that failed is not requested again for the next reference to it")
        void failedDocumentIsRequestedOnce() {
            bodyByPath.put("/agentstore/agents/" + AGENT_ID, "{\"workflows\":["
                    + "\"eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1\","
                    + "\"eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=2\"]}");
            // Two versions of one workflow (so two documents), each naming the same
            // missing LLM in many steps.
            bodyByPath.put("/workflowstore/workflows/" + WORKFLOW_ID, llmSteps(MISSING_ID, 20));

            source().readWorkflows();

            assertEquals(1, requestsByPath.get("/llmstore/llms/" + MISSING_ID), "requests: " + requestsByPath);
        }

        @Test
        @DisplayName("a source naming more documents than the request budget fails the sync instead of being read to the end")
        void requestBudgetEndsTheSync() {
            int distinct = RemoteApiResourceSource.DEFAULT_MAX_REQUESTS + 10;
            bodyByPath.put("/agentstore/agents/" + AGENT_ID, workflowRefs(1));
            // Distinct ids, every one missing: each costs a request, none is cached.
            bodyByPath.put("/workflowstore/workflows/" + WORKFLOW_ID, IntStream.range(0, distinct)
                    .mapToObj(i -> "{\"type\":\"eddi://ai.labs.llm\",\"config\":{\"uri\":\"eddi://ai.labs.llm/llmstore/llms/"
                            + String.format("%024x", i) + "?version=1\"}}")
                    .collect(Collectors.joining(",", "{\"workflowSteps\":[", "]}")));

            var source = source();
            var failure = assertThrows(RemoteApiResourceSource.RemoteReadException.class, source::readWorkflows);

            assertTrue(failure.getMessage().contains(RemoteApiResourceSource.MAX_REQUESTS_PROPERTY), failure.getMessage());
            int sent = requestsByPath.values().stream().mapToInt(Integer::intValue).sum();
            assertEquals(RemoteApiResourceSource.DEFAULT_MAX_REQUESTS, sent, "no request past the budget");
        }

        @Test
        @DisplayName("a source serving many large documents fails the sync once their total passes the response budget")
        void totalResponseBudgetEndsTheSync() {
            int distinct = 50;
            bodyByPath.put("/agentstore/agents/" + AGENT_ID, workflowRefs(1));
            bodyByPath.put("/workflowstore/workflows/" + WORKFLOW_ID, IntStream.range(0, distinct)
                    .mapToObj(i -> "{\"type\":\"eddi://ai.labs.llm\",\"config\":{\"uri\":\"eddi://ai.labs.llm/llmstore/llms/"
                            + String.format("%024x", i) + "?version=1\"}}")
                    .collect(Collectors.joining(",", "{\"workflowSteps\":[", "]}")));
            // Every LLM document is well under the per-response cap; together they are
            // not under the (here lowered) total budget.
            bodyByPath.put("/llmstore/llms/", "{\"tasks\":[],\"description\":\"" + "x".repeat(1_000) + "\"}");

            var source = source().withMaxTotalResponseBytes(10_000);
            var failure = assertThrows(RemoteApiResourceSource.RemoteReadException.class, source::readWorkflows);

            assertTrue(failure.getMessage().contains(RemoteApiResourceSource.MAX_TOTAL_RESPONSE_BYTES_PROPERTY), failure.getMessage());
            int sent = requestsByPath.values().stream().mapToInt(Integer::intValue).sum();
            assertTrue(sent < distinct, "the sync stopped reading at the budget, after " + sent + " requests");
        }

        @Test
        @DisplayName("a source that answers slowly fails the sync at its deadline: no request is sent once the time is up")
        void deadlineEndsTheSync() {
            int distinct = 50;
            bodyByPath.put("/agentstore/agents/" + AGENT_ID, workflowRefs(1));
            bodyByPath.put("/workflowstore/workflows/" + WORKFLOW_ID, IntStream.range(0, distinct)
                    .mapToObj(i -> "{\"type\":\"eddi://ai.labs.llm\",\"config\":{\"uri\":\"eddi://ai.labs.llm/llmstore/llms/"
                            + String.format("%024x", i) + "?version=1\"}}")
                    .collect(Collectors.joining(",", "{\"workflowSteps\":[", "]}")));
            bodyByPath.put("/llmstore/llms/", "{\"tasks\":[]}");
            // Every look at the clock is 25 seconds after the last one: a source that
            // answers each read just under the 30-second request timeout.
            AtomicLong nanos = new AtomicLong();
            var source = source().withMaxDuration(Duration.ofSeconds(100), () -> nanos.getAndAdd(Duration.ofSeconds(25).toNanos()));

            var failure = assertThrows(RemoteApiResourceSource.RemoteReadException.class, source::readWorkflows);

            assertTrue(failure.getMessage().contains(RemoteApiResourceSource.MAX_DURATION_PROPERTY), failure.getMessage());
            int sent = requestsByPath.values().stream().mapToInt(Integer::intValue).sum();
            assertEquals(3, sent, "requests at 25, 50 and 75 seconds; none at 100");
        }

        @Test
        @DisplayName("a read cut off at the deadline fails the sync, it is not skipped like one unreadable document")
        void readCutOffAtTheDeadlineEndsTheSync() throws Exception {
            AtomicLong nanos = new AtomicLong();
            doAnswer(invocation -> {
                // the request is in flight when the time runs out
                nanos.set(Duration.ofSeconds(61).toNanos());
                throw new HttpTimeoutException("request timed out");
            }).when(httpClient).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
            var source = source().withMaxDuration(Duration.ofSeconds(60), nanos::get);

            var failure = assertThrows(RemoteApiResourceSource.RemoteReadException.class, source::readWorkflows);

            assertTrue(failure.getMessage().contains(RemoteApiResourceSource.MAX_DURATION_PROPERTY), failure.getMessage());
        }

        @Test
        @DisplayName("a request's timeout is what is left until the deadline when that is less than the request timeout")
        void requestTimeoutIsHeldToTheDeadline() {
            AtomicLong nanos = new AtomicLong();
            var budget = new RemoteApiResourceSource.ResponseBudget(1_000, Duration.ofSeconds(40), nanos::get);

            assertEquals(Duration.ofSeconds(30), budget.timeoutFor(Duration.ofSeconds(30), "source"));
            nanos.set(Duration.ofSeconds(25).toNanos());
            assertEquals(Duration.ofSeconds(15), budget.timeoutFor(Duration.ofSeconds(30), "source"));
            nanos.set(Duration.ofSeconds(40).toNanos());
            var failure = assertThrows(RemoteApiResourceSource.RemoteReadException.class,
                    () -> budget.timeoutFor(Duration.ofSeconds(30), "source"));
            assertTrue(failure.getMessage().contains(RemoteApiResourceSource.MAX_DURATION_PROPERTY), failure.getMessage());
        }

        @Test
        @DisplayName("unset, the total response budget follows the heap: 256 MiB at most, a thirty-second of the heap, never under one response")
        void defaultTotalBudgetFollowsTheHeap() {
            long mib = 1024L * 1024;
            assertEquals(256 * mib, RemoteApiResourceSource.defaultMaxTotalResponseBytes(16 * 1024 * mib));
            assertEquals(256 * mib, RemoteApiResourceSource.defaultMaxTotalResponseBytes(8 * 1024 * mib));
            assertEquals(64 * mib, RemoteApiResourceSource.defaultMaxTotalResponseBytes(2 * 1024 * mib));
            assertEquals(RemoteApiResourceSource.DEFAULT_MAX_RESPONSE_BYTES, RemoteApiResourceSource.defaultMaxTotalResponseBytes(256 * mib),
                    "a document that may be read at all can still be read");
            assertEquals(256 * mib, RemoteApiResourceSource.defaultMaxTotalResponseBytes(Long.MAX_VALUE), "no limit reported");
            // Four operations at once take an eighth of the heap in response bytes.
            long heap = Runtime.getRuntime().maxMemory();
            assertTrue(heap == Long.MAX_VALUE || RemoteApiResourceSource.maxTotalResponseBytes() <= Math.max(heap / 32, 16 * mib));
        }

        @Test
        @DisplayName("the total response budget counts UTF-8 bytes, not characters: non-ASCII documents reach it sooner")
        void totalResponseBudgetCountsBytes() {
            int distinct = 3;
            bodyByPath.put("/agentstore/agents/" + AGENT_ID, workflowRefs(1));
            bodyByPath.put("/workflowstore/workflows/" + WORKFLOW_ID, IntStream.range(0, distinct)
                    .mapToObj(i -> "{\"type\":\"eddi://ai.labs.llm\",\"config\":{\"uri\":\"eddi://ai.labs.llm/llmstore/llms/"
                            + String.format("%024x", i) + "?version=1\"}}")
                    .collect(Collectors.joining(",", "{\"workflowSteps\":[", "]}")));
            // About 1,000 characters each, so all of them together stay well under the
            // budget counted in characters; '€' is three bytes in UTF-8, so in bytes
            // the three documents alone pass it.
            bodyByPath.put("/llmstore/llms/", "{\"tasks\":[],\"description\":\"" + "€".repeat(1_000) + "\"}");

            var source = source().withMaxTotalResponseBytes(7_000);
            var failure = assertThrows(RemoteApiResourceSource.RemoteReadException.class, source::readWorkflows);

            assertTrue(failure.getMessage().contains(RemoteApiResourceSource.MAX_TOTAL_RESPONSE_BYTES_PROPERTY), failure.getMessage());
        }

        @Test
        @DisplayName("sources sharing one budget (a batch preview) stop together: each alone fits, the batch does not")
        void sharedBudgetBoundsTheBatch() {
            bodyByPath.put("/agentstore/agents/" + AGENT_ID, workflowRefs(1));
            bodyByPath.put("/workflowstore/workflows/" + WORKFLOW_ID, llmSteps(LLM_ID, 1));
            bodyByPath.put("/llmstore/llms/" + LLM_ID, "{\"tasks\":[],\"description\":\"" + "x".repeat(3_000) + "\"}");
            var probe = new RemoteApiResourceSource.ResponseBudget(Long.MAX_VALUE);
            source().sharing(probe).readWorkflows();
            long oneSource = probe.bytesRead();
            var budget = new RemoteApiResourceSource.ResponseBudget(oneSource + oneSource / 2);

            source().sharing(budget).readWorkflows();
            var failure = assertThrows(RemoteApiResourceSource.RemoteReadException.class, () -> source().sharing(budget).readWorkflows());

            assertTrue(failure.getMessage().contains(RemoteApiResourceSource.MAX_TOTAL_RESPONSE_BYTES_PROPERTY), failure.getMessage());
            assertTrue(budget.exhausted(), "the batch stops previewing further mappings");
        }

        @Test
        @DisplayName("error bodies count against the total response budget too: a source failing every reference still runs out")
        void errorBodiesCountAgainstTheBudget() {
            int distinct = 50;
            bodyByPath.put("/agentstore/agents/" + AGENT_ID, workflowRefs(1));
            bodyByPath.put("/workflowstore/workflows/" + WORKFLOW_ID, IntStream.range(0, distinct)
                    .mapToObj(i -> "{\"type\":\"eddi://ai.labs.llm\",\"config\":{\"uri\":\"eddi://ai.labs.llm/llmstore/llms/"
                            + String.format("%024x", i) + "?version=1\"}}")
                    .collect(Collectors.joining(",", "{\"workflowSteps\":[", "]}")));
            // Every LLM read fails with a large error page; a failed extension is
            // skipped, so only the budget can stop the sync reading on.
            bodyByPath.put("/llmstore/llms/", "x".repeat(1_000));
            statusByPath.put("/llmstore/llms/", 500);

            var source = source().withMaxTotalResponseBytes(10_000);
            var failure = assertThrows(RemoteApiResourceSource.RemoteReadException.class, source::readWorkflows);

            assertTrue(failure.getMessage().contains(RemoteApiResourceSource.MAX_TOTAL_RESPONSE_BYTES_PROPERTY), failure.getMessage());
            int sent = requestsByPath.values().stream().mapToInt(Integer::intValue).sum();
            assertTrue(sent < distinct, "the sync stopped reading at the budget, after " + sent + " requests");
        }
    }

    @Test
    @DisplayName("the byte count of a body is its UTF-8 encoded length")
    void utf8LengthMatchesTheEncoding() {
        for (String text : List.of("", "plain ascii", "é and ü", "€ sign", "emoji 😀 pair", "x".repeat(1_000) + "€")) {
            assertEquals(text.getBytes(StandardCharsets.UTF_8).length, RemoteApiResourceSource.utf8Length(text), text);
        }
        assertEquals(0, RemoteApiResourceSource.utf8Length(null));
        assertEquals(3, RemoteApiResourceSource.utf8Length(String.valueOf((char) 0xD800)), "a lone surrogate is counted at its upper bound");
    }

    @Test
    @DisplayName("the executor repoints a copy of a shared source config, never the config itself")
    void executorCopyIsIndependent() throws Exception {
        WorkflowConfiguration shared = jsonSerialization.deserialize(llmSteps(LLM_ID, 1), WorkflowConfiguration.class);
        WorkflowConfiguration copy = WorkflowOnTarget.copyOf(shared);

        WorkflowExtensions.scan(copy).getFirst().repointTo(URI.create("eddi://ai.labs.llm/llmstore/llms/" + MISSING_ID + "?version=9"));

        assertTrue(jsonSerialization.serialize(shared).contains(LLM_ID), "the shared config is untouched");
        assertTrue(jsonSerialization.serialize(copy).contains(MISSING_ID));
    }

    @Nested
    @DisplayName("ZIP archive")
    class Zip {

        private Path root;

        @BeforeEach
        void setUp() throws Exception {
            root = Files.createTempDirectory("eddi-zip-repeat");
        }

        @AfterEach
        void tearDown() throws Exception {
            // ZipResourceSource.close() removes the tree itself; this is for a failure.
            if (!Files.exists(root)) {
                return;
            }
            try (Stream<Path> paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }

        @Test
        @DisplayName("a workflow named at every position is parsed once; an extension every step names is read into one string")
        void repeatedReferencesShareOneCopy() throws Exception {
            Files.writeString(root.resolve(AGENT_ID + ".agent.json"), workflowRefs(4), StandardCharsets.UTF_8);
            Path versionDir = Files.createDirectories(root.resolve(WORKFLOW_ID).resolve("1"));
            Files.writeString(versionDir.resolve(WORKFLOW_ID + ".workflow.json"), llmSteps(LLM_ID, 3), StandardCharsets.UTF_8);
            Files.writeString(versionDir.resolve(LLM_ID + ".langchain.json"), "{\"tasks\":[]}", StandardCharsets.UTF_8);

            try (var source = new ZipResourceSource(root, jsonSerialization)) {
                List<WorkflowSourceData> workflows = source.readWorkflows();

                assertEquals(4, workflows.size());
                for (int i = 0; i < workflows.size(); i++) {
                    assertEquals(i, workflows.get(i).positionIndex());
                    assertSame(workflows.getFirst().config(), workflows.get(i).config());
                }
                var extensions = List.copyOf(workflows.getFirst().extensions().values());
                assertEquals(3, extensions.size(), "each step keeps its own entry");
                assertSame(extensions.get(0).contentJson(), extensions.get(1).contentJson(), "one string for one file");
                assertSame(extensions.get(0).contentJson(), extensions.get(2).contentJson());
            }
        }
    }
}
