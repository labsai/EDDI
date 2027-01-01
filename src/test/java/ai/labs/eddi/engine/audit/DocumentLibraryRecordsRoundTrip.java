/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.model.AuditVerificationReport.ChainStatus;
import ai.labs.eddi.engine.audit.rest.RestAuditStore;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The team library's audit records against a real audit store: written as the
 * library writes them, listed by person and by document, paged after the
 * filter, and verified — with a record that was changed in the store found.
 */
final class DocumentLibraryRecordsRoundTrip {

    private DocumentLibraryRecordsRoundTrip() {
    }

    static void run(IAuditStore store, Path tempDir) throws Exception {
        var ledger = AuditLedgerService.createForTesting(store, true, 60, "test-master-key-for-the-audit-hmac-0123456789",
                new SimpleMeterRegistry(), 1000, tempDir.resolve("deadletter.jsonl").toString());
        ledger.init();
        var audit = new DocumentLibraryAudit(ledger);
        var rest = new RestAuditStore(store, ledger);
        String run = UUID.randomUUID().toString();
        String ann = "ann-" + run;
        String bob = "bob-" + run;
        String first = "first-" + run;
        String second = "second-" + run;

        audit.added(ann, Surface.REST, "team:engineering", first, null);
        for (int i = 0; i < 5; i++) {
            audit.opened(bob, Surface.TOOL, "team:engineering", second);
        }
        audit.opened(bob, Surface.MCP, "team:engineering", first);
        audit.searched(bob, Surface.REST, "team:engineering", 3);
        ledger.submit(adminAction(ann));
        ledger.flush();

        List<AuditEntry> ofFirst = rest.getDocumentLibraryRecords(null, first, null, 0, 10);
        assertEquals(List.of("TEAM_LIBRARY_ADDED", "TEAM_LIBRARY_OPENED"),
                ofFirst.stream().map(e -> e.input().get("action").toString()).sorted().toList());
        assertEquals(ofFirst.stream().map(AuditEntry::id).toList(),
                rest.getDocumentLibraryRecords(null, null, ofFirst.get(0).output().get("documentId").toString(), 0, 10).stream()
                        .map(AuditEntry::id).toList());
        assertEquals(1, rest.getDocumentLibraryRecords(bob, first, null, 0, 1).size(), "selected before it is paged");
        assertEquals(1, rest.getDocumentLibraryRecords(null, first, null, 1, 10).size());
        assertEquals(7, rest.getDocumentLibraryRecords(bob, null, null, 0, 100).size());
        assertEquals(1, rest.getDocumentLibraryRecords(ann, null, null, 0, 100).size(), "an administrative action is not a library record");
        assertEquals(0, rest.getDocumentLibraryRecords(null, "unknown-" + run, null, 0, 100).size());

        var library = rest.verifyDocumentLibraryRecords(bob, null, null, 0, 100);
        assertEquals(7, library.valid(), library.toString());
        assertEquals(ChainStatus.NOT_APPLICABLE, library.chainStatus());
        assertTrue(library.intact());
        assertEquals(1, rest.verifyAdminActions(ann, 0, 100).valid());

        // The same row under another team is what somebody who can write to the store
        // would leave behind.
        AuditEntry genuine = ofFirst.get(0);
        AuditEntry forged = new AuditEntry(UUID.randomUUID().toString(), null, null, null, genuine.userId(), null, 0, genuine.taskId(),
                genuine.taskType(), 0,
                0, genuine.input(), Map.of("surface", "rest", "team", "team:sales", "documentId", DocumentLibraryAudit.documentId(first)), null,
                null, genuine.actions(), 0.0, genuine.timestamp(), genuine.hmac(), null);
        store.appendEntry(forged);
        var after = rest.verifyDocumentLibraryRecords(null, first, null, 0, 100);
        assertEquals(2, after.valid(), after.toString());
        assertEquals(1, after.invalid());
        assertTrue(after.tamperingSuspected());

        equalTimestampsAreNotLostBetweenPages(store, rest, run);
        erasedPerson(audit, ledger, rest, run);
    }

    /**
     * Records of one millisecond, one per page: each is shown exactly once, in the
     * order of their ids. Selected by document, not by person: MongoDB's index on
     * the person would put them in that order by itself.
     */
    private static void equalTimestampsAreNotLostBetweenPages(IAuditStore store, RestAuditStore rest, String run) {
        String document = UUID.randomUUID().toString().replace("-", "");
        Instant sameTime = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String id = UUID.randomUUID().toString();
            ids.add(id);
            store.appendEntry(new AuditEntry(id, null, null, null, "cat-" + run, null, 0, DocumentLibraryAudit.TASK_ID, "documentlibrary", 0, 0,
                    Map.of("action", "TEAM_LIBRARY_SEARCHED"), Map.of("surface", "rest", "documentId", document), null, null,
                    List.of("TEAM_LIBRARY_SEARCHED"), 0.0,
                    sameTime, null, null));
        }
        List<String> paged = new ArrayList<>();
        for (int skip = 0; skip < ids.size(); skip++) {
            rest.getDocumentLibraryRecords(null, null, document, skip, 1).forEach(e -> paged.add(e.id()));
        }
        assertEquals(ids.stream().sorted(Comparator.reverseOrder()).toList(), paged);
    }

    /**
     * An erasure keeps the record of what was done, under a pseudonym and still
     * verifiable, and takes away what it was done to.
     */
    private static void erasedPerson(DocumentLibraryAudit audit, AuditLedgerService ledger, RestAuditStore rest, String run) {
        String dan = "dan-" + run;
        String third = "third-" + run;
        audit.opened(dan, Surface.REST, "team:engineering", third);
        ledger.flush();
        AuditEntry record = rest.getDocumentLibraryRecords(dan, third, null, 0, 10).get(0);

        assertEquals(1, ledger.eraseUser(dan).redacted());

        assertEquals(0, rest.getDocumentLibraryRecords(null, third, null, 0, 10).size(), "no longer found by its document");
        assertEquals(0, rest.getDocumentLibraryRecords(dan, null, null, 0, 10).size(), "nor by the person's id");
        AuditEntry kept = rest.getDocumentLibraryRecords(null, null, null, 0, 1000).stream().filter(e -> e.id().equals(record.id())).findFirst()
                .orElseThrow();
        assertEquals(List.of("TEAM_LIBRARY_OPENED"), kept.actions());
        assertEquals(record.timestamp(), kept.timestamp());
        assertEquals(1, rest.getDocumentLibraryRecords(kept.userId(), null, null, 0, 10).size(), "found by the pseudonym");
        var verified = rest.verifyDocumentLibraryRecords(kept.userId(), null, null, 0, 10);
        assertEquals(1, verified.valid(), verified.toString());
        assertTrue(verified.intact());
    }

    private static AuditEntry adminAction(String actor) {
        return new AuditEntry(UUID.randomUUID().toString(), null, null, null, actor, null, 0, AuditLedgerService.ADMIN_ACTION_TASK_ID, "admin", 0, 0,
                Map.of("method", "DELETE", "path", "/x"), Map.of("status", 200), null, null, List.of("ADMIN_DELETE"), 0.0, Instant.now(), null,
                null);
    }
}
