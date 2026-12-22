/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.rest.AdminActionRecorder;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * The reason for a configuration change is signed by the audit ledger without
 * entering it: an administrative-action record carries a keyed digest of the
 * note, bound to the changeset, and the record's HMAC covers that digest. An
 * edited note in the change log no longer matches; the ledger never holds the
 * text.
 */
class AuditNoteDigestTest {

    private static final AuditHmac.SigningKey KEY = AuditHmac.signingKey(new byte[32]);
    private static final AuditHmac.SigningKey RETIRED = AuditHmac.signingKey(filled((byte) 7));

    private static byte[] filled(byte value) {
        byte[] key = new byte[32];
        Arrays.fill(key, value);
        return key;
    }

    @Nested
    @DisplayName("the digest")
    class Digest {

        @Test
        @DisplayName("names its key and matches only the same note in the same changeset")
        void matchesOnlyTheSameNoteAndChangeset() {
            String digest = AuditHmac.noteDigest("raise the temperature for the sales agent", "cs-1", KEY);

            assertTrue(digest.matches("v1:" + KEY.id() + ":[0-9a-f]{64}"), digest);
            assertTrue(AuditHmac.noteDigestMatches("raise the temperature for the sales agent", "cs-1", digest, List.of(KEY)));
            assertFalse(AuditHmac.noteDigestMatches("raise the temperature for the sales agent!", "cs-1", digest, List.of(KEY)),
                    "an edited note does not match");
            assertFalse(AuditHmac.noteDigestMatches("raise the temperature for the sales agent", "cs-2", digest, List.of(KEY)),
                    "the same note in another changeset does not match");
            assertNotEquals(digest, AuditHmac.noteDigest("raise the temperature for the sales agent", "cs-2", KEY),
                    "identical notes in two changesets do not correlate");
        }

        @Test
        @DisplayName("the changeset is length-prefixed, so no split of changeset and note collides with another")
        void changesetAndNoteCannotBeReSplit() {
            assertNotEquals(AuditHmac.noteDigest("b|c", "a", KEY), AuditHmac.noteDigest("c", "a|b", KEY));
        }

        @Test
        @DisplayName("is checked under the key it names, a retired key included, and never under another")
        void verifiesUnderTheKeyItNames() {
            String digest = AuditHmac.noteDigest("rotate the model", "cs-1", RETIRED);

            assertTrue(AuditHmac.noteDigestMatches("rotate the model", "cs-1", digest, List.of(KEY, RETIRED)));
            assertFalse(AuditHmac.noteDigestMatches("rotate the model", "cs-1", digest, List.of(KEY)), "the naming key is not available");
            String relabelled = "v1:" + KEY.id() + digest.substring(("v1:" + RETIRED.id()).length());
            assertFalse(AuditHmac.noteDigestMatches("rotate the model", "cs-1", relabelled, List.of(KEY, RETIRED)));
        }

        @Test
        @DisplayName("refuses malformed digests rather than throwing")
        void refusesMalformedDigests() {
            for (String malformed : new String[]{null, "", "v1:", "v1::abc", "v2:" + KEY.id() + ":00", "no-prefix"}) {
                assertFalse(AuditHmac.noteDigestMatches("n", "cs", malformed, List.of(KEY)), String.valueOf(malformed));
            }
            assertFalse(AuditHmac.noteDigestMatches(null, "cs", AuditHmac.noteDigest("n", "cs", KEY), List.of(KEY)));
        }

        @Test
        @DisplayName("is separated from the pseudonyms: a note equal to a user id does not yield that user's pseudonym")
        void isDomainSeparatedFromPseudonyms() {
            String digestHex = AuditHmac.noteDigest("alice", "", KEY).substring(("v1:" + KEY.id() + ":").length());
            String pseudonymHex = AuditHmac.keyedPseudonymFor("alice", KEY.pseudonymKey()).replaceAll(".*:", "");
            assertNotEquals(pseudonymHex, digestHex);
        }

        @Test
        @DisplayName("survives the ledger's secret redaction, which runs on every input value before signing")
        void survivesSecretRedaction() {
            for (int i = 0; i < 500; i++) {
                String digest = AuditHmac.noteDigest("note " + UUID.randomUUID(), UUID.randomUUID().toString(), KEY);
                assertEquals(digest, SecretRedactionFilter.redact(digest));
            }
        }
    }

    @Nested
    @DisplayName("through the ledger")
    class ThroughTheLedger {

        @SuppressWarnings("unchecked")
        private AdminActionRecorder recorderOver(AuditLedgerService ledger) {
            Instance<AuditLedgerService> ledgerInstance = mock(Instance.class);
            when(ledgerInstance.isResolvable()).thenReturn(true);
            when(ledgerInstance.get()).thenReturn(ledger);
            Instance<SecurityIdentity> identity = mock(Instance.class);
            when(identity.isResolvable()).thenReturn(false);
            return new AdminActionRecorder(ledgerInstance, identity, true);
        }

