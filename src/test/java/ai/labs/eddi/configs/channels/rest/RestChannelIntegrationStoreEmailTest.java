/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.rest;

import java.util.Optional;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailLogView;
import ai.labs.eddi.configs.channels.model.EmailSuppressionView;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.integrations.email.EmailChannelSupport;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailSuppressionStore;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelTypeRegistry;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The {@code email} branch of {@link RestChannelIntegrationStore}. */
class RestChannelIntegrationStoreEmailTest {

    private static final String ID = "aabbccddee1122334455aabb";

    private IChannelIntegrationStore channelStore;
    private EmailChannelSupport support;
    private RestChannelIntegrationStore sut;
    private ResourceAccessGuard guard;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        channelStore = mock(IChannelIntegrationStore.class);
        IDocumentDescriptorStore descriptors = mock(IDocumentDescriptorStore.class);
        when(descriptors.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false))).thenReturn(List.of());
        support = mock(EmailChannelSupport.class);
        Instance<EmailChannelSupport> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(support);
        guard = mock(ResourceAccessGuard.class);
        sut = new RestChannelIntegrationStore(channelStore, descriptors, guard, instance);
        when(channelStore.create(any())).thenReturn(resourceId(ID, 1));
        when(channelStore.getCurrentResourceId(ID)).thenReturn(resourceId(ID, 1));
    }

    private static IResourceStore.IResourceId resourceId(String id, int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    private static ChannelIntegrationConfiguration email(Map<String, String> extra) {
        Map<String, String> pc = new HashMap<>(Map.of("mode", "trigger", "transport", "imap", "connection", "exo", "host", "outlook.office365.com",
                "address", "invoices@contoso.com"));
        pc.putAll(extra);
        var config = new ChannelIntegrationConfiguration();
        config.setName("Invoices");
        config.setChannelType("email");
        config.setPlatformConfig(pc);
        var target = new ChannelTarget();
        target.setName("intake");
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId("agent-1");
        config.setTargets(List.of(target));
        config.setDefaultTargetName("intake");
        return config;
    }

    /**
     * o30-1: an email integration logs in to its mailbox with the named connection,
     * so a save naming a connection the caller may not use is refused. The
     * deployment check decides it, against the stored version; the store must not
     * decide it without one, or no edit is possible without USE.
     */
    @Test
    @DisplayName("email naming a connection the caller may not use: 400, nothing stored")
    @SuppressWarnings("unchecked")
    void emailConnectionNeedsUse() throws Exception {
        var credentials = mock(ChannelConnectionCredentials.class);
        when(credentials.validateForSave(any(), any())).thenReturn(List.of());
        doThrow(new BadRequestException("platformConfig.connection: no usable connection 'exo'")).when(support)
                .validateAgainstDeployment(any(), isNull());
        Instance<EmailChannelSupport> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(support);
        var guarded = new RestChannelIntegrationStore(channelStore, mock(IDocumentDescriptorStore.class), mock(ResourceAccessGuard.class),
                instance, null, null, ChannelTypeRegistry.builtIns(), credentials);

        var error = assertThrows(BadRequestException.class, () -> guarded.createChannel(email(Map.of("requireAuthentication", "false"))));

        assertTrue(error.getMessage().contains("no usable connection"), error.getMessage());
        verify(channelStore, never()).create(any());
    }

    @Test
    @DisplayName("email is a registered type: checked against the deployment, scheduled after the write, warnings in a header")
    void createEmail() {
        var config = email(Map.of("requireAuthentication", "false"));
        when(support.warnings(any())).thenReturn(List.of("email.open-trigger", "email.tools-without-approvals"));

        Response response = sut.createChannel(config);

        assertEquals(201, response.getStatus());
        verify(support).validateAgainstDeployment(config, null);
        verify(support).afterSave(ID, config);
        assertEquals("email.open-trigger,email.tools-without-approvals", response.getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER));
    }

    @Test
    @DisplayName("no warnings, no header")
    void noWarnings() {
        when(support.warnings(any())).thenReturn(List.of());
        assertNull(sut.createChannel(email(Map.of())).getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER));
    }

    @Test
    @DisplayName("a refusal against the deployment stores nothing and schedules nothing")
    void deploymentRefusal() throws Exception {
        var config = email(Map.of());
        doThrow(new BadRequestException("platformConfig.host: private")).when(support).validateAgainstDeployment(config, null);

        assertThrows(BadRequestException.class, () -> sut.createChannel(config));
        verify(channelStore, never()).create(any());
        verify(support, never()).afterSave(any(), any());
    }

    @Test
    @DisplayName("conversation-mode keys on a trigger integration, and conversation mode without smtpHost, are refused before anything is "
            + "checked or stored")
    void conversationKeysRefusedInTriggerMode() throws Exception {
        var error = assertThrows(BadRequestException.class, () -> sut.createChannel(email(Map.of("replyTemplate", "{output}"))));
        assertTrue(error.getMessage().contains("conversation mode"));
        var noSmtp = assertThrows(BadRequestException.class, () -> sut.createChannel(email(Map.of("mode", "conversation"))));
        assertTrue(noSmtp.getMessage().contains("smtpHost"));
        assertThrows(BadRequestException.class,
                () -> sut.createChannel(email(Map.of("mode", "conversation", "smtpHost", "smtp.office365.com", "requireAuthentication", "false"))));
        verify(support, never()).validateAgainstDeployment(any(), any());
        verify(channelStore, never()).create(any());
    }

    @Test
    @DisplayName("conversation mode is accepted: checked against the deployment, scheduled, and its warnings returned")
    void conversationMode() {
        var config = email(Map.of("mode", "conversation", "smtpHost", "smtp.office365.com", "aiDisclosure", ""));
        when(support.warnings(any())).thenReturn(List.of("email.ai-disclosure-disabled"));

        Response response = sut.createChannel(config);

        assertEquals(201, response.getStatus());
        verify(support).validateAgainstDeployment(config, null);
        verify(support).afterSave(ID, config);
        assertEquals("email.ai-disclosure-disabled", response.getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER));
    }

    @Test
    @DisplayName("the suppression list is read and cleared through the integration, with the address in the body")
    void suppressions() throws Exception {
        when(channelStore.read(ID, 1)).thenReturn(email(Map.of()));
        when(support.suppressions(ID, 100)).thenReturn(
                List.of(new IEmailSuppressionStore.Suppression(ID, "sha256:ab", "example.com", "bounce:5.1.1",
                        Instant.parse("2026-10-25T10:00:00Z"))));
        when(support.clearSuppression(ID, "alice@example.com")).thenReturn(true);

        var listed = sut.readEmailSuppressions(ID, 100);
        assertEquals(1, listed.size());
        assertEquals("sha256:ab", listed.get(0).addressHash());
        assertEquals("2026-10-25T10:00:00Z", listed.get(0).createdAt());
        assertEquals(204, sut.clearEmailSuppression(ID, new EmailSuppressionView.ClearRequest("alice@example.com")).getStatus());
        assertEquals(404, sut.clearEmailSuppression(ID, new EmailSuppressionView.ClearRequest("bob@example.com")).getStatus());
        assertThrows(BadRequestException.class, () -> sut.clearEmailSuppression(ID, new EmailSuppressionView.ClearRequest(" ")));
    }

    @Test
    @DisplayName("mail to an address is stopped by the address, or as a mail log row reports it; a row with nothing to confirm about it is a 404")
    void suppress() throws Exception {
        when(channelStore.read(ID, 1)).thenReturn(email(Map.of()));
        when(support.suppress(ID, "row-1", "alice@example.com")).thenReturn(Optional.of("alice@example.com"));
        when(support.suppress(ID, "row-2", "alice@example.com")).thenReturn(Optional.empty());

        var stopped = sut.suppressEmailAddress(ID, new EmailSuppressionView.SuppressRequest("row-1", "alice@example.com"));

        assertEquals("example.com", stopped.domain());
        assertEquals(IEmailSuppressionStore.hash("alice@example.com"), stopped.addressHash());
        assertThrows(NotFoundException.class,
                () -> sut.suppressEmailAddress(ID, new EmailSuppressionView.SuppressRequest("row-2", "alice@example.com")));
    }

    @Test
    @DisplayName("a channel that is not an email integration has no suppression list")
    void suppressionsOnlyForEmail() throws Exception {
        var slack = email(Map.of());
        slack.setChannelType("slack");
        when(channelStore.read(ID, 1)).thenReturn(slack);

        assertThrows(NotFoundException.class, () -> sut.readEmailSuppressions(ID, 10));
        assertThrows(NotFoundException.class, () -> sut.clearEmailSuppression(ID, new EmailSuppressionView.ClearRequest("a@b.example")));
        verify(support, never()).clearSuppression(any(), any());
    }

    @Test
    @DisplayName("mail log: a stored send error is redacted before an editor sees it; its category still reads from the stored text")
    void mailLogRedactsTheReason() {
        var row = new IEmailMessageLedger.LedgerEntry("row-2", ID, IEmailMessageLedger.Kind.REPLY, IEmailMessageLedger.Direction.OUT,
                "<r@x.example>", null, null, "out:k", "bob@example.com", IEmailMessageLedger.State.FAILED, 3, null, null, null,
                "SEND: relay answered 401 for Authorization: Bearer hunter2secretTokenValue0123456789", Instant.parse("2026-11-17T10:00:00Z"),
                Instant.parse("2026-11-17T10:00:01Z"), Instant.parse("2026-12-17T10:00:00Z"));

        EmailLogView view = RestChannelIntegrationStore.logView(row,
                List.of(new IEmailMessageLedger.ReplyRecipient("row-2", ID, null, "carol@example.com", IEmailMessageLedger.RecipientRole.CC,
                        row.createdAt(), row.expiresAt(), "5.1.1")));

        assertFalse(view.reason().contains("hunter2secret"), view.reason());
        assertEquals("SEND", view.reasonCategory());
        assertEquals(List.of(new EmailLogView.Undelivered("carol@example.com", "5.1.1")), view.undelivered());
    }

    @Test
    @DisplayName("mail log: filters are parsed into the ledger query, rows mapped with their reason category, the cursor passed on")
    void mailLog() throws Exception {
        when(channelStore.read(ID, 1)).thenReturn(email(Map.of()));
        var row = new IEmailMessageLedger.LedgerEntry("row-1", ID, IEmailMessageLedger.Kind.TRIGGER, IEmailMessageLedger.Direction.IN,
                "<m@x.example>",
                null, "imap:INBOX:1:1", "in:k", "alice@example.com", IEmailMessageLedger.State.REFUSED, 0, null, null, null,
                "blocked:not_allowlisted", Instant.parse("2026-11-17T10:00:00Z"), Instant.parse("2026-11-17T10:00:01Z"),
                Instant.parse("2026-12-17T10:00:00Z"));
        var cursor = new IEmailMessageLedger.Cursor(Instant.parse("2026-11-17T09:00:00Z"), "row-0");
        ArgumentCaptor<IEmailMessageLedger.LedgerQuery> query = ArgumentCaptor.forClass(IEmailMessageLedger.LedgerQuery.class);
        when(support.mailLog(eq(ID), query.capture())).thenReturn(new IEmailMessageLedger.LedgerPage(List.of(row), "next"));

        EmailLogView.Page page = sut.readEmailLog(ID, "in", "trigger", "refused", "blocked", "2026-11-17T00:00:00Z", null, "500", cursor.encode());

        assertEquals("next", page.nextCursor());
        EmailLogView view = page.rows().get(0);
        assertEquals("blocked:not_allowlisted", view.reason());
        assertEquals("blocked", view.reasonCategory());
        assertEquals("alice@example.com", view.counterpart());
        assertEquals("2026-11-17T10:00:00Z", view.createdAt());
        var q = query.getValue();
        assertEquals(IEmailMessageLedger.Direction.IN, q.direction());
        assertEquals(IEmailMessageLedger.Kind.TRIGGER, q.kind());
        assertEquals(IEmailMessageLedger.State.REFUSED, q.state());
        assertEquals("blocked", q.reasonCategory());
        assertEquals(Instant.parse("2026-11-17T00:00:00Z"), q.since());
        assertNull(q.until());
        assertEquals(IEmailMessageLedger.MAX_PAGE, q.limit(), "the limit is clamped");
        assertEquals(cursor, q.after());
        assertFalse(q.includeMarkers());
    }

    @Test
    @DisplayName("mail log: blank parameters are no filter; a bad enum, instant or cursor is a 400, not a 500")
    void mailLogBadParameters() throws Exception {
        when(channelStore.read(ID, 1)).thenReturn(email(Map.of()));
        ArgumentCaptor<IEmailMessageLedger.LedgerQuery> query = ArgumentCaptor.forClass(IEmailMessageLedger.LedgerQuery.class);
        when(support.mailLog(eq(ID), query.capture())).thenReturn(new IEmailMessageLedger.LedgerPage(List.of(), null));

        sut.readEmailLog(ID, "", null, " ", "", null, "", null, "");
        var q = query.getValue();
        assertNull(q.direction());
        assertNull(q.state());
        assertNull(q.reasonCategory());
        assertNull(q.after());
        assertEquals(50, q.limit());

        assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, "sideways", null, null, null, null, null, null, null));
        assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, null, "unknown", null, null, null, null, null, null));
        assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, null, null, "LOST", null, null, null, null, null));
        assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, null, null, null, null, "yesterday", null, null, null));
        assertThrows(BadRequestException.class,
                () -> sut.readEmailLog(ID, null, null, null, null, null, "+400000000-01-01T00:00:00Z", null, null));
        assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, null, null, null, null, "1969-12-31T23:59:59Z", null, null, null));
        String farCursor = new IEmailMessageLedger.Cursor(Instant.parse("+400000000-01-01T00:00:00Z"), "row-0").encode();
        assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, null, null, null, null, null, null, null, farCursor));
        String nulCursor = new IEmailMessageLedger.Cursor(Instant.parse("2026-11-17T00:00:00Z"), "row" + (char) 0 + "x").encode();
        assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, null, null, null, null, null, null, null, nulCursor));
        assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, null, null, null, null, null, null, null, "%%%"));
        assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, null, null, null, null, null, null, "abc", null));
        assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, null, null, null, null, null, null, null, "bm8tYmFy"));
        assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, null, null, null, "blocked" + (char) 0 + "x", null, null, null, null));
    }

    @Test
    @DisplayName("mail log: the reason filter takes a whole category only, so it cannot probe a reason the rows show redacted")
    void mailLogReasonFilterCannotProbeHiddenText() throws Exception {
        when(channelStore.read(ID, 1)).thenReturn(email(Map.of()));
        ArgumentCaptor<IEmailMessageLedger.LedgerQuery> query = ArgumentCaptor.forClass(IEmailMessageLedger.LedgerQuery.class);
        when(support.mailLog(eq(ID), query.capture())).thenReturn(new IEmailMessageLedger.LedgerPage(List.of(), null));

        // A stored "SEND: relay answered 401 for Authorization: Bearer hunter2…" is
        // shown redacted; a prefix of it as filter would say whether the guess is
        // right.
        for (String probe : List.of("SEND: relay answered 401 for Authorization: Bearer h", "SEND:", "blocked:not_allowlisted",
                "loop:own_address", "SEND relay", "a".repeat(65))) {
            assertThrows(BadRequestException.class, () -> sut.readEmailLog(ID, null, null, null, probe, null, null, null, null), probe);
        }
        verify(support, never()).mailLog(any(), any());

        sut.readEmailLog(ID, null, null, null, " SEND ", null, null, null, null);
        assertEquals("SEND", query.getValue().reasonCategory());
        sut.readEmailLog(ID, null, null, null, "auth_temporary", null, null, null, null);
        assertEquals("auth_temporary", query.getValue().reasonCategory());
    }

    @Test
    @DisplayName("mail log lookup: the rows of one Message-ID, 404 when the ledger has none")
    void mailLogLookup() throws Exception {
        when(channelStore.read(ID, 1)).thenReturn(email(Map.of()));
        var row = new IEmailMessageLedger.LedgerEntry("row-1", ID, IEmailMessageLedger.Kind.TRIGGER, IEmailMessageLedger.Direction.IN,
                "<m@x.example>",
                "conv-1", "imap:INBOX:1:1", "in:k", "alice@example.com", IEmailMessageLedger.State.DONE, 0, null, null, null, null,
                Instant.parse("2026-11-17T10:00:00Z"), null, Instant.parse("2026-12-17T10:00:00Z"));
        when(support.lookup(ID, "<m@x.example>")).thenReturn(List.of(row));
        when(support.lookup(ID, "<gone@x.example>")).thenReturn(List.of());

        var rows = sut.lookupEmailLog(ID, new EmailLogView.LookupRequest("<m@x.example>"));
        assertEquals(1, rows.size());
        assertEquals("conv-1", rows.get(0).conversationId());
        assertNull(rows.get(0).reasonCategory());
        assertNull(rows.get(0).updatedAt());
        assertThrows(NotFoundException.class, () -> sut.lookupEmailLog(ID, new EmailLogView.LookupRequest("<gone@x.example>")));
    }

    @Test
    @DisplayName("mail log: edit access is checked first; a caller without it reads and stops nothing")
    void mailLogNeedsEditAccess() throws Exception {
        ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
        doThrow(new ForbiddenException("no")).when(guard).requireAccess(eq(ID), eq(AccessLevel.EDIT), any());
        @SuppressWarnings("unchecked")
        Instance<EmailChannelSupport> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(support);
        var guarded = new RestChannelIntegrationStore(channelStore, mock(IDocumentDescriptorStore.class), guard, instance);
        when(channelStore.read(ID, 1)).thenReturn(email(Map.of()));

        assertThrows(ForbiddenException.class, () -> guarded.readEmailLog(ID, null, null, null, null, null, null, null, null));
        assertThrows(ForbiddenException.class, () -> guarded.lookupEmailLog(ID, new EmailLogView.LookupRequest("<m@x.example>")));
        assertThrows(ForbiddenException.class, () -> guarded.suppressEmailAddress(ID, new EmailSuppressionView.SuppressRequest("row-1", null)));
        verify(support, never()).suppress(any(), any(), any());
        verify(support, never()).mailLog(any(), any());
        verify(support, never()).lookup(any(), any());
        verify(support, never()).lookup(any(), any());
    }

    @Test
    @DisplayName("a channel that is not an email integration has no mail log")
    void mailLogOnlyForEmail() throws Exception {
        var slack = email(Map.of());
        slack.setChannelType("slack");
        when(channelStore.read(ID, 1)).thenReturn(slack);

        assertThrows(NotFoundException.class, () -> sut.readEmailLog(ID, null, null, null, null, null, null, null, null));
        assertThrows(NotFoundException.class, () -> sut.lookupEmailLog(ID, new EmailLogView.LookupRequest("<m@x.example>")));
        verify(support, never()).mailLog(any(), any());
        verify(support, never()).lookup(any(), any());
    }

    @Test
    @DisplayName("observeMode targets are refused for email")
    void observeModeRefused() {
        var config = email(Map.of());
        config.getTargets().get(0).setObserveMode(true);
        var error = assertThrows(BadRequestException.class, () -> sut.createChannel(config));
        assertTrue(error.getMessage().contains("observeMode is not supported for email"));
    }

    @Test
    @DisplayName("update re-checks against the deployment excluding itself and re-syncs the schedule")
    void updateEmail() throws Exception {
        var config = email(Map.of());
        // The stored version the sender lists are compared with; a save whose stored
        // version reads as nothing is refused.
        when(channelStore.read(ID, 1)).thenReturn(email(Map.of()));
        when(channelStore.update(eq(ID), eq(1), any())).thenReturn(2);

        sut.updateChannel(ID, 1, config);

        verify(support).validateAgainstDeployment(eq(config), eq(ID), any());
        verify(support).afterSave(ID, config);
    }

    @Test
    @DisplayName("update hands the stored version it replaces to the deployment checks, so unchanged targets are not re-inspected")
    void updateEmailPassesStoredVersion() throws Exception {
        var stored = email(Map.of());
        when(channelStore.read(ID, 1)).thenReturn(stored);
        var config = email(Map.of());
        when(channelStore.update(eq(ID), eq(1), any())).thenReturn(2);

        sut.updateChannel(ID, 1, config);

        verify(support).validateAgainstDeployment(config, ID, stored);
    }

    @Test
    @DisplayName("an update turning another channel type into email inspects every target: none of them received mail before")
    void updateFromOtherChannelTypeInspectsAllTargets() throws Exception {
        var stored = email(Map.of());
        stored.setChannelType("slack");
        stored.setPlatformConfig(new HashMap<>(Map.of("channelId", "C1")));
        when(channelStore.read(ID, 1)).thenReturn(stored);
        var config = email(Map.of());
        when(channelStore.update(eq(ID), eq(1), any())).thenReturn(2);

        sut.updateChannel(ID, 1, config);

        verify(support).validateAgainstDeployment(config, ID, null);
    }

    @Test
    @DisplayName("deleting an email integration stops its polling")
    void deleteEmail() throws Exception {
        when(channelStore.read(ID, 1)).thenReturn(email(Map.of()));

        sut.deleteChannel(ID, 1, false);

        verify(support).afterDelete(ID);
    }

    private static ChannelTarget second(String name) {
        var target = new ChannelTarget();
        target.setName(name);
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId("agent-2");
        return target;
    }

    private static String refusal(ChannelIntegrationConfiguration config, RestChannelIntegrationStore sut) {
        return assertThrows(BadRequestException.class, () -> sut.createChannel(config)).getMessage();
    }

    @Test
    @DisplayName("email targets: mentions, addresses and allowedSenders are stored normalised")
    void emailTargetRulesNormalised() {
        var config = email(Map.of("aliases", "finance-agent@contoso.com"));
        var intake = config.getTargets().get(0);
        intake.setMentions(List.of(" Finance ", "AP-team"));
        intake.setAddresses(List.of("Finance-Agent@Contoso.com", "invoices+Urgent@contoso.com"));
        intake.setAllowedSenders(List.of(" *@supplier.com ", "boss@contoso.com"));

        assertEquals(201, sut.createChannel(config).getStatus());

        assertEquals(List.of("finance", "ap-team"), intake.getMentions());
        assertEquals(List.of("finance-agent@contoso.com", "invoices+urgent@contoso.com"), intake.getAddresses());
        assertEquals(List.of("*@supplier.com", "boss@contoso.com"), intake.getAllowedSenders());
    }

    @Test
    @DisplayName("email targets: bad or duplicate mentions, addresses the mailbox does not receive, bad sender patterns are refused")
    void emailTargetRulesRefused() throws Exception {
        var badHandle = email(Map.of());
        badHandle.getTargets().get(0).setMentions(List.of("@finance"));
        assertTrue(refusal(badHandle, sut).contains("mention '@finance' must be"));

        var tooMany = email(Map.of());
        tooMany.getTargets().get(0).setMentions(List.of("a1", "a2", "a3", "a4", "a5", "a6", "a7", "a8", "a9", "a10", "a11"));
        assertTrue(refusal(tooMany, sut).contains("at most 10 mentions"));

        var duplicate = email(Map.of());
        duplicate.getTargets().get(0).setMentions(List.of("finance"));
        var other = second("other");
        other.setMentions(List.of("FINANCE"));
        duplicate.setTargets(List.of(duplicate.getTargets().get(0), other));
        assertTrue(refusal(duplicate, sut).contains("Duplicate mention: 'finance'"));

        var notReceived = email(Map.of());
        notReceived.getTargets().get(0).setAddresses(List.of("finance@contoso.com"));
        assertTrue(refusal(notReceived, sut).contains("must be listed in platformConfig.aliases or be a plus-address"));

        var notAnAddress = email(Map.of());
        notAnAddress.getTargets().get(0).setAddresses(List.of("finance"));
        assertTrue(refusal(notAnAddress, sut).contains("is not a plain email address"));

        var sharedAddress = email(Map.of());
        sharedAddress.getTargets().get(0).setAddresses(List.of("invoices+x@contoso.com"));
        var twin = second("twin");
        twin.setAddresses(List.of("Invoices+X@contoso.com"));
        sharedAddress.setTargets(List.of(sharedAddress.getTargets().get(0), twin));
        assertTrue(refusal(sharedAddress, sut).contains("Duplicate target address"));

        var badSender = email(Map.of());
        badSender.getTargets().get(0).setAllowedSenders(List.of("supplier.com"));
        assertTrue(refusal(badSender, sut).contains("allowedSenders entry 'supplier.com'"));
        verify(channelStore, never()).create(any());
    }

    @Test
    @DisplayName("mentions, addresses and allowedSenders are email-only: refused on another channel type")
    void emailTargetRulesOnlyForEmail() {
        for (int i = 0; i < 3; i++) {
            var slack = email(Map.of());
            slack.setChannelType("slack");
            slack.setPlatformConfig(new HashMap<>(Map.of("channelId", "C1")));
            var target = slack.getTargets().get(0);
            switch (i) {
                case 0 -> target.setMentions(List.of("finance"));
                case 1 -> target.setAddresses(List.of("a@contoso.com"));
                default -> target.setAllowedSenders(List.of("*@contoso.com"));
            }
            assertTrue(refusal(slack, sut).contains("only supported for email integrations"));
        }
        var empty = email(Map.of());
        empty.setChannelType("slack");
        empty.setPlatformConfig(new HashMap<>(Map.of("channelId", "C1")));
        empty.getTargets().get(0).setMentions(List.of());
        assertEquals(201, sut.createChannel(empty).getStatus(), "an empty list says nothing");
    }

    @Test
    @DisplayName("consultable is email-only: refused on a Slack integration, where no mail could request a consultation")
    void consultableOnlyForEmail() throws Exception {
        var slack = email(Map.of());
        slack.setChannelType("slack");
        slack.setPlatformConfig(new HashMap<>(Map.of("channelId", "C1")));
        slack.getTargets().get(0).setConsultable(List.of("legal"));
        slack.setTargets(List.of(slack.getTargets().get(0), second("legal")));

        assertTrue(refusal(slack, sut).contains("only supported for email integrations"));
        verify(channelStore, never()).create(any());
    }

    @Test
    @DisplayName("consultable: a later target may be named, and the name is stored as that target spells it")
    void consultableStored() {
        var config = email(Map.of());
        var intake = config.getTargets().get(0);
        intake.setConsultable(List.of(" LEGAL "));
        config.setTargets(List.of(intake, second("Legal")));

        assertEquals(201, sut.createChannel(config).getStatus());

        assertEquals(List.of("Legal"), intake.getConsultable());
    }

    @Test
    @DisplayName("consultable: a target whose stored name has surrounding spaces is still named by its trimmed name")
    void consultableSpacedName() {
        var config = email(Map.of());
        var intake = config.getTargets().get(0);
        intake.setConsultable(List.of("Legal"));
        config.setTargets(List.of(intake, second("Legal ")));

        assertEquals(201, sut.createChannel(config).getStatus());

        assertEquals(List.of("Legal "), intake.getConsultable());
    }

    @Test
    @DisplayName("target names that differ only by surrounding spaces are one name, so a consultable entry cannot resolve to another target")
    void namesDifferingBySpacesAreDuplicates() {
        var config = email(Map.of());
        var intake = config.getTargets().get(0);
        intake.setConsultable(List.of(" legal "));
        config.setTargets(List.of(intake, second("legal"), second(" legal ")));

        var refused = assertThrows(BadRequestException.class, () -> sut.createChannel(config));

        assertTrue(refused.getMessage().contains("Duplicate target name"), refused.getMessage());
    }

    @Test
    @DisplayName("consultable: a save warns when the integration's owner may not use a consulted agent, and not when it may")
    void consultOwnerWarning() {
        when(support.warnings(any())).thenReturn(List.of());
        var config = email(Map.of());
        var intake = config.getTargets().get(0);
        intake.setConsultable(List.of("legal"));
        config.setTargets(List.of(intake, second("legal")));
        when(guard.ownerOf(ID)).thenReturn("alice");
        when(guard.principalMayUse("agent-2", "alice")).thenReturn(false);

        assertEquals("email.consult-owner-cannot-use", sut.createChannel(config).getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER));

        when(guard.principalMayUse("agent-2", "alice")).thenReturn(true);
        assertNull(sut.createChannel(config).getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER));

        when(guard.ownerOf(ID)).thenReturn(null);
        assertEquals("email.consult-owner-cannot-use", sut.createChannel(config).getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER),
                "an owner that cannot be named lends nothing");
    }

    @Test
    @DisplayName("consultable: unknown names, the target's own agent, a GROUP, duplicates and more than 10 are refused")
    void consultableRefused() throws Exception {
        var unknown = email(Map.of());
        unknown.getTargets().get(0).setConsultable(List.of("hr"));
        assertTrue(refusal(unknown, sut).contains("'hr' is not the name of a target"));

        var self = email(Map.of());
        var sameAgent = second("twin");
        sameAgent.setTargetId("agent-1");
        self.getTargets().get(0).setConsultable(List.of("twin"));
        self.setTargets(List.of(self.getTargets().get(0), sameAgent));
        assertTrue(refusal(self, sut).contains("this target's own agent"));

        var group = email(Map.of());
        var panel = second("panel");
        panel.setType(ChannelTarget.TargetType.GROUP);
        group.getTargets().get(0).setConsultable(List.of("panel"));
        group.setTargets(List.of(group.getTargets().get(0), panel));
        assertTrue(refusal(group, sut).contains("must be an AGENT target"));

        var fromGroup = email(Map.of());
        fromGroup.getTargets().get(0).setType(ChannelTarget.TargetType.GROUP);
        fromGroup.getTargets().get(0).setConsultable(List.of("legal"));
        fromGroup.setTargets(List.of(fromGroup.getTargets().get(0), second("legal")));
        assertTrue(refusal(fromGroup, sut).contains("only supported for AGENT targets"));

        var twice = email(Map.of());
        twice.getTargets().get(0).setConsultable(List.of("legal", "Legal"));
        twice.setTargets(List.of(twice.getTargets().get(0), second("legal")));
        assertTrue(refusal(twice, sut).contains("listed twice"));

        var tooMany = email(Map.of());
        tooMany.getTargets().get(0).setConsultable(List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k"));
        assertTrue(refusal(tooMany, sut).contains("at most 10 consultable"));
        verify(channelStore, never()).create(any());
    }

    @Test
    @DisplayName("a Slack integration never touches email support")
    void slackUntouched() throws Exception {
        var slack = email(Map.of());
        slack.setChannelType("slack");
        slack.setPlatformConfig(new HashMap<>(Map.of("channelId", "C1")));

        sut.createChannel(slack);

        verify(support, never()).validateAgainstDeployment(any(), isNull());
        verify(support, never()).afterSave(any(), any());
    }
}
