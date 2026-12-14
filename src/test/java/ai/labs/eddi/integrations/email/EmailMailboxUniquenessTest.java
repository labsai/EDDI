/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.engine.net.SafeSocketConnector;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ServiceUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * o30-1: the one-mailbox-per-integration rule compared only the free-text
 * {@code platformConfig.address}, but a password connection logs in as its own
 * user name. A second integration with another address on the same connection
 * and host polled the same mailbox.
 */
@DisplayName("EmailChannelSupport — one integration per mailbox, by login")
class EmailMailboxUniquenessTest {

    private ConnectionResolver resolver;
    private EmailIntegrationDirectory directory;
    private EmailChannelSupport support;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        resolver = mock(ConnectionResolver.class);
        Instance<ConnectionResolver> resolvers = mock(Instance.class);
        when(resolvers.isResolvable()).thenReturn(true);
        when(resolvers.get()).thenReturn(resolver);
        directory = mock(EmailIntegrationDirectory.class);
        support = new EmailChannelSupport(mock(SafeSocketConnector.class), resolvers, directory, mock(EmailPollScheduler.class),
                mock(EmailAgentToolsInspector.class));
        var existing = EmailInboundProcessorTest.integration(Map.of());
        when(directory.scan()).thenReturn(List.of(
                new EmailIntegration("existing", existing, EmailChannelSettings.from(existing.getPlatformConfig()))));
    }

    @Test
    @DisplayName("BASIC connection: another address on the same connection and host is refused")
    void sameBasicLoginRefused() {
        when(resolver.authTypeOf("${connection:mailbox}")).thenReturn(Optional.of(AuthType.BASIC));
        var second = EmailInboundProcessorTest.integration(Map.of("address", "someone-else@contoso.com"));

        var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(second, null));

        assertTrue(error.getMessage().contains("already polls this folder"), error.getMessage());
    }

    @Test
    @DisplayName("an OAuth connection may open several mailboxes: another address passes")
    void oauthConnectionMayServeSeveralAddresses() {
        when(resolver.authTypeOf("${connection:mailbox}")).thenReturn(Optional.of(AuthType.OAUTH2_CLIENT_CREDENTIALS));
        var second = EmailInboundProcessorTest.integration(Map.of("address", "someone-else@contoso.com"));

        assertDoesNotThrow(() -> support.validateAgainstDeployment(second, null));
    }

    @Test
    @DisplayName("BASIC connection on another host, or the same integration updated, passes")
    void otherHostOrSelfPasses() {
        when(resolver.authTypeOf("${connection:mailbox}")).thenReturn(Optional.of(AuthType.BASIC));

        assertDoesNotThrow(() -> support.validateAgainstDeployment(
                EmailInboundProcessorTest.integration(Map.of("address", "b@contoso.com", "host", "imap.fabrikam.com")), null));
        assertDoesNotThrow(() -> support.validateAgainstDeployment(EmailInboundProcessorTest.integration(Map.of()), "existing"));
    }

    /** Branch review B-d6: two folders of one account never see the same mail. */
    @Test
    @DisplayName("BASIC connection: another folder of the same mailbox passes")
    void otherFolderPasses() {
        when(resolver.authTypeOf("${connection:mailbox}")).thenReturn(Optional.of(AuthType.BASIC));

        assertDoesNotThrow(() -> support.validateAgainstDeployment(
                EmailInboundProcessorTest.integration(Map.of("address", "sales@contoso.com", "folder", "Sales")), null));
    }

    @Test
    @DisplayName("INBOX is case-insensitive: 'inbox' on the same BASIC login is refused")
    void inboxCaseVariantRefused() {
        when(resolver.authTypeOf("${connection:mailbox}")).thenReturn(Optional.of(AuthType.BASIC));
        var second = EmailInboundProcessorTest.integration(Map.of("address", "someone-else@contoso.com", "folder", "inbox"));

        var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(second, null));

        assertTrue(error.getMessage().contains("already polls this folder"), error.getMessage());
    }

    @Test
    @DisplayName("a failed auth-type lookup refuses the save with a retryable error, not as non-BASIC")
    void failedLookupFailsClosed() {
        when(resolver.authTypeOf("${connection:mailbox}")).thenThrow(new IllegalStateException("registry down"));
        var second = EmailInboundProcessorTest.integration(Map.of("address", "someone-else@contoso.com"));

        assertThrows(ServiceUnavailableException.class, () -> support.validateAgainstDeployment(second, null));
    }
}
