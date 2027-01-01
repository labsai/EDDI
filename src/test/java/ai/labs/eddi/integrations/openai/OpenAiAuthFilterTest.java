/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.openai;

import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.security.Principal;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import static org.mockito.ArgumentMatchers.anyString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link OpenAiAuthFilter}.
 * <p>
 * The consequential cases are the refusals: serving a caller whose identity
 * cannot be established would merge every such caller into one shared
 * conversation — and therefore one shared memory.
 */
class OpenAiAuthFilterTest {

    private static final String KEY = "sk-eddi-secret";

    private ContainerRequestContext requestContext;
    private SecurityIdentity identity;
    private final Map<String, String> headers = new HashMap<>();
    private final Map<String, Object> properties = new HashMap<>();

    @BeforeEach
    void setUp() {
        headers.clear();
        properties.clear();

        requestContext = mock(ContainerRequestContext.class);
        identity = mock(SecurityIdentity.class);
        when(identity.isAnonymous()).thenReturn(true);
        // The conversing tier, so the OIDC-mode tests below are about identity
        // resolution; the role gate has its own tests.
        when(identity.hasRole("eddi-user")).thenReturn(true);

        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getPath()).thenReturn("v1/chat/completions");
        when(requestContext.getUriInfo()).thenReturn(uriInfo);
        when(requestContext.getHeaderString(any())).thenAnswer(inv -> headers.get(inv.getArgument(0)));
        // Capture published properties so the resolved userId can be asserted.
        org.mockito.Mockito.doAnswer(inv -> {
            properties.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(requestContext).setProperty(any(), any());
    }

    private void path(String path) {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getPath()).thenReturn(path);
        when(requestContext.getUriInfo()).thenReturn(uriInfo);
    }

    private void run(OpenAiCompatConfig config) {
        run(config, true);
    }

    private void run(OpenAiCompatConfig config, boolean authorizationEnabled) {
        new OpenAiAuthFilter(config, identity, authorizationEnabled).filter(requestContext);
    }

    private Response abortedResponse() {
        ArgumentCaptor<Response> captor = ArgumentCaptor.forClass(Response.class);
        verify(requestContext).abortWith(captor.capture());
        return captor.getValue();
    }

    private String resolvedUserId() {
        return (String) properties.get(OpenAiAuthFilter.PROP_USER_ID);
    }

    // ─── scope ───

    @Test
    void ignoresPathsOutsideV1() {
        path("agents/some-id/start");
        headers.put(OpenAiAuthFilter.HEADER_USER_ID, "alice");

        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        verify(requestContext, never()).abortWith(any());
        assertNull(resolvedUserId(), "a non-/v1 request must not be touched at all");
    }

    @Test
    void matrixParameterOnTheV1SegmentDoesNotSkipTheKeyCheck() {
        // JAX-RS strips matrix parameters before routing, so this spelling reaches
        // the /v1 resource; the guard must see it as /v1 too.
        path("v1;x=y/chat/completions");

        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        assertEquals(401, abortedResponse().getStatus());
    }

    @Test
    void guardedPathMatching() {
        assertTrue(OpenAiAuthFilter.isGuarded("v1"));
        assertTrue(OpenAiAuthFilter.isGuarded("/v1/models"));
        assertTrue(OpenAiAuthFilter.isGuarded("//v1/models"));
        assertTrue(OpenAiAuthFilter.isGuarded("/v1;a=b/chat/completions"));
        assertFalse(OpenAiAuthFilter.isGuarded("v10/models"));
        assertFalse(OpenAiAuthFilter.isGuarded("agents/v1"));
        assertFalse(OpenAiAuthFilter.isGuarded(""));
    }

