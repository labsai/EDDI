/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime;

import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.engine.cluster.KvKeys;
import ai.labs.eddi.engine.model.LogEntry;
import ai.labs.eddi.secrets.ResolvedCredentials;
import org.jboss.logging.MDC;
import org.jboss.logmanager.ExtLogRecord;
import org.jboss.logmanager.ExtLogRecord.FormatStyle;
import org.jboss.logmanager.formatters.PatternFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static ai.labs.eddi.utils.LogCaptureSupport.captureLogRecordsOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A credential EDDI resolved does not reach a log record, whatever it looks
 * like: not the console line, and not the captured log that
 * {@code read_agent_logs} serves to a conversation's owner (security review
 * A3d-3).
 */
@DisplayName("log records are scrubbed of resolved credentials by value")
class LogCredentialScrubTest {

    /**
     * No known key shape, and characters every encoding changes. Built at runtime
     * so no key-shaped literal is in the source.
     */
    private static final String VAULT_VALUE = "opaque" + "7Qz".repeat(5) + "/&+\"x9";
    private static final List<String> LOG_IDS = List.of("environment", "agentId", "agentVersion", "conversationId", "userId");

    /** What the model factories record: a credential, whatever it reads like. */
    private static final String CONFIGURED_VALUE = "gateway" + "q".repeat(12);

    private final LogCaptureFilter filter = new LogCaptureFilter();
    private final PatternFormatter console = new PatternFormatter("%s%e%n");
    private ResolvedCredentials credentials;
    private BoundedLogStore store;

    @BeforeEach
    void setUp() {
        credentials = new ResolvedCredentials();
        credentials.activate();
        credentials.rememberConfigured(VAULT_VALUE, null);
        credentials.record(List.of(CONFIGURED_VALUE));
        var ids = mock(InstanceIdProducer.class);
        when(ids.getInstanceId()).thenReturn("test-host");
        store = BoundedLogStore.createForTesting(ids, mock(IDatabaseLogs.class), 100, false, 5, "WARN");
        LogCaptureFilter.setStore(store);
    }

    @AfterEach
    void tearDown() {
        LogCaptureFilter.setStore(null);
        ResolvedCredentials.deactivate();
        MDC.clear();
    }

    private static ExtLogRecord record(String message, Throwable thrown) {
        var record = new ExtLogRecord(Level.SEVERE, message, FormatStyle.NO_FORMAT, LogCredentialScrubTest.class.getName());
        record.setLoggerName("test.logger");
        record.setThrown(thrown);
        return record;
    }

    /**
     * What both sinks show for {@code record}: the console line, then the entry.
     */
    private String bothSinks(LogRecord record) {
        assertTrue(filter.isLoggable(record), "the filter never suppresses a record");
        String line = console.format(ExtLogRecord.wrap(record));
        LogEntry entry = store.getEntries(null, null, null, 1).getFirst();
        return line + "\n---\n" + entry.message() + "\n" + entry.exception();
    }

    private static void assertCarriesNone(String text, String... values) {
        for (String value : values) {
            assertFalse(text.contains(value), () -> "'" + value + "' survived in: " + text);
        }
    }

    @Test
    @DisplayName("message, exception, cause and suppressed exception: verbatim, base64 and percent-encoded")
    void everyPartOfTheRecordIsScrubbed() {
        String base64 = Base64.getEncoder().encodeToString(VAULT_VALUE.getBytes(StandardCharsets.UTF_8));
        String percent = URLEncoder.encode(VAULT_VALUE, StandardCharsets.UTF_8);
        var thrown = new IllegalStateException("rejected " + VAULT_VALUE, new RuntimeException("header was " + CONFIGURED_VALUE));
        thrown.addSuppressed(new RuntimeException("GET /v1?k=" + percent));

        String shown = bothSinks(record("Incorrect key provided: " + VAULT_VALUE + " ; custom=" + CONFIGURED_VALUE + " ; raw=" + base64, thrown));

        assertCarriesNone(shown, VAULT_VALUE, CONFIGURED_VALUE, base64, percent);
        assertTrue(shown.contains("Incorrect key provided: <REDACTED> ; custom=<REDACTED>"), shown);
        assertTrue(shown.contains("java.lang.IllegalStateException: rejected <REDACTED>"), shown);
    }

