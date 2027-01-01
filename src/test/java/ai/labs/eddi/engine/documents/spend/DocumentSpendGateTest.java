/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.spend;

import ai.labs.eddi.engine.documents.spend.DocumentSpendGate.Admission;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate.Refusal;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.memory.TenantCostHolds;
import ai.labs.eddi.engine.pricing.SpendOwner;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DocumentSpendGate — daily ceilings per user and team")
class DocumentSpendGateTest {

    private static final String USER = "5f9a1c2b3d4e5f6a7b8c9d0e";
    private static final String TEAM = "team:/acme/research";
    private static final Instant NOON = Instant.parse("2026-11-22T12:00:00Z");
    private static final long TODAY = LocalDate.of(2026, 11, 22).toEpochDay();
    private static final SpendOwner OWNER = new SpendOwner("space-tenant-1", USER, TEAM, null);

    private TenantQuotaService tenants;
    private InMemoryDocumentSpendStore store;
    private final AtomicReference<DocumentSpendLimits> limits = new AtomicReference<>(DocumentSpendLimits.defaults());
    private final AtomicReference<Instant> now = new AtomicReference<>(NOON);
    private DocumentSpendGate gate;

    @BeforeEach
    void setUp() {
        tenants = mock(TenantQuotaService.class);
        when(tenants.getDefaultTenantId()).thenReturn("default");
        when(tenants.checkCostBudget(anyString(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        store = new InMemoryDocumentSpendStore();
        gate = new DocumentSpendGate(tenants, store, limits::get, new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        });
    }

    private void ceilings(Double user, Double team) {
        limits.set(new DocumentSpendLimits(user == null ? OptionalDouble.empty() : OptionalDouble.of(user),
                team == null ? OptionalDouble.empty() : OptionalDouble.of(team), 35));
    }

    @Nested
    @DisplayName("admission")
    class Admit {

        @Test
        @DisplayName("without ceilings everything the tenant admits is admitted, and no counter is read")
        void noCeilings() {
            store.add(SubjectKind.USER, USER, TODAY, 1_000.0, TODAY - 34);
            Admission admission = gate.admit(OWNER, 50.0);
            assertTrue(admission.admitted());
            assertNull(admission.refusal());
            assertNull(admission.message());
            assertEquals(50.0, admission.estimateUsd());
        }

        @Test
        @DisplayName("the user's daily ceiling refuses with the spend so far and the ceiling")
        void userCeilingRefusesWithBothNumbers() {
            ceilings(5.0, null);
            store.add(SubjectKind.USER, USER, TODAY, 4.0, TODAY - 34);

            Admission admission = gate.admit(OWNER, 1.5);

            assertFalse(admission.admitted());
            assertEquals(Refusal.USER_DAILY_CEILING, admission.refusal());
            assertEquals(4.0, admission.spentUsd(), 1e-12);
            assertEquals(5.0, admission.ceilingUsd(), 1e-12);
            assertEquals(1.5, admission.estimateUsd(), 1e-12);
            assertTrue(admission.message().contains("$4.00") && admission.message().contains("$5.00") && admission.message().contains("$1.50"),
                    admission.message());
            assertFalse(admission.message().contains(USER), "no user id in a message a model may read");
        }

        @Test
        @DisplayName("an estimate that fits under the ceiling is admitted; one that reaches past it is not")
        void estimateAgainstTheCeiling() {
            ceilings(5.0, null);
            store.add(SubjectKind.USER, USER, TODAY, 4.0, TODAY - 34);
            assertTrue(gate.admit(OWNER, 1.0).admitted(), "4 + 1 = 5 is not over 5");
            assertFalse(gate.admit(OWNER, 1.01).admitted());
        }

        @Test
        @DisplayName("an unpriced call (estimate 0) passes a ceiling not yet reached and is refused once it is reached")
        void unpricedEstimate() {
            ceilings(5.0, null);
            store.add(SubjectKind.USER, USER, TODAY, 4.99, TODAY - 34);
            assertTrue(gate.admit(OWNER, 0.0).admitted());
            assertTrue(gate.admit(OWNER, Double.NaN).admitted(), "a non-finite estimate counts as 0");
            store.add(SubjectKind.USER, USER, TODAY, 0.01, TODAY - 34);
            Admission reached = gate.admit(OWNER, 0.0);
            assertFalse(reached.admitted());
            assertEquals(Refusal.USER_DAILY_CEILING, reached.refusal());
        }

        @Test
        @DisplayName("a ceiling of 0 refuses all document work")
        void zeroCeiling() {
            ceilings(0.0, null);
            assertFalse(gate.admit(OWNER, 0.0).admitted());
        }

        @Test
        @DisplayName("the team's daily ceiling refuses when the user's admits")
        void teamCeilingRefuses() {
            ceilings(100.0, 10.0);
            store.add(SubjectKind.TEAM, TEAM, TODAY, 9.5, TODAY - 34);

            Admission admission = gate.admit(OWNER, 1.0);

            assertEquals(Refusal.TEAM_DAILY_CEILING, admission.refusal());
            assertEquals(9.5, admission.spentUsd(), 1e-12);
            assertEquals(10.0, admission.ceilingUsd(), 1e-12);
            assertTrue(admission.message().contains("this team"), admission.message());
            assertFalse(admission.message().contains(TEAM), "no team path in the message");
        }

        @Test
        @DisplayName("order: the tenant budget refuses before the daily ceilings are read")
        void tenantFirst() {
            ceilings(5.0, 5.0);
            store.add(SubjectKind.USER, USER, TODAY, 10.0, TODAY - 34);
            when(tenants.checkCostBudget(anyString(), anyDouble())).thenReturn(QuotaCheckResult.denied("over"));

            Admission admission = gate.admit(OWNER, 1.0);

            assertEquals(Refusal.TENANT_BUDGET, admission.refusal());
            verify(tenants).checkCostBudget("default", 1.0);
        }

        @Test
        @DisplayName("order: the user's ceiling is reported before the team's when both are reached")
        void userBeforeTeam() {
            ceilings(5.0, 5.0);
            store.add(SubjectKind.USER, USER, TODAY, 5.0, TODAY - 34);
            store.add(SubjectKind.TEAM, TEAM, TODAY, 5.0, TODAY - 34);
            assertEquals(Refusal.USER_DAILY_CEILING, gate.admit(OWNER, 0.0).refusal());
        }

        @Test
        @DisplayName("the owner's tenant is the one asked; null means the default tenant")
        void ownersTenant() {
            gate.admit(new SpendOwner("k", USER, null, "tenant-b"), 2.0);
            verify(tenants).checkCostBudget("tenant-b", 2.0);
            verify(tenants, never()).checkCostBudget(eq("default"), anyDouble());
        }

        @Test
        @DisplayName("fails closed: an unreadable tenant budget refuses")
        void tenantUnavailable() {
            when(tenants.checkCostBudget(anyString(), anyDouble())).thenReturn(QuotaCheckResult.unavailable("down"));
            assertEquals(Refusal.ACCOUNTING_UNAVAILABLE, gate.admit(OWNER, 1.0).refusal());
            when(tenants.checkCostBudget(anyString(), anyDouble())).thenThrow(new IllegalStateException("down"));
            assertEquals(Refusal.ACCOUNTING_UNAVAILABLE, gate.admit(OWNER, 1.0).refusal());
        }

        @Test
        @DisplayName("fails closed: a malformed ceiling property refuses instead of throwing")
        void malformedLimits() {
            var broken = new DocumentSpendGate(tenants, store, () -> {
                throw new IllegalArgumentException("SRCFG00029: Expected a double value");
            }, Clock.fixed(NOON, ZoneOffset.UTC));
            Admission admission = assertDoesNotThrow(() -> broken.admit(OWNER, 1.0));
            assertEquals(Refusal.ACCOUNTING_UNAVAILABLE, admission.refusal());
        }

        @Test
        @DisplayName("fails closed: an unreadable daily counter refuses, but only when a ceiling needs it")
        void counterUnavailable() {
            IDocumentSpendStore broken = mock(IDocumentSpendStore.class);
            when(broken.spent(any(), anyString(), anyLong()))
                    .thenThrow(new DocumentSpendStoreException("down", null));
            var brokenGate = new DocumentSpendGate(tenants, broken, limits::get, Clock.fixed(NOON, ZoneOffset.UTC));
            assertTrue(brokenGate.admit(OWNER, 1.0).admitted(), "no ceiling, no read");
            ceilings(5.0, null);
            Admission admission = brokenGate.admit(OWNER, 1.0);
            assertEquals(Refusal.ACCOUNTING_UNAVAILABLE, admission.refusal());
            assertEquals(5.0, admission.ceilingUsd(), 1e-12);
        }

        @Test
        @DisplayName("an owner without user or team is refused while a daily ceiling is set, and checked against the tenant only when none is")
        void ownerWithoutSubjects() {
            ceilings(null, 100.0);
            Admission subjectless = gate.admit(new SpendOwner("conv-1", null, " ", null), 1.0);
            assertFalse(subjectless.admitted());
            assertEquals(Refusal.NO_ACCOUNTABLE_SUBJECT, subjectless.refusal());
            assertEquals(Refusal.NO_ACCOUNTABLE_SUBJECT, gate.admit(null, 1.0).refusal());

            ceilings(null, null);
            assertTrue(gate.admit(new SpendOwner("conv-1", null, " ", null), 1.0).admitted());
            assertTrue(gate.admit(null, 1.0).admitted());
        }

        @Test
        @DisplayName("an owner with only a user or only a team is bounded by that subject's ceiling")
        void ownerWithOneSubject() {
            SpendOwner teamOnly = new SpendOwner("k", null, TEAM, null);
            SpendOwner userOnly = new SpendOwner("k", USER, null, null);

            ceilings(null, 5.0);
            assertTrue(gate.admit(teamOnly, 1.0).admitted());
            Admission overTheTeams = gate.admit(teamOnly, 6.0);
            assertFalse(overTheTeams.admitted());
            assertEquals(Refusal.TEAM_DAILY_CEILING, overTheTeams.refusal());
            gate.record(teamOnly, 5.0);
            assertEquals(Refusal.TEAM_DAILY_CEILING, gate.admit(teamOnly, 0.0).refusal(), "the team's counter was charged");

            ceilings(5.0, null);
            assertTrue(gate.admit(userOnly, 1.0).admitted());
            Admission overTheUsers = gate.admit(userOnly, 6.0);
            assertFalse(overTheUsers.admitted());
            assertEquals(Refusal.USER_DAILY_CEILING, overTheUsers.refusal());
            gate.record(userOnly, 5.0);
            assertEquals(Refusal.USER_DAILY_CEILING, gate.admit(userOnly, 0.0).refusal(), "the user's counter was charged");

            // A ceiling for the subject an owner does not have does not apply to it.
            assertTrue(gate.admit(teamOnly, 1.0).admitted());
            ceilings(null, 5.0);
            assertTrue(gate.admit(userOnly, 1.0).admitted());
        }

        @Test
        @DisplayName("the day is the UTC day: yesterday's spend no longer counts after midnight UTC")
        void utcRollover() {
            ceilings(5.0, null);
            now.set(Instant.parse("2026-11-22T23:59:59Z"));
            gate.record(OWNER, 5.0);
            assertFalse(gate.admit(OWNER, 0.0).admitted());

            now.set(Instant.parse("2026-11-23T00:00:00Z"));
            assertTrue(gate.admit(OWNER, 0.0).admitted(), "a new UTC day starts at 0");
            assertEquals(5.0, store.spent(SubjectKind.USER, USER, TODAY), 1e-12);
        }
    }

    @Nested
    @DisplayName("the tenant's hard ceiling, with cost reservations on")
    class HardCeiling {

        private final TenantCostHolds holds = new TenantCostHolds();

        @BeforeEach
        void reservationsOn() {
            when(tenants.costReservationEnabled()).thenReturn(true);
        }

        private void holdGranted() {
            when(tenants.holdForCall(eq("default"), eq(holds), anyDouble())).thenAnswer(invocation -> {
                holds.add(7L, invocation.getArgument(2, Double.class));
                return QuotaCheckResult.OK;
            });
        }

        @Test
        @DisplayName("admission holds the estimate instead of reading the budget, and the caller keeps the hold")
        void holdsTheEstimate() {
            holdGranted();

            assertTrue(gate.admit(OWNER, 2.0, holds).admitted());

            assertEquals(2.0, holds.heldUsd(), 1e-12);
            verify(tenants, never()).checkCostBudget(anyString(), anyDouble());
        }

        @Test
        @DisplayName("a hold refused by the hard ceiling refuses the work")
        void holdRefused() {
            when(tenants.holdForCall(eq("default"), eq(holds), anyDouble())).thenReturn(QuotaCheckResult.denied("over"));

            assertEquals(Refusal.TENANT_BUDGET, gate.admit(OWNER, 2.0, holds).refusal());
            assertEquals(0.0, holds.heldUsd(), 1e-12);
        }

        @Test
        @DisplayName("a daily ceiling that refuses after the hold gives the hold back")
        void dailyRefusalGivesTheHoldBack() {
            holdGranted();
            ceilings(1.0, null);

            assertEquals(Refusal.USER_DAILY_CEILING, gate.admit(OWNER, 2.0, holds).refusal());

            verify(tenants).shrinkHolds("default", holds, 0.0);
        }

        @Test
        @DisplayName("nothing to hold (no enabled budget, a zero estimate): the read-only budget check still runs")
        void nothingHeldFallsBackToTheReadOnlyCheck() {
            when(tenants.holdForCall(eq("default"), eq(holds), anyDouble())).thenReturn(QuotaCheckResult.OK);
            when(tenants.checkCostBudget(anyString(), anyDouble())).thenReturn(QuotaCheckResult.denied("over"));

            assertEquals(Refusal.TENANT_BUDGET, gate.admit(OWNER, 0.0, holds).refusal());
        }

        @Test
        @DisplayName("without holds, or with reservations off, admission is the read-only check")
        void preFlightOnly() {
            gate.admit(OWNER, 2.0);
            when(tenants.costReservationEnabled()).thenReturn(false);
            gate.admit(OWNER, 2.0, holds);

            verify(tenants, never()).holdForCall(anyString(), any(), anyDouble());
            verify(tenants, times(2)).checkCostBudget("default", 2.0);
        }

        @Test
        @DisplayName("the holds are given back through the owner's tenant once the work is charged")
        void release() {
            gate.releaseHolds(new SpendOwner("k", USER, null, "tenant-b"), holds);

            verify(tenants).releaseHolds("tenant-b", holds);
        }
    }

    @Nested
    @DisplayName("recording")
    class Record {

        @Test
        @DisplayName("one charge adds to the user's and the team's bucket for today")
        void addsToBothBuckets() {
            gate.record(OWNER, 0.75);
            gate.record(OWNER, 0.25);
            assertEquals(1.0, store.spent(SubjectKind.USER, USER, TODAY), 1e-12);
            assertEquals(1.0, store.spent(SubjectKind.TEAM, TEAM, TODAY), 1e-12);
            assertEquals(2L, store.findBySubject(SubjectKind.USER, USER, 1).getFirst().calls());
        }

        @Test
        @DisplayName("a recorded charge is what the next admission sees")
        void recordThenAdmit() {
            ceilings(1.0, null);
            gate.record(OWNER, 1.0);
            assertEquals(Refusal.USER_DAILY_CEILING, gate.admit(OWNER, 0.0).refusal());
        }

        @Test
        @DisplayName("the retention reaches the store: buckets older than retention-days are deleted on write")
        void retention() {
            store.add(SubjectKind.USER, USER, TODAY - 35, 1.0, TODAY - 70);
            store.add(SubjectKind.USER, USER, TODAY - 34, 1.0, TODAY - 70);
            gate.record(OWNER, 1.0);
            assertEquals(0.0, store.spent(SubjectKind.USER, USER, TODAY - 35), "35 days ago is outside 35 retained days");
            assertEquals(1.0, store.spent(SubjectKind.USER, USER, TODAY - 34), 1e-12);
        }

        @Test
        @DisplayName("never throws: a store failure is logged and the work carries on")
        void storeFailureIsSwallowed() {
            IDocumentSpendStore broken = mock(IDocumentSpendStore.class);
            when(broken.addOnce(anyString(), any(), anyString(), anyLong(), anyDouble(),
                    anyLong())).thenThrow(new DocumentSpendStoreException("down", null));
            var brokenGate = new DocumentSpendGate(tenants, broken, limits::get, Clock.fixed(NOON, ZoneOffset.UTC));
            assertDoesNotThrow(() -> brokenGate.record(OWNER, 1.0));
            verify(broken).addOnce(anyString(), eq(SubjectKind.USER), eq(USER), eq(TODAY), eq(1.0), eq(TODAY - 34));
            verify(broken).addOnce(anyString(), eq(SubjectKind.TEAM), eq(TEAM), eq(TODAY), eq(1.0), eq(TODAY - 34));
        }

        @Test
        @DisplayName("a malformed retention property still records, with the default retention")
        void malformedRetention() {
            var broken = new DocumentSpendGate(tenants, store, () -> {
                throw new IllegalArgumentException("SRCFG00029: Expected an integer value");
            }, Clock.fixed(NOON, ZoneOffset.UTC));
            store.add(SubjectKind.USER, USER, TODAY - 35, 1.0, TODAY - 70);
            assertDoesNotThrow(() -> broken.record(OWNER, 2.0));
            assertEquals(2.0, store.spent(SubjectKind.USER, USER, TODAY), 1e-12);
            assertEquals(0.0, store.spent(SubjectKind.USER, USER, TODAY - 35), "35 days, the default");
        }

        @Test
        @DisplayName("an owner without user or team records nothing")
        void nothingToRecord() {
            gate.record(new SpendOwner("conv-1", null, "", null), 1.0);
            gate.record(null, 1.0);
            assertTrue(store.findBySubject(SubjectKind.USER, USER, 10).isEmpty());
        }
    }

    @Test
    @DisplayName("amounts in messages keep small figures readable")
    void formatting() {
        assertEquals("$0.00", DocumentSpendGate.usd(0.0));
        assertEquals("$0.0042", DocumentSpendGate.usd(0.0042));
        assertEquals("$12.35", DocumentSpendGate.usd(12.346));
    }
}
