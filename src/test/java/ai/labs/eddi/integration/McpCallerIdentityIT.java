/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Through the real MCP transport, with two accounts: what {@code tools/list}
 * shows depends on the caller's roles, a tool that is not listed still answers
 * for itself when called, and a session answers only the account that opened
 * it.
 * <p>
 * The unit tests call the filter and the session check directly. Only the real
 * server shows that the caller's identity is visible to the tool filter at the
 * moment a listing is built, and that the session filter runs after
 * authentication.
 */
@QuarkusTest
@TestProfile(HeaderIdentityTestProfile.class)
@DisplayName("MCP — the listing follows the caller's roles, a session belongs to its opener")
public class McpCallerIdentityIT extends BaseIntegrationIT {

    private static final String MCP = "/mcp";
    private static final String ACCEPT = "application/json, text/event-stream";
    private static final String SESSION_HEADER = "Mcp-Session-Id";

    private int nextId = 1;

    private static RequestSpecification as(String user, String roles) {
        return given().header(TestHeaderIdentityMechanism.USER_HEADER, user).header(TestHeaderIdentityMechanism.ROLES_HEADER, roles)
                .contentType(ContentType.JSON).accept(ACCEPT);
    }

    /** Opens a session as the given account and returns its id. */
    private String initialize(String user, String roles) {
        Response init = as(user, roles).body("""
                {"jsonrpc":"2.0","id":%d,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},
                 "clientInfo":{"name":"identity-it","version":"1"}}}
                """.formatted(nextId++)).post(MCP);
        assertEquals(200, init.statusCode(), init.asString());
        String session = init.getHeader(SESSION_HEADER);
        assertNotNull(session, "no session id on the initialize answer: " + init.getHeaders());
        as(user, roles).header(SESSION_HEADER, session).body("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").post(MCP);
        return session;
    }

    /**
     * Every page of tools/list for the account, as one string of the raw answers.
     */
    private String listTools(String user, String roles, String session) {
        StringBuilder all = new StringBuilder();
        String cursor = null;
        for (int page = 0; page < 20; page++) {
            String params = cursor == null ? "{}" : "{\"cursor\":\"" + cursor + "\"}";
            Response response = as(user, roles).header(SESSION_HEADER, session)
                    .body("{\"jsonrpc\":\"2.0\",\"id\":%d,\"method\":\"tools/list\",\"params\":%s}".formatted(nextId++, params)).post(MCP);
            assertEquals(200, response.statusCode(), response.asString());
            String body = response.asString();
            all.append(body);
            int at = body.indexOf("\"nextCursor\":\"");
            if (at < 0) {
                break;
            }
            int from = at + "\"nextCursor\":\"".length();
            cursor = body.substring(from, body.indexOf('"', from));
        }
        return all.toString();
    }

    private static boolean lists(String listing, String tool) {
        return listing.contains("\"name\":\"" + tool + "\"");
    }

    @Test
    @DisplayName("a viewer is listed the tools of a viewer, an administrator all of them")
    void listingFollowsTheCallersRoles() {
        String viewerSession = initialize("vera", "eddi-viewer");
        String viewer = listTools("vera", "eddi-viewer", viewerSession);
        assertTrue(lists(viewer, "talk_to_agent"), "a viewer may converse, so the tool is listed: " + viewer);
        assertFalse(lists(viewer, "deploy_agent"), "deploying is not a viewer's tool");
        assertFalse(lists(viewer, "get_eddi_version"), "nor is an administrator-only tool");

        String adminSession = initialize("adam", "eddi-admin");
        String admin = listTools("adam", "eddi-admin", adminSession);
        assertTrue(lists(admin, "talk_to_agent") && lists(admin, "deploy_agent") && lists(admin, "get_eddi_version"),
                "an administrator is listed every tier");
    }

    @Test
    @DisplayName("a tool that was not listed still answers FORBIDDEN when called, not 'unknown tool'")
    void unlistedToolAnswersForItself() {
        String session = initialize("vera", "eddi-viewer");

        Response call = as("vera", "eddi-viewer").header(SESSION_HEADER, session).body("""
                {"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"get_eddi_version","arguments":{}}}
                """.formatted(nextId++)).post(MCP);

        assertEquals(200, call.statusCode(), call.asString());
        assertTrue(call.asString().contains("FORBIDDEN"), call.asString());
    }

    @Test
    @DisplayName("a session named by a second account is answered 404; its opener keeps it")
    void sessionBelongsToItsOpener() {
        String session = initialize("vera", "eddi-viewer");
        String ping = "{\"jsonrpc\":\"2.0\",\"id\":%d,\"method\":\"ping\"}";

        Response foreign = as("adam", "eddi-admin").header(SESSION_HEADER, session).body(ping.formatted(nextId++)).post(MCP);
        assertEquals(404, foreign.statusCode(), foreign.asString());
        Response foreignStream = given().header(TestHeaderIdentityMechanism.USER_HEADER, "adam")
                .header(TestHeaderIdentityMechanism.ROLES_HEADER, "eddi-admin").header(SESSION_HEADER, session).accept("text/event-stream")
                .delete(MCP);
        assertEquals(404, foreignStream.statusCode(), "another account must not end the session either");

        Response owner = as("vera", "eddi-viewer").header(SESSION_HEADER, session).body(ping.formatted(nextId++)).post(MCP);
        assertEquals(200, owner.statusCode(), owner.asString());
    }

    @Test
    @DisplayName("an unsigned request does not reach the MCP endpoint at all")
    void unsignedIsRefused() {
        Response response = given().contentType(ContentType.JSON).accept(ACCEPT)
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}").post(MCP);
        assertEquals(401, response.statusCode(), response.asString());
    }
}
