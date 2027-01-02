/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

class InMemoryEvidenceSheetStoreTest extends EvidenceSheetStoreContract {

    private final InMemoryEvidenceSheetStore store = new InMemoryEvidenceSheetStore();

    @Override
    protected IEvidenceSheetStore store() {
        return store;
    }
}
