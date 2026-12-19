/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link McpToolUtils#toolFailure}: which failures an MCP client may read
 * verbatim. EDDI's own validation refusals are written for the caller; an
 * {@link IllegalArgumentException} raised inside a library is not, and can
 * quote server paths or class names.
 */
@DisplayName("McpToolUtils.toolFailure")
class McpToolUtilsToolFailureTest {

    private static final Logger LOG = Logger.getLogger(McpToolUtilsToolFailureTest.class);

    @Test
    @DisplayName("an IllegalArgumentException EDDI raised is described to the caller")
    void eddiValidationIsDescribed() {
        String result = McpToolUtils.toolFailure(LOG, "create_group",
                new IllegalArgumentException("members[1] repeats members[0] ('a')"));

        assertTrue(result.contains("members[1] repeats members[0]"), result);
        assertFalse(result.contains("\"errorCode\":\"INTERNAL\""), result);
    }

    @Test
    @DisplayName("a library's IllegalArgumentException (java.nio) is not echoed: it quotes a server path")
    void nioPathIsHidden() {
        IllegalArgumentException nio = assertThrows(IllegalArgumentException.class,
                () -> Path.of("C:/srv/eddi/secret-dir/" + (char) 0 + "x"));

        String result = McpToolUtils.toolFailure(LOG, "read_group", nio);

        assertFalse(result.contains("secret-dir"), result);
        assertTrue(result.contains("\"errorCode\":\"INTERNAL\""), result);
    }

    @Test
    @DisplayName("a library's IllegalArgumentException (Jackson) is not echoed: it names model classes")
    void jacksonIsHidden() {
        IllegalArgumentException jackson = assertThrows(IllegalArgumentException.class,
                () -> new ObjectMapper().convertValue(Map.of("members", "not-a-list"), Holder.class));

        String result = McpToolUtils.toolFailure(LOG, "update_group", jackson);

        assertFalse(result.contains("Holder"), result);
        assertFalse(result.contains("McpToolUtilsToolFailureTest"), result);
        assertTrue(result.contains("\"errorCode\":\"INTERNAL\""), result);
    }

    @Test
    @DisplayName("an access refusal of EDDI's guards is FORBIDDEN with its reason, not INTERNAL")
    void guardRefusalIsForbidden() {
        var denied = new ForbiddenException("Access denied: you do not have edit access to this agent");

        String described = McpToolUtils.toolFailure(LOG, "update_resource", "Failed to update resource", denied);
        String bare = McpToolUtils.toolFailure(LOG, "update_resource", denied);

        for (String result : List.of(described, bare)) {
            assertTrue(result.contains("\"errorCode\":\"FORBIDDEN\""), result);
            assertTrue(result.contains("you do not have edit access to this agent"), result);
            assertFalse(result.contains("INTERNAL"), result);
        }
        assertTrue(described.contains("Failed to update resource: Access denied"), described);
    }

    @Test
    @DisplayName("an access refusal raised outside EDDI's code keeps FORBIDDEN but not its text")
    void foreignRefusalTextIsNotEchoed() {
        var denied = new ForbiddenException("permission check io.example.Internal#check failed");
        denied.setStackTrace(new StackTraceElement[]{new StackTraceElement("io.quarkus.security.Checker", "check", "Checker.java", 1)});

        String result = McpToolUtils.toolFailure(LOG, "update_resource", "Failed to update resource", denied);

        assertTrue(result.contains("\"errorCode\":\"FORBIDDEN\""), result);
        assertTrue(result.contains("Failed to update resource: Access denied"), result);
        assertFalse(result.contains("io.example"), result);
    }

    @Test
    @DisplayName("a NumberFormatException from the JDK is not echoed either")
    void numberFormatIsHidden() {
        NumberFormatException nfe = null;
        try {
            Integer.parseInt("hunter2");
        } catch (NumberFormatException expected) {
            // Caught on purpose: the JDK's own exception is the fixture.
            nfe = expected;
        }
        assertNotNull(nfe, "fixture: parseInt must refuse the input");

        String result = McpToolUtils.toolFailure(LOG, "list_groups", nfe);

        assertFalse(result.contains("hunter2"), result);
        assertTrue(result.contains("reference"), result);
    }

    /**
     * The loopback REST client turns a 403 from EDDI's own store into a plain
     * WebApplicationException: create_agent answered an author-rule refusal as an
     * INTERNAL failure with a reference id.
     */
    @Test
    @DisplayName("a 403 from EDDI's own REST API over the loopback is FORBIDDEN, with EDDI's message")
    void loopbackForbiddenIsARefusal() {
        var refused = new WebApplicationException(Response.status(403)
                .entity("{\"error\":\"Caller token not released (eddi.caller-identity.author-roles): ...\"}").build());

        String result = McpToolUtils.toolFailure(LOG, "create_agent", "Failed to create agent", refused);

        assertTrue(result.contains("\"errorCode\":\"FORBIDDEN\""), result);
        assertTrue(result.contains("Caller token not released"), result);
        assertFalse(result.contains("\"errorCode\":\"INTERNAL\""), result);

        String unreadable = McpToolUtils.toolFailure(LOG, "create_agent", new WebApplicationException(Response.status(403).build()));
        assertTrue(unreadable.contains("\"errorCode\":\"FORBIDDEN\"") && unreadable.contains("Access denied"), unreadable);

        String other = McpToolUtils.toolFailure(LOG, "create_agent", new WebApplicationException(Response.status(500).build()));
        assertTrue(other.contains("\"errorCode\":\"INTERNAL\""), "only a 403 is a refusal: " + other);
    }

    /** Target type for the Jackson case. */
    static final class Holder {
        public List<String> members;
    }
}
