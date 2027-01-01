/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.a2a;

import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.engine.a2a.A2AModels.JsonRpcRequest;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.Authenticated;
import io.quarkus.vertx.http.runtime.security.HttpSecurityUtils;
import io.quarkus.vertx.http.runtime.security.ImmutablePathMatcher;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.Reader;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Which A2A endpoints an anonymous caller can reach, decided by
 * {@code quarkus.http.auth.permission.*} in {@code application.properties}.
 * <p>
 * <b>Why this test exists.</b> Quarkus evaluates those path policies
 * <em>before</em> declarative RBAC, so {@code @PermitAll} on a JAX-RS method
 * does not exempt its path from the {@code /*} catch-all. Five A2A endpoints
 * carried {@code @PermitAll} and were named in no permit entry, so on any
 * instance with {@code quarkus.oidc.tenant-enabled=true} they answered 401 to
 * exactly the credential-less peers they exist for — while the code read as if
 * they were open. Nothing caught it: every backend test tier but
 * {@code ui/manager/e2e/auth} runs with authorization switched off, where
 * {@link ai.labs.eddi.engine.security.DisabledAuthController} turns the path
 * policies off entirely and both postures look identical.
 * <p>
 * The auth E2E tier now asserts the resulting status codes against a real
 * Keycloak. This test is the cheap half: it resolves the shipped configuration
 * through Quarkus's own {@link ImmutablePathMatcher}, so it runs in
 * {@code ./mvnw test} with no container, and it fails the moment the
 * annotations and the configuration stop agreeing — in either direction.
 *
 * @since 6.4.0
 */
@DisplayName("A2A endpoint permissions")
class A2aEndpointPermissionsTest {

    private static final String PERMIT = "permit";
    private static final String AUTHENTICATED = "authenticated";
    /**
     * Quarkus's answer when a path matches a permission entry but the request
     * method does not: it denies rather than falling through to the catch-all.
     */
    private static final String DENIED_BY_METHOD = "<denied: method not matched>";
    /**
     * No entry matched at all — impossible here, the catch-all covers {@code /*}.
     */
    private static final String NO_POLICY = "<no policy>";

    /** Stands in for {@code {agentId}} when a template path is resolved. */
    private static final String SAMPLE_AGENT_ID = "6512a1b2c3d4e5f607182930";

    /** One {@code quarkus.http.auth.permission.<name>.*} entry. */
    private record Entry(String name, String policy, Set<String> methods) {
    }

    private static ImmutablePathMatcher<List<Entry>> matcher;

    @BeforeAll
    static void buildMatcherFromShippedConfig() throws Exception {
        var properties = applicationProperties();
        // Quarkus always gives the matcher the (normalized) root path, and puts it in
        // front of a permission path written without a leading slash, as the Teams
        // permit is; "/" is the default root.
        var builder = ImmutablePathMatcher.<List<Entry>>builder().handlerAccumulator(List::addAll).rootPath("/");

        for (var name : permissionNames(properties)) {
            var prefix = "quarkus.http.auth.permission." + name + ".";
            var policy = properties.getProperty(prefix + "policy");
            assertTrue(policy != null && !policy.isBlank(),
                    "Permission entry '" + name + "' declares paths but no policy");
            var methods = splitCsv(properties.getProperty(prefix + "methods"));
            for (var path : splitCsv(properties.getProperty(prefix + "paths"))) {
                // One list per path, exactly as AbstractPathMatchingHttpSecurityPolicy
                // builds it; the accumulator merges entries sharing a path.
                var entries = new ArrayList<Entry>();
                entries.add(new Entry(name, resolveExpression(policy), methods));
                builder.addPath(HttpSecurityUtils.normalizePath(expandPath(properties, path)), entries);
            }
        }
        matcher = builder.build();
    }

    // ==================== The five endpoints in question ====================

    @Nested
    @DisplayName("anonymous, because a peer holds no EDDI credential")
    class Public {

        @Test
        @DisplayName("GET /.well-known/agent.json — the discovery entry point")
        void defaultAgentCard() {
            assertPolicies("/.well-known/agent.json", "GET", PERMIT);
        }

        @Test
        @DisplayName("GET /a2a/agents/{agentId}/agent.json — the card a peer is pointed at")
        void perAgentCard() {
            assertPolicies("/a2a/agents/" + SAMPLE_AGENT_ID + "/agent.json", "GET", PERMIT);
        }

        @Test
        @DisplayName("GET /.well-known/agent-card.json — the A2A 0.3+/1.0 discovery path")
        void defaultAgentCardCurrentPath() {
            assertPolicies("/.well-known/agent-card.json", "GET", PERMIT);
        }

        @Test
        @DisplayName("GET /a2a/agents/{agentId}/.well-known/agent-card.json — where an SDK given the agent URL looks")
        void perAgentWellKnownCard() {
            assertPolicies("/a2a/agents/" + SAMPLE_AGENT_ID + "/.well-known/agent-card.json", "GET", PERMIT);
        }

        @Test
        @DisplayName("GET /.well-known/capabilities — eddi.a2a.capabilities.public is the gate, not the HTTP layer")
        void capabilities() {
            assertPolicies("/.well-known/capabilities", "GET", PERMIT);
        }

        @Test
        @DisplayName("GET /.well-known/capabilities/skills")
        void capabilitySkills() {
            assertPolicies("/.well-known/capabilities/skills", "GET", PERMIT);
        }
    }

    @Nested
    @DisplayName("authenticated, deliberately")
    class Protected {

        @Test
        @DisplayName("GET /a2a/agents — the roster is not part of peer discovery")
        void agentListing() {
            assertPolicies("/a2a/agents", "GET", AUTHENTICATED);
        }

        @Test
        @DisplayName("POST /a2a/agents/{agentId} — the JSON-RPC surface: authenticated at the path layer, role-gated by RBAC on top")
        void jsonRpc() {
            // The path policy requires authentication (catch-all); @RolesAllowed on
            // handleJsonRpc additionally requires a real EDDI role, so an authenticated
            // but role-less token is refused (403) rather than allowed to run a
            // conversation. The path layer only expresses "authenticated" here.
            assertPolicies("/a2a/agents/" + SAMPLE_AGENT_ID, "POST", AUTHENTICATED);
        }

        /**
         * M9 of the 2026-10-15 security review: authentication and a role are the path
         * layer's and RBAC's share; the per-agent {@code USE} grant that {@code POST
         * /agents/{id}/start} and {@code /v1} apply under enforced workspaces is the
         * endpoint's own, and used to be missing here — any peer with {@code eddi-user}
         * could start a conversation with any agent.
         */
        @Test
        @DisplayName("POST /a2a/agents/{agentId} — SEND and STREAM apply the per-agent USE gate before the task handler")
        void jsonRpcAppliesPerAgentUseGate() {
            var guard = mock(ResourceAccessGuard.class);
            var taskHandler = mock(A2ATaskHandler.class);
            var endpoint = new RestA2AEndpoint(mock(AgentCardService.class), taskHandler, mock(CapabilityRegistryService.class), guard,
                    true, false, new ObjectMapper(), new SimpleMeterRegistry());
            doThrow(new ForbiddenException("Access denied")).when(guard).requireAgentUseAccess(SAMPLE_AGENT_ID);
            var message = Map.<String, Object>of("message",
                    Map.of("role", "user", "parts", List.of(Map.of("kind", "text", "text", "hi"))));

            for (var method : List.of("SendMessage", "message/send", "tasks/send", "SendStreamingMessage", "message/stream",
                    "tasks/sendSubscribe")) {
                var request = new JsonRpcRequest("2.0", method, message, "req-1");
                assertThrows(ForbiddenException.class, () -> endpoint.handleJsonRpc(SAMPLE_AGENT_ID, null, request),
                        method + " must be refused with 403 by the USE gate, not answered as a JSON-RPC error");
            }
            verifyNoInteractions(taskHandler);
            verify(guard, times(6)).requireAgentUseAccess(SAMPLE_AGENT_ID);

            // tasks/get only ever reaches a task this principal created — which it could
            // only have done after passing the gate — so it stays principal-scoped.
            endpoint.handleJsonRpc(SAMPLE_AGENT_ID, null, new JsonRpcRequest("2.0", "tasks/get", Map.of("id", "t-1"), "req-2"));
            verifyNoMoreInteractions(guard);
        }

        @Test
        @DisplayName("the card entry permits GET only — a write under it is not permitted")
        void cardPathIsReadOnly() {
            var policies = policiesFor("/a2a/agents/" + SAMPLE_AGENT_ID + "/agent.json", "POST");
            assertTrue(!policies.equals(List.of(PERMIT)),
                    "A write under the Agent Card path must not inherit its permit, but resolved to " + policies);
        }
    }

    // ==================== The constraints on the entries ====================

    @Test
    @DisplayName("/.well-known is not wildcarded — a future sibling must be decided, not inherited")
    void wellKnownIsEnumerated() throws Exception {
        // This test was written with RFC 9728 protected-resource metadata as its
        // example of the sibling a /.well-known/* permit would open with nobody
        // deciding to. That decision has since been taken deliberately: EDDI
        // advertises /mcp as an OAuth protected resource, so the document is
        // permitted by its own narrow entry (exact paths, GET/HEAD), asserted in
        // McpOAuthDiscoveryConfigTest. The guard this test exists for is the line
        // below it: a path nobody decided on still resolves to authenticated.
        assertPolicies("/.well-known/oauth-protected-resource", "GET", PERMIT);
        // And the path-inserted document beside it, whose permit path interpolates
        // the MCP root path. Asserting it through the same matcher is what makes
        // that derivation load-bearing: read the root path from the config rather
        // than writing /mcp, or this passes on a deployment where the endpoint has
        // moved and the document has been left behind the catch-all.
        assertPolicies("/.well-known/oauth-protected-resource"
                + applicationProperties().getProperty("quarkus.mcp.server.http.root-path").trim(),
                "GET", PERMIT);
        assertPolicies("/.well-known/anything-else", "GET", AUTHENTICATED);
    }

    @Test
    @DisplayName("the permit entries name only A2A discovery paths")
    void permitEntriesAreNarrow() throws Exception {
        var properties = applicationProperties();
        for (var name : List.of("a2a-agent-card", "a2a-capabilities")) {
            var prefix = "quarkus.http.auth.permission." + name + ".";
            assertEquals(PERMIT, properties.getProperty(prefix + "policy"),
                    name + " must be a permit entry");
            assertEquals(Set.of("GET"), splitCsv(properties.getProperty(prefix + "methods")),
                    name + " must be GET-only, like the health and static-asset entries");
        }
    }

    // ==================== Code and configuration must agree ====================

    /**
     * The bare host. With the root also named in the catch-all, both entries
     * applied to it and both had to pass, so an auth-on deployment answered GET /
     * with an empty 401 instead of the page that redirects to /welcome. The page is
     * the branded redirect and nothing else; writes to / stay refused.
     */
    @Test
    @DisplayName("GET / is the public redirect page; other methods on / are refused")
    void rootIsTheRedirectPage() {
        assertPolicies("/", "GET", PERMIT);
        assertPolicies("/", "HEAD", PERMIT);
        assertPolicies("/index.html", "GET", PERMIT);
        assertEquals(List.of(DENIED_BY_METHOD), policiesFor("/", "POST"));
        assertEquals(List.of(DENIED_BY_METHOD), policiesFor("/", "DELETE"));
        // Everything below the root still needs a token.
        assertPolicies("/agentstore/agents", "GET", AUTHENTICATED);
        assertPolicies("/x", "POST", AUTHENTICATED);
    }

    /**
     * The generic guard. Every annotated endpoint on {@link RestA2AEndpoint} is
     * resolved through the same matcher, so adding an endpoint with
     * {@code @PermitAll} and forgetting the permit entry — the original bug — fails
     * here rather than in production.
     */
    @Test
    @DisplayName("every @PermitAll / @Authenticated endpoint resolves to the policy it claims")
    void annotationsMatchConfiguration() {
        int checked = 0;
        for (var method : RestA2AEndpoint.class.getDeclaredMethods()) {
            var path = method.getAnnotation(Path.class);
            if (path == null) {
                continue;
            }
            var resolved = "/" + path.value().replaceAll("\\{[^}]+}", SAMPLE_AGENT_ID);

            if (method.isAnnotationPresent(PermitAll.class)) {
                assertPolicies(resolved, httpVerbOf(method), PERMIT,
                        method.getName() + " is @PermitAll, but Quarkus checks the path policy first and"
                                + " this path does not resolve to permit — add it to a permit entry in"
                                + " application.properties, or drop the annotation");
                checked++;
            } else if (method.isAnnotationPresent(Authenticated.class)) {
                assertPolicies(resolved, httpVerbOf(method), AUTHENTICATED,
                        method.getName() + " is @Authenticated, but the path policy does not require"
                                + " authentication — a permit entry is overriding the annotation");
                checked++;
            } else if (method.isAnnotationPresent(RolesAllowed.class)) {
                // @RolesAllowed is a strengthening of @Authenticated: the HTTP path layer
                // must still resolve to authenticated (so an anonymous request is 401'd
                // before RBAC), and the specific role is then enforced on top by the
                // declarative RBAC interceptor — which is what refuses an authenticated
                // but role-less token (403). If the path resolved to permit instead, an
                // anonymous caller would reach the endpoint and only the RBAC layer would
                // stand between them and it; requiring authenticated here keeps the two
                // layers agreeing.
                assertPolicies(resolved, httpVerbOf(method), AUTHENTICATED,
                        method.getName() + " is @RolesAllowed, so its path must require authentication"
                                + " (the role is enforced by RBAC on top) — a permit entry is overriding it");
                checked++;
            }
        }
        assertEquals(8, checked,
                "Expected the six @PermitAll cards/capabilities (four card paths, two capability paths), the"
                        + " @RolesAllowed agent listing and the @RolesAllowed JSON-RPC endpoint; if an endpoint was added or"
                        + " removed, say so here deliberately");
    }

    // ==================== Helpers ====================

    /**
     * The HTTP verb an endpoint answers, read from whichever annotation is itself
     * meta-annotated {@link HttpMethod} — so {@code @PUT}, {@code @DELETE} and a
     * custom verb resolve rather than being guessed.
     * <p>
     * This was {@code isAnnotationPresent(GET.class) ? "GET" : "POST"}, which
     * graded every non-GET endpoint as a POST. The permit entries are GET-only, so
     * a {@code @PermitAll @PUT} would have been checked against a method it does
     * not serve — and this is the generic guard, so guessing is exactly what it
     * exists not to do.
     */
    private static String httpVerbOf(Method method) {
        var verbs = Arrays.stream(method.getAnnotations())
                .map(a -> a.annotationType().getAnnotation(HttpMethod.class))
                .filter(Objects::nonNull)
                .map(HttpMethod::value)
                .distinct()
                .toList();
        assertEquals(1, verbs.size(),
                method.getName() + " carries " + verbs.size() + " JAX-RS verb annotations " + verbs
                        + "; this guard resolves a path policy for exactly one");
        return verbs.get(0);
    }

    /**
     * Replicates {@code AbstractPathMatchingHttpSecurityPolicy.findHttpMatchers}:
     * entries naming the request method win; entries naming no method apply
     * otherwise; if neither matches, Quarkus denies rather than falling through.
     * Every surviving policy must pass, so an anonymous caller gets through only
     * when the result is exactly {@code [permit]}.
     */
    private static List<String> policiesFor(String path, String method) {
        var match = matcher.match(HttpSecurityUtils.normalizePath(path));
        if (match.getValue() == null || match.getValue().isEmpty()) {
            return List.of(NO_POLICY);
        }
        var applicable = applicableEntries(path, method);
        if (applicable.isEmpty()) {
            return List.of(DENIED_BY_METHOD);
        }
        return applicable.stream().map(Entry::policy).distinct().sorted().toList();
    }

    /** The entries that survive Quarkus's method filtering, in match order. */
    private static List<Entry> applicableEntries(String path, String method) {
        var entries = matcher.match(HttpSecurityUtils.normalizePath(path)).getValue();
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        var byMethod = entries.stream().filter(e -> e.methods().contains(method)).toList();
        return !byMethod.isEmpty() ? byMethod : entries.stream().filter(e -> e.methods().isEmpty()).toList();
    }

    private static void assertPolicies(String path, String method, String expected) {
        assertPolicies(path, method, expected, null);
    }

    private static void assertPolicies(String path, String method, String expected, String message) {
        assertEquals(List.of(expected), policiesFor(path, method),
                (message == null ? "" : message + " — ") + method + " " + path
                        + " (matched by " + matchingEntryNames(path, method) + ")");
    }

    /**
     * Which permission entries claimed this request, for the failure message.
     * "resolved to permit" is half the answer; which entry did it is the half a
     * reader needs to know where to look.
     */
    private static String matchingEntryNames(String path, String method) {
        var applicable = applicableEntries(path, method);
        if (!applicable.isEmpty()) {
            return names(applicable);
        }
        // Nothing survived, and the distinction matters: either no entry claimed
        // the path at all, or one claimed it and excluded this method — which
        // Quarkus turns into a denial rather than a fall-through.
        var onPath = matcher.match(HttpSecurityUtils.normalizePath(path)).getValue();
        return onPath == null || onPath.isEmpty() ? "no entry" : names(onPath) + ", but none of them for " + method;
    }

    private static String names(List<Entry> entries) {
        return entries.stream().map(Entry::name).distinct().sorted().collect(Collectors.joining(", "));
    }

    /**
     * Read from the source tree, not the classpath: {@code
     * src/test/resources/application.properties} shadows the main file under test
     * and declares no permission entries at all, so a classpath lookup would find
     * nothing and every assertion above would resolve to {@code <no policy>}.
     */
    private static Properties applicationProperties() throws Exception {
        // Paths.get, not Path.of: jakarta.ws.rs.Path owns the simple name here.
        var path = Paths.get(System.getProperty("basedir", "."))
                .resolve("src/main/resources/application.properties");
        assertTrue(Files.isRegularFile(path), "Expected the application config at " + path);

        var properties = new Properties();
        // Properties.load joins the trailing-backslash continuations that the
        // static-asset path list is written across.
        try (Reader in = Files.newBufferedReader(path)) {
            properties.load(in);
        }
        assertTrue(properties.containsKey("quarkus.http.auth.permission.authenticated.paths"),
                "The catch-all permission entry is gone; this test would pass vacuously without it");
        return properties;
    }

    /** Every {@code <name>} that declares paths, in a stable (sorted) order. */
    private static Set<String> permissionNames(Properties properties) {
        var names = new LinkedHashSet<String>();
        for (var key : new TreeSet<>(properties.stringPropertyNames())) {
            if (key.startsWith("quarkus.http.auth.permission.") && key.endsWith(".paths")) {
                names.add(key.substring("quarkus.http.auth.permission.".length(), key.length() - ".paths".length()));
            }
        }
        assertTrue(names.size() > 5, "Only " + names.size() + " permission entries parsed — the file changed shape");
        return names;
    }

    private static Set<String> splitCsv(String value) {
        if (value == null || value.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * Expand {@code ${some.property}} references embedded in a path.
     *
     * <p>
     * The OAuth metadata permit entry derives its second path from
     * {@code ${quarkus.mcp.server.http.root-path}}, so the rule follows the MCP
     * endpoint if an operator moves it. Left unexpanded, that path would enter the
     * matcher as a literal and this model would answer {@code authenticated} for
     * the document Quarkus actually permits — a wrong answer that reads like a
     * finding.
     */
    private static String expandPath(Properties properties, String value) {
        var expanded = new StringBuilder();
        int cursor = 0;
        while (cursor < value.length()) {
            int start = value.indexOf("${", cursor);
            if (start < 0) {
                expanded.append(value, cursor, value.length());
                break;
            }
            int end = value.indexOf('}', start);
            assertTrue(end > start, "unterminated property expression in path: " + value);
            expanded.append(value, cursor, start);
            expanded.append(lookup(properties, value.substring(start + 2, end)));
            cursor = end + 1;
        }
        return expanded.toString();
    }

    /** {@code key} or {@code key:default}, resolved against the shipped config. */
    private static String lookup(Properties properties, String reference) {
        int colon = reference.indexOf(':');
        var key = colon >= 0 ? reference.substring(0, colon) : reference;
        var configured = properties.getProperty(key);
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        assertTrue(colon >= 0, "a permission path references ${" + key + "}, which this file does not set");
        return reference.substring(colon + 1);
    }

    /**
     * {@code ${prop:default}} — the openai-compat entry uses one; take the default.
     */
    private static String resolveExpression(String value) {
        if (value.startsWith("${") && value.endsWith("}")) {
            var inner = value.substring(2, value.length() - 1);
            var colon = inner.indexOf(':');
            return colon >= 0 ? inner.substring(colon + 1) : inner;
        }
        return value;
    }
}
