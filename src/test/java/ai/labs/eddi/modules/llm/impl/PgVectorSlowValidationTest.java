/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A real pool and the real driver against a server that accepts every login but
 * never answers the check of a borrowed connection.
 */
@DisplayName("pgvector pools against a server too slow to pass the connection check")
class PgVectorSlowValidationTest {

    /** Just enough of the PostgreSQL protocol to log a client in. */
    private static final class MuteAfterLogin implements AutoCloseable {

        final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        final AtomicInteger logins = new AtomicInteger();
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();

        MuteAfterLogin() throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket socket = server.accept();
                        sockets.add(socket);
                        Thread.ofVirtual().start(() -> serve(socket));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        private void serve(Socket socket) {
            try (socket) {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                OutputStream out = socket.getOutputStream();
                // SSL and GSS encryption requests are refused until the startup message
                // arrives
                while (true) {
                    byte[] body = in.readNBytes(in.readInt() - 4);
                    if (body.length == 4 && body[0] == 4 && body[1] == (byte) 0xd2) {
                        out.write('N');
                    } else {
                        break;
                    }
                }
                ByteArrayOutputStream reply = new ByteArrayOutputStream();
                message(reply, 'R', new byte[4]);
                for (String parameter : List.of("server_version\00016.0", "client_encoding\000UTF8", "DateStyle\000ISO",
                        "integer_datetimes\000on", "standard_conforming_strings\000on")) {
                    message(reply, 'S', (parameter + "\000").getBytes(StandardCharsets.UTF_8));
                }
                message(reply, 'K', new byte[8]);
                message(reply, 'Z', new byte[]{'I'});
                logins.incrementAndGet();
                out.write(reply.toByteArray());
                out.flush();
                answerSetup(in, out);
            } catch (IOException e) {
                // the client gave up on the connection
            }
        }

        /**
         * Answers what opening a connection asks for, the driver's
         * {@code SET application_name} and the pool's read of the isolation level.
         * Everything else, the pool's check of a borrowed connection among it, goes
         * unanswered.
         */
        private static void answerSetup(DataInputStream in, OutputStream out) throws IOException {
            boolean isolationAsked = false;
            while (true) {
                int type = in.read();
                if (type < 0) {
                    return;
                }
                String body = new String(in.readNBytes(in.readInt() - 4), StandardCharsets.UTF_8);
                ByteArrayOutputStream reply = new ByteArrayOutputStream();
                if (type == 'Q' && body.startsWith("SET ")) {
                    message(reply, 'C', "SET\000".getBytes(StandardCharsets.UTF_8));
                    message(reply, 'Z', new byte[]{'I'});
                } else if (type == 'P') {
                    isolationAsked = body.contains("TRANSACTION ISOLATION");
                } else if (type == 'S' && isolationAsked) {
                    isolationAsked = false;
                    message(reply, '1', new byte[0]);
                    message(reply, '2', new byte[0]);
                    message(reply, 'T', isolationColumn());
                    message(reply, 'D', oneValue("read committed"));
                    message(reply, 'C', "SHOW\000".getBytes(StandardCharsets.UTF_8));
                    message(reply, 'Z', new byte[]{'I'});
                }
                out.write(reply.toByteArray());
                out.flush();
            }
        }

        private static byte[] isolationColumn() throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeShort(1);
            out.writeBytes("transaction_isolation\000");
            out.writeInt(0); // table
            out.writeShort(0); // column
            out.writeInt(25); // text
            out.writeShort(-1); // variable length
            out.writeInt(-1);
            out.writeShort(0); // text format
            return bytes.toByteArray();
        }

        private static byte[] oneValue(String value) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeShort(1);
            out.writeInt(value.length());
            out.writeBytes(value);
            return bytes.toByteArray();
        }

        private static void message(ByteArrayOutputStream target, char type, byte[] body) throws IOException {
            DataOutputStream out = new DataOutputStream(target);
            out.write(type);
            out.writeInt(body.length + 4);
            out.write(body);
        }

        @Override
        public void close() throws IOException {
            server.close();
            for (Socket socket : sockets) {
                socket.close();
            }
        }
    }

    private static SQLException borrowFailure(DataSource pool) throws Exception {
        FutureTask<SQLException> borrow = new FutureTask<>(() -> assertThrows(SQLException.class, pool::getConnection));
        Thread.ofPlatform().daemon().start(borrow);
        // without a bound on the borrow it never ends; a bounded one takes a few
        // seconds
        return borrow.get(20, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("a borrow gives up once its budget is spent, and gives the pool slot back")
    void borrowIsBounded() throws Exception {
        PgVectorConnectionPools pools = new PgVectorConnectionPools(Duration.ofSeconds(1));
        try (MuteAfterLogin server = new MuteAfterLogin()) {
            DataSource pool = pools.get(server.server.getInetAddress().getHostAddress(), server.server.getLocalPort(), "db", "user", "secret", 1);

            SQLException first = borrowFailure(pool);
            assertTrue(first.getMessage().contains("No usable connection"), first::toString);
            assertEquals(2, server.logins.get(), "the failed connection is replaced once, then the borrow stops");

            // with one slot, a connection kept by the first borrow would make this one
            // wait for the whole acquisition timeout
            SQLException second = borrowFailure(pool);
            assertTrue(second.getMessage().contains("No usable connection"), second::toString);
        } finally {
            // not before the server is gone: closing waits for a borrow in progress
            pools.closeAll();
        }
    }
}
