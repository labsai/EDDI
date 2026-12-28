/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

/** {@link WatchItemLedgerContract} against {@link InMemoryWatchItemLedger}. */
class InMemoryWatchItemLedgerContractTest implements WatchItemLedgerContract {

    private final InMemoryWatchItemLedger store = new InMemoryWatchItemLedger();

    @Override
    public IWatchItemLedger ledger() {
        return store;
    }

    /** One fake is one node; the second is the same object. */
    @Override
    public IWatchItemLedger otherLedger() {
        return store;
    }

    @Override
    public void clear() {
        store.clear();
    }
}
