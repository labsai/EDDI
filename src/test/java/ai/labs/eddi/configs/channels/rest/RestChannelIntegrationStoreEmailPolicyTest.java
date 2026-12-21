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
import ai.labs.eddi.configs.channels.model.EmailControl.SenderRole;
import ai.labs.eddi.configs.channels.model.EmailPolicySummary;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.engine.security.EscalationGuard;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.integrations.email.EmailChannelSupport;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code GET /channelstore/channels/{id}/email-policy} (email plan v3 §11): the
 * current version's policy in plain words, with view access, read-only.
 */
@DisplayName("RestChannelIntegrationStore — email policy summary")
class RestChannelIntegrationStoreEmailPolicyTest {

    private static final String ID = "aabbccddee1122334455aabb";
    private static final String PATH = "/channelstore/channels/" + ID + "/email-policy";

    private IChannelIntegrationStore channelStore;
    private ResourceAccessGuard guard;
    private RestChannelIntegrationStore sut;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        channelStore = mock(IChannelIntegrationStore.class);
        IDocumentDescriptorStore descriptors = mock(IDocumentDescriptorStore.class);
        when(descriptors.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false))).thenReturn(List.of());
        Instance<EmailChannelSupport> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(mock(EmailChannelSupport.class));
        guard = mock(ResourceAccessGuard.class);
        sut = new RestChannelIntegrationStore(channelStore, descriptors, guard, instance);
        when(channelStore.getCurrentResourceId(ID)).thenReturn(resourceId(3));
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

    private static ChannelIntegrationConfiguration email() {
        Map<String, String> pc = new HashMap<>(Map.of("mode", "conversation", "transport", "imap", "connection", "exo", "host",
                "outlook.office365.com", "smtpHost", "smtp.office365.com", "address", "eddi@contoso.com"));
        var config = new ChannelIntegrationConfiguration();
        config.setName("Support");
        config.setChannelType("email");
        config.setPlatformConfig(pc);
        var support = new ChannelTarget();
        support.setName("support");
        support.setTargetId("agent-1");
        support.setApprovalPolicy(ChannelTarget.ApprovalPolicy.ACTIONS);
        support.setReadOnlyTools(List.of("kb_search"));
        config.setTargets(List.of(support));
        config.setDefaultTargetName("support");
        config.setEmailControl(new EmailControl(List.of(new SenderRole("customer", List.of("*@customer-a.com"))),
                Map.of("customer", new RolePolicy(List.of("support"), List.of("kb_search"), null, null, null))));
        return config;
    }

    @Test
    @DisplayName("GET answers the current version's resolved policy and its summary, with view access only")
    void reads() throws Exception {
        when(channelStore.read(ID, 3)).thenReturn(email());

        EmailPolicySummary.View view = sut.readEmailPolicy(ID);

        assertEquals(3, view.version());
        assertEquals("actions", view.targets().get(0).approvalPolicy());
        assertEquals(List.of("kb_search"), view.targets().get(0).readOnlyTools());
        assertTrue(view.summary().text().contains("Role customer can reach only support."), view.summary().text());
        verify(guard).requireAccess(eq(ID), eq(AccessLevel.VIEW), anyString());
        verify(guard, never()).requireAccess(anyString(), eq(AccessLevel.EDIT), anyString());
        verify(channelStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("a viewer reads names redacted as in the document, in the fields, the parameters and the text; an administrator as stored")
    void redactsForAViewer() throws Exception {
        var stored = email();
        stored.getTargets().get(0).setName("https://bot:hunter2pass@desk.example.com");
        when(channelStore.read(ID, 3)).thenReturn(stored);

        String viewer = String.valueOf(sut.readEmailPolicy(ID));
        assertFalse(viewer.contains("hunter2pass"), viewer);
        assertTrue(viewer.contains("desk.example.com"), viewer);
        assertTrue(stored.getTargets().get(0).getName().contains("hunter2pass"), "the stored document is untouched");

        when(guard.isAdmin()).thenReturn(true);
        assertTrue(String.valueOf(sut.readEmailPolicy(ID)).contains("hunter2pass"));
    }

    @Test
    @DisplayName("without view access nothing is read")
    void refusedWithoutAccess() throws Exception {
        doThrow(new ForbiddenException()).when(guard).requireAccess(eq(ID), eq(AccessLevel.VIEW), anyString());

        assertThrows(ForbiddenException.class, () -> sut.readEmailPolicy(ID));
        verify(channelStore, never()).read(anyString(), anyInt());
    }

    @Test
    @DisplayName("an integration of another channel type is a 404")
    void nonEmailIsNotFound() throws Exception {
        var slack = email();
        slack.setChannelType("slack");
        slack.setEmailControl(null);
        when(channelStore.read(ID, 3)).thenReturn(slack);

        assertThrows(NotFoundException.class, () -> sut.readEmailPolicy(ID));
    }

    @Test
    @DisplayName("a conversation an email started may read the policy: a read is not guarded")
    void readableFromAMailTurn() throws Exception {
        assertFalse(TurnOrigin.callWith(TurnOrigin.EMAIL, () -> EscalationGuard.refuseTool("read_email_policy", false)).isPresent());
        assertFalse(TurnOrigin.callWith(TurnOrigin.EMAIL, () -> EscalationGuard.refuseRequest("GET", URI.create("http://localhost:7070" + PATH),
                false)).isPresent());
    }
}
