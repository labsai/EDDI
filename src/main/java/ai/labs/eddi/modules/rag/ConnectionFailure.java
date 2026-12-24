/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.rag;

import ai.labs.eddi.datastore.ConnectionWaitTimeouts;
import com.mongodb.MongoConnectionPoolClearedException;
import com.mongodb.MongoNodeIsRecoveringException;
import com.mongodb.MongoNotPrimaryException;
import com.mongodb.MongoServerUnavailableException;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoTimeoutException;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.UnresolvedAddressException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Whether a call to a vector store, an embedding provider or the attachment
 * store failed because the other side could not be reached, as opposed to
 * answering with a refusal.
 * <p>
 * The types are listed one by one. An {@link IOException} as such says nothing:
 * a client's "HTTP 401" and an unreadable JSON answer extend it too, and trying
 * those again changes nothing.
 *
 * @since 6.8.0
 */
public final class ConnectionFailure {

    private static final int MAX_CAUSE_DEPTH = 10;

    /** Compared by name: the stores' clients bring them, EDDI does not use them. */
    private static final Set<String> BY_NAME = Set.of("org.apache.http.conn.ConnectTimeoutException", "org.apache.http.NoHttpResponseException",
            "org.apache.http.ConnectionClosedException", "org.apache.hc.core5.http.NoHttpResponseException",
            "org.apache.hc.core5.http.ConnectionClosedException", "org.apache.hc.core5.http.ConnectionRequestTimeoutException");

    /**
     * Exceptions of an answer that came with an HTTP status. Their text, and that
     * of whatever wraps them, can quote the answer's body, which says nothing about
     * the connection. By name, as {@link #BY_NAME}.
     */
    private static final Set<String> WITH_HTTP_STATUS = Set.of("org.elasticsearch.client.ResponseException",
            "co.elastic.clients.transport.rest5_client.low_level.ResponseException", "co.elastic.clients.transport.TransportException",
            "dev.langchain4j.exception.HttpException");

    private static final String GRPC_STATUS = "io.grpc.StatusRuntimeException";

    /**
     * How the JDK's HTTP client and the socket layer word a connection the other
     * side closed before the whole answer had arrived; there is no type for it.
     */
    private static final Pattern DROPPED = Pattern.compile(
            "header parser received no bytes|EOF reached while reading|content(?:-length: \\d+)?, bytes received"
                    + "|chunked transfer encoding, state|^connection closed|broken pipe|connection reset"
                    + "|connection was forcibly closed|connection was aborted",
            Pattern.CASE_INSENSITIVE);

    private ConnectionFailure() {
    }

    /** Whether {@code failure} or one of its causes is a failure to connect. */
    public static boolean isOne(Throwable failure) {
        return isOne(failure, true);
    }

    /**
     * As {@link #isOne}, for a read of stored bytes: there, an {@link EOFException}
     * on its own is a file with a part missing, not a connection that ended.
     */
    public static boolean ofStoredBytes(Throwable failure) {
        return isOne(failure, false);
    }

    private static boolean isOne(Throwable failure, boolean endOfInput) {
        if (ConnectionWaitTimeouts.isConnectionWaitTimeout(failure)) {
            return true;
        }
        boolean byText = !hasHttpStatus(failure);
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
            if (network(current, byText) || (endOfInput && current instanceof EOFException) || database(current)
                    || BY_NAME.contains(current.getClass().getName())) {
                return true;
            }
            if (GRPC_STATUS.equals(current.getClass().getName()) && String.valueOf(current.getMessage()).startsWith("UNAVAILABLE")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasHttpStatus(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
            if (WITH_HTTP_STATUS.contains(current.getClass().getName())) {
                return true;
            }
        }
        return false;
    }

    /** {@link SocketException} covers a refused connection and a missing route. */
    private static boolean network(Throwable e, boolean byText) {
        return e instanceof SocketException || e instanceof UnknownHostException || e instanceof SocketTimeoutException
                || e instanceof HttpTimeoutException || e instanceof UnresolvedAddressException || e instanceof ClosedChannelException
                || (byText && e instanceof IOException && e.getMessage() != null && DROPPED.matcher(e.getMessage()).find());
    }

    private static boolean database(Throwable e) {
        // Not primary, recovering: a replica set between two primaries. Unavailable,
        // pool cleared: the driver gave the server up; both extend MongoClientException
        // only, not one of the types above them here
        if (e instanceof MongoSocketException || e instanceof MongoTimeoutException || e instanceof MongoNotPrimaryException
                || e instanceof MongoNodeIsRecoveringException || e instanceof MongoServerUnavailableException
                || e instanceof MongoConnectionPoolClearedException || e instanceof SQLTransientConnectionException
                || e instanceof SQLNonTransientConnectionException) {
            return true;
        }
        // 08: connection exception; 57P: the server is shutting down or starting;
        // 53300: it takes no more connections
        return e instanceof SQLException sql && sql.getSQLState() != null
                && (sql.getSQLState().startsWith("08") || sql.getSQLState().startsWith("57P") || sql.getSQLState().equals("53300"));
    }
}
