package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentAccessDeniedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentBusyException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDamagedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDerivedCapException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentRejectedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentTooLargeForMemoryException;
import ai.labs.eddi.engine.attachments.blob.BlobDamagedException;
import com.mongodb.MongoException;
import com.mongodb.MongoGridFSException;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoTimeoutException;

import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.file.NoSuchFileException;
import java.sql.SQLException;
import java.util.Optional;

/**
 * Why the store could not hand out a file that a turn may read, in one sentence
 * for the model and the conversation record. The sentence names no reference,
 * host or text of the store.
 * <p>
 * A file that does not exist and one of another conversation are not a problem
 * of this kind: {@link #of} is empty for both, so that a caller keeps its one
 * answer for the two. The stores check who is asking before they read a byte,
 * so damage is only ever found, and named, for a caller that may read the file.
 *
 * @since 6.8.0
 */
public enum StoredFileProblem {

    /** Bytes are lost for good: asking again brings nothing. */
    DAMAGED("the stored file is damaged: its bytes, or a part of them, are missing or unreadable"),
    /** The store, not the file: it may be read later. */
    UNREACHABLE("the file cannot be read at the moment; try again later");

    private static final int MAX_CAUSE_DEPTH = 10;

    private final String sentence;

    StoredFileProblem(String sentence) {
        this.sentence = sentence;
    }

    /** What to say, without a full stop. */
    public String sentence() {
        return sentence;
    }

    /**
     * What {@code failure}, thrown by a store, says about the file, read from its
     * whole cause chain: the stores report a lost connection and lost bytes alike
     * as an {@link AttachmentStoreException}, and the driver's own exceptions may
     * come through.
     *
     * @return empty for a refusal (not found, not allowed, too large, a quota) and
     *         for anything that does not come from a store
     */
    public static Optional<StoredFileProblem> of(Throwable failure) {
        boolean damaged = false;
        boolean unread = false;
        Throwable at = failure;
        for (int depth = 0; at != null && depth < MAX_CAUSE_DEPTH; depth++, at = at.getCause()) {
            if (refusal(at)) {
                return Optional.empty();
            }
            if (away(at)) {
                return Optional.of(UNREACHABLE);
            }
            damaged |= at instanceof AttachmentDamagedException || at instanceof BlobDamagedException || at instanceof NoSuchFileException
                    || at instanceof MongoGridFSException;
            unread |= at instanceof AttachmentBusyException || at instanceof AttachmentStoreException && at.getCause() != null
                    || at instanceof MongoException;
        }
        if (damaged) {
            return Optional.of(DAMAGED);
        }
        return unread ? Optional.of(UNREACHABLE) : Optional.empty();
    }

    /**
     * {@link #of} for a caller that catches everything a store throws: an unchecked
     * failure that is not the store's is thrown on.
     */
    public static Optional<StoredFileProblem> orThrow(Exception failure) {
        Optional<StoredFileProblem> problem = of(failure);
        if (problem.isEmpty() && failure instanceof RuntimeException unexpected) {
            throw unexpected;
        }
        return problem;
    }

    /** The store said no. */
    private static boolean refusal(Throwable e) {
        return e instanceof AttachmentNotFoundException || e instanceof AttachmentAccessDeniedException
                || e instanceof AttachmentTooLargeForMemoryException || e instanceof AttachmentQuotaExceededException
                || e instanceof AttachmentDerivedCapException || e instanceof AttachmentRejectedException;
    }

    /**
     * The database or the file storage did not answer: says nothing about bytes.
     */
    private static boolean away(Throwable e) {
        return e instanceof MongoTimeoutException || e instanceof MongoSocketException || e instanceof SQLException
                || e instanceof SocketException || e instanceof SocketTimeoutException;
    }
}
