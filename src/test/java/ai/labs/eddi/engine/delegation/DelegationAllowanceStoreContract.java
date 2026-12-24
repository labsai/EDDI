/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What every {@link IDelegationAllowanceStore} does. */
public interface DelegationAllowanceStoreContract {

    Instant T0 = Instant.parse("2026-12-23T10:00:00.123Z");

    IDelegationAllowanceStore store();

    private static String fresh() {
        return UUID.randomUUID().toString();
    }

    private static DelegationAllowance row(String parent, String caller, String callee) {
        return new DelegationAllowance(fresh(), parent, caller, 3, callee, 0.8, 0.0, false, null, null, T0);
    }

    @Test
    @DisplayName("a row comes back as stored, by caller, callee and parent")
    default void roundTrip() {
        String caller = fresh();
        String callee = fresh();
        String parent = fresh();
        DelegationAllowance bare = row(null, caller, null);
        DelegationAllowance full = new DelegationAllowance(fresh(), parent, fresh(), 7, callee, 0.5, 0.25, true, 0.4, null, T0);
        store().add(bare);
        store().add(full);
        assertEquals(List.of(bare), store().findByCaller(caller));
        assertEquals(List.of(full), store().findByCallee(callee));
        assertEquals(List.of(full), store().findByParent(parent));
        assertTrue(store().findByCaller(fresh()).isEmpty());
        assertEquals(Optional.of(full), store().find(full.id()));
        assertEquals(Optional.empty(), store().find(fresh()));
    }

    @Test
    @DisplayName("attach, let go, finish and settle change only their fields; a settled row keeps its amount")
    default void changes() {
        String caller = fresh();
        DelegationAllowance row = row(null, caller, null);
        store().add(row);
        store().attach(row.id(), "callee-1");
        store().letGo(row.id(), true, T0.plusSeconds(60));
        store().finish(row.id(), 0.2);
        store().finish(row.id(), 0.7);
        assertEquals(new DelegationAllowance(row.id(), null, caller, 3, "callee-1", 0.8, 0.0, true, 0.2, null, T0.plusSeconds(60)),
                store().findByCaller(caller).getFirst(), "the first finish stays");
        store().settle(row.id(), 0.1);
        DelegationAllowance settled = new DelegationAllowance(row.id(), null, caller, 3, null, 0.8, 0.0, true, 0.2, 0.1, T0.plusSeconds(60));
        assertEquals(settled, store().findByCaller(caller).getFirst());
        store().settle(row.id(), 0.9);
        store().finish(row.id(), 0.9);
        store().letGo(row.id(), false, T0);
        store().attach(row.id(), "callee-2");
        assertEquals(settled, store().findByCaller(caller).getFirst());
    }

    @Test
    @DisplayName("a deleted caller and callee are forgotten, on open and settled rows; the parent still finds the row")
    default void forgets() {
        for (boolean settled : List.of(false, true)) {
            String caller = fresh();
            String callee = fresh();
            String parent = fresh();
            DelegationAllowance row = row(parent, caller, callee);
            store().add(row);
            if (settled) {
                store().settle(row.id(), 0.6);
            }
            store().forgetCaller(row.id(), 0.3);
            store().forgetCallee(row.id());
            assertEquals(List.of(new DelegationAllowance(row.id(), parent, null, 3, null, 0.8, 0.3, false, null, settled ? 0.6 : null, T0)),
                    store().findByParent(parent));
            assertTrue(store().findByCaller(caller).isEmpty());
            assertTrue(store().findByCallee(callee).isEmpty());
        }
    }

    @Test
    @DisplayName("deleting by id; a missing row is not an error")
    default void deletes() {
        String caller = fresh();
        DelegationAllowance first = row(null, caller, null);
        DelegationAllowance other = row(null, caller, null);
        List.of(first, other).forEach(store()::add);
        store().delete(first.id());
        store().delete(first.id());
        store().settle(first.id(), 1.0);
        store().finish(first.id(), 1.0);
        store().forgetCaller(first.id(), 1.0);
        store().forgetCallee(first.id());
        assertEquals(List.of(other), store().findByCaller(caller));
    }
}
