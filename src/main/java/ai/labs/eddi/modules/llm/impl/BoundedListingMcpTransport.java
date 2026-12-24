/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import dev.langchain4j.mcp.client.McpCallContext;
import dev.langchain4j.mcp.client.transport.McpOperationHandler;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.protocol.McpClientMessage;
import dev.langchain4j.mcp.protocol.McpClientMethod;
import dev.langchain4j.mcp.protocol.McpClientParams;
import dev.langchain4j.mcp.protocol.McpClientRequest;
import dev.langchain4j.mcp.protocol.McpInitializeRequest;
import dev.langchain4j.mcp.protocol.McpListPromptsParams;
import dev.langchain4j.mcp.protocol.McpListResourceTemplatesParams;
import dev.langchain4j.mcp.protocol.McpListResourcesParams;
import dev.langchain4j.mcp.protocol.McpListToolsParams;

import java.io.IOException;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Bounds the paginated {@code tools/list}, {@code resources/list},
 * {@code resources/templates/list} and {@code prompts/list} listings an MCP
 * server can make the client walk.
 * <p>
 * langchain4j's {@code DefaultMcpClient} pages through a listing with {@code do
 * { addAll(page.items()); cursor = page.nextCursor(); } while (cursor != null)}
 * and only a per-request timeout. Each page is capped in bytes by
 * {@code BoundedJdkHttpClient}, the number of pages is not: a server that
 * answers every page with a fresh cursor held the discovering thread forever
 * and grew the list until the heap was gone, before any governance could look
 * at it. This wrapper sits between the client and the real transport and fails
 * the next request once a listing passes {@link Limits#maxPages() a page
 * count}, {@link Limits#maxItems() an item count} or {@link Limits#deadline() a
 * wall-clock deadline}. A failed request ends the client's loop with an
 * exception, and {@code onExceeded} lets the owner drop the client.
 * <p>
 * A listing is tracked per calling thread and per list method. The client
 * issues every page of one listing from the thread that asked for it (the
 * transport is called synchronously from {@code fetchPaginatedList}), so two
 * conversations listing the same cached client at once do not count each
 * other's pages. A request without a cursor starts a new listing.
 * <p>
 * Everything that is not a list request goes straight to the delegate, and so
 * do the transport's default methods, which an unwrapped default would
 * otherwise swallow.
 */
final class BoundedListingMcpTransport implements McpTransport {

    /**
     * The three bounds of one listing.
     *
     * @param maxPages
     *            most pages one listing may request, the first page included
     * @param maxItems
     *            most entries one listing may return across its pages
     * @param deadline
     *            longest one listing may take from its first page
     */
    record Limits(int maxPages, int maxItems, Duration deadline) {
    }

    /**
     * Thrown (as the cause of a failed request) when a listing passes a bound. Its
     * message names the bound, never anything the server sent.
     */
    static final class ListingLimitExceededException extends RuntimeException {
        ListingLimitExceededException(String message) {
            super(message);
        }
    }

    private static final JsonFactory JSON = new JsonFactory();

    private final McpTransport delegate;
    private final Limits limits;
    private final Runnable onExceeded;
    private final LongSupplier nanoClock;
    private final DeadlineScheduler deadlineScheduler;
    private final ThreadLocal<Map<McpClientMethod, Listing>> listings = ThreadLocal.withInitial(() -> new EnumMap<>(McpClientMethod.class));

    BoundedListingMcpTransport(McpTransport delegate, Limits limits, Runnable onExceeded) {
        this(delegate, limits, onExceeded, System::nanoTime);
    }

    BoundedListingMcpTransport(McpTransport delegate, Limits limits, Runnable onExceeded, LongSupplier nanoClock) {
        this(delegate, limits, onExceeded, nanoClock, BoundedListingMcpTransport::scheduleDeadline);
    }

    /**
     * One daemon timer thread for every transport's deadlines. A cancelled task is
     * removed from its queue at once, so a page that completed early does not keep
     * its response reachable until the deadline would have passed.
     */
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlineTimer();

    private static ScheduledThreadPoolExecutor deadlineTimer() {
        var timer = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "mcp-listing-deadline");
            thread.setDaemon(true);
            return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    /**
     * The default {@link DeadlineScheduler}: the timer only hands the task on, so a
     * slow eviction never holds up the other deadlines.
     */
    private static Runnable scheduleDeadline(long nanos, Runnable task) {
        ScheduledFuture<?> scheduled = DEADLINES.schedule(() -> ForkJoinPool.commonPool().execute(task), nanos, TimeUnit.NANOSECONDS);
        return () -> scheduled.cancel(false);
    }

