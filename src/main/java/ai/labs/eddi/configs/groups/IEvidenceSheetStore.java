/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.datastore.IResourceStore;

import java.util.List;

/**
 * Store for {@link EvidenceSheet}s: runtime documents in their own collection,
 * on the same single-version, DB-agnostic shape as
 * {@link ISharedArtifactStore}.
 */
public interface IEvidenceSheetStore {

    /**
     * Persists a new sheet and assigns its id.
     */
    String create(EvidenceSheet sheet) throws IResourceStore.ResourceStoreException;

    EvidenceSheet read(String id) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    /**
     * Persists {@code sheet} only if the stored document's {@code revision} still
     * equals {@code expectedRevision}.
     *
     * @throws IResourceStore.ResourceModifiedException
     *             lost the race - re-read and retry
     * @throws SheetGoneException
     *             the sheet was deleted concurrently
     */
    void updateIfRevision(EvidenceSheet sheet, long expectedRevision)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException;

    void delete(String id) throws IResourceStore.ResourceStoreException;

    /**
     * The sheets one group owns, oldest first, at most
     * {@code EvidenceSheet.MAX_SHEETS_PER_GROUP} plus a small overshoot. Throws
     * rather than leaving out a sheet that cannot be read.
     */
    List<EvidenceSheet> listByOwnerGroupId(String ownerGroupId) throws IResourceStore.ResourceStoreException;

    /**
     * Cascade delete for a permanently deleted group.
     *
     * @return how many sheets were removed
     * @throws IResourceStore.ResourceStoreException
     *             sheets of the group remain
     */
    long deleteByOwnerGroupId(String ownerGroupId) throws IResourceStore.ResourceStoreException;

    /**
     * GDPR erasure: permanently removes every sheet whose {@code createdBy} is
     * {@code userId}. Throws rather than reporting a partial erasure as success.
     */
    long deleteAllForUser(String userId) throws IResourceStore.ResourceStoreException;

    /**
     * GDPR export: the sheets created by {@code userId}, newest first, at most
     * {@code limit}.
     */
    List<EvidenceSheet> listAllForUser(String userId, int limit) throws IResourceStore.ResourceStoreException;

    /** Unchecked "deleted concurrently", as for shared artifacts. */
    class SheetGoneException extends RuntimeException {
        public SheetGoneException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
