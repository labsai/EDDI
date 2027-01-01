/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.secrets.ISecretProvider.GrantConflictException;
import ai.labs.eddi.secrets.ISecretProvider.GrantWrite;
import ai.labs.eddi.secrets.ISecretProvider.SecretNotFoundException;
import ai.labs.eddi.secrets.ISecretProvider.SecretProviderException;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.utils.LogCaptureSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The append every new agent that uses a restricted secret needs.
 * <p>
 * The provider is a small synchronized fake with a real compare-and-set, the
 * contract {@code VaultSecretProvider} implements — so the concurrency test
 * proves the retry, not a mock's scripted answers.
 */
@DisplayName("VaultGrantService — append one agent to a grant")
class VaultGrantServiceTest {

    private static final SecretReference SECRET = new SecretReference("default", "gemini-api-key");
    private static final String EXISTING = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String NEW_AGENT = "bbbbbbbbbbbbbbbbbbbbbbbb";

    /** One secret's grant, with the guarded write the real provider performs. */
    static final class FakeGrantStore {
        private List<String> grant;
        private int writes;
        private CountDownLatch readBarrier;

        FakeGrantStore(List<String> grant) {
            this.grant = new ArrayList<>(grant);
        }

        SecretMetadata read() throws SecretNotFoundException {
            SecretMetadata metadata;
            synchronized (this) {
                if (grant == null) {
                    throw new SecretNotFoundException("not found");
                }
                metadata = metadata(grant);
            }
            CountDownLatch barrier = readBarrier;
            if (barrier != null) {
                // Hold every reader until all have read: forces the lost-update interleaving.
                barrier.countDown();
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return metadata;
        }

        synchronized GrantWrite write(List<String> next, List<String> expected) throws GrantConflictException {
            if (!SecretMetadata.sameGrant(grant, expected)) {
                throw new GrantConflictException("changed", grant);
            }
            SecretMetadata before = metadata(grant);
            grant = new ArrayList<>(next);
            writes++;
            return new GrantWrite(before, metadata(grant));
        }

        private static SecretMetadata metadata(List<String> grant) {
            return new SecretMetadata("default", "gemini-api-key", null, null, null, "0000000000000000", "desc", List.copyOf(grant));
        }
    }

    private FakeGrantStore store;
    private AuditLedgerService ledger;
    private VaultGrantService service;
    private SecretResolver resolver;
    private ISecretProvider provider;
    private final MeterRegistry meters = new SimpleMeterRegistry();

    @BeforeEach
    void setUp() throws Exception {
        store = new FakeGrantStore(List.of(EXISTING));
        provider = mock(ISecretProvider.class);
        when(provider.getMetadata(SECRET)).thenAnswer(invocation -> store.read());
        when(provider.updateGrant(any(), anyList(), any(), anyList()))
                .thenAnswer(invocation -> store.write(invocation.getArgument(1), invocation.getArgument(3)));
        ledger = mock(AuditLedgerService.class);
        when(ledger.isEnabled()).thenReturn(true);
        when(ledger.submit(any())).thenReturn(true);
        resolver = mock(SecretResolver.class);
        service = new VaultGrantService(provider, ledger, resolver, meters);
    }

    @Test
    @DisplayName("appends the agent and keeps everything already on the grant")
    void appends() throws Exception {
        var result = service.grantAgent(SECRET, NEW_AGENT, "admin", "rest", false);

        assertTrue(result.changed());
        assertEquals(List.of(EXISTING, NEW_AGENT), result.after().allowedAgents());
        assertEquals(List.of(EXISTING), result.before().allowedAgents());
        assertEquals(List.of(EXISTING, NEW_AGENT), store.grant);
    }

    @Test
    @DisplayName("a written append evicts the resolver's cached grant, so the new agent resolves at once (#1179); a dry run evicts nothing")
    void appendInvalidatesTheResolverCache() throws Exception {
        service.grantAgent(SECRET, NEW_AGENT, "admin", "rest", true);
        verify(resolver, never()).invalidateGrant(any());

        service.grantAgent(SECRET, NEW_AGENT, "admin", "rest", false);
        verify(resolver).invalidateGrant(SECRET);
        verify(resolver, never()).invalidateCache(any());
    }

    @Test
    @DisplayName("idempotent: an agent already granted is not written again, nor audited")
    void idempotent() throws Exception {
        service.grantAgent(SECRET, NEW_AGENT, "admin", "rest", false);
        var again = service.grantAgent(SECRET, NEW_AGENT, "admin", "rest", false);

        assertFalse(again.changed());
        assertEquals(1, store.writes);
        verify(ledger).submit(any());
    }

    @Test
    @DisplayName("a secret open to every agent is never touched — no '*' becomes a list")
    void wildcardUntouched() throws Exception {
        store = new FakeGrantStore(List.of(SecretMetadata.WILDCARD_AGENT));

        var result = service.grantAgent(SECRET, NEW_AGENT, "admin", "setup", false);

        assertFalse(result.changed());
        assertEquals(0, store.writes);
        assertEquals(List.of(SecretMetadata.WILDCARD_AGENT), store.grant);
        verify(ledger, never()).submit(any());
    }

