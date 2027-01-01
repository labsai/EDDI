/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import ai.labs.eddi.configs.rest.StrictConfigurationParser;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code emailControl} (email channel v3 plan §4): its wire form, its
 * persistence through the store mapper, the strict REST parse, and its
 * validation.
 */
class EmailControlTest {

    private static final ObjectMapper MAPPER = SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false);

    static Map<String, String> trigger() {
        Map<String, String> pc = new HashMap<>();
        pc.put("mode", "trigger");
        pc.put("transport", "imap");
        pc.put("connection", "mailbox");
        pc.put("host", "outlook.office365.com");
        pc.put("address", "agent@contoso.com");
        return pc;
    }

    static ChannelIntegrationConfiguration email(Map<String, String> pc, EmailControl control) {
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setName("Mailbox");
        configuration.setChannelType("email");
        configuration.setPlatformConfig(pc);
        configuration.setEmailControl(control);
        var target = new ChannelTarget();
        target.setName("main");
        target.setTargetId("agent-1");
        target.setType(ChannelTarget.TargetType.AGENT);
        configuration.setTargets(List.of(target));
        configuration.setDefaultTargetName("main");
        return configuration;
    }

    static EmailControl smime(EmailControl.SignMode sign, String connection) {
        return new EmailControl(new EmailControl.Smime(sign, connection));
    }

    @Nested
    class WireForm {

        @Test
        void signIsABooleanOrRequired() throws Exception {
            assertEquals("{\"smime\":{\"sign\":true,\"connection\":\"cert\"}}", MAPPER.writeValueAsString(smime(EmailControl.SignMode.TRUE, "cert")));
            assertEquals("{\"smime\":{\"sign\":false}}", MAPPER.writeValueAsString(smime(EmailControl.SignMode.FALSE, null)));
            assertEquals("{\"smime\":{\"sign\":\"required\",\"connection\":\"cert\"}}",
                    MAPPER.writeValueAsString(smime(EmailControl.SignMode.REQUIRED, "cert")));
        }

        @Test
        void readsBooleansStringsAndRequired() throws Exception {
            assertEquals(EmailControl.SignMode.TRUE, MAPPER.readValue("{\"smime\":{\"sign\":true}}", EmailControl.class).getSmime().getSign());
            assertEquals(EmailControl.SignMode.FALSE, MAPPER.readValue("{\"smime\":{\"sign\":\"false\"}}", EmailControl.class).getSmime().getSign());
            assertEquals(EmailControl.SignMode.REQUIRED,
                    MAPPER.readValue("{\"smime\":{\"sign\":\"Required\"}}", EmailControl.class).getSmime().getSign());
        }

        @Test
        void anUnknownSignValueReadsAsRequiredFromTheStore() throws Exception {
            // A stored document with a value this version does not know still loads, and
            // fails closed: never as the one mode that may send unsigned.
            assertEquals(EmailControl.SignMode.REQUIRED,
                    MAPPER.readValue("{\"smime\":{\"sign\":\"sometimes\"}}", EmailControl.class).getSmime().getSign());
            assertEquals(EmailControl.SignMode.REQUIRED, MAPPER.readValue("{\"smime\":{\"sign\":7}}", EmailControl.class).getSmime().getSign());
            var read = MAPPER.readValue("{\"name\":\"m\",\"channelType\":\"email\",\"emailControl\":{\"smime\":{\"sign\":{\"x\":1},"
                    + "\"connection\":\"cert\"}}}", ChannelIntegrationConfiguration.class);
            assertEquals(EmailControl.SignMode.REQUIRED, read.getEmailControl().getSmime().getSign());
            assertTrue(EmailChannelSettings.from(read).wantsSignature(), "mail that cannot be signed is held, not sent unsigned");
            // With no signing connection named, the document no longer validates: the
            // poller
            // refuses it until the integration is saved again.
            var unnamed = email(trigger(), MAPPER.readValue("{\"smime\":{\"sign\":\"sometimes\"}}", EmailControl.class));
            assertTrue(EmailChannelSettings.validate(unnamed).stream().anyMatch(error -> error.contains("'required' needs")),
                    EmailChannelSettings.validate(unnamed).toString());
            assertEquals("cert", read.getEmailControl().getSmime().getConnection(), "the fields after it are still read");
        }

        @Test
        void anUnknownSignValueIsARestAndMcpBadRequest() {
            var parser = new StrictConfigurationParser(MAPPER);
            assertThrows(BadRequestException.class,
                    () -> parser.parse("{\"name\":\"m\",\"channelType\":\"email\",\"emailControl\":{\"smime\":{\"sign\":\"sometimes\"}}}",
                            ChannelIntegrationConfiguration.class));
            assertThrows(BadRequestException.class, () -> parser.rejectUnknownFields(
                    "{\"name\":\"m\",\"channelType\":\"email\",\"emailControl\":{\"smime\":{\"sign\":\"yes\"}}}"
                            .getBytes(StandardCharsets.UTF_8),
                    ChannelIntegrationConfiguration.class));
        }

        @Test
        void minimumKeyIsAJsonCreatorSoJackson3ReadsEveryAcceptedSpelling() throws Exception {
            var creator = EmailControl.MinimumKey.class.getMethod("fromJson", Object.class).getAnnotation(JsonCreator.class);
            assertNotNull(creator, "Jackson 3 binds REST bodies through the creator");
            assertEquals(EmailControl.MinimumKey.STRONG, EmailControl.MinimumKey.fromJson(" Strong "));
        }

        @Test
        void minimumKeyIsAnyOrStrongAndAbsentByDefault() throws Exception {
            var strong = new EmailControl(new EmailControl.Smime(EmailControl.SignMode.TRUE, "cert", EmailControl.MinimumKey.STRONG));
            assertEquals("{\"smime\":{\"sign\":true,\"connection\":\"cert\",\"minimumKey\":\"strong\"}}", MAPPER.writeValueAsString(strong));
            assertEquals(EmailControl.MinimumKey.STRONG,
                    MAPPER.readValue("{\"smime\":{\"minimumKey\":\"Strong\"}}", EmailControl.class).getSmime().getMinimumKey());
            assertEquals(EmailControl.MinimumKey.ANY,
                    MAPPER.readValue("{\"smime\":{\"minimumKey\":\"any\"}}", EmailControl.class).getSmime().getMinimumKey());
            assertNull(MAPPER.readValue("{\"smime\":{\"sign\":true}}", EmailControl.class).getSmime().getMinimumKey());
            assertEquals(EmailControl.MinimumKey.ANY,
                    EmailChannelSettings.from(trigger(), smime(EmailControl.SignMode.TRUE, "cert")).smimeMinimumKey(),
                    "absent reads as any: everything accepted before the field existed");
            assertEquals(EmailControl.MinimumKey.STRONG, EmailChannelSettings.from(trigger(), strong).smimeMinimumKey());
        }

        @Test
        void anUnknownMinimumKeyKeepsTheFloorFromTheStoreAndIsARestBadRequest() throws Exception {
            assertEquals(EmailControl.MinimumKey.STRONG,
                    MAPPER.readValue("{\"smime\":{\"minimumKey\":\"p384\"}}", EmailControl.class).getSmime().getMinimumKey());
            assertEquals(EmailControl.MinimumKey.STRONG, MAPPER.readValue("{\"smime\":{\"minimumKey\":3072}}", EmailControl.class).getSmime()
                    .getMinimumKey());
            var parser = new StrictConfigurationParser(MAPPER);
            assertThrows(BadRequestException.class,
                    () -> parser.parse("{\"name\":\"m\",\"channelType\":\"email\",\"emailControl\":{\"smime\":{\"minimumKey\":\"weak\"}}}",
                            ChannelIntegrationConfiguration.class));
        }

        @Test
        void copyKeepsTheMinimumKey() {
            var original = new EmailControl(new EmailControl.Smime(EmailControl.SignMode.TRUE, "cert", EmailControl.MinimumKey.STRONG));
            var copy = original.copy();
            assertEquals(EmailControl.MinimumKey.STRONG, copy.getSmime().getMinimumKey());
            assertEquals(original, copy);
            assertFalse(original.equals(new EmailControl(new EmailControl.Smime(EmailControl.SignMode.TRUE, "cert"))),
                    "the minimum is part of equality");
        }

        @Test
        void copyIsDeep() {
            var original = new EmailControl(new EmailControl.Smime(EmailControl.SignMode.REQUIRED, "cert"));
            var copy = original.copy();
            assertEquals(original, copy);
            copy.getSmime().setConnection("other");
            assertEquals("cert", original.getSmime().getConnection());
        }

        @Test
        void copyDeepCopiesRoleAndPolicyLists() {
            var original = new EmailControl(List.of(new EmailControl.SenderRole("a", new ArrayList<>(List.of("a@x.com")))),
                    Map.of("a", new EmailControl.RolePolicy(new ArrayList<>(List.of("t")), new ArrayList<>(List.of("k")), null, null, null)));
            var copy = original.copy();
            assertEquals(original, copy);
            copy.getSenderRoles().getFirst().senders().add("b@x.com");
            copy.getRolePolicies().get("a").targets().add("u");
            copy.getRolePolicies().get("a").tools().add("m");
            assertEquals(List.of("a@x.com"), original.getSenderRoles().getFirst().senders());
            assertEquals(List.of("t"), original.getRolePolicies().get("a").targets());
            assertEquals(List.of("k"), original.getRolePolicies().get("a").tools());
        }

        @Test
        void roundTripsOnTheIntegrationThroughTheStoreMapper() throws Exception {
            var configuration = email(trigger(), smime(EmailControl.SignMode.REQUIRED, "cert"));
            String json = MAPPER.writeValueAsString(configuration);
            var read = MAPPER.readValue(json, ChannelIntegrationConfiguration.class);
            assertEquals(configuration.getEmailControl(), read.getEmailControl());
        }

        @Test
        void absentStaysAbsent() throws Exception {
            String json = MAPPER.writeValueAsString(email(trigger(), null));
            assertFalse(json.contains("emailControl"), json);
            assertNull(MAPPER.readValue(json, ChannelIntegrationConfiguration.class).getEmailControl());
        }

        @Test
        void aStoredDocumentWithAFutureFieldStillLoads() throws Exception {
            // Lenient on read: a later phase's field does not make an older reader fail.
            var read = MAPPER.readValue("{\"name\":\"m\",\"channelType\":\"email\",\"emailControl\":{\"smime\":{\"sign\":true},"
                    + "\"senders\":{\"allow\":[\"a@b.com\"]}}}", ChannelIntegrationConfiguration.class);
            assertEquals(EmailControl.SignMode.TRUE, read.getEmailControl().getSmime().getSign());
        }

        @Test
        void aRestWriteWithATypoIsRefused() {
            var parser = new StrictConfigurationParser(MAPPER);
            assertThrows(Exception.class,
                    () -> parser.parse("{\"name\":\"m\",\"channelType\":\"email\",\"emailControl\":{\"smime\":{\"sigm\":true}}}",
                            ChannelIntegrationConfiguration.class));
        }

        @Test
        void survivesTheNonAdminRedactedRead() {
            var configuration = email(trigger(), smime(EmailControl.SignMode.REQUIRED, "cert"));
            var redacted = ConfigSecretRedactor.redact(configuration, ChannelIntegrationConfiguration.class);
            assertEquals(configuration.getEmailControl(), redacted.getEmailControl());
        }
    }

    @Nested
    class Settings {

        @Test
        void defaultsToSignTrueWithoutAConnection() {
            var settings = EmailChannelSettings.from(email(trigger(), null));
            assertEquals(EmailControl.SignMode.TRUE, settings.smimeSign());
            assertNull(settings.smimeConnection());
            assertFalse(settings.wantsSignature());
        }

        @Test
        void readsTheConnectionFromTheDocument() {
            var settings = EmailChannelSettings.from(email(trigger(), smime(null, "${connection:cert}")));
            assertEquals("cert", settings.smimeConnection());
            assertTrue(settings.wantsSignature());
        }

        @Test
        void signFalseNeverWantsASignature() {
            assertFalse(EmailChannelSettings.from(email(trigger(), smime(EmailControl.SignMode.FALSE, "cert"))).wantsSignature());
        }

        @Test
        void requiredWithoutAConnectionIsRefused() {
            var errors = EmailChannelSettings.validate(email(trigger(), smime(EmailControl.SignMode.REQUIRED, null)));
            assertTrue(errors.stream().anyMatch(e -> e.contains("'required' needs emailControl.smime.connection")), errors.toString());
        }

        @Test
        void anUnusableConnectionNameIsRefused() {
            var errors = EmailChannelSettings.validate(email(trigger(), smime(EmailControl.SignMode.TRUE, "bad name/x")));
            assertTrue(errors.stream().anyMatch(e -> e.contains("emailControl.smime.connection must be a connection name")), errors.toString());
        }

        @Test
        void aValidSmimeBlockPasses() {
            assertEquals(List.of(), EmailChannelSettings.validate(email(trigger(), smime(EmailControl.SignMode.REQUIRED, "cert"))));
        }

        @Test
        void smtpKeysAreCommonNowSoTriggerModeAcceptsThem() {
            var pc = trigger();
            pc.put("smtpHost", "smtp.office365.com");
            pc.put("smtpPort", "587");
            pc.put("fromName", "Agent");
            assertEquals(List.of(), EmailChannelSettings.validate(email(pc, null)));
            var settings = EmailChannelSettings.from(email(pc, null));
            assertTrue(settings.hasSmtp());
            assertFalse(settings.replies(), "trigger mode still never replies");
            assertEquals("smtp://smtp.office365.com:587", settings.smtpOrigin());
        }

        @Test
        void smtpPortIsCheckedInTriggerModeToo() {
            var pc = trigger();
            pc.put("smtpHost", "smtp.office365.com");
            pc.put("smtpPort", "25");
            assertTrue(EmailChannelSettings.validate(email(pc, null)).stream().anyMatch(e -> e.contains("smtpPort must be 587")));
        }

        @Test
        void replyKeysStayConversationOnly() {
            var pc = trigger();
            pc.put("replyTemplate", "{output}");
            assertTrue(EmailChannelSettings.validate(email(pc, null)).stream().anyMatch(e -> e.contains("belongs to email conversation mode")));
        }

        @Test
        void triggerModeWithoutSmtpHasNoOrigin() {
            assertNull(EmailChannelSettings.from(email(trigger(), null)).smtpOrigin());
        }

        @Test
        void warnsWhenSigningIsOnWithoutACertificate() {
            var pc = trigger();
            pc.put("smtpHost", "smtp.office365.com");
            var byDefault = EmailChannelSettings.warnings(EmailChannelSettings.from(email(pc, null)));
            assertFalse(byDefault.contains(EmailChannelSettings.WARNING_SMIME_NO_CERTIFICATE), "nobody asked for signing");
            var warnings = EmailChannelSettings.warnings(EmailChannelSettings.from(email(pc, smime(EmailControl.SignMode.TRUE, null))));
            assertTrue(warnings.contains(EmailChannelSettings.WARNING_SMIME_NO_CERTIFICATE), warnings.toString());
            var off = EmailChannelSettings.warnings(EmailChannelSettings.from(email(pc, smime(EmailControl.SignMode.FALSE, null))));
            assertFalse(off.contains(EmailChannelSettings.WARNING_SMIME_NO_CERTIFICATE));
        }
    }
    @Nested
    class ReplyReviewSettings {

        static Map<String, String> conversation() {
            var pc = trigger();
            pc.put("mode", "conversation");
            pc.put("smtpHost", "smtp.office365.com");
            return pc;
        }

        static EmailControl review(EmailControl.ReplyReview mode, String... domains) {
            return new EmailControl(null, mode, domains.length == 0 ? null : List.of(domains));
        }

        @Test
        void wireFormIsTheModeName() throws Exception {
            assertEquals("{\"replyReview\":\"firstContact\",\"internalDomains\":[\"contoso.com\"]}",
                    MAPPER.writeValueAsString(review(EmailControl.ReplyReview.FIRST_CONTACT, "contoso.com")));
            assertEquals(EmailControl.ReplyReview.EXTERNAL, MAPPER.readValue("{\"replyReview\":\"External\"}", EmailControl.class).getReplyReview());
        }

        @Test
        void anUnknownStoredModeReadsAsAlwaysNeverAsNever() throws Exception {
            // A stored value that cannot be read must not let a reply out unreviewed.
            assertEquals(EmailControl.ReplyReview.ALWAYS, MAPPER.readValue("{\"replyReview\":\"sometimes\"}", EmailControl.class).getReplyReview());
            assertEquals(EmailControl.ReplyReview.ALWAYS, MAPPER.readValue("{\"replyReview\":7}", EmailControl.class).getReplyReview());
        }

        @Test
        void anUnknownModeIsARestAndMcpBadRequest() {
            var parser = new StrictConfigurationParser(MAPPER);
            assertThrows(BadRequestException.class, () -> parser.parse(
                    "{\"name\":\"m\",\"channelType\":\"email\",\"emailControl\":{\"replyReview\":\"sometimes\"}}",
                    ChannelIntegrationConfiguration.class));
        }

        @Test
        void copyEqualsAndHashCodeKnowTheNewFields() {
            // A targeted sender-list update copies emailControl; a copy that dropped
            // replyReview would silently switch the review off.
            var original = new EmailControl(new EmailControl.Smime(EmailControl.SignMode.TRUE, "cert"), EmailControl.ReplyReview.ALWAYS,
                    new ArrayList<>(List.of("contoso.com")));
            var copy = original.copy();
            assertEquals(original, copy);
            assertEquals(original.hashCode(), copy.hashCode());
            assertEquals(EmailControl.ReplyReview.ALWAYS, copy.getReplyReview());
            copy.getInternalDomains().add("other.com");
            assertEquals(List.of("contoso.com"), original.getInternalDomains(), "deep");
            assertFalse(original.equals(review(EmailControl.ReplyReview.NEVER)));
        }

        @Test
        void roundTripsThroughTheStoreMapper() throws Exception {
            var configuration = email(conversation(), review(EmailControl.ReplyReview.EXTERNAL, "*.contoso.com"));
            var read = MAPPER.readValue(MAPPER.writeValueAsString(configuration), ChannelIntegrationConfiguration.class);
            assertEquals(configuration.getEmailControl(), read.getEmailControl());
            assertEquals(EmailControl.ReplyReview.EXTERNAL, EmailChannelSettings.from(read).replyReview());
        }

        @Test
        void defaultsToNever() {
            assertEquals(EmailControl.ReplyReview.NEVER, EmailChannelSettings.from(email(conversation(), null)).replyReview());
        }

        @Test
        void triggerModeRefusesAReviewAndReadsNever() {
            var errors = EmailChannelSettings.validate(email(trigger(), review(EmailControl.ReplyReview.ALWAYS)));
            assertTrue(errors.stream().anyMatch(e -> e.contains("emailControl.replyReview belongs to email conversation mode")), errors.toString());
            assertEquals(EmailControl.ReplyReview.NEVER,
                    EmailChannelSettings.from(email(trigger(), review(EmailControl.ReplyReview.ALWAYS))).replyReview());
            assertEquals(List.of(), EmailChannelSettings.validate(email(trigger(), review(EmailControl.ReplyReview.NEVER, "contoso.com"))),
                    "internal domains are not conversation-only");
        }

        @Test
        void replyReviewIsAJsonCreatorSoJackson3ReadsEveryAcceptedSpelling() throws Exception {
            var creator = EmailControl.ReplyReview.class.getMethod("fromJson", Object.class)
                    .getAnnotation(JsonCreator.class);
            assertNotNull(creator, "Jackson 3 binds REST bodies through the creator");
            assertEquals(EmailControl.ReplyReview.FIRST_CONTACT, EmailControl.ReplyReview.fromJson(" FIRSTCONTACT "));
        }

        @Test
        void internalDomainsAreDomainsOrWildcards() {
            assertEquals(List.of(), EmailChannelSettings.validate(email(conversation(), review(EmailControl.ReplyReview.EXTERNAL, "contoso.com",
                    "*.Contoso.co.uk"))));
            for (String bad : List.of("contoso", "@contoso.com", "*contoso.com", "a@contoso.com", "contoso..com", "*.*.com", "192.0.2.1",
                    "*.192.0.2.1", "contoso.123")) {
                var errors = EmailChannelSettings.validate(email(conversation(), review(EmailControl.ReplyReview.EXTERNAL, bad)));
                assertTrue(errors.stream().anyMatch(e -> e.contains("emailControl.internalDomains entry 1")), bad + ": " + errors);
            }
            var tooMany = new ArrayList<String>();
            for (int i = 0; i <= EmailChannelSettings.MAX_INTERNAL_DOMAINS; i++) {
                tooMany.add("d" + i + ".com");
            }
            assertTrue(EmailChannelSettings.validate(email(conversation(), new EmailControl(null, null, tooMany))).stream()
                    .anyMatch(e -> e.contains("at most")));
        }

        @Test
        void isInternalMatchesTheDomainOrItsSubdomains() {
            var settings = EmailChannelSettings
                    .from(email(conversation(), review(EmailControl.ReplyReview.EXTERNAL, "contoso.com", "*.partner.org")));
            assertTrue(settings.isInternal("bob@contoso.com"));
            assertTrue(settings.isInternal("bob@CONTOSO.com"));
            assertFalse(settings.isInternal("bob@mail.contoso.com"), "a plain entry is that domain only");
            assertTrue(settings.isInternal("bob@eu.partner.org"));
            assertFalse(settings.isInternal("bob@partner.org"), "*.partner.org names subdomains");
            assertFalse(settings.isInternal("bob@evilcontoso.com"));
            assertFalse(settings.isInternal("bob@partner.org.evil.com"));
            assertFalse(settings.isInternal(null));
            assertFalse(EmailChannelSettings.from(email(conversation(), null)).isInternal("bob@contoso.com"), "no domains: everyone is external");
        }

        @Test
        void externalWithoutDomainsWarns() {
            var warnings = EmailChannelSettings.warnings(EmailChannelSettings.from(email(conversation(), review(EmailControl.ReplyReview.EXTERNAL))));
            assertTrue(warnings.contains(EmailChannelSettings.WARNING_REPLY_REVIEW_NO_INTERNAL_DOMAINS), warnings.toString());
            var withDomains = EmailChannelSettings
                    .warnings(EmailChannelSettings.from(email(conversation(), review(EmailControl.ReplyReview.EXTERNAL, "contoso.com"))));
            assertFalse(withDomains.contains(EmailChannelSettings.WARNING_REPLY_REVIEW_NO_INTERNAL_DOMAINS));
        }
    }
    @Test
    void copyDoesNotShareTheSendOutRecipientList() {
        var recipients = new ArrayList<>(List.of("a@x.com", "b@x.com"));
        var control = new EmailControl()
                .withSendOut(new EmailControl.SendOut(true, recipients, null, null, null, null, null, null), null);

        control.copy().getSendOut().outboundRecipients().clear();
        control.withSendOut(control.getSendOut(), null).getSendOut().outboundRecipients().clear();

        assertEquals(List.of("a@x.com", "b@x.com"), control.getSendOut().outboundRecipients());
    }
}
