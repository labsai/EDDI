/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelTypeDescriptor;
import ai.labs.eddi.integrations.channels.ChannelTypeRegistry;
import ai.labs.eddi.integrations.channels.types.EmailChannelType;
import ai.labs.eddi.integrations.channels.types.SlackChannelType;
import ai.labs.eddi.integrations.channels.types.WebhookChannelType;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TeamsChannelTypeTest {

    static final String APP_ID = "11111111-2222-3333-4444-555555555555";
    static final String TENANT = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
    static final String OTHER_TENANT = "ffffffff-bbbb-cccc-dddd-eeeeeeeeeeee";

    private final TeamsChannelType type = new TeamsChannelType();

    /**
     * The built-in types plus Teams, as CDI discovers them (builtIns() is the
     * core's fallback for code outside CDI and does not know the adapters).
     */
    static ChannelTypeRegistry registry() {
        return new ChannelTypeRegistry(List.of(new SlackChannelType(), new WebhookChannelType(), new EmailChannelType(), new TeamsChannelType()));
    }

    static Map<String, String> config() {
        Map<String, String> pc = new HashMap<>();
        pc.put("appId", APP_ID);
        pc.put("tenantId", TENANT);
        pc.put("connection", "teams-bot");
        return pc;
    }

    @Test
    void registeredAsConnectionBacked() {
        assertTrue(registry().find("teams").isPresent());
        assertTrue(type.connectionBacked());
        assertEquals(Set.of(AuthType.OAUTH2_CLIENT_CREDENTIALS), type.acceptedConnectionAuthTypes());
        assertFalse(type.supportsObserveMode());
    }

    @Test
    void validConfigurationPasses() {
        assertEquals(List.of(), ChannelTypeRegistry.validatePlatformConfig(type, config()));
    }

    @Test
    @DisplayName("a secret in platformConfig is refused: credentials live in the connection")
    void secretRefused() {
        var pc = config();
        pc.put("appPassword", "${vault:teams-secret}");
        assertEquals(1, ChannelTypeRegistry.validatePlatformConfig(type, pc).size());
    }

    @Test
    void appIdAndTenantMustBeGuids() {
        var pc = config();
        pc.put("appId", "not-a-guid");
        pc.put("tenantId", "contoso.onmicrosoft.com");
        assertEquals(2, type.validate(pc).size());
        pc = config();
        pc.remove("tenantId");
        assertEquals(1, type.validate(pc).size());
    }

    @Test
    @DisplayName("aiLabel is on unless set to false, and only true or false are accepted")
    void aiLabel() {
        var pc = config();
        assertTrue(TeamsChannelType.aiLabel(pc));
        pc.put("aiLabel", "FALSE");
        assertFalse(TeamsChannelType.aiLabel(pc));
        assertEquals(List.of(), type.validate(pc));
        pc.put("aiLabel", "true");
        assertTrue(TeamsChannelType.aiLabel(pc));
        assertEquals(List.of(), ChannelTypeRegistry.validatePlatformConfig(type, pc));
        pc.put("aiLabel", "no");
        assertEquals(1, type.validate(pc).size());
    }

    @Test
    void listsAndConversationIdsAreValidated() {
        var pc = config();
        pc.put("allowedTenantIds", OTHER_TENANT + ", nope");
        pc.put("hitlApproverAadObjectIds", "x");
        pc.put("conversationId", "19:abc@thread.tacv2;messageid=1");
        pc.put("hitlApprovalConversationId", "a:personal");
        assertEquals(4, type.validate(pc).size());
        pc = config();
        pc.put("allowedTenantIds", OTHER_TENANT);
        pc.put("conversationId", "19:abc_DEF-1.2@thread.tacv2");
        assertEquals(List.of(), type.validate(pc));
    }

    @Test
    @DisplayName("routing: the channel when set, otherwise the application key — never both")
    void routingKeys() {
        assertEquals(List.of(ChannelTypeDescriptor.applicationKey(APP_ID)), type.routingKeys(null, config()));
        var pc = config();
        pc.put("conversationId", "19:abc@thread.tacv2");
        assertEquals(List.of("19:abc@thread.tacv2"), type.routingKeys(null, pc));
    }

    @Test
    void applicationIdIsLowerCase() {
        var pc = config();
        pc.put("appId", APP_ID.toUpperCase());
        assertEquals(APP_ID, type.applicationId(pc).orElseThrow());
    }

    @Test
    @DisplayName("an empty allowedTenantIds means the own tenant only, never every tenant")
    void acceptedTenants() {
        assertEquals(Set.of(TENANT), TeamsChannelType.acceptedTenants(config()));
        var pc = config();
        pc.put("allowedTenantIds", OTHER_TENANT.toUpperCase());
        assertEquals(Set.of(TENANT, OTHER_TENANT), TeamsChannelType.acceptedTenants(pc));
        pc.put("allowedTenantIds", "garbage");
        assertEquals(Set.of(), TeamsChannelType.acceptedTenants(pc));
        pc = config();
        pc.remove("tenantId");
        assertEquals(Set.of(), TeamsChannelType.acceptedTenants(pc));
    }

    @Test
    @DisplayName("the connection must be the app's own: client id, the tenant's token endpoint, the Bot Connector scope")
    void requiredIdentity() {
        var identity = type.requiredConnectionIdentity(config()).orElseThrow();
        assertEquals(APP_ID, identity.clientId());
        assertEquals("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token", identity.tokenUrl());
        assertEquals("https://api.botframework.com/.default", identity.scope());
    }

    @Test
    void userIdentityIsNamespacedAndValidated() {
        String user = "33333333-2222-3333-4444-555555555555";
        assertEquals("teams:" + APP_ID + ":" + TENANT + ":" + user,
                TeamsUserIdentity.eddiUserId(APP_ID.toUpperCase(), TENANT.toUpperCase(), user));
        assertThrows(IllegalArgumentException.class, () -> TeamsUserIdentity.eddiUserId(APP_ID, TENANT + ":x", user));
        assertThrows(IllegalArgumentException.class, () -> TeamsUserIdentity.eddiUserId("not-a-bot", TENANT, user));
    }

    @Test
    void twoBotsGiveOnePersonTwoIds() {
        String user = "33333333-2222-3333-4444-555555555555";
        String otherBot = "22222222-2222-3333-4444-555555555555";
        assertNotEquals(TeamsUserIdentity.eddiUserId(APP_ID, TENANT, user), TeamsUserIdentity.eddiUserId(otherBot, TENANT, user));
    }

    @Test
    void theTenantIsReadFromTheBotQualifiedIdOnly() {
        String user = "33333333-2222-3333-4444-555555555555";
        assertEquals(TENANT, TeamsUserIdentity.tenantOf(TeamsUserIdentity.eddiUserId(APP_ID, TENANT, user)));
        assertNull(TeamsUserIdentity.tenantOf("teams:" + TENANT + ":" + user), "the form without a bot is no longer a Teams user");
        assertNull(TeamsUserIdentity.tenantOf("slack:T1:U1"));
    }

    private ConnectionResolver resolver;
    private ChannelConnectionCredentials credentials;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void credentials() throws Exception {
        resolver = mock(ConnectionResolver.class);
        Instance<ConnectionResolver> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(resolver);
        when(resolver.oauthClientIdOf(anyString())).thenReturn(Optional.of(APP_ID.toUpperCase()));
        IConnectionStore connectionStore = mock(IConnectionStore.class);
        when(connectionStore.idOfName(anyString(), anyString())).thenReturn("5262b802dc6c4008b5000001");
        credentials = new ChannelConnectionCredentials(instance, registry(), connectionStore,
                mock(ResourceAccessGuard.class));
    }

    private static String reference() {
        return ChannelConnectionCredentials.connectionReference(config());
    }

    @Test
    @DisplayName("save proves possession: a token is obtained for the declared app id")
    void saveProvesIdentity() {
        assertEquals(List.of(), credentials.validateForSave(type, config()));
        verify(resolver).proveServiceIdentity(reference(), APP_ID, TeamsChannelType.tokenUrl(TENANT), TeamsChannelType.BOT_CONNECTOR_SCOPE);

        doThrow(new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE, "invalid_client")).when(resolver)
                .proveServiceIdentity(any(), any(), any(), any());
        assertEquals(List.of("platformConfig.connection: invalid_client"), credentials.validateForSave(type, config()));
    }

    @Test
    @DisplayName("a connection with another client id is refused before any token is requested")
    void otherClientIdRefusedFirst() {
        when(resolver.oauthClientIdOf(anyString())).thenReturn(Optional.of("99999999-2222-3333-4444-555555555555"));
        assertEquals(1, credentials.validateForSave(type, config()).size());
        verify(resolver, never()).proveServiceIdentity(any(), any(), any(), any());
    }

    @Test
    @DisplayName("at runtime the identity is re-checked, reusing a remembered proof")
    void runtimeIdentityCheck() {
        var integration = new ChannelIntegrationConfiguration();
        integration.setPlatformConfig(config());

        assertTrue(credentials.holdsRequiredIdentity(type, integration));
        doThrow(new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "other app")).when(resolver)
                .requireProvenServiceIdentity(any(), any(), any(), any());
        assertFalse(credentials.holdsRequiredIdentity(type, integration));
        verify(resolver, never()).proveServiceIdentity(any(), any(), any(), any());
    }

    @Test
    @DisplayName("an unreachable token endpoint is UNVERIFIED, not a mismatch; a refused credential is a mismatch")
    void outageIsNotAMismatch() {
        var integration = new ChannelIntegrationConfiguration();
        integration.setPlatformConfig(config());
        assertEquals(ChannelConnectionCredentials.IdentityCheck.HELD, credentials.checkRequiredIdentity(type, integration));

        doThrow(new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "503")).when(resolver)
                .requireProvenServiceIdentity(any(), any(), any(), any());
        assertEquals(ChannelConnectionCredentials.IdentityCheck.UNVERIFIED, credentials.checkRequiredIdentity(type, integration));
        assertFalse(credentials.holdsRequiredIdentity(type, integration), "an unverified identity is still refused");

        // A client credential rotated while the proof was minted is transient as well.
        doThrow(new ConnectionException(ConnectionException.Reason.SECRET_CHANGING, "rotated")).when(resolver)
                .requireProvenServiceIdentity(any(), any(), any(), any());
        assertEquals(ChannelConnectionCredentials.IdentityCheck.UNVERIFIED, credentials.checkRequiredIdentity(type, integration));

        doThrow(new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE, "invalid_client")).when(resolver)
                .requireProvenServiceIdentity(any(), any(), any(), any());
        assertEquals(ChannelConnectionCredentials.IdentityCheck.MISMATCH, credentials.checkRequiredIdentity(type, integration));
    }

    @Test
    @DisplayName("a Teams integration too incomplete to name its identity holds none: fail closed")
    void incompleteConfigHoldsNoIdentity() {
        var integration = new ChannelIntegrationConfiguration();
        var pc = config();
        pc.remove("tenantId");
        integration.setPlatformConfig(pc);
        assertFalse(credentials.holdsRequiredIdentity(type, integration));
        verify(resolver, never()).requireProvenServiceIdentity(any(), any(), any(), any());
    }
}
