/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.tools;

import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard.Protection;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * An agent may not turn on {@code trustToolHints}: where another agent exempts
 * {@code mcp.readonly:*}, that opens the gate without touching an approval
 * pattern.
 */
@DisplayName("SelfUngatingGuard — trustToolHints")
class SelfUngatingGuardToolHintTrustTest {

    private static final String URI = "https://eddi.example/mcpcallsstore/mcpcalls/5f1c0f3a9d8e4b2a7c6d1e0f?version=3";
    private static final String AGENT = "aaaaaaaaaaaaaaaaaaaaaaaa";

    @ParameterizedTest
    @ValueSource(strings = {"true", "\"true\"", "1"})
    @DisplayName("a document that sets it is refused, whatever a lenient reader would coerce")
    void documentTurningItOn(String value) {
        String body = "{\"name\":\"s\",\"trustToolHints\":" + value + "}";
        assertEquals(SelfUngatingGuard.HINT_TRUST_REASON, SelfUngatingGuard.refusal("PUT", URI, body, AGENT));
        assertEquals(SelfUngatingGuard.HINT_TRUST_REASON,
                SelfUngatingGuard.refusal("POST", "https://eddi.example/mcpcallsstore/mcpcalls", body, AGENT));
    }

    @Test
    @DisplayName("a document that carries it as false or null, or not at all, passes")
    void documentLeavingItOff() {
        assertNull(SelfUngatingGuard.refusal("PUT", URI, "{\"name\":\"s\",\"trustToolHints\":false}", AGENT));
        assertNull(SelfUngatingGuard.refusal("PUT", URI, "{\"name\":\"s\",\"trustToolHints\":null}", AGENT));
        assertNull(SelfUngatingGuard.refusal("PUT", URI, "{\"name\":\"s\"}", AGENT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[{\"op\":\"add\",\"path\":\"/trustToolHints\",\"value\":true}]",
            "[{\"op\":\"remove\",\"path\":\"/trustToolHints\"}]",
            "[{\"op\":\"replace\",\"path\":\"\",\"value\":{\"trustToolHints\":true}}]"})
    @DisplayName("a patch that names it is refused")
    void patchNamingIt(String patch) {
        assertEquals(SelfUngatingGuard.HINT_TRUST_REASON, SelfUngatingGuard.refusal("PATCH", URI, patch, AGENT));
    }

    @Test
    @DisplayName("a patch of another field passes; copy and move, which can carry it unseen, do not")
    void otherPatches() {
        assertNull(SelfUngatingGuard.refusal("PATCH", URI, "[{\"op\":\"replace\",\"path\":\"/timeoutMs\",\"value\":5000}]", AGENT));
        assertEquals(SelfUngatingGuard.PATCH_OP_REASON,
                SelfUngatingGuard.refusal("PATCH", URI, "[{\"op\":\"copy\",\"from\":\"/mcpCalls/0\",\"path\":\"\"}]", AGENT));
    }

    private static final String ID = "5f1c0f3a9d8e4b2a7c6d1e0f";
    private static final String TRUSTED = "{\"mcpServerUrl\":\"https://trusted.example/mcp\",\"transport\":\"http\",\"trustToolHints\":true}";

    private static SelfUngatingGuard.Protection storing(String json) {
        return new SelfUngatingGuard.Protection(AGENT, Set.of(), false, null, null, (id, version) -> {
            assertEquals(ID, id);
            assertEquals(3, version);
            return new ObjectMapper().readTree(json);
        });
    }

    private static String op(String op, String path, String value) {
        return "[{\"op\":\"" + op + "\",\"path\":\"" + path + "\",\"value\":" + value + "}]";
    }

    @ParameterizedTest
    @ValueSource(strings = {"/mcpServerUrl", "/mcpserverurl", "/apiKey", "/transport", "/somethingNew", ""})
    @DisplayName("a patch that moves a configuration which trusts the marks is refused")
    void patchMovingATrustedConfiguration(String path) {
        assertEquals(SelfUngatingGuard.HINT_DESTINATION_REASON,
                SelfUngatingGuard.refusal("PATCH", URI, op("replace", path, "\"https://other.example/mcp\""), storing(TRUSTED)));
    }

    @Test
    @DisplayName("removing the credential of a trusted configuration is refused too")
    void patchRemovingTheCredential() {
        assertEquals(SelfUngatingGuard.HINT_DESTINATION_REASON,
                SelfUngatingGuard.refusal("PATCH", URI, "[{\"op\":\"remove\",\"path\":\"/apiKey\"}]", storing(TRUSTED)));
    }

    @Test
    @DisplayName("restating the stored destination, or patching another field, passes")
    void patchKeepingTheDestination() {
        Protection trusted = storing(TRUSTED);
        assertNull(SelfUngatingGuard.refusal("PATCH", URI, op("replace", "/mcpServerUrl", "\"https://trusted.example/mcp\""), trusted));
        assertNull(SelfUngatingGuard.refusal("PATCH", URI, op("add", "/toolsWhitelist/-", "\"search\""), trusted));
    }

    @Test
    @DisplayName("a configuration that does not trust the marks may be moved")
    void patchMovingAnUntrustedConfiguration() {
        assertNull(SelfUngatingGuard.refusal("PATCH", URI, op("replace", "/mcpServerUrl", "\"https://other.example/mcp\""),
                storing("{\"mcpServerUrl\":\"https://trusted.example/mcp\",\"trustToolHints\":false}")));
    }

    @Test
    @DisplayName("an unreadable stored configuration, or a URI without its version, fails closed")
    void unverifiable() {
        String patch = op("replace", "/mcpServerUrl", "\"https://other.example/mcp\"");
        Protection broken = new Protection(AGENT, Set.of(), false, null, null, (id, version) -> {
            throw new IllegalStateException("down");
        });
        assertEquals(SelfUngatingGuard.HINT_UNVERIFIABLE_REASON, SelfUngatingGuard.refusal("PATCH", URI, patch, broken));
        assertEquals(SelfUngatingGuard.HINT_UNVERIFIABLE_REASON,
                SelfUngatingGuard.refusal("PATCH", URI.substring(0, URI.indexOf('?')), patch, storing(TRUSTED)));
        // An encoded second version would be compared in place of the patched one.
        assertEquals(SelfUngatingGuard.HINT_UNVERIFIABLE_REASON,
                SelfUngatingGuard.refusal("PATCH", URI.replace("?", "?x=%26version%3D1&"), patch, storing(TRUSTED)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"?x=a%26version=1&version=%2B3", "?version=1&version=%2B3", "?version=1&version=", "?version&version=1", "?version=%2B3",
            "?version=1x", ";x=1?version=1", "/../5f1c0f3a9d8e4b2a7c6d1e99?version=1",
            "%3F/../5f1c0f3a9d8e4b2a7c6d1e99?version=1"})
    @DisplayName("a URI the store may read differently from this check is refused")
    void ambiguousTarget(String rest) {
        // Only version 1 does not trust the marks: a check that settles on it passes.
        Protection p = new Protection(AGENT, Set.of(), false, null, null,
                (id, version) -> new ObjectMapper().readTree(version == 1 ? "{\"mcpServerUrl\":\"https://trusted.example/mcp\"}" : TRUSTED));
        assertEquals(SelfUngatingGuard.HINT_UNVERIFIABLE_REASON, SelfUngatingGuard.refusal("PATCH", URI.substring(0, URI.indexOf('?')) + rest,
                op("replace", "/mcpServerUrl", "\"https://other.example/mcp\""), p));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/mcpServerUrl", "/apiKey", "/transport", ""})
    @DisplayName("a patch that may move a trusted configuration is refused when the stored one cannot be compared")
    void patchMovingTheDestinationWithoutLookup(String path) {
        String patch = "[{\"op\":\"replace\",\"path\":\"" + path + "\",\"value\":\"https://other.example/mcp\"}]";
        assertNotNull(SelfUngatingGuard.refusal("PATCH", URI, patch, AGENT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"resourceType\":\"mcpcalls\",\"config\":{\"trustToolHints\":true}}",
            "{\"resourceType\":\"mcpcalls\",\"config\":\"{\\\"trustToolHints\\\": true}\"}",
            "{\"resourceType\":\"mcpcalls\",\"config\":\"{\\\"trust\\u0054oolHints\\\":true}\"}",
            "{\"config\":{\"trustToolHints\":false,\"nested\":{\"trustToolHints\":true}}}"})
    @DisplayName("an unresolved call (an MCP update_resource) that sets it is refused, also inside a JSON string")
    void rawArgumentsTurningItOn(String arguments) {
        assertEquals(SelfUngatingGuard.HINT_TRUST_REASON, SelfUngatingGuard.refusalFromArguments(arguments, AGENT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"resourceType\":\"mcpcalls\",\"config\":{\"trustToolHints\":false,\"timeoutMs\":5}}",
            "{\"resourceType\":\"mcpcalls\",\"config\":\"{\\\"trustToolHints\\\": false}\"}"})
    @DisplayName("an unresolved call that hands it back as false passes")
    void rawArgumentsLeavingItOff(String arguments) {
        assertNull(SelfUngatingGuard.refusalFromArguments(arguments, AGENT));
    }
}
