/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.tools;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
