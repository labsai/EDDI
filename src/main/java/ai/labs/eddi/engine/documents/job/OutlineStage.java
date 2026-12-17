/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDerivedCapException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.OutlinePart;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.file.Path;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Stage 0 of a document job, {@code OUTLINE}: the page count and the outline,
 * in seconds — no page's content is read. Stored once per root as the
 * {@value DocumentParts#OUTLINE_UNIT} {@code MANIFEST_PART}
 * ({@link DocumentParts}), and the page count recorded on the root
 * ({@link IAttachmentStore#setPageCount}). A job that finds the part already
 * stored does not open the file.
 * <p>
 * A document with more pages than {@code eddi.documents.processing.max-pages}
 * is refused: the job ends FAILED with the limit named, before any window is
 * read. An encrypted, corrupt or over-budget file ends the job FAILED with the
 * reader's message, which describes the file and never quotes it.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class OutlineStage implements DocumentJobStage {

    private static final Logger LOGGER = Logger.getLogger(OutlineStage.class);

    private final PdfStructureExtractor extractor;

    @Inject
    public OutlineStage(PdfStructureExtractor extractor) {
        this.extractor = extractor;
    }

    @Override
    public Stage stage() {
        return Stage.OUTLINE;
    }

    @Override
    public Progress run(Context context) throws Exception {
        OutlinePart outline = ensure(context);
        Progress before = context.progress();
        context.heartbeat(new Progress(before.windowsDone(), before.failedWindows(), before.pagesDone(), outline.pageCount(), before.costUsd()));
        return context.progress();
    }

    /**
     * The root's outline part: the stored one, else read from the file, checked
     * against {@code max-pages} and stored.
     *
     * @throws DocumentJobStage.Refused
     *             for a document over {@code max-pages} or a file that cannot be
     *             read
     */
    OutlinePart ensure(Context context) throws Exception {
        String conversation = context.readingConversation();
        IAttachmentStore store = context.attachments();
        String root = context.job().rootRef();
        Optional<OutlinePart> stored = DocumentParts.outline(store, root, conversation);
        if (stored.isPresent()) {
            OutlinePart reused = withinLimit(stored.get(), context);
            recordPageCount(store, root, reused.pageCount(), context);
            return reused;
        }
        context.checkTime();
        Path pdf = context.pdf();
        OutlinePart outline;
        try {
            outline = extractor.outline(pdf, ExtractionLimits.defaults(), context.reading());
        } catch (UnreadableDocumentException e) {
            throw new Refused(e.getMessage());
        }
        withinLimit(outline, context);
        if (!context.mayPublish()) {
            // The run stopped (claim lost, owner changed): the runner writes nothing more.
            throw new Postponed("the run no longer holds the document");
        }
        try {
            store.storeDerived(DocumentParts.encodeOutline(outline), DocumentParts.MIME, DocumentParts.OUTLINE_FILE,
                    Derivation.of(root, Derivation.Kind.MANIFEST_PART, DocumentParts.OUTLINE_UNIT), conversation);
        } catch (AttachmentDerivedCapException e) {
            throw new Refused(StructureStage.capReached(e));
        } catch (AttachmentNotFoundException e) {
            throw e;
        } catch (AttachmentStoreException e) {
            throw new Postponed("the attachment store could not be written: " + sanitize(e.getMessage()), true);
        }
        recordPageCount(store, root, outline.pageCount(), context);
        return outline;
    }

    /**
     * Records the root's page count; a reused outline repairs a count an earlier
     * failed write left missing.
     */
    private static void recordPageCount(IAttachmentStore store, String root, int pageCount, Context context) {
        if (!context.mayPublish()) {
            return;
        }
        try {
            store.setPageCount(root, pageCount);
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not record the page count of a document: %s", sanitize(e.getMessage()));
        }
    }

    private static OutlinePart withinLimit(OutlinePart outline, Context context) {
        int max = context.runLimits().maxPages();
        if (outline.pageCount() > max) {
            throw new Refused("This document has " + outline.pageCount() + " pages, more than the " + max
                    + " one document may have for background processing (eddi.documents.processing.max-pages). "
                    + "It can still be read page by page.");
        }
        return outline;
    }
}
