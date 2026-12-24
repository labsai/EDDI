/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import com.fasterxml.jackson.core.JsonParseException;
import com.mongodb.MongoConnectionPoolClearedException;
import com.mongodb.MongoNodeIsRecoveringException;
import com.mongodb.MongoNotPrimaryException;
import com.mongodb.MongoServerUnavailableException;
import com.mongodb.ServerAddress;
import com.mongodb.connection.ClusterId;
import com.mongodb.connection.ServerId;
import org.bson.BsonDocument;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.UnresolvedAddressException;
import java.sql.SQLException;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ConnectionFailure")
class ConnectionFailureTest {

    /**
     * As the Elasticsearch client words an answer it got: it extends IOException.
     */
    private static final class ResponseException extends IOException {
        ResponseException(String message) {
            super(message);
        }
    }

    static Stream<Exception> unreachable() {
        return Stream.of(new ConnectException("Connection refused"), new UnknownHostException("vectors.internal"), new NoRouteToHostException(),
                new SocketException("Connection reset"), new SocketTimeoutException("Read timed out"), new HttpConnectTimeoutException("connect"),
                new UnresolvedAddressException(), new ClosedChannelException(), new EOFException(),
                new IOException("HTTP/1.1 header parser received no bytes"), new IOException("Broken pipe"),
                new SQLException("Connection to db refused", "08001"), new SQLException("shutting down", "57P01"),
                new SQLException("sorry, too many clients already", "53300"), new SQLException("Sorry, acquisition timeout!"),
                new MongoNotPrimaryException(new BsonDocument(), new ServerAddress("db.internal")),
                new MongoNodeIsRecoveringException(new BsonDocument(), new ServerAddress("db.internal")),
                new MongoServerUnavailableException("The server at db.internal is no longer available"),
                new MongoConnectionPoolClearedException(new ServerId(new ClusterId(), new ServerAddress("db.internal")), null));
    }

    @ParameterizedTest
    @MethodSource("unreachable")
    @DisplayName("a connection that was not made, or was lost, however deep in the causes")
    void isOne(Exception failure) {
        assertTrue(ConnectionFailure.isOne(failure));
        assertTrue(ConnectionFailure.isOne(new IllegalStateException(new RuntimeException(failure))));
    }

    static Stream<Exception> answered() {
        return Stream.of(new ResponseException("method [POST], URI [/_bulk], status line [HTTP/1.1 401 Unauthorized]"),
                new JsonParseException(null, "Unexpected character"), new IOException("unexpected answer"),
                new SQLException("permission denied", "42501"), new SQLException("deadlock detected", "40P01"),
                new SQLException("disk full", "53100"), new IllegalArgumentException("dimension 3 is not 2"));
    }

    @ParameterizedTest
    @MethodSource("answered")
    @DisplayName("an answer the caller does not like is not one, also when its type extends IOException")
    void isNotOne(Exception failure) {
        assertFalse(ConnectionFailure.isOne(failure));
        assertFalse(ConnectionFailure.isOne(new IllegalStateException(failure)));
    }

    @Test
    @DisplayName("an end of input on its own is a lost connection, except where stored bytes are read: there a part of a file is missing")
    void endOfStoredBytes() {
        assertTrue(ConnectionFailure.isOne(new IOException(new EOFException())));
        assertFalse(ConnectionFailure.ofStoredBytes(new IOException(new EOFException())));
        assertTrue(ConnectionFailure.ofStoredBytes(new IOException(new SocketException("Connection reset"))));
    }

    @Test
    @DisplayName("a cause chain that turns on itself ends")
    void cyclicCauses() {
        var a = new IllegalStateException("a");
        a.initCause(new IllegalStateException("b", a));
        assertFalse(ConnectionFailure.isOne(a));
    }
}
