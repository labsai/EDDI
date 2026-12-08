/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.rest;

import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.configs.connections.model.StaticAuth;
import ai.labs.eddi.configs.connections.names.InMemoryConnectionNameClaimStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.connections.ConnectionRegistry;
import ai.labs.eddi.connections.CredentialReferenceResolver;
import ai.labs.eddi.connections.grants.IConnectionGrantStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.secrets.ISecretProvider;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A connection's name and tenant are what its grants are filed under, so these
 * are tests about refresh tokens rather than about CRUD.
 */
class RestConnectionStoreGrantLifecycleTest {

    private static final String ID = "68a1b2c3d4e5f60718293a4b";

    private IConnectionStore connectionStore;
    private IConnectionGrantStore grantStore;
    private ConnectionRegistry connectionRegistry;
    private ISecretProvider secretProvider;

    @BeforeEach
    void setUp() {
        connectionStore = mock(IConnectionStore.class);
        grantStore = mock(IConnectionGrantStore.class);
        connectionRegistry = mock(ConnectionRegistry.class);
        secretProvider = mock(ISecretProvider.class);
        lenient().when(secretProvider.isAvailable()).thenReturn(true);
    }

    private RestConnectionStore rest() {
        return new RestConnectionStore(connectionStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class), connectionRegistry,
                grantStore, secretProvider, true, adminGuard(), new InMemoryConnectionNameClaimStore(),
                mock(CredentialReferenceResolver.class));
    }

    private static ConnectionConfiguration connection(String name, String tenantId) {
        var connection = new ConnectionConfiguration();
        connection.setName(name);
        connection.setTenantId(tenantId);
        connection.setAuthType(AuthType.STATIC);
        connection.setBinding(Binding.SERVICE);
        connection.setBaseUrlAllowlist(List.of("https://api.atlassian.com"));
        var auth = new StaticAuth();
        auth.setHeaderName("Authorization");
        auth.setValueTemplate("Bearer ${vault:jira-token}");
        connection.setStaticAuth(auth);
        return connection;
    }

    private void storedAs(ConnectionConfiguration connection, int currentVersion) throws Exception {
        when(connectionStore.getCurrentResourceId(ID)).thenReturn(new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return ID;
            }

            @Override
            public Integer getVersion() {
                return currentVersion;
            }
        });
        when(connectionStore.read(ID, currentVersion)).thenReturn(connection);
    }

    @Test
    @DisplayName("a rename is refused — the old name's grants would be inherited by whatever claims it next")
    void refusesRename() throws Exception {
        storedAs(connection("jira", "acme"), 3);

        var error = assertThrows(BadRequestException.class, () -> rest().updateConnection(ID, 3, connection("jira-old", "acme")));

        assertTrue(error.getMessage().contains("jira"), error.getMessage());
        assertTrue(error.getMessage().contains("grant"), "the message must say WHY, or it reads as gratuitous: " + error.getMessage());
    }

    @Test
    @DisplayName("an authType change is refused while linked accounts exist, naming the count and the way out")
    void refusesAuthTypeChangeWithLinkedAccounts() throws Exception {
        // The rename rule was in place, but nothing stopped the same PUT from turning a
        // per-user OAuth connection into a static one: the resolver then never read the
        // grants again, and nothing deleted them either — every user's refresh token
        // at rest under a name that now meant something else.
        var perUser = connection("drive", "default");
        perUser.setAuthType(AuthType.OAUTH2_AUTHORIZATION_CODE);
        perUser.setBinding(Binding.PER_USER);
        perUser.setStaticAuth(null);
        perUser.setOauth(oauth());
        storedAs(perUser, 2);
        when(connectionStore.idOfName("default", "drive")).thenReturn(ID);
        when(grantStore.countByConnection("default", "drive")).thenReturn(2L);

        var error = assertThrows(ClientErrorException.class, () -> rest().updateConnection(ID, 2, connection("drive", "default")));

        assertEquals(409, error.getResponse().getStatus());
        assertTrue(error.getMessage().contains("2 linked account"), error.getMessage());
        assertTrue(error.getMessage().contains("DELETE /connections/drive/grant"), "the refusal must name the way out: " + error.getMessage());
        verify(connectionStore, never()).update(any(), any(), any());
    }

    @Test
    @DisplayName("an authType change goes through once nobody is linked any more")
    void permitsAuthTypeChangeWithoutLinkedAccounts() throws Exception {
        var perUser = connection("drive", "default");
        perUser.setAuthType(AuthType.OAUTH2_AUTHORIZATION_CODE);
        perUser.setBinding(Binding.PER_USER);
        perUser.setStaticAuth(null);
        perUser.setOauth(oauth());
        storedAs(perUser, 2);
        when(connectionStore.idOfName("default", "drive")).thenReturn(ID);
        when(grantStore.countByConnection("default", "drive")).thenReturn(0L);
        when(connectionStore.update(eq(ID), eq(2), any())).thenReturn(3);

        rest().updateConnection(ID, 2, connection("drive", "default"));

        verify(connectionStore).update(eq(ID), eq(2), any());
        verify(grantStore, times(2)).countByConnection("default", "drive");
        verify(grantStore, never()).deleteByConnection(anyString(), anyString());
    }

    @Test
    @DisplayName("a grant linked between the count and the update is deleted by the second count, after the update is written")
    void deletesAGrantLinkedBetweenTheCountAndTheUpdate() throws Exception {
        // The interleaving the callback cannot see: its grant landed after the first
        // count said zero, and its own re-read ran before this update was written,
        // so it still found the old shape. The count made after the write is what
        // has to catch it.
        var perUser = connection("drive", "default");
        perUser.setAuthType(AuthType.OAUTH2_AUTHORIZATION_CODE);
        perUser.setBinding(Binding.PER_USER);
        perUser.setStaticAuth(null);
        perUser.setOauth(oauth());
        storedAs(perUser, 2);
        when(connectionStore.idOfName("default", "drive")).thenReturn(ID);
        when(grantStore.countByConnection("default", "drive")).thenReturn(0L, 1L);
        when(grantStore.deleteByConnection("default", "drive")).thenReturn(1);
        when(connectionStore.update(eq(ID), eq(2), any())).thenReturn(3);

        rest().updateConnection(ID, 2, connection("drive", "default"));

        var order = inOrder(grantStore, connectionStore);
        order.verify(grantStore).countByConnection("default", "drive");
        order.verify(connectionStore).update(eq(ID), eq(2), any());
        order.verify(grantStore).countByConnection("default", "drive");
        order.verify(grantStore).deleteByConnection("default", "drive");
    }

    @Test
    @DisplayName("a post-update count that fails is logged, not turned into an error for an update that did land")
    void aFailedPostUpdateCountDoesNotFailTheUpdate() throws Exception {
        var perUser = connection("drive", "default");
        perUser.setAuthType(AuthType.OAUTH2_AUTHORIZATION_CODE);
        perUser.setBinding(Binding.PER_USER);
        perUser.setStaticAuth(null);
        perUser.setOauth(oauth());
        storedAs(perUser, 2);
        when(connectionStore.idOfName("default", "drive")).thenReturn(ID);
        when(grantStore.countByConnection("default", "drive")).thenReturn(0L).thenThrow(new IllegalStateException("blinked"));
        when(connectionStore.update(eq(ID), eq(2), any())).thenReturn(3);

        assertDoesNotThrow(() -> rest().updateConnection(ID, 2, connection("drive", "default")));

        verify(connectionStore).update(eq(ID), eq(2), any());
    }

    @Test
    @DisplayName("an update that keeps authType and binding never consults the grant store")
    void doesNotCountGrantsWhenNothingChanges() throws Exception {
        storedAs(connection("jira", "default"), 2);
        when(connectionStore.idOfName("default", "jira")).thenReturn(ID);
        when(connectionStore.update(eq(ID), eq(2), any())).thenReturn(3);
        var edited = connection("jira", "default");
        edited.setDescription("only the description");

        rest().updateConnection(ID, 2, edited);

        verify(grantStore, never()).countByConnection(anyString(), anyString());
        verify(connectionStore).update(eq(ID), eq(2), any());
    }

    private static ConnectionConfiguration mailbox(String name) {
        var mailbox = connection(name, "default");
        mailbox.setAuthType(AuthType.OAUTH2_AUTHORIZATION_CODE);
        mailbox.setBinding(Binding.MAILBOX);
        mailbox.setStaticAuth(null);
        mailbox.setBaseUrlAllowlist(List.of("imaps://imap.gmail.com", "https://gmail.googleapis.com"));
        var oauth = oauth();
        oauth.setAccountCheck(OAuthConfig.ACCOUNT_CHECK_GOOGLE_GMAIL_PROFILE);
        mailbox.setOauth(oauth);
        return mailbox;
    }

    @Test
    @DisplayName("a MAILBOX connection's 409 names the mailbox unlink, not a per-user route no one can use")
    void mailboxRefusalNamesTheMailboxUnlink() throws Exception {
        storedAs(mailbox("gws"), 2);
        when(connectionStore.idOfName("default", "gws")).thenReturn(ID);
        when(grantStore.countByConnection("default", "gws")).thenReturn(1L);

        var error = assertThrows(ClientErrorException.class, () -> rest().updateConnection(ID, 2, connection("gws", "default")));

        assertEquals(409, error.getResponse().getStatus());
        assertTrue(error.getMessage().contains("POST /connections/gws/mailbox-grants/unlink"), error.getMessage());
        assertFalse(error.getMessage().contains("/grant,"), error.getMessage());
    }

    @Test
    @DisplayName("a MAILBOX connection cannot be created where no administrator can be authenticated to link it")
    void refusesMailboxWithoutAuthorization() {
        var rest = new RestConnectionStore(connectionStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                connectionRegistry, grantStore, secretProvider, false, adminGuard(), new InMemoryConnectionNameClaimStore(),
                mock(CredentialReferenceResolver.class));

        var error = assertThrows(BadRequestException.class, () -> rest.createConnection(mailbox("gws")));

        assertTrue(error.getMessage().contains("MAILBOX connection requires authorization.enabled=true"), error.getMessage());
    }

    @Test
    @DisplayName("a PER_USER connection cannot be created where no identity is verified")
    void refusesPerUserWithoutAuthorization() {
        var rest = new RestConnectionStore(connectionStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                connectionRegistry, grantStore, secretProvider, false, adminGuard(), new InMemoryConnectionNameClaimStore(),
                mock(CredentialReferenceResolver.class));
        var connection = connection("drive", "acme");
        connection.setAuthType(AuthType.OAUTH2_AUTHORIZATION_CODE);
        connection.setBinding(Binding.PER_USER);
        connection.setStaticAuth(null);
        connection.setOauth(oauth());

        // Previously this saved happily and then took down the next boot of every
        // replica. Now it is a 400 while the administrator is still looking at it.
        var error = assertThrows(BadRequestException.class, () -> rest.createConnection(connection));

        assertTrue(error.getMessage().contains("authorization.enabled"), error.getMessage());
    }

    @Test
    @DisplayName("an OAuth connection cannot be created without an active vault")
    void refusesOAuthWithoutVault() {
        when(secretProvider.isAvailable()).thenReturn(false);
        var connection = connection("analytics", "acme");
        connection.setAuthType(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        connection.setStaticAuth(null);
        connection.setOauth(oauth());

        var error = assertThrows(BadRequestException.class, () -> rest().createConnection(connection));

        assertTrue(error.getMessage().contains("Vault") || error.getMessage().contains("VAULT"), error.getMessage());
    }

    @Test
    @DisplayName("deleting a connection cleans up grants in ITS tenant, not the default one")
    void deletesGrantsInTheConnectionsOwnTenant() throws Exception {
        storedAs(connection("jira", "acme"), 2);
        when(connectionStore.readByName("acme", "jira")).thenReturn(null);

        // Version 1 is named in the request; the identity must still be read at the
        // CURRENT version, and under the connection's own tenant.
        rest().deleteConnection(ID, 1, false);

        verify(grantStore).deleteByConnection("acme", "jira");
        verify(grantStore, never()).deleteByConnection(eq("default"), anyString());
    }

    @Test
    @DisplayName("deleting one version of a still-live connection revokes nobody")
    void keepsGrantsWhileTheNameStillResolves() throws Exception {
        storedAs(connection("jira", "acme"), 2);
        when(connectionStore.readByName("acme", "jira")).thenReturn(connection("jira", "acme"));

        rest().deleteConnection(ID, 1, false);

        // Asserted explicitly: without it this passes just as well when the identity
        // could not be resolved at all, which is a different bug wearing the same
        // green tick.
        verify(connectionStore).readByName("acme", "jira");
        verify(grantStore, never()).deleteByConnection(anyString(), anyString());
    }

    private static ConnectionConfiguration serviceClient(String clientId, String tokenUrl, String scope) {
        var connection = connection("teams-bot", "default");
        connection.setAuthType(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        connection.setStaticAuth(null);
        var oauth = new OAuthConfig();
        oauth.setTokenUrl(tokenUrl);
        oauth.setClientId(clientId);
        oauth.setClientSecret("${vault:teams-secret}");
        oauth.setScopes(List.of(scope));
        connection.setOauth(oauth);
        return connection;
    }

    @Test
    @DisplayName("a SERVICE connection that changes its OAuth identity loses the tokens minted for the old one")
    void serviceIdentityChangeDeletesGrants() {
        String token = "https://login.microsoftonline.com/t/oauth2/v2.0/token";
        String scope = "https://api.botframework.com/.default";
        var before = serviceClient("app-a", token, scope);
        var rest = rest();

        rest.deleteGrantsOfAChangedServiceIdentity(before, serviceClient("app-b", token, scope));
        verify(grantStore).deleteByConnection("default", "teams-bot");

        rest.deleteGrantsOfAChangedServiceIdentity(before, serviceClient("app-a", token + "x", scope));
        rest.deleteGrantsOfAChangedServiceIdentity(before, serviceClient("app-a", token, scope + "x"));
        var otherKey = serviceClient("app-a", token, scope);
        otherKey.getOauth().setPrivateKey("${vault:other-service-account}");
        rest.deleteGrantsOfAChangedServiceIdentity(before, otherKey);
        verify(grantStore, times(4)).deleteByConnection("default", "teams-bot");
    }

    @Test
    @DisplayName("an edit that keeps the OAuth identity keeps a valid token")
    void sameIdentityKeepsGrants() {
        String token = "https://login.microsoftonline.com/t/oauth2/v2.0/token";
        var before = serviceClient("app-a", token, "s");
        var after = serviceClient("app-a", token, "s");
        after.setBaseUrlAllowlist(List.of("https://smba.trafficmanager.net"));

        rest().deleteGrantsOfAChangedServiceIdentity(before, after);
        verify(grantStore, never()).deleteByConnection(any(), any());
    }

    private static OAuthConfig oauth() {
        var oauth = new OAuthConfig();
        oauth.setAuthorizationUrl("https://auth.example.com/authorize");
        oauth.setTokenUrl("https://auth.example.com/token");
        oauth.setClientId("client");
        oauth.setClientSecret("${vault:client-secret}");
        return oauth;
    }

    /**
     * Creating a connection is admin-only in the implementation too, not only on
     * the REST interface, so these fixtures act as an administrator.
     */
    private static ResourceAccessGuard adminGuard() {
        ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
        lenient().when(guard.isAdmin()).thenReturn(true);
        return guard;
    }
}
