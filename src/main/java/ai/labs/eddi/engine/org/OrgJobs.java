/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import java.util.Objects;
import java.util.concurrent.Callable;

/**
 * The org binding of a background entry point: a {@code @Scheduled} job, a
 * startup observer, a migration, a deployment the cluster asked for (plan
 * §7.4).
 * <p>
 * These run on threads no request bound. Their items carry no {@code orgId}
 * until the stamping package, so they cannot bind per item yet. Instead:
 * <ul>
 * <li><b>Single mode</b> binds the default org, which owns every record. Org
 * data read here is therefore bound rather than read through the unbound
 * fallback.</li>
 * <li><b>Multi mode</b> enters {@link OrgScope#platform} under {@code reason}.
 * There, {@link OrgContext#require()} throws until the entry point binds each
 * item's org with {@link OrgContext#runAs}, so a job that has not been
 * converted fails closed instead of reading one org's data as another's.</li>
 * </ul>
 * Entry points use this rather than binding {@link OrgId#DEFAULT} themselves,
 * so the conversion to per-item binding has one place to change.
 * {@code OrgEntryPointBindingTest} checks that every {@code @Scheduled} method
 * and every {@code StartupEvent} observer goes through it.
 */
public final class OrgJobs {

    private OrgJobs() {
    }

    /**
     * Runs {@code work} as the background entry point {@code reason}.
     *
     * @param reason
     *            a fixed name such as {@code "job:SchedulePollerService.poll"}; it
     *            is the platform-scope metric tag in multi mode, so never include
     *            ids
     */
    public static void run(String reason, Runnable work) {
        Objects.requireNonNull(work, "work");
        requireReason(reason);
        if (OrgContext.mode() == OrgMode.SINGLE) {
            OrgContext.runAs(OrgId.DEFAULT, work);
        } else {
            OrgScope.runPlatform(reason, work);
        }
    }

    /** {@link #run} for work that returns a value or throws a checked exception. */
    public static <T> T call(String reason, Callable<T> work) throws Exception {
        Objects.requireNonNull(work, "work");
        requireReason(reason);
        if (OrgContext.mode() == OrgMode.SINGLE) {
            return OrgContext.callAs(OrgId.DEFAULT, work);
        }
        return OrgScope.platform(reason, work);
    }

    private static void requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("a background entry point needs a reason");
        }
    }
}
