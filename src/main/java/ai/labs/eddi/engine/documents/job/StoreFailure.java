package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentAccessDeniedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentBusyException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDamagedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentTooLargeForMemoryException;
import ai.labs.eddi.engine.attachments.blob.BlobDamagedException;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed.Outage;
import ai.labs.eddi.modules.rag.ConnectionFailure;
import com.mongodb.MongoException;
import com.mongodb.MongoGridFSException;

import java.io.EOFException;
import java.nio.file.NoSuchFileException;
import java.sql.SQLException;
import java.util.Optional;

/**
 * What a failure of the document store means for the job that met it, read from
 * the whole cause chain: the stores report a lost connection, a lost file and a
 * refusal alike as a plain {@link AttachmentStoreException}, and which of a
 * file's reads fails ({@code load}, {@code open}, {@code materialize}) decides
 * only how deep the cause lies.
 *
 * @param kind
 *            what happened
 * @param what
 *            a clause for the job's reason, without a host, a reference or text
 *            of the store
 * @since 6.8.0
 */
record StoreFailure(Kind kind, String what) {

    enum Kind {
        /** The store itself: every job would meet it. */
        UNREACHABLE,
        /**
         * One file is not where its record says. It may come back (a volume that is not
         * mounted), so the job tries again, a limited number of times.
         */
        FILE_MISSING,
        /** Another writer was in the way: only this job tries again. */
        BUSY,
        /**
         * The store failed in a way not known to pass, nor to be more than this job's.
         */
        ERROR,
        /** The bytes are gone or cannot be decoded: the job ends. */
        DAMAGED,
        /** The store said no (gone, not allowed, too large): the job ends. */
        REFUSED
    }

    static final String UNREACHABLE = "the document store could not be reached";
    static final String FILE_MISSING = "a stored file of this document could not be found in the file storage";
    static final String BUSY = "another upload held the document store for too long";
    static final String ERROR = "the document store could not read or write a file of this document";
    static final String DAMAGED = "a stored file of this document is damaged: its bytes, or a part of them, are missing or unreadable";

    private static final int MAX_CAUSE_DEPTH = 10;

    /**
     * What {@code failure} says about the store.
     *
     * @param indexStage
     *            whether the INDEX stage met it: there, a database error that no
     *            attachment store reported is the index's own
     * @return empty when the store has nothing to do with it
     */
    static Optional<StoreFailure> of(Throwable failure, boolean indexStage) {
        if (ConnectionFailure.ofStoredBytes(failure)) {
            return Optional.of(new StoreFailure(Kind.UNREACHABLE, UNREACHABLE));
        }
        if (find(failure, AttachmentBusyException.class) != null) {
            return Optional.of(new StoreFailure(Kind.BUSY, BUSY));
        }
        if (find(failure, NoSuchFileException.class) != null) {
            return Optional.of(new StoreFailure(Kind.FILE_MISSING, FILE_MISSING));
        }
        if (find(failure, AttachmentDamagedException.class) != null || find(failure, BlobDamagedException.class) != null
                || find(failure, MongoGridFSException.class) != null || find(failure, EOFException.class) != null) {
            return Optional.of(new StoreFailure(Kind.DAMAGED, DAMAGED));
        }
        AttachmentStoreException reported = find(failure, AttachmentStoreException.class);
        if (reported != null) {
            return Optional.of(reported.getCause() != null ? new StoreFailure(Kind.ERROR, ERROR) : new StoreFailure(Kind.REFUSED, refusal(reported)));
        }
        if (!indexStage && (find(failure, MongoException.class) != null || find(failure, SQLException.class) != null)) {
            return Optional.of(new StoreFailure(Kind.ERROR, ERROR));
        }
        return Optional.empty();
    }

    private static String refusal(AttachmentStoreException reported) {
        if (reported instanceof AttachmentNotFoundException) {
            return "a stored file of this document no longer exists";
        }
        if (reported instanceof AttachmentAccessDeniedException) {
            return "the document may no longer be read by the conversation it was uploaded to";
        }
        if (reported instanceof AttachmentTooLargeForMemoryException) {
            return "a stored file of this document is too large to be read at once (eddi.attachments.max-size-bytes)";
        }
        if (reported instanceof AttachmentQuotaExceededException) {
            return "a storage quota is used up";
        }
        return "the document store refused a file of this document";
    }

    /** Whether another attempt may do better. */
    boolean mayPass() {
        return kind != Kind.DAMAGED && kind != Kind.REFUSED;
    }

    /** The postponement for a failure that {@link #mayPass}. */
    Postponed postponed() {
        return new Postponed(what, true, what, kind == Kind.UNREACHABLE ? Outage.ATTACHMENT_STORE : Outage.NONE);
    }

    private static <T extends Throwable> T find(Throwable failure, Class<T> type) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
        }
        return null;
    }
}