    @Test
    @DisplayName("a format parameter and an MDC value are scrubbed")
    void parametersAndMdc() {
        var record = new ExtLogRecord(Level.WARNING, "calling %s", FormatStyle.PRINTF, getClass().getName());
        record.setLoggerName("test.logger");
        record.setParameters(new Object[]{VAULT_VALUE});
        for (String id : LOG_IDS) {
            record.putMdc(id, CONFIGURED_VALUE);
        }
        record.putMdc("upstream", CONFIGURED_VALUE);

        assertCarriesNone(bothSinks(record), VAULT_VALUE);

        assertEquals("<REDACTED>", record.getMdc("upstream"));
        for (String id : LOG_IDS) {
            assertEquals(CONFIGURED_VALUE, record.getMdc(id), "records are filtered and erased by " + id);
        }
        LogEntry entry = store.getEntries(null, CONFIGURED_VALUE, null, 1).getFirst();
        assertEquals(CONFIGURED_VALUE, entry.userId());
    }

    @Test
    @DisplayName("a type that prints more than its message is judged on what it prints")
    void customToStringIsScrubbed() {
        var thrown = new RuntimeException("plain") {
            @Override
            public String toString() {
                return "Failure[key=" + VAULT_VALUE + "]";
            }
        };

        assertCarriesNone(bothSinks(record("failed", thrown)), VAULT_VALUE);
    }

    @Test
    @DisplayName("the thread that logs need not be the one that resolved")
    void anotherThreadsRecord() throws Exception {
        String[] shown = new String[1];
        Thread.ofVirtual().start(() -> shown[0] = bothSinks(record("rejected " + VAULT_VALUE, null))).join();

        assertCarriesNone(shown[0], VAULT_VALUE);
    }

    @Test
    @DisplayName("short values and vaulted names do not empty unrelated lines")
    void shortAndCommonValues() {
        credentials.record(List.of("prod"));
        credentials.rememberConfigured("postgres", null);
        credentials.rememberConfigured("localhost\n", null);
        credentials.rememberConfigured("Basic " + Base64.getEncoder().encodeToString("svc:connected".getBytes(StandardCharsets.UTF_8)), null);
        credentials.rememberConfigured("eddi_user", null);
        credentials.rememberConfigured("20270101", null);

        String line = "prod: connected to postgres on localhost as eddi_user on 20270101";

        assertTrue(bothSinks(record(line, null)).startsWith(line));
    }

    private ExtLogRecord recordOf(String conversationId, String message) {
        var record = record(message, new IllegalStateException(message));
        record.putMdc("conversationId", conversationId);
        return record;
    }

    @Test
    @DisplayName("a value a user supplied leaves that conversation's records only, so nobody can blank other people's log lines")
    void userSuppliedValues() {
        MDC.put("conversationId", "conv-a");
        MDC.put("userId", "alice");
        credentials.rememberForTurn("[SECURITY]", null);
        credentials.rememberForTurn("caller-key-7Q", null);
        MDC.clear();

        assertCarriesNone(bothSinks(recordOf("conv-a", "rejected caller-key-7Q")), "caller-key-7Q");
        assertTrue(bothSinks(recordOf("conv-b", "[SECURITY] vault opened, caller-key-7Q")).startsWith("[SECURITY] vault opened, caller-key-7Q"));
        assertTrue(bothSinks(record("[SECURITY] vault opened", null)).startsWith("[SECURITY] vault opened"));

        credentials.forget(ResolvedCredentials.ownerOfUser(KvKeys.sha256("alice")));
        assertTrue(bothSinks(recordOf("conv-a", "caller-key-7Q")).contains("caller-key-7Q"), "erased with its user");
    }

    @Test
    @DisplayName("without a conversation a user's value is not kept at all")
    void userSuppliedValueWithoutConversation() {
        credentials.rememberForTurn("caller-key-7Q", null);

        assertTrue(bothSinks(record("caller-key-7Q", null)).contains("caller-key-7Q"));
    }

