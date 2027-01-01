/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.index;

import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory.Index;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.gdpr.UserErasureParticipant;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.RagIngestionService.DeleteOutcome;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Joins GDPR erasure for the {@code documentIndexChunks}: the vectors of a
 * user's documents in the document indexes.
 * <p>
 * <b>A safety net.</b> Chunks of a conversation-owned root go with the root:
 * the erasure cascade deletes the user's conversations and their files, and
 * {@link DocumentIndexLifecycleListener} deletes each root's chunks by document
 * id. What this participant adds is a sweep by owner: in every document index,
 * every chunk whose {@code sourceKey} is the user's personal
 * {@code doclib|<ownerKey>} ({@link LibraryIdentity#ownerKeyOf}) is deleted —
 * chunks of personal-library documents, and any a missed event left behind.
 * Retained team documents keep their chunks (WP-5b.3).
 * <ul>
 * <li>{@link #stopInFlightWork}: nothing of its own — an index job is a
 * document job, which {@code DocumentJobGdprParticipant} cancels.</li>
 * <li>{@link #erase}: the sweep. An index that cannot be listed, read or
 * deleted from fails the step (it throws) rather than reporting an erasure that
 * did not happen.</li>
 * <li>{@link #export}: {@code null}. A chunk is a derived copy of a document's
 * text; the documents themselves are exported by their own participants.</li>
 * </ul>
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentIndexGdprParticipant implements IGdprParticipant, UserErasureParticipant {

    /** The participant's name in erasure results and exports. */
    public static final String NAME = "documentIndexChunks";

    private final DocumentIndexDirectory directory;
    private final RagIngestionService ingestion;

    @Inject
    public DocumentIndexGdprParticipant(DocumentIndexDirectory directory, RagIngestionService ingestion) {
        this.directory = directory;
        this.ingestion = ingestion;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String erasureStepName() {
        return NAME;
    }

    /**
     * After {@code LibraryDocumentsGdprParticipant} (order 0): the sweep then also
     * removes what the deletion of a library document could not remove at once.
     */
    @Override
    public int order() {
        return 10;
    }

    @Override
    public int stopInFlightWork(String userId) {
        return 0;
    }

    /**
     * @return how many document indexes were swept (a vector store does not report
     *         how many chunks a delete removed)
     * @throws IllegalStateException
     *             when an index could not be listed or swept
     */
    @Override
    public long erase(String userId) {
        String ownerKey = LibraryIdentity.ownerKeyOf(userId);
        if (ownerKey == null) {
            return 0L;
        }
        long swept = 0;
        List<String> failed = new ArrayList<>();
        for (Index index : directory.all()) {
            DeleteOutcome outcome;
            try {
                outcome = ingestion.deleteByOwner(index.id(), index.config(), ownerKey);
            } catch (RuntimeException e) {
                outcome = null;
            }
            if (outcome == DeleteOutcome.DELETED) {
                swept++;
            } else {
                failed.add(index.id());
            }
        }
        if (!failed.isEmpty()) {
            throw new IllegalStateException("The user's chunks could not be deleted from " + failed.size() + " document index(es): "
                    + sanitize(String.join(", ", failed)));
        }
        return swept;
    }

    @Override
    public Object export(String userId) {
        return null;
    }
}
