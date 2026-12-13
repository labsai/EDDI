/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections;

import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.configs.connections.model.StaticAuth;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.SingleRecordReads;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Connection credentials are checked against the asking agent's grant before
 * anything is resolved or looked up — an OAuth token in the grant store was
 * minted with a client secret possibly resolved for another agent (#1179).
 */
class ConnectionResolverGrantTest {

    private static final String AGENT_A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String AGENT_B = "bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final URI GRAPH = URI.create("https://graph.microsoft.com/v1.0/me");

    private SecretResolver secrets;
    private ConnectionRegistry registry;
    private AccessTokenSupplier tokens;
    private ISecretProvider provider;
    private ResolutionPrincipalContext principals;
    private ConnectionResolver resolver;

    @BeforeEach
    void setUp() throws Exception {
        registry = mock(ConnectionRegistry.class);
        tokens = mock(AccessTokenSupplier.class, Answers.CALLS_REAL_METHODS);
        when(tokens.accessToken(any(), any())).thenReturn("cached-access-token");
        // Handed out bound to the credential the connection names when the token is
        // handed out, as OAuthTokenService does.
        doAnswer(inv -> {
            ConnectionConfiguration connection = inv.getArgument(0);
            String token = tokens.accessToken(connection, inv.getArgument(1));
            return new AccessTokenSupplier.BoundAccessToken(token,
                    secrets.credentialBinding(connection.getOauth().clientCredentialReference(connection.getAuthType()), true));
        }).when(tokens).boundAccessToken(any(), any());
        provider = mock(ISecretProvider.class);
        SingleRecordReads.composedFrom(provider);
        when(provider.isAvailable()).thenReturn(true);
        when(provider.getMetadata(new SecretReference("default", "rotated-secret")))
                .thenReturn(new SecretMetadata("default", "rotated-secret", Instant.now(), null, null, "c", null, List.of(AGENT_B)));
        for (String key : List.of("client-secret", "token", "signing-key")) {
            var ref = new SecretReference("default", key);
            when(provider.resolve(ref)).thenReturn("plain-" + key);
            when(provider.getMetadata(ref)).thenReturn(new SecretMetadata("default", key, Instant.now(), null, null, "c", null, List.of(AGENT_A)));
        }
        secrets = new SecretResolver(provider, new SimpleMeterRegistry(), 5, 100, "enforce");
        secrets.init();
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        principals = new ResolutionPrincipalContext();
        resolver = new ConnectionResolver(registry, new CredentialReferenceResolver(secrets, variables), mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);
        resolver.resolutionPrincipalContext = principals;
    }

    @AfterEach
    void unbind() {
        principals.clear();
    }

    private void register(ConnectionConfiguration connection) {
        when(registry.require(any(ConnectionReference.class))).thenReturn(connection);
        when(registry.find(any(ConnectionReference.class))).thenReturn(Optional.of(connection));
    }

    private static ConnectionConfiguration oauthService() {
        var connection = new ConnectionConfiguration();
        connection.setName("exo");
        connection.setAuthType(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        connection.setBinding(Binding.SERVICE);
        connection.setBaseUrlAllowlist(List.of("https://graph.microsoft.com"));
        var oauth = new OAuthConfig();
        oauth.setTokenUrl("https://login.microsoftonline.com/tenant/oauth2/v2.0/token");
        oauth.setClientId("client");
        oauth.setClientSecret("${vault:client-secret}");
        connection.setOauth(oauth);
        return connection;
    }

    private static ConnectionConfiguration staticHeader() {
        var connection = new ConnectionConfiguration();
        connection.setName("crm");
        connection.setAuthType(AuthType.STATIC);
        connection.setBinding(Binding.SERVICE);
        connection.setBaseUrlAllowlist(List.of("https://graph.microsoft.com"));
        var auth = new StaticAuth();
        auth.setHeaderName("Authorization");
        auth.setValueTemplate("Bearer ${vault:token}");
        connection.setStaticAuth(auth);
        return connection;
    }

    @Test
    @DisplayName("a cached OAuth token is not handed to an agent the client secret's grant leaves out")
    void cachedTokenRefusedToUngrantedAgent() {
        register(oauthService());
        var e = assertThrows(ConnectionException.class,
                () -> resolver.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_B)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason());
        verify(tokens, never()).accessToken(any(), any());

        assertEquals("Bearer cached-access-token", resolver.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)).headerValue());
    }

    @Test
    @DisplayName("a STATIC connection is checked on the field it sends, not on a retained passwordRef it never resolves")
    void staticChecksOnlyItsOwnField() {
        var connection = staticHeader();
        connection.getStaticAuth().setPasswordRef("${vault:rotated-secret}"); // granted to B only, and unused by STATIC
        register(connection);

        assertEquals("Bearer plain-token", resolver.resolve("${connection:crm}", GRAPH, null, SecretAccess.agent(AGENT_A)).headerValue());

        connection.setAuthType(AuthType.BASIC);
        connection.getStaticAuth().setUsername("svc");
        var e = assertThrows(ConnectionException.class,
                () -> resolver.resolve("${connection:crm}", GRAPH, null, SecretAccess.agent(AGENT_A)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason(), "BASIC sends the password, so its grant applies");
    }

    @Test
    @DisplayName("a STATIC connection is not checked on an OAuth block it retained from an earlier type, which mints nothing")
    void staticIgnoresARetainedOAuthBlock() {
        var connection = staticHeader();
        var oauth = new OAuthConfig();
        oauth.setTokenUrl("https://login.microsoftonline.com/tenant/oauth2/v2.0/token");
        oauth.setClientId("client");
        oauth.setClientSecret("${vault:rotated-secret}"); // granted to B only, and unused by STATIC
        connection.setOauth(oauth);
        register(connection);

        assertEquals("Bearer plain-token", resolver.resolve("${connection:crm}", GRAPH, null, SecretAccess.agent(AGENT_A)).headerValue());
        assertDoesNotThrow(() -> resolver.requireGranted("${connection:crm}", SecretAccess.agent(AGENT_A)));

        connection.setAuthType(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        var e = assertThrows(ConnectionException.class, () -> resolver.resolve("${connection:crm}", GRAPH, null, SecretAccess.agent(AGENT_A)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason(), "an OAuth type mints with it, so its grant applies");
    }

    @Test
    @DisplayName("the binding fingerprint names only the credential fields the auth type sends, not a retained passwordRef or OAuth block")
    void fingerprintIgnoresRetainedUnusedFields() {
        var connection = staticHeader();
        connection.getStaticAuth().setPasswordRef("${vault:retained-password}");
        connection.getStaticAuth().setUsername("svc");
        var oauth = new OAuthConfig();
        oauth.setTokenUrl("https://login.microsoftonline.com/tenant/oauth2/v2.0/token");
        oauth.setClientId("client");
        oauth.setClientSecret("${vault:retained-client-secret}");
        connection.setOauth(oauth);
        register(connection);

        String fingerprint = resolver.bindingFingerprint("${connection:crm}");

        assertTrue(fingerprint.contains("${vault:token}"), fingerprint);
        assertFalse(fingerprint.contains("retained-password"), "a vault revision read over this must not fail on an unused secret: " + fingerprint);
        assertFalse(fingerprint.contains("retained-client-secret"), fingerprint);

        connection.setAuthType(AuthType.BASIC);
        String basic = resolver.bindingFingerprint("${connection:crm}");
        assertTrue(basic.contains("retained-password"), "BASIC sends the password: " + basic);
        assertFalse(basic.contains("${vault:token}"), "BASIC does not send the header value: " + basic);
    }

    @Test
    @DisplayName("a fingerprint of a CALLER_SUPPLIED connection says so; any other does not")
    void callerSuppliedFingerprintIsRecognised() {
        var connection = staticHeader();
        connection.setBinding(Binding.CALLER_SUPPLIED);
        register(connection);
        assertTrue(ConnectionResolver.isCallerSuppliedFingerprint(resolver.bindingFingerprint("${connection:crm}")));

        connection.setBinding(Binding.SERVICE);
        assertFalse(ConnectionResolver.isCallerSuppliedFingerprint(resolver.bindingFingerprint("${connection:crm}")));
        assertFalse(ConnectionResolver.isCallerSuppliedFingerprint(null));
        assertFalse(ConnectionResolver.isCallerSuppliedFingerprint(""));
    }

    @Test
    @DisplayName("only a SERVICE fingerprint may be served from a user-agnostic result cache")
    void nonServiceFingerprintIsRecognised() {
        var connection = staticHeader();
        register(connection);
        for (Binding binding : new Binding[]{Binding.PER_USER, Binding.CALLER_SUPPLIED}) {
            connection.setBinding(binding);
            assertTrue(ConnectionResolver.isNonServiceFingerprint(resolver.bindingFingerprint("${connection:crm}")), binding.name());
        }
        connection.setBinding(Binding.SERVICE);
        assertFalse(ConnectionResolver.isNonServiceFingerprint(resolver.bindingFingerprint("${connection:crm}")));
        assertFalse(ConnectionResolver.isNonServiceFingerprint(null));
    }

    @Test
    @DisplayName("changing the STATIC header name changes the binding fingerprint")
    void headerNameIsPartOfTheFingerprint() {
        var connection = staticHeader();
        register(connection);
        String before = resolver.bindingFingerprint("${connection:crm}");
        connection.getStaticAuth().setHeaderName("X-Other-Key");
        assertFalse(before.equals(resolver.bindingFingerprint("${connection:crm}")));
    }

    @Test
    @DisplayName("changing the BASIC header name changes the binding fingerprint")
    void basicHeaderNameIsPartOfTheFingerprint() {
        var connection = staticHeader();
        connection.setAuthType(AuthType.BASIC);
        connection.getStaticAuth().setUsername("mailer");
        connection.getStaticAuth().setPasswordRef("${vault:mail-password}");
        register(connection);
        String before = resolver.bindingFingerprint("${connection:crm}");
        connection.getStaticAuth().setHeaderName("X-Other-Auth");
        assertFalse(before.equals(resolver.bindingFingerprint("${connection:crm}")));
    }

    @Test
    @DisplayName("a BASIC username changed from a literal to a variable that expands to it is another binding: the stored text is what is sent")
    void basicUsernameAsStoredIsPartOfTheFingerprint() {
        var connection = staticHeader();
        connection.setAuthType(AuthType.BASIC);
        connection.getStaticAuth().setUsername("buildbot");
        connection.getStaticAuth().setPasswordRef("${vault:token}");
        register(connection);
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(inv -> inv.<String>getArgument(0).replace("${vars:login}", "buildbot"));
        var expanding = new ConnectionResolver(registry, new CredentialReferenceResolver(secrets, variables), mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);

        String literal = expanding.bindingFingerprint("${connection:crm}");
        assertEquals(literal, expanding.bindingFingerprint("${connection:crm}"), "an unchanged literal username still matches");
        connection.getStaticAuth().setUsername("${vars:login}");
        String viaVariable = expanding.bindingFingerprint("${connection:crm}");

        assertFalse(literal.equals(viaVariable), "the same expansion, another stored username");
    }

    @Test
    @DisplayName("a credential variable repointed to another secret changes the binding fingerprint, so a cached card is not reused")
    void fingerprintFollowsTheVariable() {
        var connection = staticHeader();
        connection.getStaticAuth().setValueTemplate("Bearer ${vars:crm-token}");
        register(connection);
        var pointsAt = new AtomicReference<>("${vault:token}");
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            return value.replace("${vars:crm-token}", pointsAt.get());
        });
        var repointable = new ConnectionResolver(registry, new CredentialReferenceResolver(secrets, variables), mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);

        String before = repointable.bindingFingerprint("${connection:crm}");
        pointsAt.set("${vault:rotated-secret}");
        String after = repointable.bindingFingerprint("${connection:crm}");

        assertTrue(before.contains("${vault:token}"), before);
        assertTrue(after.contains("${vault:rotated-secret}"), after);
        assertTrue(!before.equals(after), "the same template, another secret: another key");
    }

    @Test
    @DisplayName("a discovery credential comes with the fingerprint of the document it was resolved from, read once (#1179)")
    void discoveryCredentialCarriesItsOwnDocumentsFingerprint() {
        var boundToA = staticHeader();
        var boundToB = staticHeader();
        boundToB.getStaticAuth().setValueTemplate("Bearer ${vault:rotated-secret}");
        // A second read would see the connection rebound to B.
        when(registry.require(any(ConnectionReference.class))).thenReturn(boundToA, boundToB);
        when(registry.find(any(ConnectionReference.class))).thenReturn(Optional.of(boundToB));

        var discovered = resolver.resolveBoundForDiscovery("${connection:crm}", GRAPH, SecretAccess.agent(AGENT_A));

        assertEquals("Bearer plain-token", discovered.credential().orElseThrow().headerValue());
        assertTrue(discovered.bindingFingerprint().contains("${vault:token}"), discovered.bindingFingerprint());
        verify(registry, times(1)).require(any(ConnectionReference.class));
        verify(registry, never()).find(any(ConnectionReference.class));
    }

    @Test
    @DisplayName("a withheld discovery credential still reports the binding of the document it read")
    void withheldDiscoveryCredentialReportsItsBinding() {
        var connection = staticHeader();
        connection.setBinding(Binding.PER_USER);
        register(connection);

        var discovered = resolver.resolveBoundForDiscovery("${connection:crm}", GRAPH, SecretAccess.agent(AGENT_A));

        assertTrue(discovered.credential().isEmpty());
        assertEquals(resolver.bindingFingerprint("${connection:crm}"), discovered.bindingFingerprint());
    }

    @Test
    @DisplayName("the grant check reports the binding of the document it checked, and refuses as requireGranted does")
    void grantCheckReportsTheBindingItChecked() {
        var boundToA = staticHeader();
        var boundToB = staticHeader();
        boundToB.getStaticAuth().setValueTemplate("Bearer ${vault:rotated-secret}");
        when(registry.require(any(ConnectionReference.class))).thenReturn(boundToA, boundToB);

        String checked = resolver.requireGrantedBinding("${connection:crm}", SecretAccess.agent(AGENT_A));

        assertTrue(checked.contains("${vault:token}"), checked);
        var e = assertThrows(ConnectionException.class, () -> resolver.requireGrantedBinding("${connection:crm}", SecretAccess.agent(AGENT_A)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason(), "B's secret is granted to agent B only");
    }

    @Test
    @DisplayName("a credential variable repointed while the discovery credential is resolved does not change what is sent: one expansion")
    void variableRepointedDuringResolutionIsNotRead() throws Exception {
        var connection = staticHeader();
        connection.getStaticAuth().setValueTemplate("Bearer ${vars:crm-token}");
        register(connection);
        var pointsAt = new AtomicReference<>("${vault:token}");
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            return value.replace("${vars:crm-token}", pointsAt.get());
        });
        // Repointed by the time the secret it named is read.
        when(provider.resolve(new SecretReference("default", "token"))).thenAnswer(_ -> {
            pointsAt.set("${vault:client-secret}");
            return "plain-token";
        });
        var repointable = new ConnectionResolver(registry, new CredentialReferenceResolver(secrets, variables), mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);

        var discovered = repointable.resolveBoundForDiscovery("${connection:crm}", GRAPH, SecretAccess.agent(AGENT_A));

        assertEquals("Bearer plain-token", discovered.credential().orElseThrow().headerValue());
        assertTrue(discovered.bindingFingerprint().contains("${vault:token}"), discovered.bindingFingerprint());
    }

    /**
     * A {@code ${vars:crm-token}} that answers each expansion with the next value
     * of {@code answers}, then the last one for good: a variable repointed and
     * pointed back between two reads.
     */
    private ConnectionResolver flipping(String... answers) {
        var reads = new AtomicInteger();
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            if (!value.contains("${vars:crm-token}")) {
                return value;
            }
            String now = answers[Math.min(reads.getAndIncrement(), answers.length - 1)];
            return value.replace("${vars:crm-token}", now);
        });
        var flipping = new ConnectionResolver(registry, new CredentialReferenceResolver(secrets, variables), mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);
        flipping.resolutionPrincipalContext = principals;
        return flipping;
    }

    private ConnectionConfiguration staticOnVariable() {
        var connection = staticHeader();
        connection.getStaticAuth().setValueTemplate("Bearer ${vars:crm-token}");
        register(connection);
        return connection;
    }

    private static final String NOT_GRANTED_TO_A = "${vault:rotated-secret}";
    private static final String GRANTED_TO_A = "${vault:token}";

    @Test
    @DisplayName("the binding a grant check returns is the one it checked, when the variable flips A→B→A around the check (#1179)")
    void grantedBindingSurvivesNoFlip() {
        staticOnVariable();
        // A is not granted to agent A, B is. Expanded once per read, the fingerprint
        // saw
        // A, the check B (granted), the settle check A again: A's fingerprint was
        // returned for a check that never read A.
        var resolver = flipping(NOT_GRANTED_TO_A, GRANTED_TO_A, NOT_GRANTED_TO_A);

        var e = assertThrows(ConnectionException.class, () -> resolver.requireGrantedBinding("${connection:crm}", SecretAccess.agent(AGENT_A)));

        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason(), "the check reads the expansion the fingerprint names");
    }

    @Test
    @DisplayName("the granted binding is returned with the fingerprint of the expansion the check read")
    void grantedBindingNamesWhatWasChecked() {
        staticOnVariable();
        var resolver = flipping(GRANTED_TO_A, NOT_GRANTED_TO_A, GRANTED_TO_A);

        String binding = resolver.requireGrantedBinding("${connection:crm}", SecretAccess.agent(AGENT_A));

        assertTrue(binding.contains(GRANTED_TO_A), binding);
    }

    @Test
    @DisplayName("a discovery sends the credential its fingerprint names, when the variable flips A→B→A while it resolves (#1179)")
    void discoverySendsWhatItsFingerprintNames() throws Exception {
        staticOnVariable();
        when(provider.resolve(new SecretReference("default", "rotated-secret"))).thenReturn("plain-rotated-secret");
        // Reads of the variable: fingerprint, grant check, resolution, settle check.
        // Expanded per read, B was sent under A's fingerprint and the settle check
        // passed on A.
        var resolver = flipping(GRANTED_TO_A, GRANTED_TO_A, NOT_GRANTED_TO_A, GRANTED_TO_A);

        var discovered = resolver.resolveBoundForDiscovery("${connection:crm}", GRAPH, SecretAccess.outsideAgentGrants("A2A peer session"));

        assertTrue(discovered.bindingFingerprint().contains(GRANTED_TO_A), discovered.bindingFingerprint());
        assertEquals("Bearer plain-token", discovered.credential().orElseThrow().headerValue(), "what the fingerprint names is what is sent");
    }

    @Test
    @DisplayName("a session's discovery sends the credential of the binding it compared, when the variable flips A→B→A while it resolves")
    void sessionDiscoverySendsTheComparedBinding() throws Exception {
        staticOnVariable();
        when(provider.resolve(new SecretReference("default", "rotated-secret"))).thenReturn("plain-rotated-secret");
        String checked = flipping(GRANTED_TO_A).requireGrantedBinding("${connection:crm}", SecretAccess.agent(AGENT_A));
        // Reads: the comparison, the grant check, the resolution, the second
        // comparison.
        var resolver = flipping(GRANTED_TO_A, GRANTED_TO_A, NOT_GRANTED_TO_A, GRANTED_TO_A);

        var credential = resolver.resolveForDiscovery("${connection:crm}", GRAPH, SecretAccess.outsideAgentGrants("MCP session"), checked);

        assertEquals("Bearer plain-token", credential.orElseThrow().headerValue(), "B is never sent under A's checked binding");
    }

    @Test
    @DisplayName("a session's discovery refuses a binding other than the one checked, read through the expansion it then sends")
    void sessionDiscoveryRefusesAnotherBinding() {
        staticOnVariable();
        String checked = flipping(GRANTED_TO_A).requireGrantedBinding("${connection:crm}", SecretAccess.agent(AGENT_A));
        var resolver = flipping(NOT_GRANTED_TO_A, GRANTED_TO_A);

        var e = assertThrows(ConnectionException.class,
                () -> resolver.resolveForDiscovery("${connection:crm}", GRAPH, SecretAccess.outsideAgentGrants("MCP session"), checked));

        assertEquals(ConnectionException.Reason.SECRET_CHANGING, e.getReason());
    }

    @Test
    @DisplayName("an OAuth discovery obtains its token for the client secret its fingerprint names, not for a later read of the variable")
    void oauthDiscoveryIsPinnedToTheExpansion() {
        var connection = oauthService();
        connection.getOauth().setClientSecret("${vars:crm-token}");
        register(connection);
        var resolver = flipping("${vault:client-secret}", "${vault:rotated-secret}");
        var minted = ArgumentCaptor.forClass(ConnectionConfiguration.class);

        var discovered = resolver.resolveBoundForDiscovery("${connection:exo}", GRAPH, SecretAccess.outsideAgentGrants("MCP session"));

        verify(tokens).accessToken(minted.capture(), any());
        assertEquals("${vault:client-secret}", minted.getValue().getOauth().getClientSecret());
        assertTrue(discovered.bindingFingerprint().contains("|${vault:client-secret}|"), discovered.bindingFingerprint());
        assertEquals("${vars:crm-token}", connection.getOauth().getClientSecret(), "the registry's document is not changed");
    }

    @Test
    @DisplayName("narrowing an OAuth connection's scopes under the same client secret is another binding, so a cached result is not reused")
    void narrowedScopesAreAnotherBinding() {
        var connection = oauthService();
        connection.getOauth().setScopes(List.of("Mail.Read", "Mail.Send"));
        register(connection);
        String broad = resolver.bindingFingerprint("${connection:exo}");
        assertEquals(broad, resolver.bindingFingerprint("${connection:exo}"), "an unchanged identity keeps its binding");

        connection.getOauth().setScopes(List.of("Mail.Read"));

        assertTrue(!broad.equals(resolver.bindingFingerprint("${connection:exo}")), "the same secret, other scopes: another binding");
    }

    @Test
    @DisplayName("an OAuth discovery whose client secret variable names no single vault secret is refused before a token is asked for")
    void oauthDiscoveryRefusesANonVaultExpansion() {
        var connection = oauthService();
        connection.getOauth().setClientSecret("${vars:crm-token}");
        register(connection);
        var resolver = flipping("not-a-reference");

        var e = assertThrows(ConnectionException.class,
                () -> resolver.resolveBoundForDiscovery("${connection:exo}", GRAPH, SecretAccess.outsideAgentGrants("MCP session")));

        assertEquals(ConnectionException.Reason.INVALID_CONFIGURATION, e.getReason());
        assertTrue(!e.getMessage().contains("not-a-reference"), e.getMessage());
        verify(tokens, never()).accessToken(any(), any());
    }

    @Test
    @DisplayName("an OAuth discovery whose client secret variable does not resolve is refused, not expanded again by the token service")
    void oauthDiscoveryRefusesAnUnresolvedVariable() {
        var connection = oauthService();
        connection.getOauth().setClientSecret("${vars:crm-token}");
        register(connection);
        GlobalVariableResolver missing = mock(GlobalVariableResolver.class);
        when(missing.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        var resolver = new ConnectionResolver(registry, new CredentialReferenceResolver(secrets, missing), mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);

        var e = assertThrows(ConnectionException.class,
                () -> resolver.resolveBoundForDiscovery("${connection:exo}", GRAPH, SecretAccess.outsideAgentGrants("MCP session")));

        assertEquals(ConnectionException.Reason.INVALID_CONFIGURATION, e.getReason());
        verify(tokens, never()).accessToken(any(), any());
    }

    @Test
    @DisplayName("the copy a token is pinned to carries every field of the connection and of its OAuth block")
    void pinnedCopiesCarryEveryField() throws Exception {
        assertEveryFieldCopied(ConnectionConfiguration.class, ConnectionResolver::copyOf);
        assertEveryFieldCopied(OAuthConfig.class, ConnectionResolver::copyOf);
    }

    private static <T> void assertEveryFieldCopied(Class<T> type, UnaryOperator<T> copier) throws Exception {
        T source = type.getDeclaredConstructor().newInstance();
        List<Field> fields = new ArrayList<>();
        for (Field field : type.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            field.setAccessible(true);
            field.set(source, sample(field));
            fields.add(field);
        }
        T copy = copier.apply(source);
        for (Field field : fields) {
            assertEquals(field.get(source), field.get(copy), type.getSimpleName() + "." + field.getName() + " is not copied");
        }
    }

    private static Object sample(Field field) {
        Class<?> type = field.getType();
        if (type == String.class) {
            return "sample-" + field.getName();
        }
        if (type == boolean.class || type == Boolean.class) {
            return !Boolean.TRUE.equals(defaultOf(field));
        }
        if (type == Integer.class || type == int.class) {
            return 4242;
        }
        if (type == List.class) {
            return List.of("sample-" + field.getName());
        }
        if (type == Map.class) {
            return Map.of("k", "sample-" + field.getName());
        }
        if (type.isEnum()) {
            Object[] constants = type.getEnumConstants();
            return constants[constants.length - 1];
        }
        try {
            return type.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("no sample for " + field, e);
        }
    }

    private static Object defaultOf(Field field) {
        try {
            return field.get(field.getDeclaringClass().getDeclaredConstructor().newInstance());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void bareTokenPathChecksToo() {
        register(oauthService());
        var e = assertThrows(ConnectionException.class,
                () -> resolver.resolveAccessToken("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_B)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason());
        verify(tokens, never()).accessToken(any(), any());
    }

    @Test
    @DisplayName("a JWT bearer connection is checked against its private key, the credential that mints its token")
    void jwtBearerChecksThePrivateKey() {
        var connection = oauthService();
        connection.setAuthType(AuthType.OAUTH2_JWT_BEARER);
        connection.getOauth().setClientSecret(null);
        connection.getOauth().setPrivateKey("${vault:signing-key}");
        register(connection);
        var e = assertThrows(ConnectionException.class, () -> resolver.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_B)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason());
        assertTrue(e.getMessage().contains("signing-key"), e.getMessage());
        verify(tokens, never()).accessToken(any(), any());
    }

    @Test
    @DisplayName("a deleted client secret refuses the cached token as a configuration error, not a grant refusal")
    void missingSecretIsAConfigurationError() throws Exception {
        var ref = new SecretReference("default", "client-secret");
        when(provider.getMetadata(ref)).thenThrow(new ISecretProvider.SecretNotFoundException("gone"));
        register(oauthService());
        var e = assertThrows(ConnectionException.class, () -> resolver.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)));
        assertEquals(ConnectionException.Reason.INVALID_CONFIGURATION, e.getReason());
        verify(tokens, never()).accessToken(any(), any());
    }

    @Test
    void staticHeaderResolvesOnlyForTheGrantedAgent() throws Exception {
        register(staticHeader());
        assertEquals("Bearer plain-token", resolver.resolve("${connection:crm}", GRAPH, null, SecretAccess.agent(AGENT_A)).headerValue());
        var e = assertThrows(ConnectionException.class, () -> resolver.resolve("${connection:crm}", GRAPH, null, SecretAccess.agent(AGENT_B)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason());
    }

    @Test
    @DisplayName("requireGranted, for an MCP or A2A session cached per server")
    void requireGrantedWithoutResolving() throws Exception {
        register(oauthService());
        var e = assertThrows(ConnectionException.class, () -> resolver.requireGranted("${connection:exo}", SecretAccess.agent(AGENT_B)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason());
        assertDoesNotThrow(() -> resolver.requireGranted("${connection:exo}", SecretAccess.agent(AGENT_A)));
        verify(provider, never()).resolve(any());
    }

    @Test
    @DisplayName("a client-secret variable changed to a literal names no secret, so the cached token it minted is not handed out")
    void cachedTokenRefusedWhenTheCredentialNamesNoSecret() {
        var connection = oauthService();
        connection.getOauth().setClientSecret("${vars:exo-secret}");
        register(connection);
        // An editor may write a literal into a variable (only a reference needs an
        // admin). The token in the grant store was minted while it named the secret.
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            return value.equals("${vars:exo-secret}") ? "not-a-reference" : value;
        });
        var changed = new ConnectionResolver(registry, new CredentialReferenceResolver(secrets, variables), mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);
        changed.resolutionPrincipalContext = principals;

        var header = assertThrows(ConnectionException.class,
                () -> changed.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_B)));
        assertEquals(ConnectionException.Reason.INVALID_CONFIGURATION, header.getReason());
        assertTrue(!header.getMessage().contains("not-a-reference"), "never quotes the expansion: " + header.getMessage());
        var bare = assertThrows(ConnectionException.class,
                () -> changed.resolveAccessToken("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_B)));
        assertEquals(ConnectionException.Reason.INVALID_CONFIGURATION, bare.getReason());
        assertThrows(ConnectionException.class, () -> changed.requireGranted("${connection:exo}", SecretAccess.agent(AGENT_B)));
        verify(tokens, never()).accessToken(any(), any());

        // An emptied client secret names no secret either.
        connection.getOauth().setClientSecret("");
        var emptied = assertThrows(ConnectionException.class,
                () -> resolver.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_B)));
        assertEquals(ConnectionException.Reason.INVALID_CONFIGURATION, emptied.getReason());
        verify(tokens, never()).accessToken(any(), any());
    }

    @Test
    @DisplayName("with grants off, a client secret that names no vault secret is not refused by the resolver's grant checks")
    void grantsOffDoNotCheckTheCredentialsShape() throws Exception {
        // The resolver layer only, over a token supplier double. Whether the real token
        // service serves a token of a credential that changed is the credential
        // binding's call, in every mode: see
        // OAuthTokenServiceCredentialBindingTest.grantsOffStillRenewATokenOfAReplacedCredential.
        var connection = oauthService();
        connection.getOauth().setClientSecret("${vars:exo-secret}");
        register(connection);
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            return value.equals("${vars:exo-secret}") ? "not-a-reference" : value;
        });
        var off = new SecretResolver(provider, new SimpleMeterRegistry(), 5, 100, "off");
        off.init();
        var unchecked = new ConnectionResolver(registry, new CredentialReferenceResolver(off, variables), mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);
        unchecked.resolutionPrincipalContext = principals;

        assertEquals("Bearer cached-access-token", unchecked.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_B)).headerValue());
        assertEquals("cached-access-token", unchecked.resolveAccessToken("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_B)));
        assertDoesNotThrow(() -> unchecked.requireGranted("${connection:exo}", SecretAccess.agent(AGENT_B)));
    }

    @Test
    @DisplayName("a token minted after the credential variable was repointed is not released to an agent the new secret leaves out")
    void credentialRepointedDuringTheMintIsCheckedAgain() {
        var connection = oauthService();
        connection.getOauth().setClientSecret("${vars:exo-secret}");
        register(connection);
        var pointsAt = new AtomicReference<>("${vault:client-secret}");
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            return value.equals("${vars:exo-secret}") ? pointsAt.get() : value;
        });
        var repointing = new ConnectionResolver(registry, new CredentialReferenceResolver(secrets, variables), mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);
        repointing.resolutionPrincipalContext = principals;
        // The administrator repoints the variable while the token is being minted:
        // the check before the lookup read the old secret, the mint the new one.
        when(tokens.accessToken(any(), any())).thenAnswer(inv -> {
            pointsAt.set("${vault:rotated-secret}");
            return "minted-with-rotated-secret";
        });
        doAnswer(inv -> new AccessTokenSupplier.BoundAccessToken(tokens.accessToken(inv.getArgument(0), inv.getArgument(1)),
                secrets.credentialBinding(pointsAt.get(), true))).when(tokens).boundAccessToken(any(), any());

        var header = assertThrows(ConnectionException.class,
                () -> repointing.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, header.getReason());
        assertTrue(header.getMessage().contains("rotated-secret"), header.getMessage());

        pointsAt.set("${vault:client-secret}");
        var bare = assertThrows(ConnectionException.class,
                () -> repointing.resolveAccessToken("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, bare.getReason());

        // The agent the new secret admits gets the token.
        assertEquals("Bearer minted-with-rotated-secret",
                repointing.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_B)).headerValue());
    }

    @Test
    @DisplayName("a token minted while the credential variable pointed elsewhere and back is withheld: the grant check read the other secret")
    void credentialRepointedAndRestoredDuringTheMintIsWithheld() {
        var connection = oauthService();
        connection.getOauth().setClientSecret("${vars:exo-secret}");
        register(connection);
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            return value.equals("${vars:exo-secret}") ? "${vault:client-secret}" : value;
        });
        var repointing = new ConnectionResolver(registry, new CredentialReferenceResolver(secrets, variables), mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);
        repointing.resolutionPrincipalContext = principals;
        // Both grant checks read client-secret, which admits AGENT_A; the token came
        // from rotated-secret, which does not, during a repoint that was undone.
        doReturn(new AccessTokenSupplier.BoundAccessToken("minted-with-rotated-secret", secrets.credentialBinding("${vault:rotated-secret}", true)))
                .when(tokens).boundAccessToken(any(), any());

        var refused = assertThrows(CredentialReferenceResolver.CredentialNotTheTokens.class,
                () -> repointing.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)));
        assertEquals(ConnectionException.Reason.SECRET_CHANGING, refused.getReason(), "transient: the next request renews it");
        verify(tokens, times(2)).boundAccessToken(any(), any());
        assertThrows(CredentialReferenceResolver.CredentialNotTheTokens.class,
                () -> repointing.resolveAccessToken("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)));
    }

    @Test
    @DisplayName("a token withheld for another credential is acquired again, and the renewed one is handed out")
    void tokenOfAnotherCredentialIsAcquiredAgain() {
        register(oauthService());
        doReturn(new AccessTokenSupplier.BoundAccessToken("minted-with-rotated-secret", secrets.credentialBinding("${vault:rotated-secret}", true)),
                new AccessTokenSupplier.BoundAccessToken("renewed", secrets.credentialBinding("${vault:client-secret}", true))).when(tokens)
                .boundAccessToken(any(), any());

        assertEquals("Bearer renewed", resolver.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)).headerValue());
    }

    @Test
    @DisplayName("a token bound to a newer state than this node's cached grant is checked against that newer grant")
    void tokenOfANewerStateIsCheckedAgainstItsGrant() throws Exception {
        register(oauthService());
        assertEquals("Bearer cached-access-token", resolver.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)).headerValue());
        // Rotated and re-granted to AGENT_B only, on another node: this node's grant
        // cache still says AGENT_A, and a token was minted under the new state.
        var ref = new SecretReference("default", "client-secret");
        when(provider.getMetadata(ref))
                .thenReturn(new SecretMetadata("default", "client-secret", Instant.now(), null, null, "c2", null, List.of(AGENT_B)));
        var elsewhere = new SecretResolver(provider, new SimpleMeterRegistry(), 5, 100, "enforce");
        elsewhere.init();
        doReturn(new AccessTokenSupplier.BoundAccessToken("minted-under-the-new-state", elsewhere.credentialBinding("${vault:client-secret}", true)))
                .when(tokens).boundAccessToken(any(), any());

        var refused = assertThrows(ConnectionException.class,
                () -> resolver.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, refused.getReason());
    }

    @Test
    @DisplayName("a pinned discovery that joined another credential's acquisition acquires again, outside agent grants too")
    void pinnedDiscoveryReacquiresATokenOfAnotherPinnedCredential() {
        var connection = oauthService();
        connection.getOauth().setClientSecret("${vars:crm-token}");
        register(connection);
        // Two discoveries, one pinned to client-secret and one to rotated-secret, join
        // one token flight: the first answer is the other caller's token.
        doReturn(new AccessTokenSupplier.BoundAccessToken("minted-for-the-other-caller", secrets.credentialBinding(NOT_GRANTED_TO_A, true)),
                new AccessTokenSupplier.BoundAccessToken("minted-for-this-caller", secrets.credentialBinding("${vault:client-secret}", true)))
                .when(tokens).boundAccessToken(any(), any());

        var discovered = flipping("${vault:client-secret}").resolveBoundForDiscovery("${connection:exo}", GRAPH,
                SecretAccess.outsideAgentGrants("A2A peer session"));

        assertEquals("Bearer minted-for-this-caller", discovered.credential().orElseThrow().headerValue());
        verify(tokens, times(2)).boundAccessToken(any(), any());
    }

    @Test
    @DisplayName("a pinned discovery whose credential binds nothing refuses a token that carries a binding (#1179)")
    void pinnedCredentialWithoutBindingRefusesABoundToken() throws Exception {
        when(provider.getMetadata(new SecretReference("default", "absent-secret")))
                .thenThrow(new ISecretProvider.SecretNotFoundException("no such secret"));
        var connection = oauthService();
        connection.getOauth().setClientSecret("${vars:crm-token}");
        register(connection);
        // Pinned to a secret that does not exist (no binding); the joined flight hands
        // over a token another caller minted with client-secret.
        doReturn(new AccessTokenSupplier.BoundAccessToken("minted-with-another-credential",
                secrets.credentialBinding("${vault:client-secret}", true))).when(tokens).boundAccessToken(any(), any());
        var pinned = flipping("${vault:absent-secret}");

        var refused = assertThrows(CredentialReferenceResolver.CredentialNotTheTokens.class, () -> pinned
                .resolveBoundForDiscovery("${connection:exo}", GRAPH, SecretAccess.outsideAgentGrants("A2A peer session")));
        assertEquals(ConnectionException.Reason.SECRET_CHANGING, refused.getReason());
        verify(tokens, times(2)).boundAccessToken(any(), any());

        // Control: nothing bound on either side is not compared.
        doReturn(new AccessTokenSupplier.BoundAccessToken("unbound-token", null)).when(tokens).boundAccessToken(any(), any());
        assertEquals("Bearer unbound-token", flipping("${vault:absent-secret}")
                .resolveBoundForDiscovery("${connection:exo}", GRAPH, SecretAccess.outsideAgentGrants("A2A peer session")).credential()
                .orElseThrow().headerValue());
    }

    @Test
    @DisplayName("a discovery bound to the checked fingerprint refuses, unresolved, a connection rebound since the check (#1179)")
    void boundDiscoveryRefusesAConnectionReboundSinceTheCheck() throws Exception {
        register(staticHeader());
        String checked = resolver.requireGrantedBinding("${connection:crm}", SecretAccess.agent(AGENT_A));
        var rebound = staticHeader();
        rebound.getStaticAuth().setValueTemplate("Bearer ${vault:client-secret}");
        register(rebound);

        var refused = assertThrows(ConnectionException.class, () -> resolver.resolveBoundForDiscovery("${connection:crm}", GRAPH,
                SecretAccess.outsideAgentGrants("A2A peer session"), checked));

        assertEquals(ConnectionException.Reason.SECRET_CHANGING, refused.getReason());
        verify(provider, never()).resolve(new SecretReference("default", "client-secret"));
        // Bound as checked, it resolves.
        register(staticHeader());
        assertEquals("Bearer plain-token", resolver.resolveBoundForDiscovery("${connection:crm}", GRAPH,
                SecretAccess.outsideAgentGrants("A2A peer session"), checked).credential().orElseThrow().headerValue());
    }

    @Test
    @DisplayName("a call bound to the checked fingerprint refuses, unresolved, a connection rebound since the check (#1179)")
    void boundCallRefusesAConnectionReboundSinceTheCheck() throws Exception {
        register(staticHeader());
        SecretAccess agent = SecretAccess.agent(AGENT_A);
        String checked = resolver.requireGrantedBinding("${connection:crm}", agent);
        var rebound = staticHeader();
        rebound.getStaticAuth().setValueTemplate("Bearer ${vault:client-secret}");
        register(rebound);

        var refused = assertThrows(ConnectionException.class, () -> resolver.resolveBound("${connection:crm}", GRAPH, null, agent, checked));

        assertEquals(ConnectionException.Reason.SECRET_CHANGING, refused.getReason());
        verify(provider, never()).resolve(new SecretReference("default", "client-secret"));
        // Bound as checked, it resolves for the agent; without a fingerprint it is
        // resolve().
        register(staticHeader());
        assertEquals("Bearer plain-token", resolver.resolveBound("${connection:crm}", GRAPH, null, agent, checked).headerValue());
        assertEquals("Bearer plain-token", resolver.resolveBound("${connection:crm}", GRAPH, null, agent, null).headerValue());
    }

    @Test
    @DisplayName("a pinned discovery keeps getting another credential's token: it fails closed rather than sending it")
    void pinnedDiscoveryFailsClosedOnAnotherCredentialsToken() {
        var connection = oauthService();
        connection.getOauth().setClientSecret("${vars:crm-token}");
        register(connection);
        doReturn(new AccessTokenSupplier.BoundAccessToken("minted-for-the-other-caller", secrets.credentialBinding(NOT_GRANTED_TO_A, true)))
                .when(tokens).boundAccessToken(any(), any());
        var pinnedToA = flipping("${vault:client-secret}");

        var refused = assertThrows(CredentialReferenceResolver.CredentialNotTheTokens.class, () -> pinnedToA
                .resolveBoundForDiscovery("${connection:exo}", GRAPH, SecretAccess.outsideAgentGrants("A2A peer session")));
        assertEquals(ConnectionException.Reason.SECRET_CHANGING, refused.getReason());
        assertTrue(!refused.getMessage().contains("minted-for-the-other-caller"), refused.getMessage());
        // The caller that pinned the credential the token was minted with gets it.
        var pinnedToB = flipping(NOT_GRANTED_TO_A);
        assertEquals("Bearer minted-for-the-other-caller", pinnedToB
                .resolveBoundForDiscovery("${connection:exo}", GRAPH, SecretAccess.outsideAgentGrants("A2A peer session")).credential()
                .orElseThrow().headerValue());
    }

    @Test
    @DisplayName("a grant narrowed after the grant check is the grant a cached match is judged on: the narrower state's token is withheld")
    void cachedMatchIsJudgedOnItsOwnGrant() throws Exception {
        register(oauthService());
        var ref = new SecretReference("default", "client-secret");
        var wide = new SecretMetadata("default", "client-secret", Instant.now(), null, null, "c", null, List.of(AGENT_A, AGENT_B));
        var narrow = new SecretMetadata("default", "client-secret", Instant.now(), null, null, "c", null, List.of(AGENT_B));
        var vaultState = new AtomicReference<>(wide);
        when(provider.getMetadata(ref)).thenAnswer(inv -> vaultState.get());
        // The token belongs to the narrower state (minted under it, the reference
        // unchanged): its fingerprint, as another node computed it. Handing it over
        // arms the race below, so the grant check before the lookup runs undisturbed.
        var armed = new AtomicBoolean();
        String token = "minted-under-the-narrow-grant";
        String binding = bindingOf(narrow);
        doAnswer(inv -> {
            armed.set(true);
            return new AccessTokenSupplier.BoundAccessToken(token, binding);
        }).when(tokens).boundAccessToken(any(), any());
        // A temporary widening admits AGENT_A at the grant check after the lookup; the
        // narrowing is applied on this node right after that check, before the token is
        // matched against this node's cached state.
        SecretResolver racing = spy(secrets);
        doAnswer(inv -> {
            if (!armed.getAndSet(false)) {
                return inv.callRealMethod();
            }
            inv.callRealMethod(); // admits AGENT_A on the cached wide grant
            vaultState.set(narrow);
            racing.invalidateGrantLocal(ref);
            racing.credentialBinding("${vault:client-secret}", true); // this node's cache now holds the narrow state
            return null;
        }).when(racing).requireGranted(any(Iterable.class), any(), any());
        var checked = new ConnectionResolver(registry, new CredentialReferenceResolver(racing, identityVariables()),
                mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);
        checked.resolutionPrincipalContext = principals;

        var refused = assertThrows(ConnectionException.class,
                () -> checked.resolveAccessToken("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, refused.getReason());
        // The agent the token's own state admits still gets it.
        assertEquals(token, checked.resolveAccessToken("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_B)));
    }

    @Test
    @DisplayName("a fresh match is judged on the snapshot that matched, not on a grant cached again after it")
    void freshMatchIsJudgedOnTheSnapshotThatMatched() throws Exception {
        register(oauthService());
        var ref = new SecretReference("default", "client-secret");
        var wide = new SecretMetadata("default", "client-secret", Instant.now(), null, null, "c", null, List.of(AGENT_A, AGENT_B));
        var narrow = new SecretMetadata("default", "client-secret", Instant.now(), null, null, "c2", null, List.of(AGENT_B));
        var vaultState = new AtomicReference<>(wide);
        when(provider.getMetadata(ref)).thenAnswer(inv -> vaultState.get());
        var racingEnabled = new AtomicBoolean(true);
        var armed = new AtomicBoolean();
        var checksAfterTheLookup = new AtomicInteger();
        String token = "minted-under-the-new-state";
        String binding = bindingOf(narrow);
        doAnswer(inv -> {
            armed.set(racingEnabled.get());
            return new AccessTokenSupplier.BoundAccessToken(token, binding);
        }).when(tokens).boundAccessToken(any(), any());
        // After the lookup: the first grant check admits AGENT_A on this node's cached
        // wide grant, and the vault moves to the narrow state (the token's) right after
        // it. Any further grant check would find a wide entry, published concurrently,
        // in the cache: the token must be judged on the narrow snapshot its fingerprint
        // matched, not on a grant read again.
        SecretResolver racing = spy(secrets);
        doAnswer(inv -> {
            if (!armed.get()) {
                return inv.callRealMethod();
            }
            if (checksAfterTheLookup.incrementAndGet() == 1) {
                inv.callRealMethod();
                vaultState.set(narrow);
                return null;
            }
            vaultState.set(wide);
            racing.invalidateGrantLocal(ref);
            racing.credentialBinding("${vault:client-secret}", true);
            vaultState.set(narrow);
            return inv.callRealMethod();
        }).when(racing).requireGranted(any(Iterable.class), any(), any());
        var checked = new ConnectionResolver(registry, new CredentialReferenceResolver(racing, identityVariables()),
                mock(CallerIdentityContext.class),
                new SimpleMeterRegistry(), tokens, true);
        checked.resolutionPrincipalContext = principals;

        var refused = assertThrows(ConnectionException.class,
                () -> checked.resolveAccessToken("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, refused.getReason());

        // The agent the matching state admits still gets the token.
        racingEnabled.set(false);
        armed.set(false);
        racing.invalidateGrantLocal(ref);
        assertEquals(token, checked.resolveAccessToken("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_B)));
    }

    /**
     * The fingerprint of {@code state}, as a node whose vault holds it computes it.
     */
    private static String bindingOf(SecretMetadata state) throws Exception {
        ISecretProvider vault = mock(ISecretProvider.class);
        SingleRecordReads.composedFrom(vault);
        when(vault.isAvailable()).thenReturn(true);
        when(vault.getMetadata(new SecretReference(state.tenantId(), state.keyName()))).thenReturn(state);
        var elsewhere = new SecretResolver(vault, new SimpleMeterRegistry(), 5, 100, "enforce");
        elsewhere.init();
        return elsewhere.credentialBinding("${vault:" + state.keyName() + "}", true);
    }

    private static GlobalVariableResolver identityVariables() {
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        return variables;
    }

    @Test
    @DisplayName("a token whose credential is unknown is not handed to an agent the grant governs")
    void tokenWithoutBindingIsWithheld() {
        register(oauthService());
        doReturn(new AccessTokenSupplier.BoundAccessToken("unbound", null)).when(tokens).boundAccessToken(any(), any());

        assertThrows(CredentialReferenceResolver.CredentialNotTheTokens.class,
                () -> resolver.resolve("${connection:exo}", GRAPH, null, SecretAccess.agent(AGENT_A)));
        // Outside agent grants there is no grant the binding would protect.
        assertEquals("Bearer unbound", resolver.resolve("${connection:exo}", GRAPH, null, SecretAccess.outsideAgentGrants("test")).headerValue());
    }

    @Test
    @DisplayName("a dedicated mailbox's token is checked against the grant of the client secret that mints it")
    void mailboxTokenPathChecksToo() {
        var connection = ConnectionResolverMailboxTest.mailboxConnection(Binding.MAILBOX);
        connection.getOauth().setClientSecret("${vault:client-secret}");
        register(connection);
        URI imap = URI.create("imaps://imap.gmail.com");

        var e = assertThrows(ConnectionException.class,
                () -> resolver.resolveMailboxAccessToken("${connection:gws-mailbox}", imap, "support@company.example", SecretAccess.agent(AGENT_B)));
        assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason());
        verify(tokens, never()).accessToken(any(), any());

        // The email channel's own access is outside agent grants, as before.
        assertEquals("cached-access-token", resolver.resolveMailboxAccessToken("${connection:gws-mailbox}", imap, "support@company.example",
                SecretAccess.outsideAgentGrants("email channel integration")));
    }
}