    @Test
    void quarkusStillGuardsEverythingThisFilterDeclines() throws Exception {
        // This filter's early return on a non-/v1 path is the basis of a dismissed
        // CodeQL java/user-controlled-bypass alert (see OpenAiAuthFilter.isGuarded).
        // The dismissal rests entirely on two lines of application.properties: the
        // catch-all requires authentication for every path the filter skips, and
        // only /v1/* is exempted into 'permit' so the adapter can check its own
        // key. Both are asserted here, so editing either breaks a test rather than
        // silently invalidating a suppressed security finding.
        // Read from source, not the classpath: src/test/resources has its own
        // application.properties, which shadows the production one and declares
        // none of these keys — a classpath lookup would assert nothing about the
        // file the justification actually depends on.
        var productionConfig = Path.of("src", "main", "resources", "application.properties");
        var properties = new Properties();
        try (var in = Files.newInputStream(productionConfig)) {
            properties.load(in);
        }

        // "/*" covers every path. The root is not named in it: GET/HEAD / is the
        // static redirect page (static-assets permit) and every other method on /
        // is denied — A2aEndpointPermissionsTest#rootIsTheRedirectPage resolves both.
        assertEquals("/*", properties.getProperty("quarkus.http.auth.permission.authenticated.paths"));
        assertEquals("authenticated", properties.getProperty("quarkus.http.auth.permission.authenticated.policy"));
        assertEquals("/v1/*", properties.getProperty("quarkus.http.auth.permission.openai-compat.paths"),
                "the filter guards exactly the path set that Quarkus exempts from authentication");
    }

    @Test
    void answersDisabled_beforeTheBodyIsRead_whenAdapterDisabled() {
        // The explicit "disabled" error, not an auth failure, which would misreport
        // the reason; and given by the filter, so the body is never bound.
        run(OpenAiTestFixtures.config(b -> {
            b.enabled = false;
            b.apiKey = KEY;
        }));

        Response response = abortedResponse();
        assertEquals(404, response.getStatus());
        Response fromResource = new OpenAiExceptionMapper().toResponse(RestOpenAiAdapter.disabledError());
        assertEquals(fromResource.getEntity(), response.getEntity(), "the same body the resource gives");
    }

    // ─── api-key mode ───

    @Test
    void rejectsMissingApiKey() {
        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        assertEquals(401, abortedResponse().getStatus());
    }

    @Test
    void rejectsWrongApiKey() {
        headers.put(HttpHeaders.AUTHORIZATION, "Bearer sk-wrong");

        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        assertEquals(401, abortedResponse().getStatus());
    }

    @Test
    void rejectsKeyWithoutBearerPrefix() {
        headers.put(HttpHeaders.AUTHORIZATION, KEY);

        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        assertEquals(401, abortedResponse().getStatus());
    }

    @Test
    void acceptsCorrectApiKey_caseInsensitiveScheme() {
        headers.put(HttpHeaders.AUTHORIZATION, "bearer " + KEY);
        headers.put(OpenAiAuthFilter.HEADER_USER_ID, "alice");

        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        verify(requestContext, never()).abortWith(any());
        assertEquals("openwebui:alice", resolvedUserId());
    }

    @Test
    void skipsKeyCheck_whenNoKeyConfigured() {
        headers.put(OpenAiAuthFilter.HEADER_USER_ID, "alice");

        run(OpenAiTestFixtures.enabledConfig());

        verify(requestContext, never()).abortWith(any());
        assertEquals("openwebui:alice", resolvedUserId());
    }

    // ─── identity resolution ───

    @Test
    void refusesWhenIdentityUnresolvable_ratherThanSharingAConversation() {
        headers.put(HttpHeaders.AUTHORIZATION, "Bearer " + KEY);
        // No X-OpenWebUI-User-Id, and anonymity not allowed.

        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        assertEquals(401, abortedResponse().getStatus());
        assertNull(resolvedUserId());
    }

    @Test
    void fallsBackToDefaultUser_onlyWhenAnonymityAllowed() {
        headers.put(HttpHeaders.AUTHORIZATION, "Bearer " + KEY);

        run(OpenAiTestFixtures.config(b -> {
            b.apiKey = KEY;
            b.allowAnonymous = true;
            b.defaultUser = "shared-user";
        }));

        verify(requestContext, never()).abortWith(any());
        assertEquals("shared-user", resolvedUserId());
    }

    @Test
    void ignoresUserHeader_whenNotTrusted() {
        headers.put(HttpHeaders.AUTHORIZATION, "Bearer " + KEY);
        headers.put(OpenAiAuthFilter.HEADER_USER_ID, "alice");

        run(OpenAiTestFixtures.config(b -> {
            b.apiKey = KEY;
            b.trustUserHeaders = false;
        }));

        assertEquals(401, abortedResponse().getStatus());
    }

