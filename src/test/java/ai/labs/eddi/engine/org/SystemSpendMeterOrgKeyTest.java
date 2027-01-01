/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import ai.labs.eddi.engine.pricing.SpendOwner;
import ai.labs.eddi.engine.pricing.SpendSinks;
import ai.labs.eddi.engine.pricing.SystemSpendMeter;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.llm.pricing.PriceOverride;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The meter charges the key the document spend gate admitted against: an owner
 * with no explicit tenant resolves to the bound org's quota key in multi mode,
 * never the deployment default.
 */
@DisplayName("SystemSpendMeter — org quota key for an owner without a tenant")
class SystemSpendMeterOrgKeyTest {

    @AfterEach
    void reset() {
        SystemSpendMeter.install(null);
        OrgContext.configure(OrgMode.SINGLE, OrgContextObserver.NONE);
    }

    @Test
    @DisplayName("multi mode charges the bound org, not the deployment default")
    void multiModeChargesTheBoundOrg() {
        TenantQuotaService quota = mock(TenantQuotaService.class);
        when(quota.getDefaultTenantId()).thenReturn("default");
        when(quota.recordCostOnce(anyString(), anyString(), any(), anyDouble())).thenReturn(CostPosting.RECORDED);
        SystemSpendMeter.install(new SystemSpendMeter(quota, new SpendSinks(List.of(event -> {
        }))));
        OrgContext.configure(OrgMode.MULTI, null);
        SpendOwner noTenant = new SpendOwner(null, "5f9a1c2b3d4e5f6a7b8c9d0e", null, null);

        OrgContext.runAs(OrgId.of("acme"), () -> SystemSpendMeter.charge(noTenant, "sum:leaf:org", PriceOverride.of(1.0, 2.0),
                Map.of("inputTokens", 1_000_000, "outputTokens", 500_000), "summary:leaf"));

        verify(quota).recordCostOnce(eq("acme"), anyString(), any(), eq(2.0));
        verify(quota, never()).recordCostOnce(eq("default"), anyString(), any(), anyDouble());
    }

    @Test
    @DisplayName("single mode still charges the configured default")
    void singleModeChargesTheDefault() {
        TenantQuotaService quota = mock(TenantQuotaService.class);
        when(quota.getDefaultTenantId()).thenReturn("default");
        when(quota.recordCostOnce(anyString(), anyString(), any(), anyDouble())).thenReturn(CostPosting.RECORDED);
        SystemSpendMeter.install(new SystemSpendMeter(quota, new SpendSinks(List.of(event -> {
        }))));
        SpendOwner noTenant = new SpendOwner(null, "5f9a1c2b3d4e5f6a7b8c9d0e", null, null);

        OrgContext.runAs(OrgId.DEFAULT, () -> SystemSpendMeter.charge(noTenant, "sum:leaf:one", PriceOverride.of(1.0, 2.0),
                Map.of("inputTokens", 1_000_000, "outputTokens", 500_000), "summary:leaf"));

        verify(quota).recordCostOnce(eq("default"), anyString(), any(), eq(2.0));
    }
}
