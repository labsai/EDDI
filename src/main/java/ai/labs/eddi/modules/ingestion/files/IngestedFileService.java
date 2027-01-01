/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.files;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.DocumentState;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.ExtractionBusyException;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.ExtractionPool;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import ai.labs.eddi.modules.ingestion.media.ImageSegmenter;
import ai.labs.eddi.modules.ingestion.media.MediaTypes;
import ai.labs.eddi.utils.LogSanitizer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Accepting, listing and removing the files of an upload source.
 *
 * <p>
 * The limits are enforced here rather than in the REST layer because they are
 * about the source, not about the request: a batch of twenty files has to be
 * measured against what the source already holds and against the files earlier
 * in the same batch, which a per-request check cannot see.
 */
@ApplicationScoped
public class IngestedFileService {

    private static final Logger LOGGER = Logger.getLogger(IngestedFileService.class);

    /**
     * How many document-state rows to read when listing a source's files. Above the
     * largest file count a source can hold, so the status of every file it has is
     * covered.
     */
    private static final int MAX_DOCUMENT_STATES = 10_000;

    /**
     * Locks that serialise the check-and-store step of uploads to one source, on
     * this instance. Striped rather than one per source, so the set cannot grow
     * with the number of sources ever uploaded to.
     */
    private static final int LOCK_STRIPES = 64;

    /**
     * How long the upload-time probe may spend finding text in one file. The
     * request waits for it, and a genuine document shows text on its first pages
     * well within this; the full extraction budget belongs to the run.
     */
    static final Duration UPLOAD_PROBE_DURATION = Duration.ofSeconds(10);

    /**
     * How long the probes of one upload request may take together. Each file has
     * {@link #UPLOAD_PROBE_DURATION}, but a request may carry hundreds of files and
     * a rejected file does not stop the batch, so without a shared budget one
     * request could hold a worker for minutes (branch review B-d7). Once it is
     * spent, the remaining files are refused unread, with a message saying to send
     * them again.
     */
    static final Duration UPLOAD_REQUEST_PROBE_BUDGET = Duration.ofSeconds(60);

    /**
     * Uploaded files handled at once on this node. One is read into memory, checked
     * and stored at a time per slot, so this many files, at their size limit, are
     * the most that uploads hold; what parsing them takes is bounded by the
     * {@link ExtractionPool} they share with the runs.
     */
    static final int UPLOAD_SLOTS = 4;

    /** Files that may wait for a slot; more are refused at once. */
    static final int UPLOAD_WAITERS = 32;

    /** How long a file waits for a slot, and then for an extraction thread. */
    static final Duration UPLOAD_WAIT = Duration.ofSeconds(20);

    /** As {@link #UPLOAD_WAIT}; shortened in tests. */
    Duration uploadWait = UPLOAD_WAIT;

    private final Semaphore uploadSlots = new Semaphore(UPLOAD_SLOTS, true);

    /** The time the probe budget is measured with; replaceable only in tests. */
    Clock clock = Clock.systemUTC();

    private final Object[] sourceLocks = Stream.generate(Object::new).limit(LOCK_STRIPES).toArray();

    private final IIngestedFileStore fileStore;
    private final DocumentExtractors extractors;
    private final IngestionPipeline pipeline;
    private final IIngestionStateStore stateStore;
    private final MeterRegistry meterRegistry;

    @Inject
    public IngestedFileService(IIngestedFileStore fileStore, DocumentExtractors extractors,
            IngestionPipeline pipeline, IIngestionStateStore stateStore, MeterRegistry meterRegistry) {
        this.fileStore = fileStore;
        this.extractors = extractors;
        this.pipeline = pipeline;
        this.stateStore = stateStore;
        this.meterRegistry = meterRegistry;
    }

    private static final String PROBE_BUDGET_SPENT = "This upload took too long to check; this file was not read. "
            + "Send it again in another request.";