    @Test
    void ignoresBlankUserHeader() {
        headers.put(HttpHeaders.AUTHORIZATION, "Bearer " + KEY);
        headers.put(OpenAiAuthFilter.HEADER_USER_ID, "   ");

        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        assertEquals(401, abortedResponse().getStatus());
    }

    @Test
    void headerUserId_isNamespaced_soItCannotEqualABareOidcPrincipal() {
        // The core of item 4: a shared-key holder sets the header to an OIDC user's
        // principal ("oidc-subject"). The resolved EDDI userId must NOT be that bare
        // principal — otherwise the caller reaches that OIDC user's conversations and
        // memories. Namespacing guarantees the two identities can never collide.
        String oidcPrincipal = "oidc-subject";
        headers.put(HttpHeaders.AUTHORIZATION, "Bearer " + KEY);
        headers.put(OpenAiAuthFilter.HEADER_USER_ID, oidcPrincipal);

        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        String resolved = resolvedUserId();
        assertNotEquals(oidcPrincipal, resolved,
                "a header-supplied id must never resolve to a bare OIDC principal");
        assertEquals("openwebui:" + oidcPrincipal, resolved);
        assertTrue(OpenAiUserIdentity.isNamespaced(resolved));
    }

    @Test
    void namespacing_isIdempotent_soAHeaderCannotForgeADeeperNamespace() {
        // A caller who already writes "openwebui:x" gets exactly that, not
        // "openwebui:openwebui:x" — but still, crucially, a namespaced id.
        headers.put(HttpHeaders.AUTHORIZATION, "Bearer " + KEY);
        headers.put(OpenAiAuthFilter.HEADER_USER_ID, "openwebui:x");

        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        assertEquals("openwebui:x", resolvedUserId());
    }

    // ─── OIDC mode ───

    @Test
    void oidcMode_usesPrincipal_andIgnoresApiKeyAndUserHeader() {
        Principal principal = mock(Principal.class);
        when(principal.getName()).thenReturn("oidc-subject");
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.getPrincipal()).thenReturn(principal);
        headers.put(OpenAiAuthFilter.HEADER_USER_ID, "spoofed");
        // Deliberately no Authorization header: Quarkus already authenticated.

        run(OpenAiTestFixtures.config(b -> {
            b.httpPolicy = OpenAiCompatConfig.POLICY_AUTHENTICATED;
            b.apiKey = KEY;
        }));

