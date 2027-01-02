/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDerivedCapException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.modules.ingestion.extract.ExtractionBusyException;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.OutlinePart;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.WindowPart;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Stage 1 of a document job, {@code STRUCTURE}: the document read a window of
 * {@code eddi.documents.structure.window-pages} pages at a time, each window in
 * its own open of the file under its own decode budget and deadline. Per window
 * a {@code TEXT_PART} and a {@code MANIFEST_PART} are stored, keyed
 * {@code w<first>-<last>} ({@link DocumentParts}); from then on a unit's text
 * and the manifest under any split come from them, without opening the PDF.
 * <p>
 * <b>Resumable.</b> A window whose parts exist is skipped, so a job re-queued
 * after a crash — or postponed by a limit — continues where it stopped and ends
 * with the parts an uninterrupted run would have stored. A crash loses at most
 * the window in flight.
 * <p>
 * <b>Limits, checked before each window.</b> The run's time
 * ({@code eddi.documents.processing.max-job-minutes}: the job ends FAILED; when
 * the run stored a new window, a later request resumes, see
 * {@link DocumentJobService#mayRunAgain}), and the user's pages for the day
 * ({@code .max-pages-per-user-per-day}: the job goes back to the queue). A
 * window that cannot be read twice in a row is stored as unread, named in the
 * job's {@code failedWindows}, and the job ends PARTIAL.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class StructureStage implements DocumentJobStage {

    private static final Logger LOGGER = Logger.getLogger(StructureStage.class);

    /** Reads of one window before it is recorded as unread. */
    static final int WINDOW_TRIES = 2;

    private final PdfStructureExtractor extractor;
    private final OutlineStage outlineStage;

    @Inject
    public StructureStage(PdfStructureExtractor extractor, OutlineStage outlineStage) {
        this.extractor = extractor;
        this.outlineStage = outlineStage;
    }

    @Override
    public Stage stage() {
        return Stage.STRUCTURE;
    }

    @Override
    public Progress run(Context context) throws Exception {
        String conversation = context.readingConversation();
        IAttachmentStore store = context.attachments();
        String root = context.job().rootRef();
        // The outline stage normally ran first; a job without it still needs the page
        // count, which its part records.
        OutlinePart outline = outlineStage.ensure(context);
        int pages = outline.pageCount();
        int windowPages = context.windowPages();
        Progress prior = context.progress();
        double cost = prior.costUsd();
        List<String> failed = new ArrayList<>();
        int windowsDone = 0;
        int pagesDone = 0;
        boolean beat = false;
        for (int first = 1; first <= pages;) {
            int last = (int) Math.min(pages, (long) first + windowPages - 1);
            String unit = DocumentParts.windowUnit(first, last);
            Optional<WindowPart> stored = stored(store, root, conversation, unit);
            if (stored.isEmpty()) {
                context.checkTime();
                if (!context.chargePages(last - first + 1)) {
                    if (context.stopped()) {
                        return context.progress();
                    }
                    throw new Postponed("its user has read the " + context.runLimits().maxPagesPerUserPerDay()
                            + " pages one user may have processed per day (eddi.documents.processing.max-pages-per-user-per-day); "
                            + "it continues tomorrow");
                }
                WindowPart window = fitting(read(context.pdf(), context, pages, first, last), context);
                if (!context.mayPublish()) {
                    return context.progress();
                }
                write(store, root, conversation, window);
                context.windowStored();
                stored = Optional.of(window);
            }
            if (stored.get().unread()) {
                failed.add(unit);
            }
            windowsDone++;
            pagesDone += last - first + 1;
            if (!context.heartbeat(
                    new Progress(Math.max(windowsDone, prior.windowsDone()), failed, Math.max(pagesDone, prior.pagesDone()), pages, cost))) {
                return context.progress();
            }
            beat = true;
            first = last + 1;
        }
        if (!beat) {
            context.heartbeat(new Progress(windowsDone, failed, pagesDone, pages, cost));
        }
        return context.progress();
    }

    /**
     * A window's parts, when both are stored: the manifest part (decoded, without
     * text) — the text part only has to exist.
     */
    private static Optional<WindowPart> stored(IAttachmentStore store, String root, String conversation, String unit)
            throws AttachmentStoreException {
        Optional<IAttachmentStore.Attachment> scan = store.findDerived(root, Derivation.Kind.MANIFEST_PART, unit, conversation);
        if (scan.isEmpty() || store.findDerived(root, Derivation.Kind.TEXT_PART, unit, conversation).isEmpty()) {
            return Optional.empty();
        }
        return DocumentParts.decodeScan(store.load(scan.get().storageRef(), conversation));
    }

    /** One window, tried {@link #WINDOW_TRIES} times, else recorded as unread. */
    private WindowPart read(Path pdf, Context context, int pages, int first, int last) {
        for (int attempt = 1; attempt <= WINDOW_TRIES; attempt++) {
            try {
                return extractor.window(pdf, pages, first, last, ExtractionLimits.defaults(), context.reading());
            } catch (ExtractionBusyException e) {
                // Not read: the run that reads the window charges its pages.
                context.refundPages(last - first + 1);
                throw new Postponed("other files are being read");
            } catch (UnreadableDocumentException | IllegalStateException e) {
                LOGGER.debugf("Window %d-%d of document job %s could not be read (attempt %d): %s", first, last, sanitize(context.job().id()),
                        attempt, sanitize(e.getMessage()));
            }
        }
        LOGGER.infof("Window %d-%d of document job %s could not be read; it is recorded as unread", first, last,
                sanitize(context.job().id()));
        return WindowPart.unreadable(first, last);
    }

    /**
     * The window, or — when its text part would be larger than the store accepts
     * ({@code eddi.attachments.max-size-bytes}) — the window recorded as unread, so
     * one very dense window ends the job PARTIAL instead of stopping it.
     */
    private static WindowPart fitting(WindowPart window, Context context) {
        if (window.unread() || DocumentParts.encodeText(window).length <= context.maxPartBytes()) {
            return window;
        }
        LOGGER.infof("Window %d-%d of document job %s is too large to store (eddi.attachments.max-size-bytes); it is recorded as unread",
                window.firstPage(), window.lastPage(), sanitize(context.job().id()));
        return WindowPart.unreadable(window.firstPage(), window.lastPage());
    }

    /**
     * The text part first, then the manifest part: a manifest part implies text.
     */
    private static void write(IAttachmentStore store, String root, String conversation, WindowPart window) throws AttachmentStoreException {
        String unit = DocumentParts.windowUnit(window.firstPage(), window.lastPage());
        try {
            store.storeDerived(DocumentParts.encodeText(window), DocumentParts.MIME, DocumentParts.textFileName(window.firstPage(),
                    window.lastPage()), Derivation.of(root, Derivation.Kind.TEXT_PART, unit).withPage(window.firstPage()), conversation);
            store.storeDerived(DocumentParts.encodeScan(window), DocumentParts.MIME, DocumentParts.scanFileName(window.firstPage(),
                    window.lastPage()), Derivation.of(root, Derivation.Kind.MANIFEST_PART, unit).withPage(window.firstPage()), conversation);
        } catch (AttachmentDerivedCapException e) {
            throw new Refused(capReached(e));
        }
    }

    /** The refusal for a root whose stored views reached a per-source cap. */
    static String capReached(AttachmentDerivedCapException e) {
        return "The stored text of this document reached its limit (eddi.attachments.derived." + e.getCap() + ").";
    }
}