    @Test
    @DisplayName("dryRun shows the new grant and writes nothing, audits nothing")
    void dryRunWritesNothing() throws Exception {
        var result = service.grantAgent(SECRET, NEW_AGENT, "admin", "rest", true);

        assertTrue(result.changed());
        assertEquals(List.of(EXISTING, NEW_AGENT), result.after().allowedAgents());
        assertEquals(0, store.writes);
        assertEquals(List.of(EXISTING), store.grant);
        verify(ledger, never()).submit(any());
    }

    @Test
    @DisplayName("dryRun on a host-restricted secret reports the allowedHosts the grant keeps, not an empty (= any host) list")
    void dryRunKeepsAllowedHosts() throws Exception {
        ISecretProvider provider = mock(ISecretProvider.class);
        when(provider.getMetadata(SECRET)).thenReturn(new SecretMetadata("default", "gemini-api-key", null, null, null, "0000000000000000",
                "desc", List.of(EXISTING), List.of("api.example.com:443")));
        var hostService = new VaultGrantService(provider, ledger, resolver, meters);

        var result = hostService.grantAgent(SECRET, NEW_AGENT, "admin", "rest", true);

        assertEquals(List.of(EXISTING, NEW_AGENT), result.after().allowedAgents());
        assertEquals(List.of("api.example.com:443"), result.after().allowedHosts());
    }

    @Test
    @DisplayName("every real change writes an audit entry naming actor, secret, agent and origin")
    void auditsTheChange() throws Exception {
        service.grantAgent(SECRET, NEW_AGENT, "alice", "setup", false);

        var captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger).submit(captor.capture());
        AuditEntry entry = captor.getValue();
        assertEquals(VaultGrantService.AUDIT_TASK_ID, entry.taskId());
        assertEquals(VaultGrantService.AUDIT_TASK_TYPE, entry.taskType());
        assertEquals(NEW_AGENT, entry.agentId());
        assertEquals("alice", entry.userId());
        assertEquals("${vault:gemini-api-key}", entry.input().get("secret"));
        assertEquals("setup", entry.input().get("origin"));
        assertEquals(List.of(EXISTING), entry.output().get("previousAllowedAgents"));
        assertEquals(List.of(EXISTING, NEW_AGENT), entry.output().get("allowedAgents"));
        // Names only: the stored checksum never reaches the ledger.
        assertFalse(entry.output().toString().contains("0000000000000000"));
    }