        verify(requestContext, never()).abortWith(any());
        assertEquals("oidc-subject", resolvedUserId(),
                "the OIDC principal must win over a client-supplied user header");
    }

    @Test
    void oidcMode_refusesAPrincipalCarryingTheReservedOpenWebUiPrefix() {
        // An OIDC user named "openwebui:alice" would be the same EDDI identity as the
        // shared-key caller who sends X-OpenWebUI-User-Id: alice. The prefix is
        // reserved for header-derived ids, so such a principal is refused outright —
        // not served as itself, and not downgraded to the anonymous default either.
        Principal principal = mock(Principal.class);
        when(principal.getName()).thenReturn("openwebui:alice");
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.getPrincipal()).thenReturn(principal);

        run(OpenAiTestFixtures.config(b -> {
            b.httpPolicy = OpenAiCompatConfig.POLICY_AUTHENTICATED;
            b.allowAnonymous = true;
        }));

        assertEquals(401, abortedResponse().getStatus());
        assertNull(resolvedUserId());
    }

    @Test
    void oidcMode_refusesAPrincipalNamedLikeTheAnonymousDefaultUser() {
        // With allow-anonymous on, "openai-anonymous" owns every unauthenticated /v1
        // conversation. An OIDC account of exactly that name would own them all.
        Principal principal = mock(Principal.class);
        when(principal.getName()).thenReturn("OpenAI-Anonymous ");
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.getPrincipal()).thenReturn(principal);

        run(OpenAiTestFixtures.config(b -> {
            b.httpPolicy = OpenAiCompatConfig.POLICY_AUTHENTICATED;
            b.allowAnonymous = true;
        }));

        assertEquals(401, abortedResponse().getStatus());
        assertNull(resolvedUserId());
    }

    @Test
    void oidcMode_refusesAPrincipalNamedLikeAConfiguredDefaultUser() {
        Principal principal = mock(Principal.class);
        when(principal.getName()).thenReturn("shared-user");
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.getPrincipal()).thenReturn(principal);

        run(OpenAiTestFixtures.config(b -> {
            b.httpPolicy = OpenAiCompatConfig.POLICY_AUTHENTICATED;
            b.allowAnonymous = true;
            b.defaultUser = "shared-user";
        }));

        assertEquals(401, abortedResponse().getStatus());
    }

    @Test
    void oidcMode_refusesAnonymousIdentity() {
        when(identity.isAnonymous()).thenReturn(true);

        run(OpenAiTestFixtures.config(b -> b.httpPolicy = OpenAiCompatConfig.POLICY_AUTHENTICATED));

        assertEquals(401, abortedResponse().getStatus());
    }

    // ─── OIDC mode: role gate (F3) ───

    private void namedCaller(String name) {
        Principal principal = mock(Principal.class);
        when(principal.getName()).thenReturn(name);
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.getPrincipal()).thenReturn(principal);
    }

    @Test
    void oidcMode_refusesATokenWithNoEddiRole() {
        namedCaller("service-account-x");
        when(identity.hasRole(anyString())).thenReturn(false);

        run(OpenAiTestFixtures.config(b -> b.httpPolicy = OpenAiCompatConfig.POLICY_AUTHENTICATED));

        Response response = abortedResponse();
        assertEquals(403, response.getStatus(), "a role-less token must not converse — /agents/{id}/start refuses it too");
        assertNull(resolvedUserId());
    }

    @Test
    void oidcMode_admitsEachConversingRole() {
        for (String role : List.of("eddi-admin", "eddi-editor", "eddi-user")) {
            properties.clear();
            namedCaller("alice");
            when(identity.hasRole(anyString())).thenAnswer(i -> role.equals(i.getArgument(0)));

            run(OpenAiTestFixtures.config(b -> b.httpPolicy = OpenAiCompatConfig.POLICY_AUTHENTICATED));

            assertEquals("alice", resolvedUserId(), role + " must be admitted");
        }
        verify(requestContext, never()).abortWith(any());
    }

    @Test
    void oidcMode_viewerAloneIsNotAConversingRole() {
        namedCaller("vic");
        when(identity.hasRole(anyString())).thenAnswer(i -> "eddi-viewer".equals(i.getArgument(0)));

        run(OpenAiTestFixtures.config(b -> b.httpPolicy = OpenAiCompatConfig.POLICY_AUTHENTICATED));

        assertEquals(403, abortedResponse().getStatus());
    }

    @Test
    void oidcMode_noRoleGate_whileAuthorizationIsDisabled() {
        namedCaller("anyone");
        when(identity.hasRole(anyString())).thenReturn(false);

        run(OpenAiTestFixtures.config(b -> b.httpPolicy = OpenAiCompatConfig.POLICY_AUTHENTICATED), false);

        verify(requestContext, never()).abortWith(any());
        assertEquals("anyone", resolvedUserId());
    }

    @Test
    void permitMode_isNotRoleGated_theSharedKeyIsTheCredential() {
        when(identity.hasRole(anyString())).thenReturn(false);
        headers.put(HttpHeaders.AUTHORIZATION, "Bearer " + KEY);
        headers.put(OpenAiAuthFilter.HEADER_USER_ID, "bob");

        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        verify(requestContext, never()).abortWith(any());
        assertEquals("openwebui:bob", resolvedUserId());
    }

    @Test
    void abortsOnce_whenApiKeyIsWrong() {
        headers.put(HttpHeaders.AUTHORIZATION, "Bearer sk-wrong");

        run(OpenAiTestFixtures.config(b -> b.apiKey = KEY));

        // A second abort (from identity resolution) would overwrite the 401 reason.
        verify(requestContext, times(1)).abortWith(any());
    }
}