    BoundedListingMcpTransport(McpTransport delegate, Limits limits, Runnable onExceeded, LongSupplier nanoClock,
            DeadlineScheduler deadlineScheduler) {
        this.delegate = delegate;
        this.limits = limits;
        this.onExceeded = onExceeded != null ? onExceeded : () -> {
        };
        this.nanoClock = nanoClock;
        this.deadlineScheduler = deadlineScheduler;
    }

    /**
     * Runs a task once {@code nanos} have passed, and returns what cancels it. A
     * seam, so a test can fire the deadline itself.
     */
    @FunctionalInterface
    interface DeadlineScheduler {
        Runnable schedule(long nanos, Runnable task);
    }

    /** The wrapped transport (tests). */
    McpTransport delegate() {
        return delegate;
    }

    /** One listing in progress on one thread. */
    private static final class Listing {
        private final long startedNanos;
        private int pages = 1;
        private final AtomicInteger items = new AtomicInteger();

        private Listing(long startedNanos) {
            this.startedNanos = startedNanos;
        }
    }

    @Override
    public CompletableFuture<String> sendRequest(McpCallContext context) {
        McpClientMessage message = context != null ? context.message() : null;
        return guarded(message, () -> delegate.sendRequest(context));
    }

    @Override
    public CompletableFuture<String> sendRequest(McpClientMessage message) {
        return guarded(message, () -> delegate.sendRequest(message));
    }

    private interface Send {
        CompletableFuture<String> send();
    }

    private CompletableFuture<String> guarded(McpClientMessage message, Send send) {
        String itemsField = message != null ? itemsField(message.method) : null;
        if (itemsField == null || !(message instanceof McpClientRequest request)) {
            return send.send();
        }
        McpClientMethod method = message.method;
        Map<McpClientMethod, Listing> perThread = listings.get();
        long now = nanoClock.getAsLong();
        Listing listing = perThread.get(method);
        if (cursorOf(request.getParams()) == null || listing == null) {
            listing = new Listing(now);
            perThread.put(method, listing);
        } else {
            listing.pages++;
            String breach = null;
            if (listing.pages > limits.maxPages()) {
                breach = "more than " + limits.maxPages() + " pages";
            } else if (Duration.ofNanos(now - listing.startedNanos).compareTo(limits.deadline()) >= 0) {
                // Reached counts as passed: a request starting exactly at the deadline has no
                // time left, and would otherwise run with no limit at all.
                breach = "longer than " + limits.deadline().toMillis() + " ms";
            }
            if (breach != null) {
                perThread.remove(method);
                return CompletableFuture.failedFuture(exceeded(method, breach));
            }
        }
        Listing current = listing;
        CompletableFuture<String> source = send.send();
        CompletableFuture<String> mapped = source.thenApply(response -> {
            int total = current.items.addAndGet(countItems(response, itemsField));
            if (total > limits.maxItems()) {
                throw exceeded(method, "more than " + limits.maxItems() + " entries");
            }
            return response;
        });
        // The client cancels what it is handed when a request times out; a dependent
        // stage does not pass that on, so the transport's own future (and its open
        // response subscription) is cancelled here.
        mapped.whenComplete((response, failure) -> {
            if (mapped.isCancelled()) {
                source.cancel(true);
            }
        });
        // The deadline covers every page while it is pending, the first included: a
        // server that answers one page slowly must not hold the listing past it just
        // because no next request comes to be checked. What is left of the deadline
        // fails the page, drops the client and cancels the transport's request.
        long remainingNanos = limits.deadline().toNanos() - (now - current.startedNanos);
        // remainingNanos is positive here: a continuation at or past the deadline was
        // refused above, and a first page starts with the whole of it. The owner is
        // told
        // only when the timeout wins — a page that completed first evicts nothing.
        Runnable cancelDeadline = deadlineScheduler.schedule(Math.max(remainingNanos, 1L), () -> {
            if (mapped.completeExceptionally(limitException(method, "longer than " + limits.deadline().toMillis() + " ms"))) {
                notifyExceeded();
                source.cancel(true);
            }
        });
        // A page that completes first releases its timer: the task holds both futures,
        // and with them the raw response, until it runs or is cancelled.
        if (cancelDeadline != null) {
            mapped.whenComplete((response, failure) -> cancelDeadline.run());
        }
        return mapped;
    }

    private ListingLimitExceededException exceeded(McpClientMethod method, String breach) {
        notifyExceeded();
        return limitException(method, breach);
    }

    private void notifyExceeded() {
        try {
            onExceeded.run();
        } catch (RuntimeException ignored) {
            // dropping the client is best effort; the request fails regardless
        }
    }

