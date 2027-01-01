/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * With OIDC on and the OpenAI-compatible adapter in {@code permit} mode,
 * {@code OpenAiPermitModeAuthMechanism} lets {@code /v1} requests past OIDC so
 * the adapter can check its own API key. Traversal-style spellings that start
 * with {@code /v1} but may be routed elsewhere must never reach a protected
 * resource without a token — with or without the adapter's API key.
 * <p>
 * Requests are written to a raw socket so that no client normalises the target.
 * The protected resource used is {@code /agentstore/agents/descriptors}, which
 * answers {@code 200} with a JSON array to an authenticated caller.
 */
@QuarkusTest
@TestProfile(OpenAiPermitModeOidcTestProfile.class)
@DisplayName("OpenAI permit mode: traversal spellings never reach a protected resource")
public class OpenAiPermitModePathTraversalIT extends BaseIntegrationIT {

    private static final String PROTECTED = "/agentstore/agents/descriptors";
    private static final Pattern STATUS_LINE = Pattern.compile("HTTP/1\\.[01] (\\d{3})");

    private static int rawStatus(String target, String authorization) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", RestAssured.port)) {
            socket.setSoTimeout(15_000);
            String request = "GET " + target + " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n"
                    + (authorization == null ? "" : "Authorization: " + authorization + "\r\n") + "\r\n";
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            String statusLine = new String(in.readNBytes(12), StandardCharsets.ISO_8859_1);
            // A cut connection or a non-HTTP answer must fail the test with the raw text,
            // not with an unexplained parse exception.
            Matcher status = STATUS_LINE.matcher(statusLine);
            if (!status.matches()) {
                fail(target + ": no HTTP status line in the response, got '" + statusLine + "'");
            }
            return Integer.parseInt(status.group(1));
        }
    }

    @Test
    @DisplayName("controls: the resource is protected, and a valid token reaches it")
    void controls() throws IOException {
        assertEquals(401, rawStatus(PROTECTED, null));
        assertEquals(401, rawStatus(PROTECTED, "Bearer " + OpenAiCompatTestProfile.API_KEY));
        assertEquals(200, rawStatus(PROTECTED, "Bearer " + FakeOidcProviderResource.token("it-admin", "eddi-admin")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/models/Sales%2FSupport", "/v1/models/Sales%3BSupport", "/v1/models/100%25%20Sales"})
    @DisplayName("an agent name with an encoded slash, semicolon or percent sign is left to OIDC (documented, deliberate)")
    void encodedAgentNameIsLeftToOidc(String target) {
        // OpenAI SDKs percent-encode the model id into the path. The mechanism stands
        // down for such a path (fail closed), so OIDC answers instead of the adapter.
        // Changing this is a security decision: see docs/open-webui-integration.md.
        var response = given().urlEncodingEnabled(false)
                .header("Authorization", "Bearer " + OpenAiCompatTestProfile.API_KEY)
                .header("X-OpenWebUI-User-Id", "traversal-it")
                .when().get(target).then().statusCode(401).extract();
        assertTrue(response.header("WWW-Authenticate") != null, target + ": expected OIDC's challenge");
        assertFalse(response.asString().contains("invalid_api_key"), target + ": the adapter must not have answered");
    }

    @Test
    @DisplayName("a valid OIDC token is not the adapter's key: /v1 still answers invalid_api_key")
    void validJwtWithoutTheAdapterKeyIsRefusedByTheAdapter() {
        String body = given().header("Authorization", "Bearer " + FakeOidcProviderResource.token("it-admin", "eddi-admin"))
                .header("X-OpenWebUI-User-Id", "traversal-it")
                .when().get("/v1/models").then().statusCode(401).extract().asString();
        assertTrue(body.contains("invalid_api_key"), body);
    }

    @Test
    @DisplayName("the adapter still serves /v1 with its API key and refuses a wrong one in its own envelope")
    void adapterStillWorks() {
        given().header("Authorization", "Bearer " + OpenAiCompatTestProfile.API_KEY)
                .header("X-OpenWebUI-User-Id", "traversal-it")
                .when().get("/v1/models").then().statusCode(200);
        String body = given().header("Authorization", "Bearer sk-wrong").when().get("/v1/models")
                .then().statusCode(401).extract().asString();
        assertTrue(body.contains("invalid_api_key"), body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/..%2fagentstore/agents/descriptors", "/v1/..%2Fagentstore/agents/descriptors",
            "/v1/%2e%2e/agentstore/agents/descriptors", "/v1/%2e%2e%2fagentstore/agents/descriptors",
            "/v1/.%2e/agentstore/agents/descriptors", "/v1/..;x=1/agentstore/agents/descriptors",
            "/v1;x=1/../agentstore/agents/descriptors", "/v1//../agentstore/agents/descriptors",
            "/v1/..%252fagentstore/agents/descriptors", "/v1/models/..%2f..%2fagentstore/agents/descriptors",
            "/v1/%2Fagentstore/agents/descriptors", "/v1%2F..%2Fagentstore/agents/descriptors",
            "/v1/%5c..%5cagentstore/agents/descriptors", "/v1/../agentstore/agents/descriptors"})
    @DisplayName("no traversal spelling reaches the protected resource without a token")
    void traversalNeverReachesTheProtectedResource(String target) throws IOException {
        for (String authorization : new String[]{null, "Bearer " + OpenAiCompatTestProfile.API_KEY, "Bearer sk-wrong"}) {
            int status = rawStatus(target, authorization);
            assertNotEquals(200, status, target + " with " + authorization + " reached a resource");
            assertTrue(status == 400 || status == 401 || status == 403 || status == 404,
                    target + " with " + authorization + " answered " + status);
        }
    }
}
