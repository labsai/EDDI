/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.MailboxGrants;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.mail.SmimeTestCertificates;
import ai.labs.eddi.engine.net.SafeSocketConnector;
import ai.labs.eddi.engine.net.SocketPolicyException;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailSuppressionStore;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import ai.labs.eddi.utils.LogCaptureSupport.CapturedRecord;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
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
        when(suppressions.remove("int-1", "alice@example.com")).thenReturn(true);

        assertTrue(support.clearSuppression("int-1", "Alice@Example.com"));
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