    @Test
    @DisplayName("one conversation keeps its newest values, within its memory bound")
    void turnValuesAreBounded() {
        MDC.put("conversationId", "conv-a");
        String padding = "\"&<>/'".repeat(1_300);
        for (int i = 0; i < 200; i++) {
            credentials.rememberForTurn("key-" + (1000 + i) + padding, null);
        }

        assertCarriesNone(bothSinks(recordOf("conv-a", "key-1199" + padding)), padding);
        assertTrue(bothSinks(recordOf("conv-a", "key-1000" + padding)).contains("key-1000"));
    }

    @Test
    @DisplayName("a deleted secret is no longer kept; a model client's credential is")
    void deletedSecret() {
        String owner = ResolvedCredentials.ownerOf("${vault:some-key}");
        credentials.rememberConfigured("deleted-key-1", owner);
        credentials.rememberConfigured(CONFIGURED_VALUE, owner);

        credentials.forget(owner);

        assertTrue(bothSinks(record("deleted-key-1", null)).startsWith("deleted-key-1"));
        assertCarriesNone(bothSinks(record(CONFIGURED_VALUE, null)), CONFIGURED_VALUE);
    }

    @Test
    @DisplayName("a flood of resolved secrets cannot push out what model clients hold")
    void floodLeavesModelCredentials() {
        for (int i = 0; i < 30_000; i++) {
            credentials.rememberConfigured("flood-value-" + i, null);
        }

        assertCarriesNone(bothSinks(record("rejected " + CONFIGURED_VALUE, null)), CONFIGURED_VALUE);
    }

    @Test
    @DisplayName("a short credential withholds the failure it is pinned to, and nothing else")
    void shortPinnedValue() {
        var failure = new IllegalStateException("bad key pw-7x");
        credentials.pin(failure, List.of("pw-7x"));

        assertCarriesNone(bothSinks(record("call failed: bad key pw-7x", new RuntimeException("wrapped", failure))), "pw-7x");
        assertTrue(bothSinks(record("see ticket pw-7x", null)).contains("see ticket pw-7x"));
    }

    @Test
    @DisplayName("when the scrub itself fails, neither sink shows the record and the caller is not thrown at")
    void failingScrubWithholdsTheRecord() {
        new ResolvedCredentials() {
            @Override
            public UnaryOperator<String> scrubberForOutput(Throwable failure, String conversationId) {
                return text -> {
                    throw new IllegalStateException("scrub failed");
                };
            }
        }.activate();

        String shown = bothSinks(record("rejected " + VAULT_VALUE, new RuntimeException(VAULT_VALUE)));

        assertCarriesNone(shown, VAULT_VALUE);
        assertEquals(2, shown.split(LogRecordRedactor.REDACTION_FAILED, -1).length - 1, "both sinks say a line was withheld: " + shown);
    }

    @Test
    @DisplayName("a record logged before the store exists is held scrubbed")
    void preStartRecord() {
        LogCaptureFilter.setStore(null);
        filter.isLoggable(record("rejected " + VAULT_VALUE, new RuntimeException(VAULT_VALUE)));
        LogCaptureFilter.setStore(store);

        LogEntry entry = store.getEntries(null, null, null, 1).getFirst();
        assertCarriesNone(entry.message() + entry.exception(), VAULT_VALUE);
    }

    @Test
    @DisplayName("the line RetryConfiguration really emits for an echoed key")
    void realCallSite() {
        var failure = new IllegalArgumentException("{\"error\":{\"message\":\"Incorrect key provided: " + VAULT_VALUE + "\"}}");
        List<LogRecord> emitted = captureLogRecordsOf(RetryConfiguration.class, () -> assertThrows(RuntimeException.class,
                () -> RetryConfiguration.executeWithRetryUnwrapped(() -> {
                    throw failure;
                }, new RetryConfiguration(), "Chat model execution")));

        assertTrue(emitted.stream().anyMatch(r -> console.format(ExtLogRecord.wrap(r)).contains(VAULT_VALUE)),
                "the call site logs the provider's text, so this is the line that leaked");
        emitted.forEach(r -> assertCarriesNone(bothSinks(r), VAULT_VALUE));
    }
}
