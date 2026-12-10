/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.api.IRestAgentHealth;
import ai.labs.eddi.engine.api.IRestHealthPortfolio;
import ai.labs.eddi.engine.health.HealthPeriods;
import ai.labs.eddi.engine.health.HealthProfileValidator.Violation;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.core.Response;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("McpHealthTools — read-only health tools over the in-process REST beans")
class McpHealthToolsTest {

    private IRestAgentHealth health;
    private IRestHealthPortfolio portfolio;
    private IJsonSerialization json;
    private SecurityIdentity identity;
    private McpHealthTools tools;

    @BeforeEach
    void setUp() throws Exception {
        health = mock(IRestAgentHealth.class);
        portfolio = mock(IRestHealthPortfolio.class);
        json = mock(IJsonSerialization.class);
        identity = mock(SecurityIdentity.class);
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.hasRole(anyString())).thenAnswer(inv -> "eddi-viewer".equals(inv.getArgument(0)));
        when(json.serialize(any())).thenReturn("{}");
        tools = new McpHealthTools(health, portfolio, json, identity, true);
    }

    @Test
    @DisplayName("read_agent_health passes the arguments through, origins split from a comma list")
    void readsHealth() {
        tools.readAgentHealth(" agent ", "7d", null, null, 3, "api, v1,,");
        verify(health).readHealth("agent", "7d", null, null, 3, List.of("api", "v1"));
    }

    @Test
    @DisplayName("compare and portfolio delegate; no status filter over MCP")
    void delegates() {
        tools.compareAgentVersionsHealth("agent", 7, 8, 14, null);
        verify(health).compareVersions("agent", 7, 8, 14, null);
        tools.listAgentHealth("30d", "traffic", 10, null);
        verify(portfolio).listAgentHealth("30d", "traffic", null, 10, null);
    }

    @Test
    @DisplayName("H3: the session list and the suggestions delegate with comma lists split; a missing agent id is a coded error")
    void sessionsAndSuggestions() {
        tools.listAgentHealthSessions(" agent ", "7d", 3, "api", "ABANDONED, OPEN", "inferred", 20, "40");
        verify(health).listSessions("agent", "7d", null, null, 3, List.of("api"), List.of("ABANDONED", "OPEN"), List.of("inferred"), 20, "40");
        tools.suggestOutcomeMappings("agent", null, null, null);
        verify(health).suggestOutcomes("agent", null, null, null, null, null);
        assertTrue(tools.listAgentHealthSessions(" ", null, null, null, null, null, null, null).contains("BAD_REQUEST"));
        assertTrue(tools.suggestOutcomeMappings(null, null, null, null).contains("BAD_REQUEST"));
        when(health.listSessions(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new ForbiddenException("Access denied"));
        assertTrue(tools.listAgentHealthSessions("agent", null, null, null, null, null, null, null).contains("FORBIDDEN"));
        doThrow(new ClientErrorException(
                Response.status(403).entity(Map.of("error", "forbidden", "reason", "REVIEW_DISABLED", "message", "review is off")).build()))
                .when(health).listSessions(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        String refused = tools.listAgentHealthSessions("agent", null, null, null, null, null, null, null);
        assertTrue(refused.contains("REVIEW_DISABLED") && refused.contains("Conversation review is not enabled"), refused);
        assertFalse(refused.contains("review is off"), "the response's own message is not echoed: " + refused);
    }

    @Test
    @DisplayName("a missing agent id, a bad parameter and a refusal come back as coded errors")
    void errors() {
        assertTrue(tools.readAgentHealth(" ", null, null, null, null, null).contains("BAD_REQUEST"));
        when(health.readHealth(any(), any(), any(), any(), any(), any())).thenThrow(HealthPeriods.badRequest("period must be one of 7d"));
        assertTrue(tools.readAgentHealth("agent", "1d", null, null, null, null).contains("bad_request"));
        when(health.compareVersions(any(), any(), any(), any(), any())).thenThrow(new ForbiddenException("Access denied"));
        assertTrue(tools.compareAgentVersionsHealth("agent", 1, 2, null, null).contains("FORBIDDEN"));
    }

    @Test
    @DisplayName("roles outside the health tier are refused before anything is read")
    void tier() {
        SecurityIdentity user = mock(SecurityIdentity.class);
        when(user.isAnonymous()).thenReturn(false);
        when(user.hasRole(anyString())).thenAnswer(inv -> "eddi-user".equals(inv.getArgument(0)));
        McpHealthTools refused = new McpHealthTools(health, portfolio, json, user, true);
        assertThrows(ForbiddenException.class, () -> refused.listAgentHealth(null, null, null, null));
        verifyNoInteractions(portfolio);
    }
    @Test
    @DisplayName("update_agent_health_profile: a refused save is an error result with its violations, not a normal result")
    void refusedProfileSave() {
        identity = mock(SecurityIdentity.class);
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.hasRole(anyString())).thenReturn(true);
        McpHealthTools real = new McpHealthTools(health, portfolio, new JsonSerialization(new ObjectMapper()), identity, true);
        // Map.of has no fixed order: the error must lead whatever the entity's order.
        when(health.updateProfile(eq("agent"), any())).thenReturn(Response.status(400).entity(Map.of("error", "bad_request", "message",
                "The health profile is invalid", "violations", List.of(new Violation("thresholds.resolutionRate.red", "must be below green"))))
                .build());
        String refused = real.updateAgentHealthProfile("agent", "{\"preset\":\"support\"}");
        assertTrue(refused.startsWith("{\"error\":\"The health profile is invalid\""), refused);
        assertTrue(refused.contains("\"errorCode\":\"BAD_REQUEST\""), refused);
        assertTrue(refused.contains("thresholds.resolutionRate.red") && refused.contains("must be below green"), refused);

        when(health.updateProfile(eq("agent"), any())).thenReturn(Response.ok(Map.of("preset", "support")).build());
        assertTrue(real.updateAgentHealthProfile("agent", "{}").startsWith("{\"preset\""), "a save answers the profile as before");
    }

    @Test
    @DisplayName("update_agent_health_profile: a field of the wrong type is named by its path, without its value; broken JSON stays distinct")
    void wrongTypeNamesTheField() {
        identity = mock(SecurityIdentity.class);
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.hasRole(anyString())).thenReturn(true);
        McpHealthTools real = new McpHealthTools(health, portfolio, new JsonSerialization(new ObjectMapper()), identity, true);
        String wrongType = real.updateAgentHealthProfile("agent", "{\"budgets\":{\"costPerSessionUsd\":\"s3cret-abc\"}}");
        assertTrue(wrongType.contains("budgets.costPerSessionUsd"), wrongType);
        assertTrue(wrongType.contains("\"errorCode\":\"BAD_REQUEST\""), wrongType);
        assertFalse(wrongType.contains("s3cret-abc"), "the value is never echoed: " + wrongType);
        assertTrue(real.updateAgentHealthProfile("agent", "{\"budgets\":").contains("profile is not valid JSON"));
    }
}
