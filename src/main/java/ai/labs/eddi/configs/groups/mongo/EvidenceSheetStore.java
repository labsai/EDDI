/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.IEvidenceSheetStore;
import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * DB-agnostic store for {@link EvidenceSheet}s, on the same single-version
 * runtime-document shape as {@code SharedArtifactStore} (the {@code mongo}
 * package name is historic - backend-neutral via
 * {@link IResourceStorageFactory}). The CAS is on the numeric {@code revision}
 * field.
 */
@ApplicationScoped
public class EvidenceSheetStore implements IEvidenceSheetStore {

    private static final Logger LOGGER = Logger.getLogger(EvidenceSheetStore.class);

    private static final int SINGLE_VERSION = 1;

    /**
     * Both backends turn a String filter into an UNANCHORED regex — ids must be
     * validated before they are interpolated into one. Group ids are Mongo
     * ObjectIds or UUIDs on the two backends, both within this set.
     */
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9-]+");

    /** Same spin bound and rationale as {@code GroupConversationStore}. */
    private static final int MAX_ERASURE_PASSES = 1_000;

    private final IResourceStorage<EvidenceSheet> storage;

    @Inject
    public EvidenceSheetStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder) {
        this.storage = storageFactory.create("evidencesheets", documentBuilder, EvidenceSheet.class,
                "ownerGroupId", "createdBy");
    }

    @Override
    public String create(EvidenceSheet sheet) throws IResourceStore.ResourceStoreException {
        try {
            IResourceStorage.IResource<EvidenceSheet> resource = storage.newResource(sheet);
            storage.store(resource);
            String id = resource.getId();
            sheet.setId(id);
            return id;
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to create evidence sheet: " + e.getMessage(), e);
        }
    }

    @Override
    public EvidenceSheet read(String id) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        try {
            IResourceStorage.IResource<EvidenceSheet> resource = storage.read(id, SINGLE_VERSION);
            if (resource == null) {
                // Deliberately does not embed the caller-supplied id — reflected-value
                // sink, same rule as GroupConversationStore.read.
                throw new IResourceStore.ResourceNotFoundException("Evidence sheet not found.");
            }
            EvidenceSheet sheet = resource.getData();
            sheet.setId(id);
            return sheet;
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read evidence sheet: " + e.getMessage(), e);
        }
    }

    @Override
    public void updateIfRevision(EvidenceSheet sheet, long expectedRevision)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException {
        try {
            IResourceStorage.IResource<EvidenceSheet> resource = storage.newResource(sheet.getId(), SINGLE_VERSION, sheet);
            storage.storeIfFieldEquals(resource, "revision", expectedRevision);
        } catch (IResourceStore.ResourceNotFoundException e) {
            // Unchecked, so CAS call sites can tell "gone" (404) from a genuine
            // version conflict (409) — same shape as GroupConversationGoneException.
            throw new SheetGoneException("Evidence sheet no longer exists.", e);
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to update evidence sheet: " + e.getMessage(), e);
        }
    }

    @Override
    public void delete(String id) throws IResourceStore.ResourceStoreException {
        try {
            storage.removeAllPermanently(id);
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete evidence sheet: " + e.getMessage(), e);
        }
    }

    @Override
    public List<EvidenceSheet> listByOwnerGroupId(String ownerGroupId) throws IResourceStore.ResourceStoreException {
        if (ownerGroupId == null || !SAFE_ID.matcher(ownerGroupId).matches()) {
            return List.of();
        }
        try {
            var filter = new IResourceFilter.QueryFilters(
                    List.of(IResourceFilter.QueryFilter.exact("ownerGroupId", ownerGroupId)));
            var resourceIds = storage.findResources(
                    new IResourceFilter.QueryFilters[]{filter}, "createdAt", 0, IResourceStorage.MAX_RESULT_LIMIT);
            List<EvidenceSheet> sheets = new ArrayList<>();
            for (var resourceId : resourceIds) {
                try {
                    var resource = storage.read(resourceId.getId(), SINGLE_VERSION);
                    if (resource == null) {
                        continue;
                    }
                    EvidenceSheet sheet = resource.getData();
                    // The anchored regex only narrows; equality decides — same
                    // narrow-then-recheck rule as every other cross-document filter.
                    if (!ownerGroupId.equals(sheet.getOwnerGroupId())) {
                        continue;
                    }
                    sheet.setId(resourceId.getId());
                    sheets.add(sheet);
                } catch (IOException e) {
                    LOGGER.warnf("Skipping unreadable evidence sheet %s: %s", resourceId.getId(), e.getMessage());
                }
            }
            // findResources sorts DESC on both backends; the contract is oldest first.
            sheets.sort(Comparator.comparing(EvidenceSheet::getCreatedAt,
                    Comparator.nullsLast(Comparator.naturalOrder())));
            return sheets;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to list evidence sheets: " + e.getMessage(), e);
        }
    }

    @Override
    public long deleteByOwnerGroupId(String ownerGroupId) throws IResourceStore.ResourceStoreException {
        if (ownerGroupId == null || !SAFE_ID.matcher(ownerGroupId).matches()) {
            return 0;
        }
        long deleted = 0;
        var processed = new HashSet<String>();
        // The per-group cap keeps a team's sheets far below one
        // page, but the loop stays honest anyway: delete until a pass finds
        // nothing — with the same processed-set/no-progress guard as
        // deleteAllForUser, so a row removeAllPermanently cannot dislodge is
        // counted once and ends the loop instead of spinning it.
        for (int pass = 0; pass < MAX_ERASURE_PASSES; pass++) {
            List<EvidenceSheet> sheets = listByOwnerGroupId(ownerGroupId);
            if (sheets.isEmpty()) {
                return deleted;
            }
            long newThisPass = 0;
            for (EvidenceSheet sheet : sheets) {
                if (!processed.add(sheet.getId())) {
                    continue;
                }
                newThisPass++;
                delete(sheet.getId());
                deleted++;
            }
            if (newThisPass == 0) {
                LOGGER.warnf("Cascade delete made no progress; %d evidence sheet(s) may remain", sheets.size());
                return deleted;
            }
        }
        return deleted;
    }

    @Override
    public List<EvidenceSheet> listAllForUser(String userId, int limit) throws IResourceStore.ResourceStoreException {
        List<EvidenceSheet> sheets = new ArrayList<>();
        if (userId == null || userId.isBlank()) {
            return sheets;
        }
        try {
            var filter = new IResourceFilter.QueryFilters(
                    List.of(new IResourceFilter.QueryFilter("createdBy", "^" + escapeRegex(userId) + "$")));
            // Over-matches by the regex are dropped below, so read one page and keep the
            // exact matches; a page of MAX_RESULT_LIMIT is far beyond any export cap.
            var resourceIds = storage.findResources(new IResourceFilter.QueryFilters[]{filter}, "createdAt", 0, limit);
            for (var resourceId : resourceIds) {
                var resource = storage.read(resourceId.getId(), SINGLE_VERSION);
                if (resource == null || !userId.equals(resource.getData().getCreatedBy())) {
                    continue;
                }
                EvidenceSheet sheet = resource.getData();
                sheet.setId(resourceId.getId());
                sheets.add(sheet);
            }
            return sheets;
        } catch (Exception e) {
            // Unlike the per-discussion listing, an unreadable row fails the call: an
            // access request answered without it would be silently incomplete.
            throw new IResourceStore.ResourceStoreException("Failed to list evidence sheets for user: " + e.getMessage(), e);
        }
    }

    @Override
    public long deleteAllForUser(String userId) throws IResourceStore.ResourceStoreException {
        if (userId == null || userId.isBlank()) {
            return 0;
        }
        long deleted = 0;
        var processed = new HashSet<String>();
        try {
            var filter = new IResourceFilter.QueryFilters(
                    List.of(new IResourceFilter.QueryFilter("createdBy", "^" + escapeRegex(userId) + "$")));

            // Page until an empty pass, always from offset 0 (rows are removed as we
            // go); fail loudly on an owned row that will not delete. Contract and
            // reasoning identical to GroupConversationStore.deleteAllForUser.
            for (int pass = 0; pass < MAX_ERASURE_PASSES; pass++) {
                var resourceIds = storage.findResources(
                        new IResourceFilter.QueryFilters[]{filter}, "createdAt", 0, IResourceStorage.MAX_RESULT_LIMIT);
                if (resourceIds == null || resourceIds.isEmpty()) {
                    return deleted;
                }

                long newThisPass = 0;
                long failedToDelete = 0;
                for (var resourceId : resourceIds) {
                    if (!processed.add(resourceId.getId())) {
                        continue;
                    }
                    newThisPass++;
                    try {
                        var resource = storage.read(resourceId.getId(), SINGLE_VERSION);
                        if (resource == null) {
                            continue;
                        }
                        if (!userId.equals(resource.getData().getCreatedBy())) {
                            // regex matched more than it should have — never delete on it
                            LOGGER.warnf("Skipping evidence sheet %s during erasure: createdBy is not an exact match", resourceId.getId());
                            continue;
                        }
                        storage.removeAllPermanently(resourceId.getId());
                        deleted++;
                    } catch (IOException e) {
                        failedToDelete++;
                        LOGGER.warnf("Failed to erase evidence sheet %s: %s", resourceId.getId(), e.getMessage());
                    }
                }

                if (failedToDelete > 0) {
                    throw new IResourceStore.ResourceStoreException(
                            "Erasure incomplete: " + failedToDelete + " evidence sheet(s) belonging to the user could not be deleted after "
                                    + deleted + " successful deletion(s)");
                }
                if (newThisPass == 0) {
                    return deleted;
                }
            }
            LOGGER.warnf("Erasure stopped after %d passes; more evidence sheets may remain", MAX_ERASURE_PASSES);
        } catch (IResourceStore.ResourceStoreException e) {
            throw e;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete evidence sheets for user: " + e.getMessage(), e);
        }
        return deleted;
    }

    /**
     * Backslash-escape the regex metacharacters shared by both backends' engines.
     * Not {@link Pattern#quote}: its {@code \Q...\E} form is Java-specific and
     * PostgreSQL rejects it.
     */
    private static String escapeRegex(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ("\\^$.|?*+()[]{}".indexOf(c) >= 0) {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }
}
