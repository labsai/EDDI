/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

/** {@link WatchStateStoreContract} against {@link InMemoryWatchStateStore}. */
class InMemoryWatchStateStoreContractTest implements WatchStateStoreContract {

    private final InMemoryWatchStateStore store = new InMemoryWatchStateStore();

    @Override
    public IWatchStateStore store() {
        return store;
    }

    /** One fake is one node; the second is the same object. */
    @Override
    public IWatchStateStore otherStore() {
        return store;
    }

    @Override
    public void clear() {
        store.clear();
    }
}