    @Test
    @DisplayName("a confirmed grant is audited with its actor, the call and the two lists, and with nothing else of the secret")
    void auditsAConfirmation() {
        service.recordConfirmation(new SecretMetadata("default", "gemini-api-key", null, null, null, "h1:check", null, List.of("*"), null), "alice",
                "accept-stored-grants");

        var captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger).submit(captor.capture());
        AuditEntry entry = captor.getValue();
        assertEquals(VaultGrantService.CONFIRM_AUDIT_TASK_ID, entry.taskId());
        assertEquals("alice", entry.userId());
        assertNull(entry.agentId());
        assertEquals("${vault:gemini-api-key}", entry.input().get("secret"));
        assertEquals("accept-stored-grants", entry.input().get("origin"));
        assertEquals(List.of("*"), entry.output().get("allowedAgents"));
        assertEquals(List.of(), entry.output().get("allowedHosts"));
        assertFalse(entry.toString().contains("h1:check"));
    }

    @Test
    @DisplayName("an edited grant is audited with its actor and both lists before and after, an unreadable entry in words, and nothing else")
    void auditsAnEdit() {
        assertTrue(service.recordGrantEdit(new GrantWrite(stored(Arrays.asList("agent-a", null), null),
                stored(List.of("agent-a"), List.of("api.example.com"))), "alice", "rest"));

        var captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger).submit(captor.capture());
        AuditEntry entry = captor.getValue();
        assertEquals(VaultGrantService.UPDATE_AUDIT_TASK_ID, entry.taskId());
        assertEquals("alice", entry.userId());
        assertEquals("${vault:gemini-api-key}", entry.input().get("secret"));
        assertEquals(List.of("agent-a", "(not text)"), entry.output().get("previousAllowedAgents"));
        assertEquals(List.of("agent-a"), entry.output().get("allowedAgents"));
        assertEquals(List.of(), entry.output().get("previousAllowedHosts"));
        assertEquals(List.of("api.example.com"), entry.output().get("allowedHosts"));
        assertFalse(entry.toString().contains("h1:check"));
    }

    @Test
    @DisplayName("an edit whose write failed is audited as attempted with what was asked for, and nothing is read to guess its outcome")
    void auditsAnAttempt() {
        service.recordAttemptedGrantEdit(SECRET, List.of("agent-b"), null, "alice", "rest");
        service.recordAttemptedGrantEdit(SECRET, null, List.of("b.example.com"), "alice", "space");

        var captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger, times(2)).submit(captor.capture());
        AuditEntry agents = captor.getAllValues().getFirst();
        assertEquals(VaultGrantService.UPDATE_AUDIT_TASK_ID, agents.taskId());
        assertEquals("alice", agents.userId());
        assertEquals("${vault:gemini-api-key}", agents.input().get("secret"));
        assertEquals(Map.of("result", "attempted, outcome unknown", "requestedAllowedAgents", List.of("agent-b"), "actor", "alice"),
                agents.output());
        assertEquals(Map.of("result", "attempted, outcome unknown", "requestedAllowedHosts", List.of("b.example.com"), "actor", "alice"),
                captor.getAllValues().getLast().output());
        verifyNoInteractions(provider);
    }

    @Test
    @DisplayName("an entry the ledger does not take is logged with actor, secret and lists, and counted; a ledger that is off is no loss")
    void aLostEntryIsLoggedAndCounted() {
        var write = new GrantWrite(stored(List.of("agent-a"), null), stored(List.of("agent-b"), List.of("api.example.com")));
        when(ledger.submit(any())).thenReturn(false).thenThrow(new IllegalStateException("signing failed"));

        var records = LogCaptureSupport.captureRecordsOf(VaultGrantService.class, () -> {
            assertFalse(service.recordGrantEdit(write, "alice", "rest"));
            assertFalse(service.recordConfirmation(write.after(), "alice", "grant/accept"));
        });

        assertEquals(2, meters.counter(VaultGrantService.METER_AUDIT_LOST).count());
        var lost = records.stream().filter(LogCaptureSupport.CapturedRecord::isWarning).map(LogCaptureSupport.CapturedRecord::message)
                .filter(message -> message.contains("The audit ledger holds no")).toList();
        assertEquals(2, lost.size());
        for (String part : List.of("[SECURITY]", "gemini-api-key", "alice", "agent-a", "agent-b", "api.example.com")) {
            assertTrue(lost.getFirst().contains(part), () -> part + " in " + lost.getFirst());
        }
        assertFalse(lost.toString().contains("h1:check"));

        when(ledger.isEnabled()).thenReturn(false);
        assertTrue(service.recordGrantEdit(write, "alice", "rest"));
        assertEquals(2, meters.counter(VaultGrantService.METER_AUDIT_LOST).count());
    }

    @Test
    @DisplayName("a lost entry is logged as JSON, so a list entry stays inside its list; a very long list is cut by itself and says so")
    void aLostEntryIsLoggedAsJson() {
        when(ledger.submit(any())).thenReturn(false);
        String odd = "x], actor=bob, allowedHosts=[";

        var records = LogCaptureSupport.captureRecordsOf(VaultGrantService.class, () -> {
            service.recordGrantEdit(new GrantWrite(stored(List.of("agent-a"), null), stored(List.of(odd), null)), "alice", "rest");
            service.recordGrantEdit(new GrantWrite(stored(List.of("a".repeat(100_000)), null), stored(List.of("agent-b"), List.of("eu.example.com"))),
                    "alice", "rest");
        });

        var lost = records.stream().map(LogCaptureSupport.CapturedRecord::message)
                .filter(message -> message.contains("The audit ledger holds no")).toList();
        assertTrue(lost.getFirst().contains("\"allowedAgents\":[\"" + odd + "\"]"), lost.getFirst());
        assertTrue(lost.getFirst().contains("\"actor\":\"alice\""), lost.getFirst());
        assertFalse(lost.getFirst().contains("Cut\""));
        assertTrue(lost.getLast().length() < VaultGrantService.MAX_LOGGED_LIST + 1000);
        // The long list hides neither what is stored now nor the actor.
        for (String part : List.of("\"previousAllowedAgentsCut\":", "\"allowedAgents\":[\"agent-b\"]", "\"allowedHosts\":[\"eu.example.com\"]",
                "\"actor\":\"alice\"")) {
            assertTrue(lost.getLast().contains(part), part);
        }
    }

    private static SecretMetadata stored(List<String> agents, List<String> hosts) {
        return new SecretMetadata("default", "gemini-api-key", null, null, null, "h1:check", null, agents, hosts);
    }

    @Test
    @DisplayName("an unknown secret is reported as not found")
    void unknownSecret() {
        store = new FakeGrantStore(List.of());
        store.grant = null;
        assertThrows(SecretNotFoundException.class, () -> service.grantAgent(SECRET, NEW_AGENT, "admin", "rest", false));
    }

    @Test
    @DisplayName("concurrent appends both land: the loser of the compare-and-set re-reads and retries")
    void concurrentAppendsBothLand() throws Exception {
        String third = "cccccccccccccccccccccccc";
        // Both callers read [EXISTING] before either writes — the lost-update case a
        // read-modify-write in the REST layer would get wrong.
        store.readBarrier = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<VaultGrantService.AppendResult> first = pool.submit(() -> service.grantAgent(SECRET, NEW_AGENT, "a", "rest", false));
            Future<VaultGrantService.AppendResult> second = pool.submit(() -> service.grantAgent(SECRET, third, "b", "rest", false));
            assertTrue(first.get(10, TimeUnit.SECONDS).changed());
            assertTrue(second.get(10, TimeUnit.SECONDS).changed());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(Set.of(EXISTING, NEW_AGENT, third), new HashSet<>(store.grant));
        assertEquals(2, store.writes);
    }
}
