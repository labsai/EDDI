/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.channels.model.EmailSenderLists;
import ai.labs.eddi.configs.channels.model.EmailSenderRoles;
import ai.labs.eddi.configs.channels.rest.RestChannelIntegrationStore;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.MailboxGrants;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.mail.SmimeTestCertificates;
import ai.labs.eddi.engine.net.SafeSocketConnector;
import ai.labs.eddi.engine.net.SocketPolicyException;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailSuppressionStore;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import ai.labs.eddi.utils.LogCaptureSupport.CapturedRecord;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static ai.labs.eddi.utils.LogCaptureSupport.captureRecordsOf;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The deployment checks of {@link EmailChannelSupport} for conversation mode:
 * the SMTP relay passes the <em>author</em> socket policy, and the connection
 * may log in to the SMTP origin as well as the IMAP one.
 */
class EmailChannelSupportTest {

    private SafeSocketConnector connector;
    private ConnectionResolver resolver;
    private EmailIntegrationDirectory directory;
    private EmailChannelSupport support;
    private IEmailSuppressionStore suppressions;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        connector = mock(SafeSocketConnector.class);
        resolver = mock(ConnectionResolver.class);
        Instance<ConnectionResolver> resolvers = mock(Instance.class);
        when(resolvers.isResolvable()).thenReturn(true);
        when(resolvers.get()).thenReturn(resolver);
        directory = mock(EmailIntegrationDirectory.class);
        when(directory.scan()).thenReturn(List.of());
        support = new EmailChannelSupport(connector, resolvers, directory, mock(EmailPollScheduler.class), mock(EmailAgentToolsInspector.class));
        suppressions = mock(IEmailSuppressionStore.class);
        Instance<IEmailSuppressionStore> store = mock(Instance.class);
        when(store.isResolvable()).thenReturn(true);
        when(store.get()).thenReturn(suppressions);
        support.suppressions = store;
    }

    private static ChannelIntegrationConfiguration conversation() {
        var configuration = EmailInboundProcessorTest.integration(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com"));
        return configuration;
    }

    @Test
    @DisplayName("conversation mode checks the SMTP host under the author policy and both origins on the connection")
    void conversationChecks() throws Exception {
        assertDoesNotThrow(() -> support.validateAgainstDeployment(conversation(), null));

        verify(connector).resolve("smtp.contoso.com", 587, SafeSocketConnector.Protocol.SMTP);
        verify(connector, never()).resolveOperator(anyString(), anyInt(), any(), any());
        verify(resolver).requireMailLoginTarget("${connection:mailbox}", URI.create("imaps://imap.contoso.com"));
        verify(resolver).requireMailLoginTarget("${connection:mailbox}", URI.create("smtp://smtp.contoso.com:587"));
    }

    @Test
    @DisplayName("an SMTP host the author policy refuses refuses the save")
    void smtpHostRefused() throws Exception {
        when(connector.resolve("smtp.contoso.com", 587, SafeSocketConnector.Protocol.SMTP))
                .thenThrow(new SocketPolicyException(SocketPolicyException.Reason.PRIVATE_ADDRESS, "resolves to a private address"));

        var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(conversation(), null));
        assertTrue(error.getMessage().contains("platformConfig.smtpHost"), error.getMessage());
    }

    @Test
    @DisplayName("a connection whose allowlist lacks the SMTP origin refuses the save, naming the origin")
    void smtpOriginRequired() {
        doThrow(new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, "not on the allowlist")).when(resolver)
                .requireMailLoginTarget(eq("${connection:mailbox}"), eq(URI.create("smtp://smtp.contoso.com:587")));

        var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(conversation(), null));
        assertTrue(error.getMessage().contains("smtp://smtp.contoso.com:587"), error.getMessage());
    }

    @Test
    @DisplayName("trigger mode never resolves an SMTP host or asks for an SMTP origin")
    void triggerModeNoSmtp() throws Exception {
        support.validateAgainstDeployment(EmailInboundProcessorTest.integration(Map.of()), null);

        verify(connector, never()).resolve(anyString(), anyInt(), eq(SafeSocketConnector.Protocol.SMTP));
        verify(resolver, never()).requireMailLoginTarget(anyString(), eq(URI.create("smtp://null:587")));
    }

    private static EmailIntegrationDirectory.EmailIntegration other(Map<String, String> platformConfig) {
        var configuration = EmailInboundProcessorTest.integration(platformConfig);
        return new EmailIntegrationDirectory.EmailIntegration("ffffffffffffffffffffffff", configuration,
                EmailChannelSettings.from(configuration.getPlatformConfig()));
    }

    @Test
    @DisplayName("an alias that is another integration's address or alias, or an address that is another's alias, refuses the save")
    void aliasClash() {
        when(directory.scan()).thenReturn(List.of(other(Map.of("address", "orders@contoso.com", "aliases", "sales@contoso.com"))));

        for (String aliases : List.of("orders@contoso.com", "Sales@contoso.com")) {
            var error = assertThrows(BadRequestException.class,
                    () -> support.validateAgainstDeployment(EmailInboundProcessorTest.integration(Map.of("aliases", aliases)), null));
            assertTrue(error.getMessage().contains("already the address or an alias of another email integration"), error.getMessage());
        }
        var ownIsAlias = assertThrows(BadRequestException.class,
                () -> support.validateAgainstDeployment(EmailInboundProcessorTest.integration(Map.of("address", "sales@contoso.com")), null));
        assertTrue(ownIsAlias.getMessage().contains("already the address or an alias"), ownIsAlias.getMessage());
        assertDoesNotThrow(() -> support.validateAgainstDeployment(EmailInboundProcessorTest.integration(Map.of("aliases", "ap@contoso.com")), null));
        assertDoesNotThrow(() -> support.validateAgainstDeployment(EmailInboundProcessorTest.integration(Map.of("aliases", "sales@contoso.com")),
                "ffffffffffffffffffffffff"), "an integration never clashes with itself");
    }

    @Test
    @DisplayName("an alias that is a plus-address of another integration's address, or the reverse, refuses the save")
    void aliasPlusAddressClash() {
        when(directory.scan()).thenReturn(List.of(other(Map.of("address", "orders@contoso.com", "aliases", "sales+eu@contoso.com"))));

        var aliasIsOthersPlus = assertThrows(BadRequestException.class,
                () -> support.validateAgainstDeployment(EmailInboundProcessorTest.integration(Map.of("aliases", "Orders+Urgent@contoso.com")), null));
        assertTrue(aliasIsOthersPlus.getMessage().contains("already the address or an alias of another email integration"),
                aliasIsOthersPlus.getMessage());
        var othersAliasIsOurPlus = assertThrows(BadRequestException.class,
                () -> support.validateAgainstDeployment(EmailInboundProcessorTest.integration(Map.of("address", "sales@contoso.com")), null));
        assertTrue(othersAliasIsOurPlus.getMessage().contains("already the address or an alias"), othersAliasIsOurPlus.getMessage());
        assertDoesNotThrow(
                () -> support.validateAgainstDeployment(EmailInboundProcessorTest.integration(Map.of("aliases", "orders-eu@contoso.com")), null),
                "a different local part is not a plus-address");
    }

    @Nested
    @DisplayName("emailControl.smime against the deployment")
    class Smime {

        void certificate(String issuedTo) throws Exception {
            certificate(SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid(issuedTo)));
        }

        @SuppressWarnings("unchecked")
        void certificate(SmimeTestCertificates.Issued issued) throws Exception {
            String pem = SmimeTestCertificates.pem(issued);
            when(resolver.resolveSmimeSigning(eq("${connection:cert}"), any(), any()))
                    .thenReturn(new ConnectionResolver.SmimeMaterial("cert", pem, null));
            Instance<EmailSmimeSigning> signing = mock(Instance.class);
            when(signing.isResolvable()).thenReturn(true);
            EmailSmimeSigning real = new EmailSmimeSigning(mockResolvers());
            when(signing.get()).thenReturn(real);
            support.smimeSigning = signing;
        }

        @SuppressWarnings("unchecked")
        Instance<ConnectionResolver> mockResolvers() {
            Instance<ConnectionResolver> resolvers = mock(Instance.class);
            when(resolvers.isResolvable()).thenReturn(true);
            when(resolvers.get()).thenReturn(resolver);
            return resolvers;
        }

        ChannelIntegrationConfiguration signed(EmailControl.SignMode sign) {
            var configuration = conversation();
            configuration.setEmailControl(new EmailControl(new EmailControl.Smime(sign, "cert")));
            return configuration;
        }

        @Test
        @DisplayName("under 'required' a certificate for another address refuses the save (SAN mismatch)")
        void requiredMismatchRefused() throws Exception {
            certificate("ceo@contoso.com");
            var error = assertThrows(BadRequestException.class,
                    () -> support.validateAgainstDeployment(signed(EmailControl.SignMode.REQUIRED), null));
            assertTrue(error.getMessage().contains("issued to ceo@contoso.com"), error.getMessage());
        }

        @Test
        @DisplayName("under 'true' the same certificate saves with a warning")
        void onMismatchWarns() throws Exception {
            certificate("ceo@contoso.com");
            assertDoesNotThrow(() -> support.validateAgainstDeployment(signed(EmailControl.SignMode.TRUE), null));
            assertTrue(support.warnings(signed(EmailControl.SignMode.TRUE)).contains(EmailChannelSettings.WARNING_SMIME_CERTIFICATE_UNUSABLE));
        }

        @Test
        @DisplayName("a certificate for the mailbox saves under 'required'; its private CA is reported as untrusted")
        void requiredMatchSaves() throws Exception {
            certificate("invoices@contoso.com");
            assertDoesNotThrow(() -> support.validateAgainstDeployment(signed(EmailControl.SignMode.REQUIRED), null));
            var warnings = support.warnings(signed(EmailControl.SignMode.REQUIRED));
            assertTrue(warnings.contains(EmailChannelSettings.WARNING_SMIME_UNTRUSTED_CHAIN), warnings.toString());
            assertFalse(warnings.contains(EmailChannelSettings.WARNING_SMIME_CERTIFICATE_UNUSABLE), warnings.toString());
        }

        @Test
        @DisplayName("an RSA-2048 certificate saves with the weak-key warning; a P-384 one without it")
        void weakKeyWarns() throws Exception {
            certificate("invoices@contoso.com");
            assertTrue(support.warnings(signed(EmailControl.SignMode.TRUE)).contains(EmailChannelSettings.WARNING_SMIME_WEAK_KEY));

            certificate(SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid("invoices@contoso.com").ec(),
                    SmimeTestCertificates.ecKey("secp384r1")));
            var warnings = support.warnings(signed(EmailControl.SignMode.TRUE));
            assertFalse(warnings.contains(EmailChannelSettings.WARNING_SMIME_WEAK_KEY), warnings.toString());
            assertFalse(warnings.contains(EmailChannelSettings.WARNING_SMIME_CERTIFICATE_UNUSABLE), warnings.toString());
        }

        @Test
        @DisplayName("minimumKey 'strong' under 'required' refuses an RSA-2048 certificate and accepts a P-384 one")
        void strongMinimumUnderRequired() throws Exception {
            var configuration = conversation();
            configuration.setEmailControl(
                    new EmailControl(new EmailControl.Smime(EmailControl.SignMode.REQUIRED, "cert", EmailControl.MinimumKey.STRONG)));

            certificate("invoices@contoso.com");
            var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(configuration, null));
            assertTrue(error.getMessage().contains("minimumKey"), error.getMessage());

            certificate(SmimeTestCertificates.issue(SmimeTestCertificates.Leaf.valid("invoices@contoso.com").ec(),
                    SmimeTestCertificates.ecKey("secp384r1")));
            assertDoesNotThrow(() -> support.validateAgainstDeployment(configuration, null));
        }

        @Test
        @DisplayName("a connection that is not SMIME_SIGNING, or does not allow the relay, refuses the save")
        void wrongConnection() {
            doThrow(new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT, "Connection 'cert' is BASIC, not SMIME_SIGNING"))
                    .when(resolver).requireSmimeSigningTarget(eq("${connection:cert}"), any());
            var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(signed(EmailControl.SignMode.TRUE), null));
            assertTrue(error.getMessage().contains("emailControl.smime.connection"), error.getMessage());
        }

        @SuppressWarnings("unchecked")
        void caller(IConnectionStore connections, ResourceAccessGuard access) {
            // Built before the stubbing below: mockResolvers() stubs too.
            var real = new ChannelConnectionCredentials(mockResolvers(), null, connections, access);
            Instance<ChannelConnectionCredentials> credentials = mock(Instance.class);
            when(credentials.isResolvable()).thenReturn(true);
            when(credentials.get()).thenReturn(real);
            support.connectionCredentials = credentials;
        }

        @Test
        @DisplayName("a signing connection the caller may not use is refused like a missing one, before anything describes it")
        void signingConnectionNeedsUse() throws Exception {
            var connections = mock(IConnectionStore.class);
            when(connections.idOfName(anyString(), eq("mailbox"))).thenReturn("m1");
            when(connections.idOfName(anyString(), eq("cert"))).thenReturn("c1");
            var access = mock(ResourceAccessGuard.class);
            doThrow(new ForbiddenException()).when(access).requireUseAccess("c1", "connection");
            caller(connections, access);

            var forbidden = assertThrows(BadRequestException.class,
                    () -> support.validateAgainstDeployment(signed(EmailControl.SignMode.REQUIRED), null));
            assertTrue(forbidden.getMessage().contains("emailControl.smime.connection: no usable connection 'cert'"), forbidden.getMessage());
            verify(resolver, never()).requireSmimeSigningTarget(anyString(), any());
            verify(resolver, never()).resolveSmimeSigning(anyString(), any(), any());

            when(connections.idOfName(anyString(), eq("cert"))).thenReturn(null);
            var missing = assertThrows(BadRequestException.class,
                    () -> support.validateAgainstDeployment(signed(EmailControl.SignMode.REQUIRED), null));
            assertTrue(missing.getMessage().equals(forbidden.getMessage()), "a missing and a forbidden connection read the same");
        }

        @Test
        @DisplayName("the mail login connection needs use access too")
        void mailLoginNeedsUse() throws Exception {
            var connections = mock(IConnectionStore.class);
            when(connections.idOfName(anyString(), eq("mailbox"))).thenReturn("m1");
            var access = mock(ResourceAccessGuard.class);
            doThrow(new ForbiddenException()).when(access).requireUseAccess("m1", "connection");
            caller(connections, access);

            var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(conversation(), null));
            assertTrue(error.getMessage().contains("platformConfig.connection: no usable connection 'mailbox'"), error.getMessage());
            verify(resolver, never()).requireMailLoginTarget(anyString(), any());
            // The auth type of a connection the caller may not use is not looked up either:
            // it would
            // show up as a duplicate-login error and tell a caller without USE that it
            // exists.
            verify(resolver, never()).authTypeOf(anyString());
        }

        /** Every connection exists, and the caller may use none of them. */
        ResourceAccessGuard denyEveryConnection() throws Exception {
            var connections = mock(IConnectionStore.class);
            when(connections.idOfName(anyString(), eq("mailbox"))).thenReturn("m1");
            when(connections.idOfName(anyString(), eq("cert"))).thenReturn("c1");
            when(connections.idOfName(anyString(), eq("other"))).thenReturn("o1");
            var access = mock(ResourceAccessGuard.class);
            doThrow(new ForbiddenException()).when(access).requireUseAccess(anyString(), eq("connection"));
            caller(connections, access);
            return access;
        }

        ChannelIntegrationConfiguration withPlatformConfig(ChannelIntegrationConfiguration configuration, String key, String value) {
            var platformConfig = new HashMap<>(configuration.getPlatformConfig());
            platformConfig.put(key, value);
            configuration.setPlatformConfig(platformConfig);
            return configuration;
        }

        @Test
        @DisplayName("an update that keeps the stored connections needs no USE on them; one that names another connection does")
        void keptConnectionsNeedNoUse() throws Exception {
            certificate("invoices@contoso.com");
            var access = denyEveryConnection();
            var stored = signed(EmailControl.SignMode.REQUIRED);

            assertDoesNotThrow(() -> support.validateAgainstDeployment(signed(EmailControl.SignMode.REQUIRED), "int-1", stored),
                    "an edit of the sender lists, the roles or a held-mail decision keeps both connections");
            verify(access, never()).requireUseAccess(anyString(), anyString());

            var otherMailbox = withPlatformConfig(signed(EmailControl.SignMode.REQUIRED), "connection", "other");
            var mailbox = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(otherMailbox, "int-1", stored));
            assertTrue(mailbox.getMessage().contains("platformConfig.connection: no usable connection 'other'"), mailbox.getMessage());
            assertFalse(mailbox.getMessage().contains("emailControl.smime.connection"), mailbox.getMessage());

            var otherCertificate = conversation();
            otherCertificate.setEmailControl(new EmailControl(new EmailControl.Smime(EmailControl.SignMode.REQUIRED, "other")));
            var signing = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(otherCertificate, "int-1", stored));
            assertTrue(signing.getMessage().contains("emailControl.smime.connection: no usable connection 'other'"), signing.getMessage());
            assertFalse(signing.getMessage().contains("platformConfig.connection"), signing.getMessage());

            assertThrows(BadRequestException.class,
                    () -> support.validateAgainstDeployment(signed(EmailControl.SignMode.REQUIRED), null, null),
                    "a create, or an update whose stored version could not be read, checks every connection");
        }

        @Test
        @DisplayName("the same connection put to a new use is checked: another mail host, or signing switched on")
        void connectionPutToANewUseNeedsUse() throws Exception {
            certificate("invoices@contoso.com");
            denyEveryConnection();

            var repointed = withPlatformConfig(signed(EmailControl.SignMode.REQUIRED), "host", "imap.fabrikam.com");
            var login = assertThrows(BadRequestException.class,
                    () -> support.validateAgainstDeployment(repointed, "int-1", signed(EmailControl.SignMode.REQUIRED)));
            assertTrue(login.getMessage().contains("platformConfig.connection: no usable connection 'mailbox'"), login.getMessage());

            var signingWasOff = signed(EmailControl.SignMode.FALSE);
            var signing = assertThrows(BadRequestException.class,
                    () -> support.validateAgainstDeployment(signed(EmailControl.SignMode.REQUIRED), "int-1", signingWasOff));
            assertTrue(signing.getMessage().contains("emailControl.smime.connection: no usable connection 'cert'"), signing.getMessage());
            assertFalse(signing.getMessage().contains("platformConfig.connection"), signing.getMessage());
        }

        @Test
        @DisplayName("another mailbox address on the same connection needs USE, whatever the auth type; the same address does not")
        void changedAddressNeedsUse() throws Exception {
            var access = denyEveryConnection();
            for (AuthType authType : List.of(AuthType.OAUTH2_CLIENT_CREDENTIALS, AuthType.OAUTH2_AUTHORIZATION_CODE, AuthType.BASIC)) {
                when(resolver.authTypeOf("${connection:mailbox}")).thenReturn(Optional.of(authType));
                for (var stored : List.of(conversation(), EmailInboundProcessorTest.integration(Map.of()))) {
                    var moved = EmailInboundProcessorTest.integration(stored.getPlatformConfig());
                    withPlatformConfig(moved, "address", "ceo@contoso.com");
                    var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(moved, "int-1", stored),
                            authType.name());
                    assertTrue(error.getMessage().contains("platformConfig.connection: no usable connection 'mailbox'"), error.getMessage());
                }
            }
            verify(resolver, never()).requireMailLoginTarget(anyString(), any());

            clearInvocations(access);
            var respelled = withPlatformConfig(conversation(), "address", "Invoices@Contoso.com");
            withPlatformConfig(respelled, "senderAllowlist", "*@partner.com");
            assertDoesNotThrow(() -> support.validateAgainstDeployment(respelled, "int-1", conversation()),
                    "the login uses the normalised address, so another spelling is the same mailbox");
            verify(access, never()).requireUseAccess(anyString(), anyString());

            doNothing().when(access).requireUseAccess("m1", "connection");
            var allowed = withPlatformConfig(conversation(), "address", "orders@contoso.com");
            assertDoesNotThrow(() -> support.validateAgainstDeployment(allowed, "int-1", conversation()), "a caller with USE may move it");
            verify(access).requireUseAccess("m1", "connection");
        }

        @Test
        @DisplayName("another mailbox address needs USE on the signing connection too, before its certificate is looked at")
        void changedAddressNeedsUseOfTheSigningConnection() throws Exception {
            certificate("invoices@contoso.com");
            var connections = mock(IConnectionStore.class);
            when(connections.idOfName(anyString(), eq("mailbox"))).thenReturn("m1");
            when(connections.idOfName(anyString(), eq("cert"))).thenReturn("c1");
            var access = mock(ResourceAccessGuard.class);
            doThrow(new ForbiddenException()).when(access).requireUseAccess("c1", "connection");
            caller(connections, access);

            for (var sign : List.of(EmailControl.SignMode.TRUE, EmailControl.SignMode.REQUIRED)) {
                var moved = withPlatformConfig(signed(sign), "address", "orders@contoso.com");
                var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(moved, "int-1", signed(sign)),
                        sign.name());
                assertTrue(error.getMessage().contains("emailControl.smime.connection: no usable connection 'cert'"), error.getMessage());
                assertFalse(error.getMessage().contains("platformConfig.connection"), error.getMessage());
            }
            verify(resolver, never()).requireSmimeSigningTarget(anyString(), any());
            verify(resolver, never()).resolveSmimeSigning(anyString(), any(), any());
        }

        @Test
        @DisplayName("switching replies on through a relay the integration already named needs USE; switching them off does not")
        void repliesSwitchedOnNeedUse() throws Exception {
            var access = denyEveryConnection();
            var trigger = EmailInboundProcessorTest.integration(Map.of("smtpHost", "smtp.contoso.com"));

            var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(conversation(), "int-1", trigger));
            assertTrue(error.getMessage().contains("platformConfig.connection: no usable connection 'mailbox'"), error.getMessage());

            // The signing connection signs those replies: it is checked as well.
            var signedTrigger = withPlatformConfig(signed(EmailControl.SignMode.TRUE), "mode", "trigger");
            var signing = assertThrows(BadRequestException.class,
                    () -> support.validateAgainstDeployment(signed(EmailControl.SignMode.TRUE), "int-1", signedTrigger));
            assertTrue(signing.getMessage().contains("emailControl.smime.connection: no usable connection 'cert'"), signing.getMessage());

            clearInvocations(access);
            assertDoesNotThrow(() -> support.validateAgainstDeployment(trigger, "int-1", conversation()));
            verify(access, never()).requireUseAccess(anyString(), anyString());
        }

        @Test
        @DisplayName("another folder, another processed action and a changed send-out need USE; switching send-out off does not")
        void newUsesOfTheMailboxNeedUse() throws Exception {
            denyEveryConnection();
            var stored = conversation();
            var one = withSendOut("*@partner.com");
            for (var changed : List.of(withPlatformConfig(conversation(), "folder", "HR/Confidential"),
                    withPlatformConfig(conversation(), "processedAction", "move:Elsewhere"), one)) {
                var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(changed, "int-1", stored));
                assertTrue(error.getMessage().contains("platformConfig.connection: no usable connection 'mailbox'"), error.getMessage());
            }
            assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(withSendOut("*@elsewhere.com"), "int-1", one));
            assertDoesNotThrow(() -> support.validateAgainstDeployment(withSendOut("*@partner.com"), "int-1", one));
            assertDoesNotThrow(() -> support.validateAgainstDeployment(stored, "int-1", one));
        }

        @Test
        @DisplayName("with send-out on, letting another agent or role send needs USE; fewer recipients or a lower limit do not")
        void wideningSendOutNeedsUse() throws Exception {
            denyEveryConnection();
            var stored = sendOut(List.of("*@partner.com", "*@other.com"), 10);
            assertDoesNotThrow(() -> support.validateAgainstDeployment(sendOut(List.of("*@other.com", "*@partner.com"), 10), "int-1", stored));
            assertDoesNotThrow(() -> support.validateAgainstDeployment(sendOut(List.of("*@other.com"), 5), "int-1", stored));
            assertThrows(BadRequestException.class,
                    () -> support.validateAgainstDeployment(sendOut(List.of("*@other.com"), 11), "int-1", stored));

            var target = sendOut(List.of("*@other.com"), 10);
            target.getTargets().getFirst().setSendOutTarget(true);
            assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(target, "int-1", stored));
            assertDoesNotThrow(() -> support.validateAgainstDeployment(sendOut(List.of("*@other.com"), 10), "int-1", target));

            var role = sendOut(List.of("*@other.com"), 10);
            role.getEmailControl().setRolePolicies(Map.of("staff", new EmailControl.RolePolicy(null, null, null, true, null)));
            assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(role, "int-1", stored));
        }

        @Test
        @DisplayName("with send-out on, every edit that lets another sender ask for a send needs USE")
        void widerSendOutSendersNeedUse() throws Exception {
            denyEveryConnection();
            var guest = role("guest", "bob@contoso.com");
            var staff = role("staff", "alice@contoso.com", "*@team.contoso.com");
            var stored = reach(List.of(guest, staff));

            for (var roles : List.of(
                    // a new sender, a domain, subdomains
                    List.of(guest, role("staff", "alice@contoso.com", "*@team.contoso.com", "carol@contoso.com")),
                    List.of(guest, role("staff", "alice@contoso.com", "*@team.contoso.com", "*@partner.com")),
                    List.of(guest, role("staff", "alice@contoso.com", "*@team.contoso.com", "*@*.team.contoso.com")),
                    // a sender moved to the send-out role
                    List.of(role("guest", "dave@contoso.com"), role("staff", "alice@contoso.com", "*@team.contoso.com", "bob@contoso.com")))) {
                assertNeedsUse(reach(roles), stored);
            }

            // Roles are first match: losing or moving the earlier role is a new assignment.
            var wide = role("staff", "*@contoso.com");
            var shadowed = reach(List.of(guest, wide));
            assertNeedsUse(reach(List.of(wide)), shadowed);
            assertNeedsUse(reach(List.of(wide, guest)), shadowed);
            assertNeedsUse(reach(List.of(role("guest", "dave@contoso.com"), wide)), shadowed);
        }

        @Test
        @DisplayName("sender lists, target senders and a role's targets or tools that let another sender ask for a send need USE")
        void widerSendOutGatesNeedUse() throws Exception {
            denyEveryConnection();
            var roles = List.of(role("staff", "*@contoso.com"));
            var open = reach(roles);
            var allowed = withPlatformConfig(reach(roles), "senderAllowlist", "alice@contoso.com");
            assertNeedsUse(withPlatformConfig(reach(roles), "senderAllowlist", "alice@contoso.com, carol@contoso.com"), allowed);
            assertNeedsUse(open, allowed);
            assertNeedsUse(open, withPlatformConfig(reach(roles), "senderBlocklist", "mallory@contoso.com"));

            var restricted = reach(roles);
            restricted.getTargets().getFirst().setAllowedSenders(List.of("alice@contoso.com"));
            assertNeedsUse(open, restricted);

            var otherTarget = withPolicy(reach(roles), new EmailControl.RolePolicy(List.of("other"), null, null, true, null));
            assertNeedsUse(open, otherTarget);
            var noTools = withPolicy(reach(roles), new EmailControl.RolePolicy(null, List.of(), null, true, null));
            assertNeedsUse(open, noTools);
        }

        @Test
        @DisplayName("where not-allowlisted mail is held for review, the allowlist keeps nobody from asking for a send")
        void reviewedAllowlistIsNoGate() throws Exception {
            denyEveryConnection();
            var guest = role("guest", "dave@contoso.com");
            var dropped = withPlatformConfig(reach(List.of(guest, role("staff", "alice@contoso.com"))), "senderAllowlist",
                    "alice@contoso.com");
            var reviewed = heldForReview(withPlatformConfig(reach(List.of(guest, role("staff", "alice@contoso.com"))), "senderAllowlist",
                    "alice@contoso.com"));
            var wider = heldForReview(withPlatformConfig(reach(List.of(guest, role("staff", "alice@contoso.com", "carol@contoso.com"))),
                    "senderAllowlist", "alice@contoso.com"));

            // A reviewer can release anyone's held mail, which then runs under its role.
            assertNeedsUse(wider, reviewed);
            var wideRole = withPlatformConfig(reach(List.of(role("staff", "*@contoso.com"))), "senderAllowlist", "alice@contoso.com");
            assertNeedsUse(heldForReview(wideRole), withPlatformConfig(reach(List.of(role("staff", "*@contoso.com"))), "senderAllowlist",
                    "alice@contoso.com"));
            // Switching it on lets nobody new in while only listed senders may send.
            assertDoesNotThrow(() -> support.validateAgainstDeployment(reviewed, "int-1", dropped));
        }

        private ChannelIntegrationConfiguration heldForReview(ChannelIntegrationConfiguration config) {
            config.getEmailControl().setOnRefused(new EmailControl.OnRefused(EmailControl.OnRefused.REVIEW, null, null));
            return config;
        }

        @Test
        @DisplayName("with send-out on, edits that add nobody who can ask for a send need no USE")
        void narrowerSendOutNeedsNoUse() throws Exception {
            var access = denyEveryConnection();
            var guest = role("guest", "bob@contoso.com");
            var staff = role("staff", "alice@contoso.com", "*@team.contoso.com");
            var stored = reach(List.of(guest, staff));
            clearInvocations(access);

            for (var roles : List.of(
                    List.of(guest, role("staff", "alice@contoso.com")),
                    List.of(role("guest", "bob@contoso.com", "alice@contoso.com"), staff),
                    List.of(guest, staff, role("late", "*@partner.com")),
                    // already covered by the domain
                    List.of(guest, role("staff", "alice@contoso.com", "*@team.contoso.com", "eve@team.contoso.com")),
                    // no longer listed: role default, which never sends out
                    List.of(staff, role("guest", "zed@contoso.com")))) {
                assertDoesNotThrow(() -> support.validateAgainstDeployment(reach(roles), "int-1", stored));
            }
            var narrowed = withPlatformConfig(reach(List.of(guest, staff)), "senderAllowlist", "alice@contoso.com");
            assertDoesNotThrow(() -> support.validateAgainstDeployment(narrowed, "int-1", stored));
            var unprivileged = withPlatformConfig(reach(List.of(guest, staff)), "senderAllowlist", "alice@contoso.com, zed@partner.com");
            assertDoesNotThrow(() -> support.validateAgainstDeployment(unprivileged, "int-1", narrowed));
            verify(access, never()).requireUseAccess(anyString(), anyString());
        }

        private void assertNeedsUse(ChannelIntegrationConfiguration changed, ChannelIntegrationConfiguration stored) {
            var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(changed, "int-1", stored));
            assertTrue(error.getMessage().contains("platformConfig.connection: no usable connection 'mailbox'"), error.getMessage());
        }

        private static EmailControl.SenderRole role(String name, String... senders) {
            return new EmailControl.SenderRole(name, List.of(senders));
        }

        /** Send-out on, one send-out target; every role but guest and late may send. */
        private ChannelIntegrationConfiguration reach(List<EmailControl.SenderRole> roles) {
            var config = withSendOut("*@partner.com");
            var target = EmailInboundProcessorTest.target("intake", EmailInboundProcessorTest.AGENT);
            target.setSendOutTarget(true);
            config.setTargets(List.of(target, EmailInboundProcessorTest.target("other", "another-agent")));
            Map<String, EmailControl.RolePolicy> policies = new HashMap<>();
            for (var role : roles) {
                boolean sends = !role.role().equals("guest") && !role.role().equals("late");
                policies.put(role.role(), new EmailControl.RolePolicy(null, null, null, sends, null));
            }
            config.getEmailControl().setSenderRoles(roles);
            config.getEmailControl().setRolePolicies(policies);
            return config;
        }

        private ChannelIntegrationConfiguration withPolicy(ChannelIntegrationConfiguration config, EmailControl.RolePolicy staff) {
            config.getEmailControl().setRolePolicies(Map.of("staff", staff));
            return config;
        }

        private ChannelIntegrationConfiguration sendOut(List<String> recipients, int maxPerDay) {
            var config = withSendOut("x");
            config.getEmailControl().setSendOut(new EmailControl.SendOut(true, recipients, null, null, maxPerDay, null, null, null));
            return config;
        }

        private ChannelIntegrationConfiguration withSendOut(String recipients) {
            var config = conversation();
            var control = config.getEmailControl() == null ? new EmailControl() : config.getEmailControl();
            control.setSendOut(new EmailControl.SendOut(true, List.of(recipients), null, null, null, null, null, null));
            config.setEmailControl(control);
            return config;
        }

        @Test
        @DisplayName("when the USE check is unavailable, a changed connection is refused and a kept one is not")
        @SuppressWarnings("unchecked")
        void useCheckUnavailable() {
            Instance<ChannelConnectionCredentials> credentials = mock(Instance.class);
            when(credentials.isResolvable()).thenReturn(false);
            support.connectionCredentials = credentials;
            var stored = conversation();

            assertDoesNotThrow(() -> support.validateAgainstDeployment(conversation(), "int-1", stored));
            var changed = withPlatformConfig(conversation(), "connection", "other");
            var error = assertThrows(BadRequestException.class, () -> support.validateAgainstDeployment(changed, "int-1", stored));
            assertTrue(error.getMessage().contains("platformConfig.connection could not be checked right now"), error.getMessage());
        }

        @Test
        @DisplayName("a sender-list and a roles edit by an editor without USE on the integration's connections succeed")
        @SuppressWarnings("unchecked")
        void targetedEditsKeepTheirConnections() throws Exception {
            certificate("invoices@contoso.com");
            denyEveryConnection();
            String id = "aabbccddee1122334455aabb";
            var channelStore = mock(IChannelIntegrationStore.class);
            when(channelStore.getCurrentResourceId(id)).thenReturn(new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return id;
                }

                @Override
                public Integer getVersion() {
                    return 3;
                }
            });
            // A fresh copy per read, as a real store answers.
            when(channelStore.read(id, 3)).thenAnswer(invocation -> signed(EmailControl.SignMode.REQUIRED));
            when(channelStore.update(eq(id), eq(3), any())).thenReturn(4);
            IDocumentDescriptorStore descriptors = mock(IDocumentDescriptorStore.class);
            when(descriptors.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false))).thenReturn(List.of());
            Instance<EmailChannelSupport> supports = mock(Instance.class);
            when(supports.isResolvable()).thenReturn(true);
            when(supports.get()).thenReturn(support);
            var rest = new RestChannelIntegrationStore(channelStore, descriptors, mock(ResourceAccessGuard.class), supports);

            Response senders = rest.updateEmailSenders(id, new EmailSenderLists.UpdateRequest(3,
                    new EmailSenderLists.Entries(List.of("bob@partner.com"), List.of()), null, "partner onboarding", null));
            assertEquals(200, senders.getStatus());
            Response roles = rest.updateEmailRoles(id, new EmailSenderRoles.UpdateRequest(3,
                    List.of(new EmailControl.SenderRole("customer", List.of("*@customer-a.com"))),
                    Map.of("customer", new EmailControl.RolePolicy(List.of("intake"), null, null, null, null)), "customer role"));
            assertEquals(200, roles.getStatus());
        }

        @Test
        @DisplayName("a trigger-mode integration with an smtpHost checks the relay for its self-test")
        void triggerModeWithRelay() throws Exception {
            support.validateAgainstDeployment(EmailInboundProcessorTest.integration(Map.of("smtpHost", "smtp.contoso.com")), null);
            verify(connector).resolve("smtp.contoso.com", 587, SafeSocketConnector.Protocol.SMTP);
            verify(resolver).requireMailLoginTarget("${connection:mailbox}", URI.create("smtp://smtp.contoso.com:587"));
        }
    }

    @Test
    @DisplayName("clearing a suppression takes a plain address; deleting the integration drops its list")
    void suppressions() {
        when(suppressions.remove("int-1", "Alice@Example.com")).thenReturn(true);

        assertTrue(support.clearSuppression("int-1", "Alice@Example.com"), "the store gets the spelling of the request");
        assertFalse(support.clearSuppression("int-1", "bob@example.com"));
        assertThrows(BadRequestException.class, () -> support.clearSuppression("int-1", "not an address"));
        support.afterDelete("int-1");
        verify(suppressions).removeAll("int-1");
    }

    private static IEmailMessageLedger.LedgerEntry row(String integrationId, IEmailMessageLedger.Direction direction, String messageId) {
        Instant now = Instant.parse("2026-11-17T10:00:00Z");
        return new IEmailMessageLedger.LedgerEntry(UUID.randomUUID().toString(), integrationId,
                direction == IEmailMessageLedger.Direction.IN ? IEmailMessageLedger.Kind.TRIGGER : IEmailMessageLedger.Kind.REPLY, direction,
                messageId, null, "ref", integrationId + direction + messageId, "alice@example.com", IEmailMessageLedger.State.DONE, 0, null, null,
                null,
                null, now, now, now.plus(Duration.ofDays(30)));
    }

    @Test
    @DisplayName("mail log: one integration's rows only; lookup finds IN and OUT rows, bracketed or bare, never a marker row; blank or overlong ids are refused")
    @SuppressWarnings("unchecked")
    void mailLogIsScopedToTheIntegration() {
        InMemoryEmailMessageLedger ledger = new InMemoryEmailMessageLedger();
        Instance<IEmailMessageLedger> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(ledger);
        support.ledger = instance;
        ledger.insertIfAbsent(row("int-1", IEmailMessageLedger.Direction.IN, "<m1@x.example>"));
        ledger.insertIfAbsent(row("int-1", IEmailMessageLedger.Direction.OUT, "<m1@x.example>"));
        ledger.insertIfAbsent(row("int-2", IEmailMessageLedger.Direction.IN, "<m1@x.example>"));
        ledger.insertIfAbsent(row("int-2", IEmailMessageLedger.Direction.IN, "<m2@x.example>"));

        var page = support.mailLog("int-1", IEmailMessageLedger.LedgerQuery.all(50));
        assertEquals(2, page.rows().size());
        assertTrue(page.rows().stream().allMatch(r -> r.integrationId().equals("int-1")));

        var found = support.lookup("int-1", " m1@x.example ");
        assertEquals(2, found.size());
        assertEquals(IEmailMessageLedger.Direction.IN, found.get(0).direction(), "inbound first");
        assertTrue(found.stream().allMatch(r -> r.integrationId().equals("int-1")));
        assertTrue(support.lookup("int-1", "<m2@x.example>").isEmpty(), "another integration's mail is not found");

        Instant now = Instant.parse("2026-11-17T10:00:00Z");
        ledger.insertIfAbsent(new IEmailMessageLedger.LedgerEntry(UUID.randomUUID().toString(), "int-1", IEmailMessageLedger.Kind.TRIGGER,
                IEmailMessageLedger.Direction.IN, "dkim-signature:abc", null, "signature-of:x", "int-1INdkim-signature:abc",
                "alice@example.com", IEmailMessageLedger.State.REFUSED, 0, null, null, null, IEmailMessageLedger.MARKER_REASON, now, now,
                now.plus(Duration.ofDays(30))));
        assertTrue(support.lookup("int-1", "dkim-signature:abc").isEmpty(), "a signature marker row is not a mail: its key finds nothing");
        assertThrows(BadRequestException.class, () -> support.lookup("int-1", " "));
        assertThrows(BadRequestException.class, () -> support.lookup("int-1", "<" + "a".repeat(600) + "@x.example>"));
        assertThrows(BadRequestException.class, () -> support.lookup("int-1", "missing:" + (char) 0 + "x"), "a NUL is a 400, not a 500");
        assertThrows(BadRequestException.class, () -> support.lookup("int-1", "<m1" + (char) 0 + "@x.example>"));
    }

    @SuppressWarnings("unchecked")
    private MailboxGrants mailboxGrants() {
        MailboxGrants grants = mock(MailboxGrants.class);
        Instance<MailboxGrants> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(grants);
        support.mailboxGrants = instance;
        return grants;
    }

    @Test
    @DisplayName("a MAILBOX connection whose mailbox is not linked saves with email.mailbox-not-linked")
    void mailboxNotLinkedWarning() {
        MailboxGrants grants = mailboxGrants();
        when(resolver.bindingOf("${connection:mailbox}")).thenReturn(Optional.of(Binding.MAILBOX));
        when(grants.isLinked("mailbox", "invoices@contoso.com")).thenReturn(false);

        assertTrue(support.warnings(EmailInboundProcessorTest.integration(Map.of())).contains(EmailChannelSettings.WARNING_MAILBOX_NOT_LINKED));
        assertDoesNotThrow(() -> support.validateAgainstDeployment(EmailInboundProcessorTest.integration(Map.of()), null),
                "an unlinked mailbox is a warning, never a refused save");
    }

    private List<String> sendOutWarnings(Boolean enabled, Boolean allowReplies, String window) {
        var configuration = conversation();
        configuration.setEmailControl(new EmailControl(List.of(), Map.of(),
                new EmailControl.SendOut(enabled, List.of("*@customer.com"), null, null, null, null, allowReplies, window), List.of()));
        return support.warnings(configuration);
    }

    @Test
    @DisplayName("a send-out replyWindow longer than the ledger retention saves with a warning, never clamped or refused")
    void replyWindowBeyondRetentionWarns() {
        String warning = EmailChannelSettings.WARNING_REPLY_WINDOW_EXCEEDS_RETENTION;
        assertTrue(sendOutWarnings(true, true, "P31D").contains(warning));
        assertTrue(sendOutWarnings(true, null, "P31D").contains(warning), "answers are allowed by default");
        assertFalse(sendOutWarnings(true, true, "P30D").contains(warning), "within the retention");
        assertFalse(sendOutWarnings(true, true, null).contains(warning), "the default window");
        assertFalse(sendOutWarnings(true, false, "P31D").contains(warning), "answers switched off");
        assertFalse(sendOutWarnings(false, true, "P31D").contains(warning), "send-out switched off");
        support.ledgerRetention = Duration.ofDays(7);
        assertTrue(sendOutWarnings(true, true, null).contains(warning), "the default window, a short retention");
    }

    @Test
    @DisplayName("a linked mailbox, or a connection of any other binding, gets no such warning")
    void noWarningWhenLinkedOrNotMailbox() {
        MailboxGrants grants = mailboxGrants();
        when(resolver.bindingOf("${connection:mailbox}")).thenReturn(Optional.of(Binding.MAILBOX));
        when(grants.isLinked("mailbox", "invoices@contoso.com")).thenReturn(true);
        assertFalse(support.warnings(EmailInboundProcessorTest.integration(Map.of())).contains(EmailChannelSettings.WARNING_MAILBOX_NOT_LINKED));

        when(resolver.bindingOf("${connection:mailbox}")).thenReturn(Optional.of(Binding.SERVICE));
        assertFalse(support.warnings(EmailInboundProcessorTest.integration(Map.of())).contains(EmailChannelSettings.WARNING_MAILBOX_NOT_LINKED));
        verify(grants, never()).isLinked("other", "invoices@contoso.com");
    }

    @Test
    @DisplayName("the clear-suppression log line names the address by keyed pseudonym, never by the address or its unkeyed hash")
    @SuppressWarnings("unchecked")
    void clearSuppressionLogsPseudonym() {
        GdprPseudonymizer pseudonymizer = mock(GdprPseudonymizer.class);
        when(pseudonymizer.pseudonymFor("alice@example.com")).thenReturn("gdpr-erased:k1:keyed-token");
        Instance<GdprPseudonymizer> pseudonymizers = mock(Instance.class);
        when(pseudonymizers.isResolvable()).thenReturn(true);
        when(pseudonymizers.get()).thenReturn(pseudonymizer);
        support.pseudonymizer = pseudonymizers;
        when(suppressions.remove("int-1", "alice@example.com")).thenReturn(true);

        List<CapturedRecord> lines = captureRecordsOf(EmailChannelSupport.class, () -> support.clearSuppression("int-1", "Alice@Example.com"));

        assertTrue(lines.stream().anyMatch(line -> line.message().contains("gdpr-erased:k1:keyed-token")), "names the pseudonym: " + lines);
        assertNoAddress(lines, "alice@example.com");
    }

    @Test
    @DisplayName("the pseudonym is that of the address as it is compared")
    @SuppressWarnings("unchecked")
    void clearSuppressionPseudonymOfTheSameAddress() {
        String kelvinSign = Character.toString(0x212A);
        GdprPseudonymizer pseudonymizer = mock(GdprPseudonymizer.class);
        Instance<GdprPseudonymizer> pseudonymizers = mock(Instance.class);
        when(pseudonymizers.isResolvable()).thenReturn(true);
        when(pseudonymizers.get()).thenReturn(pseudonymizer);
        support.pseudonymizer = pseudonymizers;

        support.clearSuppression("int-1", kelvinSign + "IM@Example.com");

        verify(pseudonymizer).pseudonymFor(kelvinSign + "im@example.com");
    }

    @Test
    @DisplayName("without a pseudonymizer the clear-suppression log line names no address at all")
    void clearSuppressionLogsNoAddressWithoutPseudonymizer() {
        when(suppressions.remove("int-1", "alice@example.com")).thenReturn(false);

        List<CapturedRecord> lines = captureRecordsOf(EmailChannelSupport.class, () -> support.clearSuppression("int-1", "alice@example.com"));

        assertFalse(lines.isEmpty(), "the administrator action is still logged");
        assertNoAddress(lines, "alice@example.com");
    }

    private static void assertNoAddress(List<CapturedRecord> lines, String normalized) {
        // The bare hex, so neither the sha256: form nor any other wrapping slips past.
        String unkeyedHex = IEmailSuppressionStore.hash(normalized).substring("sha256:".length());
        for (CapturedRecord line : lines) {
            String message = line.message().toLowerCase(Locale.ROOT);
            assertFalse(message.contains(normalized), "the address reached the log: " + line.message());
            assertFalse(message.contains(unkeyedHex), "the unkeyed SHA-256 of the address reached the log: " + line.message());
        }
    }

    @Test
    @DisplayName("a certificate check's sentence continues the 'required, but …' message in lower case; acronyms are kept")
    void lowerFirstContinuesASentence() {
        assertEquals("the signing certificate cannot sign this mailbox's mail.",
                EmailChannelSupport.lowerFirst("The signing certificate cannot sign this mailbox's mail."));
        assertEquals("RSA 1024 is too weak", EmailChannelSupport.lowerFirst("RSA 1024 is too weak"));
        assertEquals("", EmailChannelSupport.lowerFirst(""));
    }
}
