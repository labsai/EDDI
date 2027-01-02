/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Build guard (plan §6.3, §14.2): work handed to another thread does not carry
 * the org binding unless it is wrapped with {@link OrgPropagation}.
 * <p>
 * Two chokepoints carry it for most work:
 * <ul>
 * <li>{@code BaseRuntime.submitCallable}, which captures at submission;</li>
 * <li>the conversation coordinators, which capture at enqueue.</li>
 * </ul>
 * Every other raw async call is a hand-off the binding does not survive.
 * <p>
 * This guard is a ratchet. The {@link #NOT_YET_PROPAGATING} classes used raw
 * async APIs before org propagation existed. The later packages work through
 * them, and the guard enforces three rules:
 * <ul>
 * <li>a new class that uses one must propagate;</li>
 * <li>a class that starts propagating must leave the list;</li>
 * <li>a class that stops using raw async APIs must leave the list.</li>
 * </ul>
 * It sees only that a class mentions {@code OrgPropagation}, not that every
 * hand-off in it is wrapped; review covers that. It also does not see a
 * non-async continuation ({@code whenComplete}, {@code thenApply}) on a future
 * that another thread completes: the {@code orTimeout} and
 * {@code completeOnTimeout} that arm such a future are what it matches.
 * <p>
 * Open, and invisible to the class-level check because the class mentions
 * {@code OrgCapturedTask}: {@code ClusterConversationCoordinator}'s dead-letter
 * forwarder (the periodic pass, the reconnect callback and the retry scheduler)
 * runs {@code forwardLocalDeadLetters()} on the NATS scheduler with no binding,
 * and reads per-conversation erasure and existence state. It belongs to package
 * 5b: platform scope for the job plus a per-entry org bind, once dead letters
 * carry their org.
 */
class OrgHandOffGuardTest {

    private static final Path MAIN = Path.of("src", "main", "java");

    /**
     * Thread hand-offs: executors, async futures, Mutiny threading, raw threads and
     * the pools made with {@code PoolThreads}, and the work that runs after a
     * resource method returned ({@code StreamingOutput} bodies,
     * {@code SseEventSink} writes; plan §6.2).
     */
    private static final Pattern RAW_ASYNC = Pattern.compile("Executors\\.new|newVirtualThread|ManagedExecutor|supplyAsync\\(|runAsync\\("
            + "|then(Apply|Accept|Compose|Run|Combine)Async|(whenComplete|handle|exceptionally)Async|emitOn\\(|runSubscriptionOn\\("
            + "|PoolThreads\\.(named|numbered|virtual)\\("
            + "|Thread\\.ofVirtual|Thread\\.ofPlatform|Thread\\.startVirtualThread|new Thread\\(|ForkJoinPool|parallelStream\\(|executeBlocking\\("
            + "|\\.orTimeout\\(|completeOnTimeout\\(|delayedExecutor\\("
            + "|(?i:executor|scheduler|pool)\\w*(\\(\\))?\\.(execute|submit|schedule|scheduleAtFixedRate|scheduleWithFixedDelay)\\("
            + "|\\.schedule(AtFixedRate|WithFixedDelay)\\(|\\.execute\\(\\(\\) ->|\\.submit\\(\\(\\) ->|\\bStreamingOutput\\b|\\bSseEventSink\\b");
    /**
     * A variable, field or parameter typed as an executor, whatever it is called.
     */
    private static final Pattern EXECUTOR_DECLARATION = Pattern
            .compile("\\b(?:Scheduled)?(?:ExecutorService|Executor|ManagedExecutor)\\s+(\\w+)\\s*[;=,)]");
    /**
     * An interface only declares a hand-off's signature; its implementation does
     * it.
     */
    private static final Pattern INTERFACE = Pattern.compile("(?m)^public interface ");
    /**
     * A {@code default} or {@code static} interface method with a body: it
     * executes, so a hand-off in it counts like one in a class.
     */
    private static final Pattern INTERFACE_BODY = Pattern
            .compile("(?m)^\\s+(?:public\\s+)?(?:default|static)\\s[^;{]*\\)\\s*(?:throws[^{;]*)?\\{");
    /**
     * {@code OrgPropagation} itself, the coordinators' capture, or the caller
     * identity wrappers, which carry the org binding with the identity (package 6).
     */
    private static final Pattern PROPAGATES = Pattern
            .compile("\\bOrgPropagation\\b|\\bOrgCapturedTask\\b|callerIdentityContext\\.(withIdentity|withIdentitySupplying|propagate)\\(");

    /**
     * Raw async users that do not propagate yet. Shrink it; never grow it without
     * deciding the hand-off needs no org (and then say so in the class instead).
     */
    private static final Set<String> NOT_YET_PROPAGATING = Set.of(
            "A2AInFlightLimiter", "AlertDeliveryStage", "AlertDispatcher", "AlertEngine", "ApiCallsTask",
            "AttachmentGrantBackfill", "AuditKeyring", "AuditLedgerService", "BoundedBodyReader", "BoundedFanOut",
            "BoundedHostResolver", "BoundedListingMcpTransport", "BoundedLogStore", "ClusterActivityLog", "ClusterHitlRecovery",
            "ClusterPresence", "ClusterWatcher", "ConversationMemoryStore", "DeploymentListener", "DrainBarrier",
            "EmailReplyComposer", "EmailReplySender", "GroupApprovedResultActions", "HealthOutcomeEvaluator",
            "HealthRollupService", "HealthTurnRecorder", "HitlCrashRecoveryObserver", "HttpCallToolsProvider", "HttpClientModule",
            "JetStreamEventBus", "KnowledgeBaseReembedService", "KvLeaseManager", "LlmConfiguration", "LlmTask",
            "McpToolProviderManager", "MetricsScrapeRoute", "MongoEmailMessageLedger", "NatsClusterRpc", "NatsConnectionManager",
            "NatsLeaseManager", "OAuthTokenService", "ObservableChatModel", "OffloadingScheduler", "OpenAiConversationBridge",
            "OutboundHttp", "OutputMatchHook", "PostgresAuditStore", "PostgresConversationMemoryStore",
            "PostgresEmailMessageLedger", "PostgresFieldIndexSwaps", "PostgresSubstringSearchIndexes", "ProgressLogger",
            "RestA2AEndpoint", "RestAgentEngineStreaming", "RestAgentHealth", "RestAlertEvents", "RestApprovalAnalytics",
            "RestAttachmentUpload", "RestClusterAdmin", "RestConversationRatingAdmin", "RestCoordinatorAdmin",
            "RestDocumentLibrary", "RestLogAdmin", "RestRagIngestion", "RestTeamsWebhook", "RestUserEvents", "RetryConfiguration",
            "SampledAuditRecorder", "ServiceConvergenceJudge", "SseChannel", "SseResponseHead", "SseStreams", "SseUserEventSink",
            "StreamingLegacyChatExecutor", "TeamsActivityHandler", "TeamsSigningKeys",
            "ToolLoopRunner", "TurnIdempotencyService",
            "UnrestrictedSecretsCheck", "UserEventHub", "WebScraperTool", "WorkspaceNotifications");

    /**
     * True when the text hands work to another thread: a raw async API, or a call
     * on a variable declared as an executor, under any name and with any argument
     * (a method reference or a variable, not only an inline lambda).
     */
    static boolean handsOffWork(String text) {
        if (RAW_ASYNC.matcher(text).find()) {
            return true;
        }
        Matcher declaration = EXECUTOR_DECLARATION.matcher(text);
        while (declaration.find()) {
            Pattern call = Pattern.compile("\\b" + Pattern.quote(declaration.group(1))
                    + "(?:\\(\\))?\\s*\\.\\s*(?:execute|submit|schedule|scheduleAtFixedRate|scheduleWithFixedDelay|invokeAll|invokeAny)\\(");
            if (call.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * What counts as the file's work: all of a class, but only the bodies of the
     * {@code default} and {@code static} methods of an interface, whose other lines
     * are signatures (a {@code SseEventSink} parameter hands nothing off).
     */
    static String executableText(String text) {
        if (!INTERFACE.matcher(text).find()) {
            return text;
        }
        StringBuilder bodies = new StringBuilder();
        Matcher method = INTERFACE_BODY.matcher(text);
        while (method.find()) {
            int depth = 1;
            int i = method.end();
            while (i < text.length() && depth > 0) {
                char c = text.charAt(i++);
                depth += c == '{' ? 1 : c == '}' ? -1 : 0;
            }
            bodies.append(text, method.end(), i).append('\n');
        }
        return bodies.toString();
    }
    private record Source(String name, String text) {
    }

    private static List<Source> sources() throws IOException {
        List<Source> all = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            files.filter(f -> f.toString().endsWith(".java")).filter(f -> !f.toString().replace('\\', '/').contains("/engine/org/"))
                    .forEach(f -> {
                        try {
                            all.add(new Source(f.getFileName().toString().replace(".java", ""), Files.readString(f)));
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
        }
        return all;
    }

    @Test
    void theDetectorSeesExecutorCallsUnderAnyReceiverNameAndArgument() {
        assertTrue(handsOffWork("class A { void f(ExecutorService worker, Runnable task) { worker.submit(task); } }"));
        assertTrue(handsOffWork("class A { private Executor worker; void f(Runnable command) { worker.execute(command); } }"));
        assertTrue(handsOffWork("class A { void f(ScheduledExecutorService ticker) { ticker.scheduleAtFixedRate(this::run, 1, 1, null); } }"));
        assertFalse(handsOffWork("class A { void f(ExecutorService worker) { worker.shutdown(); } }"));
        assertFalse(handsOffWork("class A { void f(Store store, Runnable task) { store.submit(task); } }"));
    }

    @Test
    void anInterfaceIsJudgedByItsExecutableMethodsOnly() {
        // a signature naming a hand-off type hands nothing off
        assertFalse(handsOffWork(executableText("public interface A {\n    void run(@Context SseEventSink sink);\n}\n")));
        assertFalse(handsOffWork(executableText(
                "public interface A {\n    void run(@Context SseEventSink sink);\n    default int one() {\n        return 1;\n    }\n}\n")));
        // a default or static method that hands work off is judged like a class
        assertTrue(handsOffWork(executableText(
                "public interface A {\n    default void run(Executor executor, Runnable task) {\n        executor.execute(task);\n    }\n}\n")));
        assertTrue(handsOffWork(executableText(
                "public interface A {\n    static void run(Executor executor, Runnable task) throws Exception {\n        if (task != null) {\n            executor.execute(task);\n        }\n    }\n}\n")));
        assertTrue(handsOffWork(executableText("public class A {\n    void run(SseEventSink sink) {\n    }\n}\n")));
    }
    @Test
    void everyHandOffPropagatesTheOrgOrIsAKnownLeftover() throws IOException {
        Set<String> unpropagated = new TreeSet<>();
        Set<String> propagating = new TreeSet<>();
        for (Source s : sources()) {
            if (!handsOffWork(executableText(s.text()))) {
                continue;
            }
            if (PROPAGATES.matcher(s.text()).find()) {
                propagating.add(s.name());
            } else {
                unpropagated.add(s.name());
            }
        }
        assertTrue(propagating.containsAll(Set.of("BaseRuntime", "ClusterConversationCoordinator", "UserDirectory")),
                "the chokepoints no longer propagate, or the pattern is broken: " + propagating);

        Set<String> added = new TreeSet<>(unpropagated);
        added.removeAll(NOT_YET_PROPAGATING);
        assertTrue(added.isEmpty(), "These classes hand work to another thread without carrying the org binding. Wrap the work "
                + "with OrgPropagation (plan §6.3), or submit it through IRuntime.submitCallable: " + added);

        Set<String> done = new TreeSet<>(NOT_YET_PROPAGATING);
        done.removeAll(unpropagated);
        assertTrue(done.isEmpty(), "These classes now propagate the org or no longer hand work off; remove them from "
                + "NOT_YET_PROPAGATING: " + done);
    }
}
