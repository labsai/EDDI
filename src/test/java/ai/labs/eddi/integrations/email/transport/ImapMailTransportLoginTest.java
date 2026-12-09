/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.transport;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.engine.net.SafeSocketConnector;
import jakarta.enterprise.inject.Instance;
import jakarta.mail.AuthenticationFailedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Which login the IMAP side makes: a {@code MAILBOX}-bound connection logs in
 * with the integration's own mailbox grant (and nothing else), every other
 * OAuth connection as before, and an unlinked mailbox fails as
 * {@code NOT_CONNECTED} so the poller can tell the owners what to do.
 */
class ImapMailTransportLoginTest {

    private static final String REFERENCE = "${connection:gws-mailbox}";
    private static final URI IMAP = URI.create("imaps://imap.gmail.com");

    private ConnectionResolver resolver;
    private ImapMailTransport transport;
    private EmailChannelSettings settings;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        resolver = mock(ConnectionResolver.class);
        Instance<ConnectionResolver> resolvers = mock(Instance.class);
        when(resolvers.isResolvable()).thenReturn(true);
        when(resolvers.get()).thenReturn(resolver);
        transport = new ImapMailTransport(mock(SafeSocketConnector.class), (host, port) -> null, resolvers);
        settings = EmailChannelSettings.from(Map.of("transport", "imap", "connection", "gws-mailbox", "host", "imap.gmail.com", "address",
                "support@company.example"));
        when(resolver.authTypeOf(REFERENCE)).thenReturn(Optional.of(AuthType.OAUTH2_AUTHORIZATION_CODE));
    }

    @Test
    @DisplayName("a MAILBOX connection logs in with the integration's own mailbox grant, never the generic token path")
    void mailboxUsesMailboxToken() throws Exception {
        when(resolver.bindingOf(REFERENCE)).thenReturn(Optional.of(Binding.MAILBOX));
        when(resolver.resolveMailboxAccessToken(eq(REFERENCE), eq(IMAP), eq("support@company.example"), any())).thenReturn("ya29.mailbox");

        assertArrayEquals(new String[]{"support@company.example", "ya29.mailbox", "XOAUTH2"}, transport.login(settings));
        verify(resolver, never()).resolveAccessToken(anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("a SERVICE OAuth connection still takes the client-credentials token")
    void serviceOAuthUnchanged() throws Exception {
        when(resolver.authTypeOf(REFERENCE)).thenReturn(Optional.of(AuthType.OAUTH2_CLIENT_CREDENTIALS));
        when(resolver.bindingOf(REFERENCE)).thenReturn(Optional.of(Binding.SERVICE));
        when(resolver.resolveAccessToken(eq(REFERENCE), eq(IMAP), isNull(), any())).thenReturn("eyJ.service");

        assertArrayEquals(new String[]{"support@company.example", "eyJ.service", "XOAUTH2"}, transport.login(settings));
        verify(resolver, never()).resolveMailboxAccessToken(anyString(), any(), anyString(), any());
    }

    @Test
    @DisplayName("NOT_CONNECTED on a non-MAILBOX connection stays CREDENTIAL — owners are not told to link a mailbox")
    void notConnectedOnServiceIsCredential() {
        when(resolver.authTypeOf(REFERENCE)).thenReturn(Optional.of(AuthType.OAUTH2_CLIENT_CREDENTIALS));
        when(resolver.bindingOf(REFERENCE)).thenReturn(Optional.of(Binding.SERVICE));
        when(resolver.resolveAccessToken(eq(REFERENCE), eq(IMAP), isNull(), any()))
                .thenThrow(new ConnectionException(ConnectionException.Reason.NOT_CONNECTED, "grant disappeared mid-refresh"));

        assertEquals(MailboxException.Category.CREDENTIAL, assertThrows(MailboxException.class, () -> transport.login(settings)).getCategory());
    }

    @Test
    @DisplayName("a refused login keeps only an allow-listed response code, never the server's text (which can echo the password)")
    void refusedLoginCarriesNoServerText() {
        String password = "Hunter2-fake-imap-pw";
        var direct = ImapMailTransport.loginRefused("imap.gmail.com", "gws-mailbox", "PLAIN LOGIN",
                new AuthenticationFailedException("[AUTHENTICATIONFAILED] Invalid credentials for support@company.example / " + password));
        assertEquals(MailboxException.Category.AUTHENTICATION, direct.getCategory());
        assertEquals("The IMAP server imap.gmail.com refused the login of connection 'gws-mailbox' (PLAIN LOGIN): [AUTHENTICATIONFAILED].",
                direct.getMessage());

        var nested = ImapMailTransport.loginRefused("imap.gmail.com", "gws-mailbox", "XOAUTH2",
                new AuthenticationFailedException("login failed", new IllegalStateException("[" + password + "] [ALERT] " + password)));
        assertEquals("The IMAP server imap.gmail.com refused the login of connection 'gws-mailbox' (XOAUTH2).", nested.getMessage(),
                "neither bracketed free text nor a code outside the allow-list is copied");
        assertFalse(nested.getMessage().contains(password));
    }

    @Test
    @DisplayName("an unlinked mailbox fails NOT_CONNECTED; any other credential failure stays CREDENTIAL")
    void notConnectedCategory() {
        when(resolver.bindingOf(REFERENCE)).thenReturn(Optional.of(Binding.MAILBOX));
        when(resolver.resolveMailboxAccessToken(eq(REFERENCE), eq(IMAP), eq("support@company.example"), any()))
                .thenThrow(new ConnectionException(ConnectionException.Reason.NOT_CONNECTED, "not linked"));

        assertEquals(MailboxException.Category.NOT_CONNECTED, assertThrows(MailboxException.class, () -> transport.login(settings)).getCategory());

        doThrow(new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "blip")).when(resolver)
                .resolveMailboxAccessToken(eq(REFERENCE), eq(IMAP), eq("support@company.example"), any());
        assertEquals(MailboxException.Category.CREDENTIAL, assertThrows(MailboxException.class, () -> transport.login(settings)).getCategory());
    }
}