    /** Why a file was refused that nothing is wrong with. */
    public static final String UPLOADS_BUSY = "The server is busy checking other uploads; this file was not stored. "
            + "Send it again in a moment.";

    /** Takes a slot for one file, or says there is none. */
    private boolean admitUpload() {
        if (uploadSlots.tryAcquire()) {
            return true;
        }
        if (uploadSlots.getQueueLength() >= UPLOAD_WAITERS) {
            return false;
        }
        try {
            return uploadSlots.tryAcquire(uploadWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean budgetSpent(Instant probeDeadline) {
        return !clock.instant().isBefore(probeDeadline);
    }

    /**
     * Stores what it can and reports what it could not, rather than refusing the
     * whole batch.
     *
     * <p>
     * Somebody who drags in a folder of thirty documents, one of which is a
     * scanned-image PDF, should end up with twenty-nine stored files and one line
     * saying which failed — not with nothing and a single error about a file they
     * would then have to find.
     *
     * <h2>Limits under concurrency</h2>
     * <p>
     * The source's file count and total size used to be read once, when the request
     * arrived, and then measured against: two uploads arriving together both saw
     * the same headroom and both filled it, so a source limited to 500 files held
     * 998. Each file is now measured against a fresh listing, taken under a lock
     * that serialises the check and the store for that source on this instance.
     * Across instances the lock cannot reach, a new file that turns out to have
     * overshot once it is stored is taken back out again — a replacement cannot be,
     * since the file it replaced is already gone, so there the limit can be passed
     * by what the replaced file used to take.
     */
    public UploadOutcome upload(String ragConfigId, IngestionSource source, List<IncomingFile> incoming) {
        return upload(ragConfigId, source, incoming, Set.of());
    }

    /**
     * As above, on a source whose {@code settings.media} reads {@code media}: a
     * file of one of those modalities is confirmed from its bytes and stored
     * without a text probe; any other image is refused with "enable media on this
     * source".
     */
    public UploadOutcome upload(String ragConfigId, IngestionSource source, List<IncomingFile> incoming,
                                Set<MediaModality> media) {
        return upload(ragConfigId, source, incoming, media,
                source.settings().mediaOrDefault().maxMediaBytesOrDefault());
    }

    /**
     * As above, under {@code maxMediaBytes} for media, which may be smaller than
     * the source's own limit.
     */
    public UploadOutcome upload(String ragConfigId, IngestionSource source, List<IncomingFile> incoming,
                                Set<MediaModality> media, long maxMediaBytes) {
        return upload(ragConfigId, source, incoming, media, maxMediaBytes, () -> true);
    }

    /**
     * As above, for a caller that can go away.
     *
     * @param wanted
     *            asked on the calling thread while a file is read; once false — the
     *            client hung up — the reading stops and the files left are not read
     */
    public UploadOutcome upload(String ragConfigId, IngestionSource source, List<IncomingFile> incoming,
                                Set<MediaModality> media, long maxMediaBytes, BooleanSupplier wanted) {
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        List<IIngestedFileStore.StoredFile> accepted = new ArrayList<>();
        List<RejectedFile> rejected = new ArrayList<>();
        Instant probeDeadline = clock.instant().plus(UPLOAD_REQUEST_PROBE_BUDGET);

        for (IncomingFile file : incoming) {
            // Before its bytes are read, so that waiting costs no memory. Past the
            // request's
            // budget no file is read, so none waits for a slot either.
            boolean spent = budgetSpent(probeDeadline);
            if (!spent && (!wanted.getAsBoolean() || !admitUpload())) {
                rejected.add(new RejectedFile(IngestedFileIds.sanitize(file.fileName()), UPLOADS_BUSY));
                continue;
            }
            try {
                acceptFile(sourceKey, source, file, media, maxMediaBytes, probeDeadline, spent, wanted, accepted, rejected);
            } finally {
                if (!spent) {
                    uploadSlots.release();
                }
            }
        }

        // Tagged by source: a global counter says something is being refused but
        // not which knowledge base, which is the part an operator needs.
        Tags tags = Tags.of("source", String.valueOf(source.getName()));
        meterRegistry.counter("eddi.ingestion.files.stored", tags).increment(accepted.size());
        meterRegistry.counter("eddi.ingestion.files.rejected", tags).increment(rejected.size());
        return new UploadOutcome(accepted, rejected);
    }

    /** One file of a batch: added to {@code accepted} or to {@code rejected}. */
    private void acceptFile(String sourceKey, IngestionSource source, IncomingFile file, Set<MediaModality> media, long maxMediaBytes,
                            Instant probeDeadline, boolean spent, BooleanSupplier wanted, List<IIngestedFileStore.StoredFile> accepted,
                            List<RejectedFile> rejected) {
        IngestionSource.UploadSource limits = source.upload();
        String fileName = IngestedFileIds.sanitize(file.fileName());
        String fileId = IngestedFileIds.forFileName(fileName);

        if (file.declaredSize() > limits.maxFileBytesOrDefault()) {
            // Refused on the size the request declared, before the bytes are read:
            // reading a 60 MB part into memory in order to say it is too big is
            // the cost the limit exists to avoid.
            rejected.add(new RejectedFile(fileName, tooLarge(file.declaredSize(), limits)));
            return;
        }

        if (spent) {
            // Refused before it is read: a spent budget must not keep allocating
            // file buffers and resolving MIME types for the rest of a large batch.
            rejected.add(new RejectedFile(fileName, PROBE_BUDGET_SPENT));
            return;
        }

        byte[] content;
        try {
            // Read here, one file at a time, so a batch holds one file's bytes
            // rather than the whole request's. Reading them all up front made
            // the peak cost of an upload the size of the request, per
            // concurrent request.
            content = file.content().read();
        } catch (IOException e) {
            LOGGER.warnf(e, "An uploaded part of source '%s' could not be read",
                    LogSanitizer.sanitize(source.getName()));
            rejected.add(new RejectedFile(fileName, "This file could not be read from the request."));
            return;
        }

        String sizeRefusal = refuseSize(content, limits);
        if (sizeRefusal != null) {
            rejected.add(new RejectedFile(fileName, sizeRefusal));
            return;
        }

        String mimeType;
        String mediaType = MediaTypes.detect(content);
        if (mediaType != null && readsAsDocument(fileName, content)) {
            // A Markdown file that starts with "GIF8" is text under its name, as the
            // extractor registry decides first.
            mediaType = null;
        }
        if (mediaType != null) {
            MediaModality modality = MediaTypes.modalityOf(mediaType);
            if (!media.contains(modality)) {
                // Refused, not accepted and then failed by every run: a run fails an
                // unreadable file definitively, which retires its chunks.
                rejected.add(new RejectedFile(fileName, "This is an image (" + mediaType + "). Images are "
                        + "indexed only on a source with media enabled: set settings.media on this source and "
                        + "multimodal on its knowledge base, in the current version of the knowledge base."));
                return;
            }
            if (content.length > maxMediaBytes) {
                rejected.add(new RejectedFile(fileName, "This image is larger than settings.media.maxMediaBytes ("
                        + maxMediaBytes + " bytes)."));
                return;
            }
            try {
                // The header only — format, dimensions, sample depth — on the request
                // thread: a bomb or a mislabelled file is refused here, and the pixels
                // are decoded by the run, under its decode limit.
                ImageSegmenter.probe(content, mediaType);
            } catch (UnreadableDocumentException e) {
                rejected.add(new RejectedFile(fileName, e.getMessage()));
                return;
            }
            mimeType = mediaType;
            int storedBefore = accepted.size();
            try {
                RejectedFile refused = storeWithinLimits(sourceKey, source, fileName, fileId, mimeType, content,
                        accepted);
                if (refused != null) {
                    rejected.add(refused);
                }
            } catch (IIngestedFileStore.IngestedFileStoreException e) {
                LOGGER.errorf(e, "Could not store an uploaded file for source '%s'",
                        LogSanitizer.sanitize(source.getName()));
                // As below: stored before the failure, it is in the accepted list only.
                if (accepted.size() == storedBefore) {
                    rejected.add(new RejectedFile(fileName, "This file could not be stored. Try again."));
                }
            }
            return;
        }
        try {
            mimeType = extractors.resolveMimeType(fileName, content,
                    ExtractionLimits.defaults().withMaxDuration(UPLOAD_PROBE_DURATION), uploadWait, wanted);
            // Resolved and then checked: a type this build can name but has no
            // extractor for would otherwise be stored and fail on every run.
            if (extractors.extractorFor(mimeType).isEmpty()) {
                throw new UnreadableDocumentException("Files of type " + mimeType + " cannot be ingested.");
            }
            // Read now, as a run would read it, and refused if it yields nothing.
            // A scanned PDF used to be stored, listed as waiting to be indexed, and
            // skipped as blank by every run, with nothing anywhere saying why.
            //
            // The request waits for it, so on a short leash: the probe stops at the
            // first characters of text, and a file that cannot show any within
            // UPLOAD_PROBE_DURATION is refused rather than holding the worker.
            //
            // Under the source's own visibility setting, as a run applies it: a source
            // that keeps hidden text (visibleTextOnly=false) must not have a file
            // refused for having nothing but hidden text.
            Duration left = Duration.between(clock.instant(), probeDeadline);
            if (left.isNegative() || left.isZero()) {
                throw new UnreadableDocumentException(PROBE_BUDGET_SPENT);
            }
            extractors.requireText(content, mimeType,
                    ExtractionLimits.defaults().withMaxDuration(left.compareTo(UPLOAD_PROBE_DURATION) < 0 ? left : UPLOAD_PROBE_DURATION)
                            .withVisibleTextOnly(source.settings().visibleTextOnlyOrDefault(source.isUpload())),
                    uploadWait, wanted);
        } catch (UnreadableDocumentException e) {
            rejected.add(new RejectedFile(fileName, e.getMessage()));
            return;
        } catch (ExtractionBusyException e) {
            LOGGER.debugf("An upload to source '%s' was not checked: %s", LogSanitizer.sanitize(source.getName()), e.getMessage());
            rejected.add(new RejectedFile(fileName, UPLOADS_BUSY));
            return;
        }

        int acceptedBefore = accepted.size();
        try {
            RejectedFile refused = storeWithinLimits(sourceKey, source, fileName, fileId, mimeType, content,
                    accepted);
            if (refused != null) {
                rejected.add(refused);
            }
        } catch (IIngestedFileStore.IngestedFileStoreException e) {
            LOGGER.errorf(e, "Could not store an uploaded file for source '%s'",
                    LogSanitizer.sanitize(source.getName()));
            // A failure after the file was stored (releasing the admission) leaves it
            // accepted: a file is in exactly one list.
            if (accepted.size() == acceptedBefore) {
                rejected.add(new RejectedFile(fileName, "This file could not be stored. Try again."));
            }
        }
    }

    /** Whether the extractors read the file as a document of their own. */
    private boolean readsAsDocument(String fileName, byte[] content) {
        try {
            extractors.resolveMimeType(fileName, content);
            return true;
        } catch (UnreadableDocumentException e) {
            return false;
        }
    }

    /**
     * Measures one file against what the source holds right now, and stores it if
     * it fits — the two as one step for this source on this instance.
     *
     * @return the refusal, or null when the file was stored and added to
     *         {@code accepted}
     */
    private RejectedFile storeWithinLimits(String sourceKey, IngestionSource source, String fileName, String fileId,
                                           String mimeType, byte[] content,
                                           List<IIngestedFileStore.StoredFile> accepted) {
        synchronized (sourceLocks[Math.floorMod(sourceKey.hashCode(), LOCK_STRIPES)]) {
            // The store's own admission on top of this instance's lock: it holds across
            // instances, so the listing below, the limit check and the store are one step
            // for the source and two instances cannot both fill the same headroom.
            return fileStore.withUploadAdmission(sourceKey,
                    () -> admitAndStore(sourceKey, source, fileName, fileId, mimeType, content, accepted));
        }
    }

    private RejectedFile admitAndStore(String sourceKey, IngestionSource source, String fileName, String fileId,
                                       String mimeType, byte[] content, List<IIngestedFileStore.StoredFile> accepted) {
        IngestionSource.UploadSource limits = source.upload();
        // What each name already occupies, so replacing a 10 MB file with a 1 MB
        // one frees space rather than counting both against the source's total.
        // One listing, not a listing plus a usage query: the totals are the
        // listing summed, and two reads can disagree with each other.
        Map<String, Long> sizeByFileId = sizesOf(sourceKey);
        Long replacedBytes = sizeByFileId.get(fileId);
        boolean isReplacement = replacedBytes != null;
        long usedBytes = sizeByFileId.values().stream().mapToLong(Long::longValue).sum();
        long otherBytes = usedBytes - (isReplacement ? replacedBytes : 0L);

        String refusal = refuse(content, limits, sizeByFileId.size(), isReplacement, otherBytes);
        if (refusal != null) {
            return new RejectedFile(fileName, refusal);
        }
        IIngestedFileStore.StoredFile stored = fileStore.store(sourceKey, fileName, mimeType, content);

        if (!isReplacement) {
            // The admission above makes the check and the store one step across
            // instances; this re-listing is the backstop for an admission that expired
            // under a stalled holder (the MongoDB lease) or a store without one. A new
            // file that took the source past a limit is taken back out, in one
            // conditional delete of the version written here: nothing was replaced, so
            // nothing is lost by it.
            Map<String, Long> after = sizesOf(sourceKey);
            long total = after.values().stream().mapToLong(Long::longValue).sum();
            if ((after.size() > limits.maxFilesOrDefault() || total > limits.maxTotalBytesOrDefault())
                    && fileStore.deleteVersion(sourceKey, stored)) {
                return new RejectedFile(fileName, "Other files were uploaded to this source at the same "
                        + "time and it is now full. Delete some files, or raise the limit in the source's "
                        + "settings.");
            }
        }
        accepted.add(stored);
        return null;
    }

    private Map<String, Long> sizesOf(String sourceKey) {
        Map<String, Long> sizeByFileId = new HashMap<>();
        for (IIngestedFileStore.StoredFile stored : fileStore.list(sourceKey)) {
            sizeByFileId.put(stored.fileId(), stored.sizeBytes());
        }
        return sizeByFileId;
    }

    /** The refusal for a file's own size, or null when it may go on. */
    private static String refuseSize(byte[] content, IngestionSource.UploadSource limits) {
        if (content == null || content.length == 0) {
            return "This file is empty.";
        }
        if (content.length > limits.maxFileBytesOrDefault()) {
            return tooLarge(content.length, limits);
        }
        return null;
    }

    private static String tooLarge(long bytes, IngestionSource.UploadSource limits) {
        return "This file is " + megabytes(bytes) + " MB. The limit for one file is "
                + megabytes(limits.maxFileBytesOrDefault()) + " MB.";
    }

    /**
     * The refusal for this file against what the source holds, or null when it
     * fits.
     */
    private static String refuse(byte[] content, IngestionSource.UploadSource limits,
                                 int usedFiles, boolean isReplacement, long otherBytes) {

        String sizeRefusal = refuseSize(content, limits);
        if (sizeRefusal != null) {
            return sizeRefusal;
        }
        if (!isReplacement && usedFiles >= limits.maxFilesOrDefault()) {
            return "This source already holds its maximum of " + limits.maxFilesOrDefault()
                    + " files. Delete some, or raise the limit in the source's settings.";
        }
        if (otherBytes + content.length > limits.maxTotalBytesOrDefault()) {
            return "This source would exceed its total of " + megabytes(limits.maxTotalBytesOrDefault())
                    + " MB. Delete some files, or raise the limit in the source's settings.";
        }
        return null;
    }

    /**
     * Rounded up, so a file just over the limit never reads as exactly the limit.
     */
    private static long megabytes(long bytes) {
        return Math.max(1, (bytes + 1024 * 1024 - 1) / (1024 * 1024));
    }

    public List<IIngestedFileStore.StoredFile> list(String ragConfigId, IngestionSource source) {
        return fileStore.list(IngestionPipeline.stateKey(ragConfigId, source));
    }

    public Optional<IIngestedFileStore.StoredFile> find(String ragConfigId, IngestionSource source, String fileId) {
        return fileStore.find(IngestionPipeline.stateKey(ragConfigId, source), fileId);
    }

    /**
     * Removes a file and the vectors it produced.
     *
     * @return what happened, so the caller can tell "no such file" from "removed,
     *         but its chunks are still retrievable because this vector store cannot
     *         delete them"
     */
    public DeleteOutcome delete(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source,
                                String fileId) {

        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        Optional<IIngestedFileStore.StoredFile> found = fileStore.find(sourceKey, fileId);
        if (found.isEmpty()) {
            return DeleteOutcome.NOT_FOUND;
        }

        // Under the source's run claim, not merely after checking for a run. A run
        // that starts between a check and the delete lists the file, loads the bytes
        // that are about to go, embeds them and records the document as ingested —
        // which clears the tombstone the delete just wrote. The file would be gone
        // and its content still retrievable, for a source with no cron indefinitely.
        Optional<String> claim = pipeline.claimForMaintenance(ragConfigId, source);
        if (claim.isEmpty()) {
            return DeleteOutcome.BUSY;
        }
        try {
            // The vectors go first. Deleting the file first and then failing to
            // remove its chunks would leave content in the knowledge base that the
            // operator can no longer see, let alone delete.
            var vectors = pipeline.forgetDocument(ragConfigId, knowledgeBase, source, fileId, claim.get());
            if (vectors == IngestionPipeline.ForgetOutcome.FAILED) {
                // Kept, so there is still something to delete once the store recovers.
                // Deleting it anyway stranded the chunks for good: the document is
                // tombstoned, reconciliation passes tombstoned documents over, and no
                // file was left for the operator to try again with.
                return DeleteOutcome.REMOVAL_FAILED;
            }
            // Only the version found above, and only while the claim holds: a delete that
            // lost its claim at the vector store may have left a successor's chunks, and
            // that run's file must stay.
            try {
                fileStore.deleteVersionUnderClaim(sourceKey, found.get(), claim.get());
            } catch (IIngestedFileStore.ClaimNotHeldException e) {
                LOGGER.warnf("The claim on source '%s' was lost while a file was deleted; the file is kept",
                        LogSanitizer.sanitize(source.getName()));
                return DeleteOutcome.BUSY;
            }
            meterRegistry.counter("eddi.ingestion.files.deleted",
                    Tags.of("source", String.valueOf(source.getName()))).increment();
            return vectors == IngestionPipeline.ForgetOutcome.REMOVED
                    ? DeleteOutcome.DELETED
                    : DeleteOutcome.DELETED_BUT_CHUNKS_REMAIN;
        } finally {
            // Always, including after a failure: a claim that is never released
            // blocks the source until it is reaped, which takes the source's run time
            // budget plus fifteen minutes of 409s for every run and every delete.
            pipeline.releaseClaim(ragConfigId, source, claim.get());
        }
    }

    /**
     * Everything one source holds, with what the knowledge base currently knows
     * about each file.
     *
     * <p>
     * Worth the extra read: without it, a file that was uploaded, a file that was
     * indexed, a file whose text could not be extracted and a file that has changed
     * since the last run all look exactly the same in the Manager — and the only
     * way to find out is to run the source and compare counters.
     */
    public List<FileStatus> listWithStatus(String ragConfigId, IngestionSource source) {
        String sourceKey = IngestionPipeline.stateKey(ragConfigId, source);
        Map<String, DocumentState> known = new HashMap<>();
        try {
            for (DocumentState state : stateStore.listDocuments(sourceKey, MAX_DOCUMENT_STATES)) {
                known.put(state.documentId(), state);
            }
        } catch (RuntimeException e) {
            // The files are the answer; their status is a detail. A state store that
            // is unwell must not empty the operator's file list.
            LOGGER.warnf(e, "Could not read the ingestion state of source '%s'; its files are listed without it",
                    LogSanitizer.sanitize(source.getName()));
        }

        List<FileStatus> statuses = new ArrayList<>();
        for (IIngestedFileStore.StoredFile file : fileStore.list(sourceKey)) {
            statuses.add(new FileStatus(file, indexState(known.get(file.fileId()), file)));
        }
        return statuses;
    }

    private static IndexState indexState(DocumentState state, IIngestedFileStore.StoredFile file) {
        if (state == null || state.lastIngestedAt() == null) {
            return IndexState.NOT_INDEXED;
        }
        if (state.tombstoned()) {
            // Removed from retrieval while the file is still here: it was deleted
            // and re-uploaded, or a past run could not read it.
            return IndexState.NOT_INDEXED;
        }
        return state.hasChanged(file.contentHash()) ? IndexState.CHANGED : IndexState.INDEXED;
    }

    /** Removes every file of a source — used when the source itself goes. */
    public long deleteAll(String ragConfigId, IngestionSource source) {
        return fileStore.deleteAll(IngestionPipeline.stateKey(ragConfigId, source));
    }

    /**
     * A file as it arrived, not yet read.
     *
     * <p>
     * A supplier rather than the bytes: a request can carry several files, and
     * materialising all of them before the first is examined makes an upload's peak
     * memory the size of the request — for every request in flight. The runtime has
     * already spooled each part to disk, so reading them one at a time costs
     * nothing but the read.
     */
    public record IncomingFile(String fileName, long declaredSize, FileContent content) {

        /** A file whose size is only known once it is read. */
        public IncomingFile(String fileName, FileContent content) {
            this(fileName, -1, content);
        }

        /** For a caller that already holds the bytes, such as a test. */
        public static IncomingFile of(String fileName, byte[] content) {
            return new IncomingFile(fileName, content.length, () -> content);
        }

        @FunctionalInterface
        public interface FileContent {
            byte[] read() throws IOException;
        }
    }

    public record RejectedFile(String fileName, String reason) {
    }

    public record UploadOutcome(List<IIngestedFileStore.StoredFile> accepted, List<RejectedFile> rejected) {

        /**
         * Whether nothing was stored only because the server had no room to check it.
         */
        public boolean busy() {
            return accepted.isEmpty() && !rejected.isEmpty()
                    && rejected.stream().allMatch(file -> UPLOADS_BUSY.equals(file.reason()));
        }
    }

    public enum DeleteOutcome {
        DELETED, DELETED_BUT_CHUNKS_REMAIN, NOT_FOUND,
        /**
         * The vector store failed to remove the file's chunks, so the file was kept and
         * the delete can be tried again.
         */
        REMOVAL_FAILED,
        /** A run holds the source's claim; deleting under it would race with it. */
        BUSY
    }

    /** Whether the knowledge base currently answers from a file. */
    public enum IndexState {
        /** Uploaded, and no completed run has embedded it yet. */
        NOT_INDEXED,
        /** Its text is in the knowledge base, and the file has not changed since. */
        INDEXED,
        /** It was re-uploaded after it was indexed; the next run picks it up. */
        CHANGED
    }

    public record FileStatus(IIngestedFileStore.StoredFile file, IndexState indexState) {
    }
}
