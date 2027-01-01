/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * One charge to one counter, bound to the period it was incurred in. The
 * {@code id} is what makes posting it idempotent: a counter takes a given id
 * once, however often and from whichever node it is posted.
 *
 * @param id
 *            unique per (charge, counter)
 * @param target
 *            the counter it belongs to
 * @param subject
 *            the tenant, user or team space charged; null only for a tenant
 *            charge whose default tenant could not be resolved yet
 * @param epochDay
 *            the UTC day of a daily charge; for a tenant charge the UTC day it
 *            was incurred on
 * @param incurredAt
 *            when the spend happened
 * @param usd
 *            the dollars; may be 0 for a daily charge (its call still counts)
 * @param retentionDays
 *            for a daily charge: how many days of buckets the store keeps
 * @param kind
 *            what incurred a tenant charge, for its {@link SpendEvent}
 * @param userId
 *            the user it is attributed to, or null
 * @param groupId
 *            the group, or null
 * @param groupConversationId
 *            the group conversation, or null
 * @param detail
 *            the event's label, or null
 * @param unpricedCalls
 *            for the event
 * @param inputTokens
 *            for the event
 * @param outputTokens
 *            for the event
 */
public record SpendCharge(String id, Target target, String subject, long epochDay, Instant incurredAt, double usd, int retentionDays,
        SpendEvent.Kind kind, String userId, String groupId, String groupConversationId, String detail, int unpricedCalls, long inputTokens,
        long outputTokens) {

    /** The counter a charge belongs to. */
    public enum Target {
        /** The tenant's monthly cost. */
        TENANT_MONTH,
        /** A user's daily document spend. */
        USER_DAY,
        /** A team space's daily document spend. */
        TEAM_DAY
    }

    /** A fresh charge id. */
    public static String newId() {
        return UUID.randomUUID().toString();
    }

    /** A daily document charge. */
    public static SpendCharge daily(Target target, String subject, long epochDay, Instant incurredAt, double usd, int retentionDays) {
        return new SpendCharge(newId(), target, subject, epochDay, incurredAt, usd, retentionDays, SpendEvent.Kind.DOCUMENT,
                target == Target.USER_DAY ? subject : null, null, null, null, 0, 0L, 0L);
    }

    /** The UTC month a tenant charge belongs to. */
    public YearMonth month() {
        return YearMonth.from(incurredAt.atZone(ZoneOffset.UTC));
    }

    /** This charge without its user (GDPR erasure of a tenant charge). */
    public SpendCharge withoutUser() {
        return new SpendCharge(id, target, subject, epochDay, incurredAt, usd, retentionDays, kind, null, groupId, groupConversationId, detail,
                unpricedCalls, inputTokens, outputTokens);
    }
}
