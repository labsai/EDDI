/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import dev.langchain4j.mcp.client.McpCallContext;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.protocol.McpCallToolRequest;
import dev.langchain4j.mcp.protocol.McpClientMessage;
import dev.langchain4j.mcp.protocol.McpClientMethod;
import dev.langchain4j.mcp.protocol.McpListResourcesRequest;
import dev.langchain4j.mcp.protocol.McpListToolsRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The page, item and deadline bounds on paginated MCP listings — the guard
 * against a server that answers every {@code tools/list} page with a fresh
 * cursor.
 */
@DisplayName("BoundedListingMcpTransport — paginated listings are bounded")
class BoundedListingMcpTransportTest {

    private static final BoundedListingMcpTransport.Limits LIMITS = new BoundedListingMcpTransport.Limits(3, 10, Duration.ofSeconds(30));

    private static String page(int tools, String cursor) {
        var sb = new StringBuilder("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":[");
        for (int i = 0; i < tools; i++) {
            sb.append(i > 0 ? "," : "").append("{\"name\":\"t").append(i).append("\",\"inputSchema\":{\"type\":\"object\"}}");
        }
        sb.append("]");
        if (cursor != null) {
            sb.append(",\"nextCursor\":\"").append(cursor).append('"');
        }
        return sb.append("}}").toString();
    }

    private static McpCallContext list(String cursor) {
        return new McpCallContext(null, new McpListToolsRequest(1L, cursor));
    }

    private static McpTransport answering(String response, AtomicInteger sent) {
        McpTransport delegate = mock(McpTransport.class);
        when(delegate.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> {
            sent.incrementAndGet();
            return CompletableFuture.completedFuture(response);
        });
        return delegate;
    }

    @Test
    @Timeout(10)
    @DisplayName("an endless cursor chain is refused at the page bound, unsent, and the owner is told")
    void endlessCursorStopsAtPageBound() {
        var sent = new AtomicInteger();
        var exceeded = new AtomicInteger();
        var transport = new BoundedListingMcpTransport(answering(page(1, "again"), sent), LIMITS, exceeded::incrementAndGet);

        // The client's loop: first page without a cursor, every later one with the
        // cursor the server handed back.
        transport.sendRequest(list(null)).join();
        transport.sendRequest(list("again")).join();
        transport.sendRequest(list("again")).join();
        CompletableFuture<String> fourth = transport.sendRequest(list("again"));

        var failure = assertThrows(ExecutionException.class, () -> fourth.get(5, TimeUnit.SECONDS));
        assertInstanceOf(BoundedListingMcpTransport.ListingLimitExceededException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("more than 3 pages"), failure.getCause().getMessage());
        assertEquals(3, sent.get(), "the page past the bound must never be sent");
        assertEquals(1, exceeded.get());
    }

    @Test
    @DisplayName("a request without a cursor starts a new listing, so a finite listing per turn is never refused")
    void cursorlessRequestResetsTheCount() {
        var sent = new AtomicInteger();
        var transport = new BoundedListingMcpTransport(answering(page(1, null), sent), LIMITS, null);

        for (int turn = 0; turn < 5; turn++) {
            transport.sendRequest(list(null)).join();
            transport.sendRequest(list("next")).join();
        }
        assertEquals(10, sent.get());
    }

    @Test
    @DisplayName("entries past the item bound fail the listing even on its first page")
    void itemBound() {
        var exceeded = new AtomicInteger();
        var transport = new BoundedListingMcpTransport(answering(page(11, null), new AtomicInteger()), LIMITS, exceeded::incrementAndGet);

        var failure = assertThrows(ExecutionException.class, () -> transport.sendRequest(list(null)).get());
        assertInstanceOf(BoundedListingMcpTransport.ListingLimitExceededException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("more than 10 entries"));
        assertEquals(1, exceeded.get());
    }

    @Test
    @DisplayName("items are counted across pages")
    void itemsAccumulateAcrossPages() {
        var transport = new BoundedListingMcpTransport(answering(page(4, "more"), new AtomicInteger()),
                new BoundedListingMcpTransport.Limits(100, 10, Duration.ofSeconds(30)), null);

        transport.sendRequest(list(null)).join();
        transport.sendRequest(list("more")).join();
        assertThrows(ExecutionException.class, () -> transport.sendRequest(list("more")).get(), "12 entries > 10");
    }

    @Test
    @DisplayName("a listing that outlives the deadline is refused at its next page")
    void deadline() {
        var clock = new AtomicLong();
        var transport = new BoundedListingMcpTransport(answering(page(1, "slow"), new AtomicInteger()),
                new BoundedListingMcpTransport.Limits(100, 1000, Duration.ofSeconds(30)), null, clock::get);

        transport.sendRequest(list(null)).join();
        clock.addAndGet(Duration.ofSeconds(31).toNanos());

        var failure = assertThrows(ExecutionException.class, () -> transport.sendRequest(list("slow")).get());
        assertTrue(failure.getCause().getMessage().contains("longer than 30000 ms"));
    }

    @Test
    @DisplayName("listings of different methods are counted separately")
    void perMethod() {
        var sent = new AtomicInteger();
        var transport = new BoundedListingMcpTransport(answering("{\"result\":{\"resources\":[]}}", sent), LIMITS, null);

        transport.sendRequest(list(null)).join();
        transport.sendRequest(new McpCallContext(null, new McpListResourcesRequest(2L, null))).join();
        transport.sendRequest(list("a")).join();
        transport.sendRequest(list("b")).join();
        assertEquals(4, sent.get());
    }

    @Test
    @DisplayName("a tool call passes straight through, whatever it returns")
    void nonListPassesThrough() {
        var sent = new AtomicInteger();
        McpTransport delegate = answering(page(50, "x"), sent);
        var transport = new BoundedListingMcpTransport(delegate, LIMITS, null);
        McpClientMessage call = new McpCallToolRequest(5L, "search", Map.of());

        assertEquals(page(50, "x"), transport.sendRequest(new McpCallContext(null, call)).join());
        assertEquals(1, sent.get());
    }

    @Test
    @DisplayName("the transport's default methods reach the delegate instead of being swallowed")
    void defaultMethodsDelegate() throws Exception {
        McpTransport delegate = mock(McpTransport.class);
        when(delegate.requiresCancellationNotification()).thenReturn(true);
        var transport = new BoundedListingMcpTransport(delegate, LIMITS, null);

        transport.setModernProtocol(true);
        transport.setProtocolVersion("2025-06-18");
        transport.checkHealth();
        transport.stop();
        transport.close();

        verify(delegate).setModernProtocol(true);
        verify(delegate).setProtocolVersion("2025-06-18");
        verify(delegate).checkHealth();
        verify(delegate).stop();
        verify(delegate).close();
        assertTrue(transport.requiresCancellationNotification());
        assertSame(delegate, transport.delegate());
    }

    @Test
    @DisplayName("an empty top-level decoy array does not hide a full result.<field> from the item bound")
    void decoyArrayDoesNotBypassTheItemBound() {
        String decoy = page(11, null).replace("{\"jsonrpc\"", "{\"tools\":[],\"jsonrpc\"");
        assertEquals(11, BoundedListingMcpTransport.countItems(decoy, "tools"));
        assertEquals(3, BoundedListingMcpTransport.countItems("{\"result\":{\"tools\":[],\"tools\":[1,2,3]}}", "tools"),
                "a repeated key counts its largest");

        var transport = new BoundedListingMcpTransport(answering(decoy, new AtomicInteger()), LIMITS, null);
        assertThrows(ExecutionException.class, () -> transport.sendRequest(list(null)).get(5, TimeUnit.SECONDS));
    }

    @Test
    @Timeout(10)
    @DisplayName("the deadline also covers a pending page, the first one included: it fails, the owner is told, the request is cancelled")
    void deadlineCoversAPendingFirstPage() throws InterruptedException {
        CompletableFuture<String> pending = new CompletableFuture<>();
        McpTransport delegate = mock(McpTransport.class);
        when(delegate.sendRequest(any(McpCallContext.class))).thenReturn(pending);
        var exceeded = new AtomicInteger();
        var transport = new BoundedListingMcpTransport(delegate, new BoundedListingMcpTransport.Limits(100, 1000, Duration.ofMillis(200)),
                exceeded::incrementAndGet);

        var failure = assertThrows(ExecutionException.class, () -> transport.sendRequest(list(null)).get(5, TimeUnit.SECONDS));

        assertInstanceOf(BoundedListingMcpTransport.ListingLimitExceededException.class, failure.getCause());
        // The cancel follows the failure on the timer thread; give it a moment.
        for (int i = 0; i < 100 && !pending.isCancelled(); i++) {
            Thread.sleep(20);
        }
        assertTrue(pending.isCancelled(), "the transport's request is cancelled");
        assertEquals(1, exceeded.get());
    }

    @Test
    @DisplayName("a continuation arriving exactly at the deadline is refused, unsent — reached counts as passed")
    void continuationExactlyAtTheDeadlineIsRefused() {
        var clock = new AtomicLong();
        var sent = new AtomicInteger();
        var transport = new BoundedListingMcpTransport(answering(page(1, "next"), sent),
                new BoundedListingMcpTransport.Limits(100, 1000, Duration.ofSeconds(30)), null, clock::get, (nanos, task) -> () -> {
                });

        transport.sendRequest(list(null)).join();
        clock.addAndGet(Duration.ofSeconds(30).toNanos());

        var failure = assertThrows(ExecutionException.class, () -> transport.sendRequest(list("next")).get(5, TimeUnit.SECONDS));
        assertInstanceOf(BoundedListingMcpTransport.ListingLimitExceededException.class, failure.getCause());
        assertEquals(1, sent.get(), "no time was left, so nothing is sent");
    }

    @Test
    @DisplayName("a page that completes before its deadline fires does not tell the owner: the client is not evicted after a success")
    void deadlineFiringAfterCompletionDoesNotNotify() throws Exception {
        CompletableFuture<String> pending = new CompletableFuture<>();
        McpTransport delegate = mock(McpTransport.class);
        when(delegate.sendRequest(any(McpCallContext.class))).thenReturn(pending);
        var exceeded = new AtomicInteger();
        var timers = new ArrayList<Runnable>();
        var cancelled = new AtomicInteger();
        var transport = new BoundedListingMcpTransport(delegate, LIMITS, exceeded::incrementAndGet, System::nanoTime, (nanos, task) -> {
            timers.add(task);
            return cancelled::incrementAndGet;
        });

        CompletableFuture<String> result = transport.sendRequest(list(null));
        assertEquals(0, cancelled.get(), "pending: the deadline stays armed");
        pending.complete(page(1, null));
        assertEquals(1, cancelled.get(), "completed: its timer is released, and with it the response it holds");
        timers.forEach(Runnable::run);

        assertEquals(page(1, null), result.get(5, TimeUnit.SECONDS));
        assertEquals(0, exceeded.get(), "the timeout lost, so it must not drop the client");
        assertFalse(pending.isCancelled());
    }

    @Test
    @DisplayName("cancelling the listing future cancels the transport's own future")
    void cancellationReachesTheDelegate() {
        CompletableFuture<String> pending = new CompletableFuture<>();
        McpTransport delegate = mock(McpTransport.class);
        when(delegate.sendRequest(any(McpCallContext.class))).thenReturn(pending);
        var transport = new BoundedListingMcpTransport(delegate, LIMITS, null);

        transport.sendRequest(list(null)).cancel(true);

        assertTrue(pending.isCancelled(), "the delegate's response subscription must not stay open");
    }

    @Test
    @DisplayName("items are counted in result.<field> and at top level; anything else counts zero")
    void countItems() {
        assertEquals(2, BoundedListingMcpTransport.countItems(page(2, "c"), "tools"));
        assertEquals(3, BoundedListingMcpTransport.countItems("{\"tools\":[1,2,{\"a\":[1]}]}", "tools"));
        assertEquals(0, BoundedListingMcpTransport.countItems("{\"result\":{\"other\":[1,2]}}", "tools"));
        assertEquals(0, BoundedListingMcpTransport.countItems("not json", "tools"));
        assertEquals(0, BoundedListingMcpTransport.countItems(null, "tools"));
        assertEquals("resourceTemplates", BoundedListingMcpTransport.itemsField(McpClientMethod.RESOURCES_TEMPLATES_LIST));
        assertNull(BoundedListingMcpTransport.itemsField(McpClientMethod.TOOLS_CALL));
        assertFalse(BoundedListingMcpTransport.itemsField(McpClientMethod.PROMPTS_LIST).isEmpty());
    }

    @Test
    @DisplayName("the client's reconnect loop is never armed: a failure action does not reach the delegate")
    void failureActionIsNotRegistered() {
        McpTransport delegate = mock(McpTransport.class);

        new BoundedListingMcpTransport(delegate, LIMITS, null).onFailure(() -> {
        });

        verify(delegate, never()).onFailure(any());
    }
}
