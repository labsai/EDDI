/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy.model;

import java.util.ArrayList;
import java.util.List;

/**
 * The body of {@code PUT /administration/quotas/{tenantId}}: a
 * {@link TenantQuota} whose fields can be told apart from absent.
 * <p>
 * The PUT replaces the whole quota. Read straight into {@link TenantQuota}, a
 * limit the body left out arrived as {@code 0}: one PUT that named only the
 * cost limit set {@code maxAgentsPerTenant} to 0 and every deployment in the
 * tenant was refused with a 429 (and a left-out {@code enabled} switched
 * enforcement off). Nothing can be inferred for an absent field &mdash; 0
 * blocks everything, -1 would lift a limit the admin may have meant to keep
 * &mdash; so every field is required and an absent one is refused with a 400
 * naming it. {@code tenantId} is optional: the path names the tenant.
 *
 * @see TenantQuota for what each field means
 */
public record TenantQuotaUpdate(String tenantId, Integer maxConversationsPerDay, Integer maxAgentsPerTenant, Integer maxApiCallsPerMinute,
        Double maxMonthlyCostUsd, Boolean enabled) {

    /** The update that writes exactly {@code quota}. */
    public static TenantQuotaUpdate of(TenantQuota quota) {
        return new TenantQuotaUpdate(quota.tenantId(), quota.maxConversationsPerDay(), quota.maxAgentsPerTenant(), quota.maxApiCallsPerMinute(),
                quota.maxMonthlyCostUsd(), quota.enabled());
    }

    /** The required fields this body left out, in declaration order. */
    public List<String> missingFields() {
        List<String> missing = new ArrayList<>();
        if (maxConversationsPerDay == null) {
            missing.add("maxConversationsPerDay");
        }
        if (maxAgentsPerTenant == null) {
            missing.add("maxAgentsPerTenant");
        }
        if (maxApiCallsPerMinute == null) {
            missing.add("maxApiCallsPerMinute");
        }
        if (maxMonthlyCostUsd == null) {
            missing.add("maxMonthlyCostUsd");
        }
        if (enabled == null) {
            missing.add("enabled");
        }
        return missing;
    }

    /**
     * The quota this update writes for {@code tenant}; call only when
     * {@link #missingFields()} is empty.
     */
    public TenantQuota toQuota(String tenant) {
        return new TenantQuota(tenant, maxConversationsPerDay, maxAgentsPerTenant, maxApiCallsPerMinute, maxMonthlyCostUsd, enabled);
    }
}
