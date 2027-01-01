/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.gdpr;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.ViewSummary;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.gdpr.UserDataExport;
import ai.labs.eddi.engine.gdpr.UserErasureParticipant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Joins GDPR erasure and export for the user's <b>personal document library</b>
 * (WP-5a.4): the documents saved into it, their derived views, the grants on
 * them and the library's quota reservations.
 * <ul>
 * <li>{@link #stopInFlightWork} returns 0: the library runs no work of its own
 * — document jobs are cancelled by {@code DocumentJobGdprParticipant}, and the
 * library's reservations are released by the delete.</li>
 * <li>{@link #erase} runs after the conversation cascade, so it looks at no
 * conversation: everything goes by the owner key
 * {@link LibraryIdentity#ownerKeyOf} derives from the user id.
 * {@link IAttachmentStore#deleteByOwner} deletes every document with its
 * lineage, grants and reservations and announces each root, which removes its
 * jobs, memory cards, structure-cache entries and index chunks through their
 * listeners. Returns the number of documents deleted. Bytes a blob backend
 * could not delete yet fail the erasure in
 * {@link LibraryPendingDeletesGdprParticipant}, which runs after it.</li>
 * <li>{@link #export} lists the documents, soft-removed ones included, with
 * their derived views: metadata only — never the bytes, storage references or
 * owner keys.</li>
 * </ul>
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class LibraryDocumentsGdprParticipant implements IGdprParticipant, UserErasureParticipant {

    /** The participant's name in erasure results and exports. */
    public static final String NAME = "libraryDocuments";

    /** An export carries at most this many documents. */
    static final int MAX_EXPORTED_DOCUMENTS = 1_000;
    /** Documents read per store call while exporting. */
    static final int PAGE = 100;

    private final Instance<IAttachmentStore> storeInstance;
    private final IAttachmentStore directStore;

    @Inject
    public LibraryDocumentsGdprParticipant(Instance<IAttachmentStore> attachmentStore) {
        this.storeInstance = attachmentStore;
        this.directStore = null;
    }

    /** Direct construction, for tests; {@code null}: no attachment store. */
    public LibraryDocumentsGdprParticipant(IAttachmentStore attachmentStore) {
        this.storeInstance = null;
        this.directStore = attachmentStore;
    }

    private IAttachmentStore store() {
        if (storeInstance != null) {
            return storeInstance.isResolvable() ? storeInstance.get() : null;
        }
        return directStore;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String erasureStepName() {
        return NAME;
    }

    @Override
    public int stopInFlightWork(String userId) {
        return 0;
    }

    @Override
    public long erase(String userId) {
        String ownerKey = LibraryIdentity.ownerKeyOf(userId);
        IAttachmentStore store = store();
        if (ownerKey == null || store == null) {
            return 0L;
        }
        return store.deleteByOwner(ownerKey);
    }

    @Override
    public Object export(String userId) {
        String ownerKey = LibraryIdentity.ownerKeyOf(userId);
        IAttachmentStore store = store();
        if (ownerKey == null || store == null) {
            return null;
        }
        // One more than the cap, to know whether the cap cut anything off.
        List<LibraryEntry> held = new ArrayList<>();
        // The store may clamp a page below PAGE, so only an empty one is the end.
        while (held.size() <= MAX_EXPORTED_DOCUMENTS) {
            List<LibraryEntry> page = store.pageOfLibrary(ownerKey, held.isEmpty() ? null : held.getLast().storageRef(), PAGE);
            if (page.isEmpty()) {
                break;
            }
            held.addAll(page);
        }
        if (held.isEmpty()) {
            return null;
        }
        boolean truncated = held.size() > MAX_EXPORTED_DOCUMENTS;
        List<Map<String, Object>> documents = new ArrayList<>();
        for (LibraryEntry entry : truncated ? held.subList(0, MAX_EXPORTED_DOCUMENTS) : held) {
            documents.add(row(entry, store.libraryViews(ownerKey, entry.storageRef())));
        }
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("documents", documents);
        section.put(UserDataExport.SECTION_TRUNCATED, truncated);
        return section;
    }

    private static Map<String, Object> row(LibraryEntry entry, List<ViewSummary> views) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", DocumentLibraryService.nameOf(entry).format());
        row.put("title", entry.title());
        row.put("fileName", entry.filename());
        row.put("mimeType", entry.mimeType());
        row.put("sizeBytes", entry.sizeBytes());
        row.put("pages", entry.pageCount());
        row.put("scope", DocumentLibraryService.scopeOf(entry).wire());
        row.put("savedAt", text(entry.savedAt()));
        row.put("lastOpenedAt", text(entry.lastAccessedAt()));
        row.put("removedAt", text(entry.removedAt()));
        row.put("retentionDays", entry.retentionDays());
        List<Map<String, Object>> derived = new ArrayList<>();
        for (ViewSummary view : views) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("kind", view.kind());
            v.put("count", view.count());
            v.put("totalBytes", view.totalBytes());
            derived.add(v);
        }
        row.put("derivedViews", derived);
        return row;
    }

    private static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