    private static ListingLimitExceededException limitException(McpClientMethod method, String breach) {
        return new ListingLimitExceededException("MCP " + methodName(method) + " stopped: the server's listing ran " + breach
                + " (eddi.mcp.list.max-pages / max-items / deadline-ms)");
    }

    private static String methodName(McpClientMethod method) {
        return switch (method) {
            case TOOLS_LIST -> "tools/list";
            case RESOURCES_LIST -> "resources/list";
            case RESOURCES_TEMPLATES_LIST -> "resources/templates/list";
            case PROMPTS_LIST -> "prompts/list";
            default -> method.name();
        };
    }

    /**
     * The result field holding a list method's entries, or null for any other
     * method.
     */
    static String itemsField(McpClientMethod method) {
        if (method == null) {
            return null;
        }
        return switch (method) {
            case TOOLS_LIST -> "tools";
            case RESOURCES_LIST -> "resources";
            case RESOURCES_TEMPLATES_LIST -> "resourceTemplates";
            case PROMPTS_LIST -> "prompts";
            default -> null;
        };
    }

    private static String cursorOf(McpClientParams params) {
        if (params instanceof McpListToolsParams p) {
            return p.getCursor();
        }
        if (params instanceof McpListResourcesParams p) {
            return p.getCursor();
        }
        if (params instanceof McpListResourceTemplatesParams p) {
            return p.getCursor();
        }
        if (params instanceof McpListPromptsParams p) {
            return p.getCursor();
        }
        return null;
    }

    /**
     * Number of entries a list response carries under {@code <field>}, counted with
     * a streaming parser so the page is not materialised a second time.
     * <p>
     * Every array of that name counts — in {@code result} (what the client reads)
     * and at top level — and the largest wins: a server cannot put an empty decoy
     * array first, or repeat the key, to pass a full one under the bound. A
     * response that breaks off mid-way keeps what was counted before the break.
     */
    static int countItems(String json, String field) {
        if (json == null || json.isEmpty()) {
            return 0;
        }
        int[] largest = {0};
        try (JsonParser parser = JSON.createParser(json)) {
            if (parser.nextToken() == JsonToken.START_OBJECT) {
                scan(parser, field, true, largest);
            }
        } catch (IOException | RuntimeException e) {
            // unreadable from here on; the client rejects it on its own
        }
        return largest[0];
    }

    private static void scan(JsonParser parser, String field, boolean topLevel, int[] largest) throws IOException {
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            String name = parser.currentName();
            JsonToken value = parser.nextToken();
            if (field.equals(name) && value == JsonToken.START_ARRAY) {
                int count = 0;
                for (JsonToken token = parser.nextToken(); token != null && token != JsonToken.END_ARRAY; token = parser.nextToken()) {
                    largest[0] = Math.max(largest[0], ++count);
                    parser.skipChildren();
                }
            } else if (topLevel && "result".equals(name) && value == JsonToken.START_OBJECT) {
                scan(parser, field, false, largest);
            } else {
                parser.skipChildren();
            }
        }
    }

    // ---- everything else is the delegate's ----

    @Override
    public void start(McpOperationHandler messageHandler) {
        delegate.start(messageHandler);
    }

    @Override
    public CompletableFuture<String> sendInitializeRequest(McpInitializeRequest request) {
        return delegate.sendInitializeRequest(request);
    }

    @Override
    public void sendMessage(McpCallContext context) {
        delegate.sendMessage(context);
    }

    @Override
    public void sendMessage(McpClientMessage message) {
        delegate.sendMessage(message);
    }

    @Override
    public void checkHealth() {
        delegate.checkHealth();
    }

    @Override
    public void stop() {
        delegate.stop();
    }

    /**
     * Deliberately does not register the action. {@code DefaultMcpClient} hands in
     * "wait, then reconnect", and a reconnect that fails triggers it again: since
     * langchain4j 1.25.0 every cached client of a server that went down would
     * reconnect every five seconds, with a warning each time, until the cache drops
     * it. Nothing is lost: every request is an HTTP exchange of its own, and the
     * transport starts a new session when a request finds the old one gone.
     */
    @Override
    public void onFailure(Runnable actionOnFailure) {
        // see above
    }

    @Override
    public void setModernProtocol(boolean modernProtocol) {
        delegate.setModernProtocol(modernProtocol);
    }

    @Override
    public void setProtocolVersion(String protocolVersion) {
        delegate.setProtocolVersion(protocolVersion);
    }

    @Override
    public boolean requiresCancellationNotification() {
        return delegate.requiresCancellationNotification();
    }

    @Override
    public void close() throws IOException {
        delegate.close();
    }
}
