/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentAccessDeniedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentBusyException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDamagedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.blob.BlobDamagedException;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed.Outage;
import ai.labs.eddi.engine.documents.job.StoreFailure.Kind;
import com.mongodb.MongoGridFSException;
import com.mongodb.MongoSocketReadException;
import com.mongodb.MongoWriteException;
import com.mongodb.ServerAddress;
import com.mongodb.WriteError;
import org.bson.BsonDocument;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.SocketException;
import java.nio.file.NoSuchFileException;
import java.sql.SQLException;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("what a failure of the attachment store says about it")
class StoreFailureTest {

    static Stream<Arguments> failures() {
        return Stream.of(Arguments.of(new SQLException("refused", "08001"), Kind.UNREACHABLE),
                Arguments.of(new SocketException("Connection reset"), Kind.UNREACHABLE),
                Arguments.of(new MongoSocketReadException("end of stream", new ServerAddress("db.internal")), Kind.UNREACHABLE),
                Arguments.of(new AttachmentBusyException("Please retry."), Kind.BUSY),
                Arguments.of(new NoSuchFileException("/mnt/blobs/1"), Kind.FILE_MISSING),
                Arguments.of(new SQLException("deadlock detected", "40P01"), Kind.ERROR),
                Arguments.of(new IOException("Input/output error"), Kind.ERROR),
                Arguments.of(new AttachmentDamagedException("no bytes"), Kind.DAMAGED),
                Arguments.of(new BlobDamagedException("chunk 3 is missing"), Kind.DAMAGED),
                Arguments.of(new MongoGridFSException("Missing chunk for file_id"), Kind.DAMAGED), Arguments.of(new EOFException(), Kind.DAMAGED));
    }

    @ParameterizedTest
    @MethodSource("failures")
    @DisplayName("the same cause means the same however the read was made: thrown as it is, wrapped by the store, or from a stream")
    void kinds(Exception cause, Kind kind) {
        var wrapped = new AttachmentStoreException("Failed to load", cause);
        assertEquals(kind, StoreFailure.of(wrapped, false).orElseThrow().kind());
        assertEquals(kind, StoreFailure.of(wrapped, true).orElseThrow().kind());
        if (cause instanceof IOException io) {
            assertEquals(kind, StoreFailure.of(new AttachmentStoreException("x", new UncheckedIOException(io)), false).orElseThrow().kind());
        }
        StoreFailure failure = StoreFailure.of(wrapped, false).orElseThrow();
        assertEquals(Set.of(Kind.UNREACHABLE, Kind.BUSY, Kind.FILE_MISSING, Kind.ERROR).contains(kind), failure.mayPass());
        assertEquals(kind == Kind.UNREACHABLE ? Outage.ATTACHMENT_STORE : Outage.NONE, failure.postponed().outage());
        assertTrue(failure.postponed().countsAsAttempt());
    }

    @Test
    @DisplayName("what the store refuses is an answer, and the reason does not repeat its text")
    void refusals() {
        for (var refusal : new AttachmentStoreException[]{new AttachmentNotFoundException("Attachment not found: 65a1"),
                new AttachmentAccessDeniedException("conversation 65a1 may not"), new AttachmentStoreException("The file 65a1 records no owner.")}) {
            StoreFailure failure = StoreFailure.of(refusal, false).orElseThrow();
            assertEquals(Kind.REFUSED, failure.kind());
            assertFalse(failure.mayPass());
            assertFalse(failure.what().contains("65a1"), failure.what());
        }
    }

    @Test
    @DisplayName("a database's own error in the index stage is the index's, not the store's; what is no store failure is none")
    void notTheStores() {
        var write = new MongoWriteException(new WriteError(2, "bad value", new BsonDocument()), new ServerAddress(), Set.of());
        assertEquals(Kind.ERROR, StoreFailure.of(write, false).orElseThrow().kind());
        assertEquals(Optional.empty(), StoreFailure.of(write, true));
        assertEquals(Optional.empty(), StoreFailure.of(new SQLException("permission denied", "42501"), true));
        assertEquals(Optional.empty(), StoreFailure.of(new IllegalStateException("bug"), false));
    }
}
