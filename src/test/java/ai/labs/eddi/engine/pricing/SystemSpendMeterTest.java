/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.llm.pricing.PriceOverride;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doubleThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Group machinery spend: ledger, tenant charge and sinks, without double
 * counting.
 */
class SystemSpendMeterTest {

    private final List<SpendEvent> events = new ArrayList<>();
    private TenantQuotaService quota;
    private GroupConversation gc;
    private SpendOutbox outbox;

    @BeforeEach
    void setUp() {
        quota = mock(TenantQuotaService.class);
        when(quota.getDefaultTenantId()).thenReturn("default");
        when(quota.recordCostOnce(anyString(), anyString(), any(), anyDouble())).thenReturn(CostPosting.RECORDED);
        when(quota.checkCostBudget(anyString(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        outbox = new SpendOutbox(quota, null, new SpendSinks(List.of(events::add)), null, Clock.systemUTC());
        SystemSpendMeter.install(new SystemSpendMeter(quota, outbox, null));
        gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("team-a");
    }

    @AfterEach
    void tearDown() {
        SystemSpendMeter.install(null);
    }

    private static Map<String, Object> usage(int in, int out) {
        return Map.of("inputTokens", in, "outputTokens", out);
    }

    @Test
    void aWindowSummaryIsChargedToTheTenantAndTheLedger() {
        double cost = SystemSpendMeter.charge(gc, "system:summarizer:full:10", PriceOverride.of(1.0, 2.0), usage(1_000_000, 500_000), "w");
        assertEquals(2.0, cost, 1e-12);
        assertEquals(2.0, gc.getMemberCosts().get("system:summarizer:full:10"), 1e-12);
        verify(quota).recordCostOnce(eq("default"), anyString(), any(), eq(2.0));
        assertEquals(1, events.size());
        assertEquals("team-a", events.getFirst().groupId());
        assertEquals(SpendEvent.Kind.GROUP_SYSTEM, events.getFirst().kind());
    }

    @Test
    void anUnavailableQuotaStoreShowsNoSpendEventButTheLedgerKeepsTheCost() {
        when(quota.recordCostOnce(anyString(), anyString(), any(), anyDouble())).thenReturn(CostPosting.UNAVAILABLE);

        SystemSpendMeter.charge(gc, "system:summarizer:full:10", PriceOverride.of(1.0, 2.0), usage(1_000_000, 500_000), "w");

        assertEquals(0, events.size(), "the tenant counter did not take the charge, so no sink sees it");
        assertEquals(2.0, gc.getMemberCosts().get("system:summarizer:full:10"), 1e-12);
    }

    @Test
    void aCarriedChargeIsReportedUnderTheGroupThatIncurredIt() {
        when(quota.recordCostOnce(anyString(), anyString(), any(), anyDouble())).thenReturn(CostPosting.UNAVAILABLE, CostPosting.RECORDED);
        var other = new GroupConversation();
        other.setId("gc-2");
        other.setGroupId("team-b");

        SystemSpendMeter.charge(gc, "system:summarizer:full:10", PriceOverride.of(1.0, 2.0), usage(1_000_000, 500_000), "w");
        outbox.sweep();
        SystemSpendMeter.charge(other, "system:summarizer:full:10", PriceOverride.of(1.0, 2.0), usage(1_000_000, 0), "w");

        verify(quota, times(2)).recordCostOnce(eq("default"), anyString(), any(), eq(2.0));
        assertEquals(2, events.size());
        assertEquals("team-a", events.get(0).groupId());
        assertEquals(2.0, events.get(0).usd(), 1e-12);
        assertEquals(500_000, events.get(0).outputTokens());
        assertEquals("team-b", events.get(1).groupId());
        assertEquals(1.0, events.get(1).usd(), 1e-12);
        assertEquals(0, events.get(1).outputTokens());
    }

    @Test
    void aChargeTheStoreCouldNotTakeIsCarriedAndTheTenantThenSeesTheFullAmount() {
        when(quota.recordCostOnce(anyString(), anyString(), any(), anyDouble())).thenReturn(CostPosting.UNAVAILABLE, CostPosting.RECORDED);

        SystemSpendMeter.charge(gc, "system:summarizer:full:10", PriceOverride.of(1.0, 2.0), usage(1_000_000, 500_000), "w");
        assertEquals(0, events.size());
        outbox.sweep();
        SystemSpendMeter.charge(gc, "system:summarizer:full:20", PriceOverride.of(1.0, 2.0), usage(1_000_000, 0), "w");

        var ids = ArgumentCaptor.forClass(String.class);
        verify(quota, times(2)).recordCostOnce(eq("default"), ids.capture(), any(), eq(2.0));
        assertEquals(1, Set.copyOf(ids.getAllValues()).size(), "retried under its own id, so a counter that had taken it ignores the retry");
        var newId = ArgumentCaptor.forClass(String.class);
        verify(quota).recordCostOnce(eq("default"), newId.capture(), any(), eq(1.0));
        assertNotEquals(ids.getValue(), newId.getValue(), "another charge has another id");
        assertEquals(2, events.size(), "one event per charge, each with its own amount");
        assertEquals(2.0, events.get(0).usd(), 1e-12, "the carried $2");
        assertEquals(1.0, events.get(1).usd(), 1e-12, "the new $1");
    }

    @Test
    void aReRunOfTheSameOperationChargesOnlyTheIncrease() {
        SystemSpendMeter.charge(gc, "k", PriceOverride.of(1.0, null), usage(1_000_000, 0), "w");
        SystemSpendMeter.charge(gc, "k", PriceOverride.of(1.0, null), usage(1_000_000, 0), "w");
        SystemSpendMeter.charge(gc, "k", PriceOverride.of(1.0, null), usage(1_500_000, 0), "w");
        verify(quota).recordCostOnce(eq("default"), anyString(), any(), eq(1.0));
        verify(quota).recordCostOnce(eq("default"), anyString(), any(), doubleThat(d -> Math.abs(d - 0.5) < 1e-12));
        var ids = ArgumentCaptor.forClass(String.class);
        verify(quota, times(2)).recordCostOnce(any(), ids.capture(), any(), anyDouble());
        assertEquals(2, Set.copyOf(ids.getAllValues()).size(), "the increase is a charge of its own");
        assertEquals(2, events.size());
    }

    @Test
    void anUnpricedCallChargesNothing() {
        assertEquals(0.0, SystemSpendMeter.charge(gc, "k", PriceOverride.NONE, usage(10, 10), "w"));
        verify(quota, never()).recordCostOnce(any(), any(), any(), anyDouble());
    }

    @Test
    void admissionFollowsTheTenantBudgetAndFailsClosed() {
        assertTrue(SystemSpendMeter.admit());
        when(quota.checkCostBudget(anyString(), anyDouble())).thenReturn(QuotaCheckResult.denied("over"));
        assertFalse(SystemSpendMeter.admit());
        when(quota.checkCostBudget(anyString(), anyDouble())).thenThrow(new IllegalStateException("down"));
        assertFalse(SystemSpendMeter.admit());
        SystemSpendMeter.install(null);
        assertTrue(SystemSpendMeter.admit(), "without a meter nothing is gated, as before");
    }
}
