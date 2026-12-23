/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import ai.labs.eddi.engine.pricing.SpendCharge.Target;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What every {@link ISpendOutboxStore} does; each test drains the store. */
public interface SpendOutboxStoreContract {

    Instant T0 = Instant.parse("2026-12-23T10:00:00Z");

    ISpendOutboxStore store();

    static SpendCharge tenantCharge(String user, Instant at) {
        return new SpendCharge(SpendCharge.newId(), Target.TENANT_MONTH, "tenant-a", 20_810L, at, 1.25, 0, SpendEvent.Kind.DOCUMENT, user, "g", "gc",
                "bridge", 2, 30L, 40L);
    }

    private void drain() {
        while (true) {
            var next = store().claimNext(Instant.parse("2099-01-01T00:00:00Z"), Instant.parse("2099-01-02T00:00:00Z"));
            if (next.isEmpty()) {
                return;
            }
            store().settle(next.get().id());
        }
    }

    @Test
    @DisplayName("a charge comes back exactly as stored, nulls included, and a second add of its id changes nothing, whatever it carries")
    default void roundTrip() {
        drain();
        SpendCharge full = tenantCharge("u-1", T0);
        SpendCharge bare = new SpendCharge(SpendCharge.newId(), Target.TENANT_MONTH, null, 20_810L, T0.plusSeconds(1), 0.5, 0,
                SpendEvent.Kind.GROUP_SYSTEM, null, null, null, null, 0, 0L, 0L);
        store().add(full);
        store().add(new SpendCharge(full.id(), Target.TENANT_MONTH, "tenant-b", 20_811L, T0.plusSeconds(5), 9.0, 0, SpendEvent.Kind.GROUP_SYSTEM,
                "u-2", null, null, "other", 0, 0L, 0L));
        store().add(bare);

        assertEquals(full, store().claimNext(T0, T0.plusSeconds(60)).orElseThrow(), "oldest first");
        assertEquals(bare, store().claimNext(T0, T0.plusSeconds(60)).orElseThrow());
        assertTrue(store().claimNext(T0, T0.plusSeconds(60)).isEmpty());
    }

    @Test
    @DisplayName("a claimed charge is leased: hidden until the lease ends, then due again")
    default void leases() {
        drain();
        SpendCharge charge = tenantCharge("u-1", T0);
        store().add(charge);
        assertTrue(store().claimNext(T0, T0.plusSeconds(120)).isPresent());
        store().add(charge); // must not make it due again
        assertTrue(store().claimNext(T0.plusSeconds(119), T0.plusSeconds(300)).isEmpty());
        assertEquals(charge, store().claimNext(T0.plusSeconds(120), T0.plusSeconds(300)).orElseThrow());
    }

    @Test
    @DisplayName("erasing one charge deletes a daily one and strips the user from a tenant's; other charges stay")
    default void eraseCharge() {
        drain();
        SpendCharge tenant = tenantCharge("u-1", T0);
        SpendCharge daily = SpendCharge.daily(Target.USER_DAY, "u-1", 20_810L, T0.plusSeconds(1), 0.25, 35);
        SpendCharge other = tenantCharge("u-1", T0.plusSeconds(2));
        List.of(tenant, daily, other).forEach(store()::add);

        store().eraseCharge(tenant.id());
        store().eraseCharge(daily.id());
        store().eraseCharge("no-such-charge");

        assertEquals(List.of(other), store().findByUser("u-1", 10));
        assertEquals(tenant.withoutUser(), store().claimNext(T0, T0.plusSeconds(60)).orElseThrow());
        assertEquals(other, store().claimNext(T0, T0.plusSeconds(60)).orElseThrow());
        assertTrue(store().claimNext(T0, T0.plusSeconds(60)).isEmpty());
    }

    @Test
    @DisplayName("only one caller settles a charge")
    default void settlesOnce() {
        SpendCharge charge = tenantCharge("u-1", T0);
        store().add(charge);
        assertTrue(store().settle(charge.id()));
        assertFalse(store().settle(charge.id()));
    }

    @Test
    @DisplayName("erasure deletes the user's daily charges and keeps their tenant charges without the user")
    default void erasure() {
        drain();
        String user = "user-" + UUID.randomUUID();
        SpendCharge tenant = tenantCharge(user, T0);
        SpendCharge daily = SpendCharge.daily(Target.USER_DAY, user, 20_810L, T0.plusSeconds(1), 0.25, 35);
        SpendCharge other = tenantCharge("someone-else", T0.plusSeconds(2));
        List.of(tenant, daily, other).forEach(store()::add);
        assertEquals(List.of(tenant, daily), store().findByUser(user, 10));
        assertEquals(1, store().findByUser(user, 1).size());

        assertEquals(2L, store().eraseUser(user));

        assertTrue(store().findByUser(user, 10).isEmpty());
        SpendCharge kept = store().claimNext(T0, T0.plusSeconds(60)).orElseThrow();
        assertEquals(tenant.id(), kept.id());
        assertNull(kept.userId());
        assertEquals(1.25, kept.usd());
        assertEquals(other, store().claimNext(T0, T0.plusSeconds(60)).orElseThrow());
        assertTrue(store().claimNext(T0, T0.plusSeconds(60)).isEmpty(), "the daily charge is gone");
    }
}
