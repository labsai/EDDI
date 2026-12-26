/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.spendcontrol;

import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.pricing.ModelPriceCatalogService;
import ai.labs.eddi.engine.pricing.model.ModelPriceCatalog;
import ai.labs.eddi.engine.spendcontrol.model.SpendControlChange;
import ai.labs.eddi.engine.spendcontrol.model.SpendControlChange.Kind;
import ai.labs.eddi.engine.spendcontrol.model.SpendControlChange.Status;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SpendControlChangeGdprParticipantTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final String PSEUDONYM = "gdpr-erased:k1:fixture";

    private final InMemorySpendControlChangeStore store = new InMemorySpendControlChangeStore();
    private SpendControlChangeGdprParticipant participant;

    @BeforeEach
    void setUp() {
        var service = new SpendControlChangeService(store, mock(ModelPriceCatalogService.class), mock(TenantQuotaService.class),
                mock(SpendControlAudit.class), new SimpleMeterRegistry(), true, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
        var pseudonymizer = mock(GdprPseudonymizer.class);
        when(pseudonymizer.pseudonymFor("alice")).thenReturn(PSEUDONYM);
        when(pseudonymizer.pseudonymFor("bob")).thenReturn("gdpr-erased:k1:other");
        participant = new SpendControlChangeGdprParticipant(service, pseudonymizer);
    }

    private void holds(String id, Status status, String proposedBy, String decidedBy, long decidedAt) {
        store.create(
                new SpendControlChange(id, Kind.MODEL_PRICES, status, null, 1L, null, new ModelPriceCatalog(1, null, null, proposedBy, List.of()),
                        null, List.of("price up"), List.of(), "reason of " + proposedBy, proposedBy, "mcp", NOW - 10, NOW + 10_000, decidedBy,
                        decidedBy == null ? null : decidedAt, decidedBy == null ? null : "note of " + decidedBy, null, "hash"));
    }

    @Test
    @DisplayName("an erasure replaces the person on decided changes and keeps everybody else")
    void replacesThePerson() {
        holds("proposed", Status.APPLIED, "alice", "bob", NOW - 5);
        holds("decided", Status.REJECTED, "bob", "alice", NOW - 5);
        holds("other", Status.APPLIED, "bob", "carol", NOW - 5);
        String untouched = store.rows.get("other");

        assertEquals(2, participant.erase("alice"));

        assertFalse(store.rows.toString().contains("alice"));
        assertEquals(PSEUDONYM, store.read("proposed").orElseThrow().proposedBy());
        assertEquals("note of bob", store.read("proposed").orElseThrow().decisionNote());
        assertEquals(PSEUDONYM, store.read("decided").orElseThrow().decidedBy());
        assertEquals("reason of bob", store.read("decided").orElseThrow().reason());
        assertEquals(untouched, store.rows.get("other"));
    }

    @Test
    @DisplayName("a proposal of the person that waits for a decision is withdrawn")
    void withdrawsPending() {
        holds("pending", Status.PENDING, "alice", null, 0);
        holds("others", Status.PENDING, "bob", null, 0);

        assertEquals(1, participant.erase("alice"));

        assertEquals(Status.WITHDRAWN, store.read("pending").orElseThrow().status());
        assertFalse(store.rows.toString().contains("alice"));
        assertEquals(Status.PENDING, store.read("others").orElseThrow().status());
    }

    @Test
    @DisplayName("a proposal of somebody else stays pending when the person only saved the catalog before it")
    void earlierUpdaterOnly() {
        store.create(new SpendControlChange("others", Kind.MODEL_PRICES, Status.PENDING, null, 1L, null,
                new ModelPriceCatalog(1, null, null, "alice", List.of()), null, List.of("price up"), List.of(), "reason", "bob", "mcp", NOW - 10,
                NOW + 10_000, null, null, null, null, "hash"));

        assertEquals(1, participant.erase("alice"));

        SpendControlChange change = store.read("others").orElseThrow();
        assertEquals(Status.PENDING, change.status());
        assertEquals("bob", change.proposedBy());
        assertEquals("reason", change.reason());
        assertEquals(PSEUDONYM, change.proposedCatalog().updatedBy());
    }

    @Test
    @DisplayName("two erasures of one change at the same moment replace both names")
    void concurrentErasures() {
        holds("both", Status.APPLIED, "alice", "bob", NOW - 5);
        store.beforeReplace = () -> participant.erase("alice");

        participant.erase("bob");

        assertFalse(store.rows.toString().contains("alice"), store.rows.toString());
        assertFalse(store.rows.toString().contains("bob"), store.rows.toString());
    }

    @Test
    @DisplayName("a change being applied right now is rewritten too")
    void beingDecided() {
        holds("running", Status.APPLYING, "bob", "alice", NOW - 5);

        assertEquals(1, participant.erase("alice"));
        assertEquals(Status.APPLYING, store.read("running").orElseThrow().status());
        assertFalse(store.rows.toString().contains("alice"));
    }

    @Test
    @DisplayName("an approval that was interrupted long ago is rewritten like a finished one")
    void interruptedApproval() {
        holds("stuck", Status.APPLYING, "bob", "alice", NOW - 3_600_000);

        assertEquals(1, participant.erase("alice"));
        assertEquals(Status.APPLYING, store.read("stuck").orElseThrow().status());
    }

    @Test
    @DisplayName("an export carries the person's own text and does not name the other party")
    @SuppressWarnings("unchecked")
    void exportsOwnRows() {
        holds("proposed", Status.APPLIED, "alice", "bob", NOW - 5);
        holds("other", Status.APPLIED, "bob", "carol", NOW - 5);

        var section = (List<Map<String, Object>>) participant.export("alice");

        assertEquals(1, section.size());
        assertEquals("reason of alice", section.getFirst().get("reason"));
        assertFalse(section.toString().contains("bob"));
        assertNull(participant.export("dave"));
    }

    @Test
    void reservedActorsNameNoPerson() {
        holds("anonymous", Status.APPLIED, ChangeContext.ANONYMOUS_ACTOR, ChangeContext.ANONYMOUS_ACTOR, NOW - 5);

        assertEquals(0, participant.erase(ChangeContext.ANONYMOUS_ACTOR));
        assertNull(participant.export(ChangeContext.ANONYMOUS_ACTOR));
    }
}
