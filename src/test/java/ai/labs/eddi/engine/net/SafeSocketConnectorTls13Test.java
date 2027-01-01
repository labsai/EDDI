/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.net;

import ai.labs.eddi.modules.llm.tools.UrlValidationUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code eddi.email.tls13-only}: against a loopback server that speaks only TLS
 * 1.2, the option is what decides whether the handshake succeeds — so the test
 * proves the option, not the server, refuses 1.2.
 */
class SafeSocketConnectorTls13Test {

    private SSLServerSocket server;
    private Thread serverThread;

    @AfterEach
    void stop() throws Exception {
        if (server != null) {
            server.close();
        }
        if (serverThread != null) {
            serverThread.join(5_000);
        }
    }

    /**
     * A TLS server on loopback with the test certificate, limited to
     * {@code protocols}.
     */
    private int serve(String... protocols) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(E2eMailServers.keystore())) {
            keyStore.load(in, E2eMailServers.PASSWORD.toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(keyStore, E2eMailServers.PASSWORD.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        server = (SSLServerSocket) context.getServerSocketFactory().createServerSocket(0, 1, InetAddress.getLoopbackAddress());
        server.setEnabledProtocols(protocols);
        serverThread = new Thread(() -> {
            try (SSLSocket accepted = (SSLSocket) server.accept()) {
                accepted.setSoTimeout(5_000);
                accepted.startHandshake();
            } catch (IOException e) {
                // A refused handshake or a closed server socket ends the thread.
            }
        }, "tls13-test-server");
        serverThread.setDaemon(true);
        serverThread.start();
        return server.getLocalPort();
    }

    private static SafeSocketConnector connector(boolean tls13Only) throws Exception {
        return new SafeSocketConnector(List.of(), E2eMailServers::resolve, UrlValidationUtils::isPrivateAddress, E2eMailServers.clientContext(),
                Duration.ofSeconds(5), Duration.ofSeconds(5), tls13Only);
    }

    private static SafeSocketConnector.Endpoint endpoint(int port) {
        return SafeSocketTestSupport.loopback(E2eMailServers.IMAP_HOST, port, SafeSocketConnector.Protocol.IMAP,
                SafeSocketConnector.TlsMode.IMPLICIT);
    }

    @Test
    @DisplayName("by default a TLS 1.2-only server is still reached, over TLS 1.2")
    void defaultAcceptsTls12() throws Exception {
        int port = serve("TLSv1.2");
        try (Socket socket = connector(false).connect(endpoint(port))) {
            assertEquals("TLSv1.2", ((SSLSocket) socket).getSession().getProtocol());
        }
    }

    @Test
    @DisplayName("with tls13-only, the same TLS 1.2-only server is refused at the handshake")
    void tls13OnlyRefusesTls12() throws Exception {
        int port = serve("TLSv1.2");
        assertThrows(SSLHandshakeException.class, () -> connector(true).connect(endpoint(port)).close());
    }

    @Test
    @DisplayName("with tls13-only, a TLS 1.3 server is reached over TLS 1.3")
    void tls13OnlyAcceptsTls13() throws Exception {
        int port = serve("TLSv1.3", "TLSv1.2");
        try (Socket socket = connector(true).connect(endpoint(port))) {
            assertEquals("TLSv1.3", ((SSLSocket) socket).getSession().getProtocol());
        }
    }

    @Test
    @DisplayName("Angus Mail is told the same protocol list")
    void angusProtocols() throws Exception {
        var endpoint = new SafeSocketConnector.Endpoint("imap.example.com", 993, SafeSocketConnector.Protocol.IMAP,
                SafeSocketConnector.TlsMode.IMPLICIT, InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34}));

        Properties strict = connector(true).angusProperties(endpoint);
        Properties lenient = connector(false).angusProperties(endpoint);

        assertEquals("TLSv1.3", strict.getProperty("mail.imap.ssl.protocols"));
        assertEquals("TLSv1.3 TLSv1.2", lenient.getProperty("mail.imap.ssl.protocols"));
    }

    @Test
    @DisplayName("the public single-argument constructor keeps TLS 1.2 allowed")
    void publicConstructorDefault() throws Exception {
        var endpoint = new SafeSocketConnector.Endpoint("smtp.example.com", 465, SafeSocketConnector.Protocol.SMTP,
                SafeSocketConnector.TlsMode.IMPLICIT, InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34}));
        Map<Object, Object> properties = new SafeSocketConnector(Optional.empty()).angusProperties(endpoint);
        assertEquals("TLSv1.3 TLSv1.2", properties.get("mail.smtp.ssl.protocols"));
    }
}
