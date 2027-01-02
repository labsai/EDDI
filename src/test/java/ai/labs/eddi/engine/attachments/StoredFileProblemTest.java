package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentAccessDeniedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentBusyException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDamagedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentRejectedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentTooLargeForMemoryException;
import ai.labs.eddi.engine.attachments.blob.BlobDamagedException;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoGridFSException;
import com.mongodb.MongoTimeoutException;
import org.bson.BsonDocument;
import com.mongodb.ServerAddress;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.nio.file.NoSuchFileException;
import java.sql.SQLException;
import java.util.Optional;
import java.util.stream.Stream;

import static ai.labs.eddi.engine.attachments.StoredFileProblem.DAMAGED;
import static ai.labs.eddi.engine.attachments.StoredFileProblem.UNREACHABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("what a store's failure says about a file")
class StoredFileProblemTest {

    private static AttachmentStoreException wrapping(Throwable cause) {
        return new AttachmentStoreException("Failed to read the attachment's bytes", cause);
    }

    static Stream<Throwable> lost() {
        return Stream.of(new AttachmentDamagedException("Attachment x has no bytes"), new MongoGridFSException("Could not find file chunk"),
                wrapping(new MongoGridFSException("Could not find file chunk")), wrapping(new NoSuchFileException("blob")),
                wrapping(new BlobDamagedException("chunk 3 is missing")), new IllegalStateException(new BlobDamagedException("chunk 3 is missing")));
    }

    static Stream<Throwable> away() {
        return Stream.of(new MongoTimeoutException("no server"), wrapping(new SQLException("no connection")),
                wrapping(new IOException("the storage answered 503")), new AttachmentBusyException("retry"),
                new MongoCommandException(new BsonDocument(), new ServerAddress()), wrapping(new NoSuchFileExceptionBehind(new ConnectException())));
    }

    /** Damage that a lost connection caused is no damage. */
    private static final class NoSuchFileExceptionBehind extends BlobDamagedException {
        NoSuchFileExceptionBehind(Throwable cause) {
            super("the object ended early");
            initCause(cause);
        }
    }

    static Stream<Throwable> refusals() {
        return Stream.of(new AttachmentNotFoundException("x"), new AttachmentAccessDeniedException("x"),
                new IllegalStateException(new AttachmentAccessDeniedException("x")),
                new AttachmentTooLargeForMemoryException(9, 5), new AttachmentStoreException("some refusal"),
                because(new AttachmentNotFoundException("x"), new NoSuchFileException("blob")),
                because(new AttachmentAccessDeniedException("x"), new MongoGridFSException("chunk")),
                because(new AttachmentTooLargeForMemoryException(9, 5), new SQLException("no connection")),
                new AttachmentRejectedException("x"), because(new AttachmentRejectedException("x"), new SQLException("no connection")),
                wrapping(new AttachmentNotFoundException("x")));
    }

    /** A refusal stays one, whatever made the store refuse. */
    private static Throwable because(Throwable refusal, Throwable cause) {
        return refusal.initCause(cause);
    }

    @ParameterizedTest
    @MethodSource("lost")
    void lostBytes(Throwable failure) {
        assertEquals(Optional.of(DAMAGED), StoredFileProblem.of(failure));
    }

    @ParameterizedTest
    @MethodSource("away")
    @DisplayName("a store that does not answer says nothing about the bytes")
    void unreachable(Throwable failure) {
        assertEquals(Optional.of(UNREACHABLE), StoredFileProblem.of(failure));
    }

    @ParameterizedTest
    @MethodSource("refusals")
    @DisplayName("not found and not allowed are not told apart, nor from any other refusal")
    void refused(Throwable failure) {
        assertEquals(Optional.empty(), StoredFileProblem.of(failure));
    }

    @Test
    @DisplayName("a failure that is not a store's is thrown on")
    void anotherFailure() {
        var other = new UncheckedIOException(new IOException("a PDF that ends early"));
        assertSame(other, assertThrows(UncheckedIOException.class, () -> StoredFileProblem.orThrow(other)));
        assertEquals(Optional.empty(), StoredFileProblem.orThrow(new AttachmentNotFoundException("x")));
        assertEquals(Optional.of(DAMAGED), StoredFileProblem.orThrow(new MongoGridFSException("chunk")));
    }
}
