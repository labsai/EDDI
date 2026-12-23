/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.rest;

import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.channels.model.EmailControl.RolePolicy;
import ai.labs.eddi.configs.channels.model.EmailControl.SendOut;
import ai.labs.eddi.configs.channels.model.EmailControl.SenderRole;
import ai.labs.eddi.configs.channels.model.EmailSendOut;
import ai.labs.eddi.configs.channels.model.EmailSenderRoles;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.engine.security.EscalationGuard;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.integrations.email.EmailChannelSupport;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code GET} and {@code PUT /channelstore/channels/{id}/email-send-out} (email
 * plan v3 §10.2): expected version, audit, the roles kept — and never from a
 * conversation an email started.
 */
@DisplayName("RestChannelIntegrationStore — email send-out")
class RestChannelIntegrationStoreEmailSendOutTest {

    private static final String ID = "aabbccddee1122334455aabb";
    private static final String PATH = "/channelstore/channels/" + ID + "/email-send-out";

    private IChannelIntegrationStore channelStore;
    private EmailChannelSupport support;
    private RestChannelIntegrationStore sut;
    private EmailControl stored;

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
        sut = new RestChannelIntegrationStore(channelStore, descriptors, mock(ResourceAccessGuard.class), instance);
        when(channelStore.getCurrentResourceId(ID)).thenReturn(resourceId(3));
        when(channelStore.update(eq(ID), eq(3), any())).thenReturn(4);
        stored = new EmailControl(List.of(new SenderRole("staff", List.of("*@contoso.com"))),
                Map.of("staff", new RolePolicy(null, null, null, true, null)),
                new SendOut(true, List.of("jane@customer-a.com"), null, null, null, null, null, null), List.of("contoso.com"));
        when(channelStore.read(ID, 3)).thenAnswer(invocation -> email(stored));
    }

    private static IResourceStore.IResourceId resourceId(int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return ID;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    private static ChannelIntegrationConfiguration email(EmailControl control) {
        Map<String, String> pc = new HashMap<>(Map.of("mode", "conversation", "transport", "imap", "connection", "exo", "host",
                "outlook.office365.com", "smtpHost", "smtp.office365.com", "address", "eddi@contoso.com"));
        var config = new ChannelIntegrationConfiguration();
        config.setName("Clerk");
        config.setChannelType("email");
        config.setPlatformConfig(pc);
        var clerk = new ChannelTarget();
        clerk.setName("clerk");
        clerk.setTargetId("agent-1");
        clerk.setSendOutTarget(true);
        config.setTargets(List.of(clerk));
        config.setDefaultTargetName("clerk");
        config.setEmailControl(control == null
                ? null
                : new EmailControl(control.getSenderRoles(), control.getRolePolicies(), control.getSendOut(), control.getInternalDomains()));
        return config;
    }

    @Test
    @DisplayName("GET answers the current version's send-out settings")
    void reads() {
        var view = sut.readEmailSendOut(ID);

        assertEquals(3, view.version());
        assertEquals(List.of("jane@customer-a.com"), view.sendOut().outboundRecipients());
        assertEquals(List.of("contoso.com"), view.internalDomains());
    }

    @Test
    @DisplayName("PUT meeting a save that landed after the version check answers 409 with the current send-out settings")
    void lateConflict() throws Exception {
        var newer = new EmailControl(null, null, new SendOut(true, List.of("carol@customer-c.com"), null, null, null, null, null, null),
                List.of("contoso.com"));
        when(channelStore.read(ID, 4)).thenReturn(email(newer));
        when(channelStore.update(eq(ID), eq(3), any())).thenAnswer(invocation -> {
            // Another writer got there between the version check and this write.
            when(channelStore.getCurrentResourceId(ID)).thenReturn(resourceId(4));
            throw new IResourceStore.ResourceModifiedException("modified");
        });
        var request = new EmailSendOut.UpdateRequest(3,
                new SendOut(true, List.of("jane@customer-a.com", "bob@customer-a.com"), null, null, null, null,
                        null, null),
                null, null);

        Response response = sut.updateEmailSendOut(ID, request);

        assertEquals(409, response.getStatus());
        var view = (EmailSendOut.View) response.getEntity();
        assertEquals(4, view.version());
        assertEquals(List.of("carol@customer-c.com"), view.sendOut().outboundRecipients());
    }

    @Test
    @DisplayName("PUT writes a new version, keeps the roles, and audits fields and counts - never an address")
    void replaceKeepsRolesAndAudits() throws Exception {
        var request = new EmailSendOut.UpdateRequest(3,
                new SendOut(true, List.of("Jane@Customer-A.com", "*@customer-b.de"), null, "every", 10, null, null, null), List.of("contoso.com"),
                "customer B goes live");

        Response response = sut.updateEmailSendOut(ID, request);

        assertEquals(200, response.getStatus());
        var captor = ArgumentCaptor.forClass(ChannelIntegrationConfiguration.class);
        verify(channelStore).update(eq(ID), eq(3), captor.capture());
        EmailControl saved = captor.getValue().getEmailControl();
        assertEquals(List.of("jane@customer-a.com", "*@customer-b.de"), saved.getSendOut().outboundRecipients());
        assertEquals("staff", saved.getSenderRoles().getFirst().role(), "the roles are kept");
        verify(support).auditSendOutChange(ID, 3, 4, List.of("outboundRecipients+1", "sendOut.approveInternal", "sendOut.maxPerDay"),
                "customer B goes live");
        verify(support, never()).auditSenderRolesChange(anyString(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a partial PUT is a merge patch: omitted fields and the internal domains keep their stored values")
    void partialUpdateKeeps() throws Exception {
        stored = new EmailControl(stored.getSenderRoles(), stored.getRolePolicies(),
                new SendOut(true, List.of("jane@customer-a.com"), "every", "never", 5, false, false, "P3D"), List.of("contoso.com"));

        sut.updateEmailSendOut(ID, new EmailSendOut.UpdateRequest(3, new SendOut(null, null, null, null, 7, null, null, null), null, "cap"));

        var captor = ArgumentCaptor.forClass(ChannelIntegrationConfiguration.class);
        verify(channelStore).update(eq(ID), eq(3), captor.capture());
        var saved = captor.getValue().getEmailControl();
        assertEquals(7, saved.getSendOut().maxPerDay());
        assertEquals(List.of("jane@customer-a.com"), saved.getSendOut().outboundRecipients());
        assertEquals("never", saved.getSendOut().approveInternal());
        assertEquals(false, saved.getSendOut().allowReplies());
        assertEquals(List.of("contoso.com"), saved.getInternalDomains(), "omitted domains are kept");
    }

    @Test
    @DisplayName("an explicit empty internalDomains clears them")
    void explicitEmptyClears() throws Exception {
        sut.updateEmailSendOut(ID, new EmailSendOut.UpdateRequest(3, null, List.of(), null));

        var captor = ArgumentCaptor.forClass(ChannelIntegrationConfiguration.class);
        verify(channelStore).update(eq(ID), eq(3), captor.capture());
        assertEquals(null, captor.getValue().getEmailControl().getInternalDomains());
        assertEquals(List.of("jane@customer-a.com"), captor.getValue().getEmailControl().getSendOut().outboundRecipients());
    }

    @Test
    @DisplayName("a stale expectedVersion is a 409 with the current settings, and nothing is written")
    void staleConflicts() throws Exception {
        Response response = sut.updateEmailSendOut(ID, new EmailSendOut.UpdateRequest(2, null, null, null));

        assertEquals(409, response.getStatus());
        assertEquals(3, ((EmailSendOut.View) response.getEntity()).version());
        verify(channelStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("enabled without outboundRecipients, or a relaxed approveExternal, is refused")
    void invalidRefused() throws Exception {
        assertThrows(BadRequestException.class, () -> sut.updateEmailSendOut(ID,
                new EmailSendOut.UpdateRequest(3, new SendOut(true, List.of(), null, null, null, null, null, null), null, null)));
        assertThrows(BadRequestException.class, () -> sut.updateEmailSendOut(ID,
                new EmailSendOut.UpdateRequest(3, new SendOut(true, List.of("*@c.com"), "never", null, null, null, null, null), null, null)));
        verify(channelStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("the roles edit keeps the send-out settings")
    void rolesEditKeepsSendOut() throws Exception {
        sut.updateEmailRoles(ID, new EmailSenderRoles.UpdateRequest(3, List.of(new SenderRole("staff", List.of("*@contoso.com"))),
                Map.of("staff", new RolePolicy(null, null, "none", true, null)), "allow send-out"));

        var captor = ArgumentCaptor.forClass(ChannelIntegrationConfiguration.class);
        verify(channelStore).update(eq(ID), eq(3), captor.capture());
        assertEquals(List.of("jane@customer-a.com"), captor.getValue().getEmailControl().getSendOut().outboundRecipients());
        assertEquals(Boolean.TRUE, captor.getValue().getEmailControl().getRolePolicies().get("staff").sendOut());
    }

    @Test
    @DisplayName("sendOutTarget is refused on other channel types and on GROUP targets")
    void sendOutTargetOnlyOnEmailAgents() {
        var group = new ChannelTarget();
        group.setName("panel");
        group.setType(ChannelTarget.TargetType.GROUP);
        group.setSendOutTarget(true);
        assertThrows(BadRequestException.class, () -> RestChannelIntegrationStore.validateSendOutTarget(group, true));
        var agent = new ChannelTarget();
        agent.setName("clerk");
        agent.setSendOutTarget(true);
        assertThrows(BadRequestException.class, () -> RestChannelIntegrationStore.validateSendOutTarget(agent, false));
        RestChannelIntegrationStore.validateSendOutTarget(agent, true);
    }

    @Test
    @DisplayName("a conversation an email started can never change the send-out settings, by REST or MCP")
    void taintedTurnCannotEdit() throws Exception {
        // The sending side: the MCP tool and the loopback request of a mail turn (the
        // receiving side: TaintedRequestFilterEmailSendOutTest).
        assertTrue(TurnOrigin.callWith(TurnOrigin.EMAIL, () -> EscalationGuard.refuseTool("update_email_send_out", true)).isPresent(),
                "the MCP tool, approved or not");
        assertTrue(TurnOrigin.callWith(TurnOrigin.EMAIL, () -> EscalationGuard.refuseTool("eddi_update_email_send_out", true)).isPresent(),
                "behind a proxy prefix too");
        assertTrue(TurnOrigin.callWith(TurnOrigin.EMAIL, () -> EscalationGuard.refuseRequest("PUT", URI.create("http://localhost:7070" + PATH),
                true)).isPresent(), "the REST write");
        assertFalse(TurnOrigin.callWith(TurnOrigin.EMAIL, () -> EscalationGuard.refuseTool("list_email_send_out", false)).isPresent(),
                "reading stays possible");
        assertFalse(EscalationGuard.refuseTool("update_email_send_out", false).isPresent(), "an untainted turn may");
    }
}