        private IAuditStore store() {
            IAuditStore auditStore = mock(IAuditStore.class);
            when(auditStore.maxSequence(anyString())).thenReturn(AuditEntry.UNSEQUENCED);
            when(auditStore.maxSequenceOrNoEntries(anyString())).thenCallRealMethod();
            return auditStore;
        }

        @SuppressWarnings("unchecked")
        private AuditEntry stored(AuditLedgerService ledger, IAuditStore auditStore) {
            ledger.flush();
            ArgumentCaptor<List<AuditEntry>> batch = ArgumentCaptor.forClass(List.class);
            verify(auditStore, atLeastOnce()).appendBatch(batch.capture());
            List<AuditEntry> entries = batch.getAllValues().stream().flatMap(List::stream).toList();
            assertEquals(1, entries.size());
            return entries.get(0);
        }

        @Test
        @DisplayName("a configuration write's record signs the note's digest; the note text never enters the ledger")
        void theRecordSignsTheNote() {
            IAuditStore auditStore = store();
            AuditLedgerService ledger = AuditLedgerService.createForTesting(auditStore, true, 60, "master-key", new SimpleMeterRegistry());
            ledger.init();
            String note = "switch the support agent to the cheaper model";

            recorderOver(ledger).record("PUT", "/llmstore/llms/abc123", Map.of(), "RestLlmStore#updateLlm", 200,
                    "eddi://ai.labs.llm/llmstore/llms/abc123?version=5", "cs-1", note);

            AuditEntry entry = stored(ledger, auditStore);
            String digest = (String) entry.input().get("noteDigest");
            assertNotNull(digest);
            assertFalse(entry.toString().contains(note), "the ledger never holds the note");
            assertTrue(AuditHmac.verifyHmac(entry, ledger.getHmacKey()), "the record, digest included, is signed");
            assertTrue(ledger.noteDigestMatches(note, "cs-1", digest), "the change log's note matches the signed record");
            assertFalse(ledger.noteDigestMatches(note + " (edited)", "cs-1", digest), "an edited note does not");

            var rewritten = new LinkedHashMap<>(entry.input());
            rewritten.put("noteDigest", AuditHmac.noteDigest("a different reason", "cs-1", AuditHmac.signingKey(ledger.getHmacKey())));
            AuditEntry tampered = entry.withPayload(rewritten, entry.output(), entry.llmDetail(), entry.toolCalls());
            assertFalse(AuditHmac.verifyHmac(tampered, ledger.getHmacKey()), "a substituted digest breaks the record's HMAC");
        }

        @Test
        @DisplayName("an MCP tool call's record carries its changeset and signs its note the same way")
        void aToolCallSignsItsNote() {
            IAuditStore auditStore = store();
            AuditLedgerService ledger = AuditLedgerService.createForTesting(auditStore, true, 60, "master-key", new SimpleMeterRegistry());
            ledger.init();

            recorderOver(ledger).recordToolCall("update_resource", null, List.of("abc123"), "McpConfigTools#updateResource", 200, "cs-9",
                    "tighten the prompt");

            AuditEntry entry = stored(ledger, auditStore);
            assertEquals("cs-9", entry.input().get("changesetId"));
            assertTrue(ledger.noteDigestMatches("tighten the prompt", "cs-9", (String) entry.input().get("noteDigest")));
        }

        @Test
        @DisplayName("a ledger that does not sign records no digest: an unkeyed hash of a short note could be guessed")
        void noDigestWithoutASigningKey() {
            IAuditStore auditStore = store();
            AuditLedgerService ledger = AuditLedgerService.createForTesting(auditStore, true, 60, null, new SimpleMeterRegistry());
            ledger.init();

            recorderOver(ledger).record("PUT", "/llmstore/llms/abc123", Map.of(), "RestLlmStore#updateLlm", 200,
                    "eddi://ai.labs.llm/llmstore/llms/abc123?version=5", "cs-1", "a reason");

            AuditEntry entry = stored(ledger, auditStore);
            assertEquals("cs-1", entry.input().get("changesetId"));
            assertFalse(entry.input().containsKey("noteDigest"));
            assertNull(ledger.noteDigest("a reason", "cs-1"));
        }

        @Test
        @DisplayName("no changeset or no note, no digest")
        void noDigestWithoutChangesetOrNote() {
            IAuditStore auditStore = store();
            AuditLedgerService ledger = AuditLedgerService.createForTesting(auditStore, true, 60, "master-key", new SimpleMeterRegistry());
            ledger.init();

            recorderOver(ledger).record("PUT", "/admin/thing", Map.of(), "RestAdmin#thing", 200, null, null, "a reason");

            assertFalse(stored(ledger, auditStore).input().containsKey("noteDigest"));
            assertNull(ledger.noteDigest(null, "cs-1"));
            assertNull(ledger.noteDigest("", "cs-1"));
        }
    }
}
