/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.rest;

import ai.labs.eddi.configs.channels.IRestChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.vertx.http.runtime.security.HttpSecurityUtils;
import io.quarkus.vertx.http.runtime.security.ImmutablePathMatcher;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RestTeamsAppPackageTest {

    /**
     * Lower-case hex letters, so the upper-cased form a test passes in really
     * differs.
     */
    static final String APP = "1a2b3c4d-5e6f-4a1b-8c2d-3e4f5a6b7c8d";

    private final ObjectMapper mapper = new ObjectMapper();

    private RestTeamsAppPackage endpoint(String type, String appId) {
        IRestChannelIntegrationStore store = mock(IRestChannelIntegrationStore.class);
        var integration = new ChannelIntegrationConfiguration();
        integration.setName("helpdesk");
        integration.setChannelType(type);
        Map<String, String> pc = new HashMap<>();
        pc.put("appId", appId);
        integration.setPlatformConfig(pc);
        when(store.readChannel("abc", 1)).thenReturn(integration);
        return new RestTeamsAppPackage(store, mapper);
    }

    @Test
    void anObserverAddsTheRscPermissions() {
        var integration = new ChannelIntegrationConfiguration();
        integration.setName("helpdesk");
        var observer = new ChannelTarget();
        observer.setName("watcher");
        observer.setObserveMode(true);
        integration.setTargets(List.of(new ChannelTarget(), observer));
        integration.setPlatformConfig(Map.of("conversationId", "19:general@thread.tacv2"));
        Map<String, Object> manifest = endpoint("teams", APP).manifest(integration, APP, "EDDI", "https://eddi.technology",
                "https://eddi.technology", "https://eddi.technology", "#4F46E5", "1.1.0");
        JsonNode json = mapper.valueToTree(manifest);
        // The admin raises packageVersion when the permissions change; Teams installs
        // only a higher version.
        assertEquals("1.1.0", json.get("version").asText());
        JsonNode rsc = json.get("authorization").get("permissions").get("resourceSpecific");
        assertEquals("ChannelMessage.Read.Group", rsc.get(0).get("name").asText());
        assertEquals("Application", rsc.get(0).get("type").asText());
        assertEquals("ChatMessage.Read.Chat", rsc.get(1).get("name").asText());
        assertEquals(APP, json.get("webApplicationInfo").get("id").asText());
    }

    @Test
    void aGroupObserverAsksForNothing() {
        var integration = new ChannelIntegrationConfiguration();
        var observer = new ChannelTarget();
        observer.setType(ChannelTarget.TargetType.GROUP);
        observer.setObserveMode(true);
        integration.setTargets(List.of(observer));
        integration.setPlatformConfig(Map.of("conversationId", "19:general@thread.tacv2"));
        assertFalse(RestTeamsAppPackage.observes(integration), "only AGENT targets observe in Teams");
    }

    @Test
    void anObserverWithoutABoundConversationAsksForNothing() {
        var integration = new ChannelIntegrationConfiguration();
        var observer = new ChannelTarget();
        observer.setObserveMode(true);
        integration.setTargets(List.of(observer));
        integration.setPlatformConfig(Map.of("appId", APP));
        assertFalse(RestTeamsAppPackage.observes(integration), "it never answers, so the permission would be for nothing");
        integration.setPlatformConfig(Map.of("appId", APP, "conversationId", "19:general@thread.tacv2"));
        assertTrue(RestTeamsAppPackage.observes(integration));
    }

    @Test
    void packageHoldsManifestAndIcons() throws Exception {
        var response = endpoint("teams", APP.toUpperCase()).appPackage("abc", 1, "EDDI", "https://eddi.technology", null, null, "#4F46E5", null);
        byte[] zip = (byte[]) response.getEntity();
        Map<String, byte[]> entries = new HashMap<>();
        try (var in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                entries.put(entry.getName(), in.readAllBytes());
            }
        }
        assertEquals(3, entries.size());
        JsonNode manifest = mapper.readTree(entries.get("manifest.json"));
        assertEquals("1.29", manifest.get("manifestVersion").asText());
        assertEquals(APP, manifest.get("id").asText());
        assertEquals(APP, manifest.get("bots").get(0).get("botId").asText());
        assertEquals("https://eddi.technology", manifest.get("developer").get("privacyUrl").asText());
        assertEquals("1.0.0", manifest.get("version").asText());
        assertFalse(manifest.has("authorization"), "no RSC permission without an observer");
        assertNotNull(entries.get("color.png"));
        assertNotNull(entries.get("outline.png"));
    }

    @Test
    void emptyParametersFallBackToDefaults() {
        var response = endpoint("teams", APP).appPackage("abc", 1, null, null, null, null, null, null);
        assertEquals(200, response.getStatus());
        assertThrows(BadRequestException.class, () -> endpoint("teams", APP).appPackage("abc", null, null, null, null, null, null, null));
    }

    @Test
    void refusesOtherTypesAndPlainHttp() {
        assertThrows(BadRequestException.class,
                () -> endpoint("slack", APP).appPackage("abc", 1, "EDDI", "https://eddi.technology", null, null, "#4F46E5", null));
        assertThrows(BadRequestException.class,
                () -> endpoint("teams", APP).appPackage("abc", 1, "EDDI", "http://eddi.technology", null, null, "#4F46E5", null));
        assertThrows(BadRequestException.class,
                () -> endpoint("teams", APP).appPackage("abc", 1, "EDDI", "https://eddi.technology", null, null, "red", null));
    }

    @Test
    void authMechanismCoversOnlyThePostToTheMessagingEndpoint() {
        assertTrue(TeamsWebhookAuthMechanism.appliesTo(context(HttpMethod.POST, "/integrations/teams/messages"), "/integrations/teams/messages"));
        assertFalse(TeamsWebhookAuthMechanism.appliesTo(context(HttpMethod.GET, "/integrations/teams/messages"), "/integrations/teams/messages"));
        assertFalse(TeamsWebhookAuthMechanism.appliesTo(context(HttpMethod.POST, "/integrations/teams/messages/x"), "/integrations/teams/messages"));
        assertFalse(
                TeamsWebhookAuthMechanism.appliesTo(context(HttpMethod.POST, "/channelstore/teams/abc/app-package"), "/integrations/teams/messages"));
        assertFalse(TeamsWebhookAuthMechanism.appliesTo(context(HttpMethod.POST, "/integrations/teams/../../agentstore/agents"),
                "/integrations/teams/messages"));
    }

    @Test
    void authMechanismMatchesTheRootPrefixedPathUnderAQuarkusRootPath() {
        assertEquals("/integrations/teams/messages", TeamsWebhookAuthMechanism.messagesPath("/"));
        assertEquals("/integrations/teams/messages", TeamsWebhookAuthMechanism.messagesPath(null));
        assertEquals("/eddi/integrations/teams/messages", TeamsWebhookAuthMechanism.messagesPath("/eddi/"));
        assertEquals("/eddi/integrations/teams/messages", TeamsWebhookAuthMechanism.messagesPath("eddi"));

        String underRoot = TeamsWebhookAuthMechanism.messagesPath("/eddi");
        assertTrue(TeamsWebhookAuthMechanism.appliesTo(context(HttpMethod.POST, "/eddi/integrations/teams/messages"), underRoot));
        assertFalse(TeamsWebhookAuthMechanism.appliesTo(context(HttpMethod.POST, "/integrations/teams/messages"), underRoot));
        assertFalse(TeamsWebhookAuthMechanism.appliesTo(context(HttpMethod.POST, "/eddi/agentstore/agents"), underRoot));
    }

    @Test
    @DisplayName("the permit in application.properties covers the endpoint the mechanism selects, with and without a root path")
    void permitAndMechanismAgreeUnderARootPath() throws Exception {
        var path = Path.of(System.getProperty("basedir", ".")).resolve("src/main/resources/application.properties");
        var properties = new Properties();
        try (Reader in = Files.newBufferedReader(path)) {
            properties.load(in);
        }
        String permit = properties.getProperty("quarkus.http.auth.permission.teams.paths");
        assertNotNull(permit);
        assertEquals("permit", properties.getProperty("quarkus.http.auth.permission.teams.policy"));
        assertEquals("POST", properties.getProperty("quarkus.http.auth.permission.teams.methods"));

        // "/eddi/" is the form Quarkus passes on once it has normalized the configured
        // root path; "/eddi" checks the builder copes with a root as an author writes
        // it.
        for (String root : List.of("/", "/eddi", "/eddi/")) {
            // Built the way Quarkus builds its permission matcher: normalized path, root
            // path applied.
            ImmutablePathMatcher<String> matcher = ImmutablePathMatcher.<String>builder()
                    .handlerAccumulator((a, b) -> {
                    })
                    .rootPath(root)
                    .addPath(HttpSecurityUtils.normalizePath(permit), "teams")
                    .addPath("/*", "authenticated")
                    .build();
            String endpoint = TeamsWebhookAuthMechanism.messagesPath(root);
            assertEquals("teams", matcher.match(endpoint).getValue(), "root path " + root);
            assertTrue(TeamsWebhookAuthMechanism.appliesTo(context(HttpMethod.POST, endpoint), endpoint), "root path " + root);
        }
    }

    private static RoutingContext context(HttpMethod method, String path) {
        RoutingContext context = mock(RoutingContext.class);
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.method()).thenReturn(method);
        when(context.request()).thenReturn(request);
        when(context.normalizedPath()).thenReturn(path);
        return context;
    }

    @Test
    @DisplayName("the app version is 1.0.0 unless a higher one is asked for, and must be three numbers")
    void packageVersion() throws Exception {
        var endpoint = endpoint("teams", APP);
        assertEquals("1.0.0", manifestOf(endpoint.appPackage("abc", 1, null, null, null, null, null, null)).get("version").asText());
        assertEquals("1.2.3", manifestOf(endpoint.appPackage("abc", 1, null, null, null, null, null, " 1.2.3 ")).get("version").asText());
        assertThrows(BadRequestException.class, () -> endpoint.appPackage("abc", 1, null, null, null, null, null, "1.2"));
        assertThrows(BadRequestException.class, () -> endpoint.appPackage("abc", 1, null, null, null, null, null, "1.2.3-beta"));
        assertThrows(BadRequestException.class, () -> endpoint.appPackage("abc", 1, null, null, null, null, null, "01.0.0"));
        assertEquals("10.0.100", manifestOf(endpoint.appPackage("abc", 1, null, null, null, null, null, "10.0.100")).get("version").asText());
    }

    private JsonNode manifestOf(Response response) throws Exception {
        try (var in = new ZipInputStream(new ByteArrayInputStream((byte[]) response.getEntity()))) {
            for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                if ("manifest.json".equals(entry.getName())) {
                    return mapper.readTree(in.readAllBytes());
                }
            }
        }
        throw new AssertionError("no manifest.json");
    }
}
