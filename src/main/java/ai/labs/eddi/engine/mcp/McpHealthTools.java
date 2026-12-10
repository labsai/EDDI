/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IRestAgentHealth;
import ai.labs.eddi.engine.api.IRestHealthPortfolio;
import ai.labs.eddi.engine.health.HealthDrillDownAccess;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.health.model.HealthProfile;
import com.fasterxml.jackson.databind.JsonMappingException;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.engine.mcp.McpToolUtils.codedFailure;
import static ai.labs.eddi.engine.mcp.McpToolUtils.errorJson;
import static ai.labs.eddi.engine.mcp.McpToolUtils.requireAnyRole;

/**
 * MCP tools for Agent Health — read-only: one agent's health report, the
 * portfolio of every agent the caller may view, a version-to-version compare,
 * the session drill-down and outcome-mapping suggestions.
 * <p>
 * <b>Same rule as REST, applied to the MCP caller.</b> The tools call the
 * in-process resource beans ({@code IRestAgentHealth},
 * {@code IRestHealthPortfolio}), whose {@code ResourceAccessGuard} reads the
 * request's {@link SecurityIdentity} — here the MCP caller: VIEW on the agent
 * for the report and the compare, only viewable agents in the portfolio, and
 * the quality section {@code restricted} for callers who may not read ratings,
 * and for the session list EDIT on the agent plus conversation review enabled
 * on the version.
 * <p>
 * Tier {@link McpRoles#HEALTH_READ} (admin, editor, viewer; written in
 * {@link McpToolTiers}), equal to the REST {@code @RolesAllowed}.
 *
 * @since 6.7.0
 */
@ApplicationScoped
@OrgBound
@McpErrorResults
@McpAuditBinding
public class McpHealthTools {

    private static final Logger LOGGER = Logger.getLogger(McpHealthTools.class);

    /** The drill-down's refusal codes and the stable text each answers with. */
    static final Map<String, String> SESSIONS_REFUSALS = Map.of(HealthDrillDownAccess.REASON_FORBIDDEN,
            "Listing sessions needs EDIT on the agent (the people who maintain it)", HealthDrillDownAccess.REASON_REVIEW_DISABLED,
            "Conversation review is not enabled on the agent version whose sessions were asked for");

    private static final String ORIGINS_ARG = "Comma-separated origins to include (api, v1, mcp, email, slack, webhook, schedule, a2a, "
            + "group-member, delegated, agent-test). Default: the interactive ones (or all but agent-test for an agent driven only by "
            + "schedules, webhooks, A2A or groups). agent-test is included only when named";

    private final IRestAgentHealth health;
    private final IRestHealthPortfolio portfolio;
    private final IJsonSerialization jsonSerialization;
    private final SecurityIdentity identity;
    private final boolean authEnabled;

    @Inject
    public McpHealthTools(IRestAgentHealth health, IRestHealthPortfolio portfolio, IJsonSerialization jsonSerialization, SecurityIdentity identity,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authEnabled) {
        this.health = health;
        this.portfolio = portfolio;
        this.jsonSerialization = jsonSerialization;
        this.identity = identity;
        this.authEnabled = authEnabled;
    }

    @Tool(name = "read_agent_health", description = "Read an agent's health over a period: reliability (agent-caused vs. provider/platform "
            + "failures, Apdex response time, p95 duration, fallback rate), efficiency (cost per session, tokens per turn), adoption "
            + "(sessions, engaged sessions, distinct and returning users), effectiveness (resolution split into confirmed, self-reported, "
            + "agent-closed and silence; escalation, abandonment, deflection, outcome coverage — rates are null while coverage is below "
            + "the minimum), quality (ratings — restricted unless you may read ratings), business (event:<type> — business events an "
            + "external system reported through a health-outcomes webhook target and matched to the agent's sessions, per event type "
            + "the agent declares in healthConfig.outcomeEvents, split by reference / conversation id, with value sums) and the "
            + "golden-suite check. Each measure has its "
            + "value, sample size n, interval, the previous period's value, the delta, whether the change is significant, and a band "
            + "(GREEN/AMBER/RED; GREY for an informational measure, which has no thresholds, or for a scored measure without enough "
            + "data, which carries a hint). Use it to answer 'is agent X healthy', 'does it resolve conversations' or "
            + "'why did X get worse'.")
    public String readAgentHealth(@ToolArg(description = "Agent id (required)") String agentId,
                                  @ToolArg(description = "7d, 30d or 90d (default 30d)", required = false) String period,
                                  @ToolArg(description = "First day YYYY-MM-DD (with to, instead of period)", required = false) String from,
                                  @ToolArg(description = "Last day YYYY-MM-DD (with from)", required = false) String to,
                                  @ToolArg(description = "Only this agent version", required = false) Integer version,
                                  @ToolArg(description = ORIGINS_ARG, required = false) String origins) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("read_agent_health"));
        if (agentId == null || agentId.isBlank()) {
            return errorJson("agentId is required", "BAD_REQUEST", null);
        }
        try {
            return jsonSerialization.serialize(health.readHealth(agentId.trim(), period, from, to, version, list(origins)));
        } catch (Exception e) {
            return codedFailure(LOGGER, "read_agent_health", e);
        }
    }

    @Tool(name = "list_agent_health", description = "List the health of every agent you may view, the ones needing attention first "
            + "(significantly worse key measures, then red/amber bands, then traffic): sessions and their change, up to three key "
            + "measures (agent-caused failures, Apdex, cost per session), and platform incidents — days on which provider failures of one "
            + "class hit several agents at once, which points at the provider rather than the agents.")
    public String listAgentHealth(@ToolArg(description = "7d, 30d or 90d (default 7d)", required = false) String period,
                                  @ToolArg(description = "attention, name or traffic (default attention)", required = false) String sort,
                                  @ToolArg(description = "Page size, default 100, at most 500", required = false) Integer limit,
                                  @ToolArg(description = "nextCursor of the previous page", required = false) String cursor) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_agent_health"));
        try {
            return jsonSerialization.serialize(portfolio.listAgentHealth(period, sort, null, limit, cursor));
        } catch (Exception e) {
            return codedFailure(LOGGER, "list_agent_health", e);
        }
    }

    @Tool(name = "compare_agent_versions_health", description = "Compare two versions of an agent: the newer version since its first "
            + "turn against the older one over its last days before the newer took over (default 14). Returns both sides' sections and "
            + "per-measure deltas with significance and whether the change is better. Use it after a deployment: 'is v8 better than v7?'.")
    public String compareAgentVersionsHealth(@ToolArg(description = "Agent id (required)") String agentId,
                                             @ToolArg(description = "One version (required)") Integer fromVersion,
                                             @ToolArg(description = "The other version (required)") Integer toVersion,
                                             @ToolArg(description = "Days of the older version, 1 to 90 (default 14)", required = false) Integer days,
                                             @ToolArg(description = ORIGINS_ARG, required = false) String origins) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("compare_agent_versions_health"));
        if (agentId == null || agentId.isBlank()) {
            return errorJson("agentId is required", "BAD_REQUEST", null);
        }
        try {
            return jsonSerialization.serialize(health.compareVersions(agentId.trim(), fromVersion, toVersion, days, list(origins)));
        } catch (Exception e) {
            return codedFailure(LOGGER, "compare_agent_versions_health", e);
        }
    }

    @Tool(name = "list_agent_health_sessions", description = "List an agent's sessions with how they ended — the drill-down behind the "
            + "effectiveness measures: conversation id, session number, start and end, version, origin, engaged, outcome (RESOLVED, "
            + "ASSUMED_RESOLVED, ESCALATED, ABANDONED, FAILED, DEFLECTED, ENDED_QUIETLY, OPEN), evidence (external_event, "
            + "conversation_id_event — a matched business event, the strongest —, agent_action, self_reported, agent_closed, silence, "
            + "structural, inferred), provisional, turns, cost, failures; newest first, no user ids, no content. Needs "
            + "EDIT on the agent and conversation review enabled on the version — otherwise the error says FORBIDDEN or REVIEW_DISABLED. "
            + "Use it to find the conversations behind a rate, then read_conversation to read one.")
    public String listAgentHealthSessions(@ToolArg(description = "Agent id (required)") String agentId,
                                          @ToolArg(description = "7d, 30d or 90d (default 30d)", required = false) String period,
                                          @ToolArg(description = "Only this agent version", required = false) Integer version,
                                          @ToolArg(description = ORIGINS_ARG, required = false) String origins,
                                          @ToolArg(description = "Comma-separated outcomes to include", required = false) String outcomes,
                                          @ToolArg(description = "Comma-separated evidence values to include", required = false) String evidence,
                                          @ToolArg(description = "Page size, 1 to 100 (default 50)", required = false) Integer limit,
                                          @ToolArg(description = "nextCursor of the previous page", required = false) String cursor) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_agent_health_sessions"));
        if (agentId == null || agentId.isBlank()) {
            return errorJson("agentId is required", "BAD_REQUEST", null);
        }
        try {
            return jsonSerialization.serialize(health.listSessions(agentId.trim(), period, null, null, version, list(origins), list(outcomes),
                    list(evidence), limit, cursor));
        } catch (ClientErrorException e) {
            // The drill-down's 403 says why — FORBIDDEN or REVIEW_DISABLED — as its code.
            Object entity = e.getResponse() == null ? null : e.getResponse().getEntity();
            // Answered with a stable text per code: the response's own message is not
            // echoed into a tool result.
            if (entity instanceof Map<?, ?> body && body.get("reason") instanceof String reason && SESSIONS_REFUSALS.containsKey(reason)) {
                return errorJson(SESSIONS_REFUSALS.get(reason), reason, null);
            }
            return codedFailure(LOGGER, "list_agent_health_sessions", e);
        } catch (Exception e) {
            return codedFailure(LOGGER, "list_agent_health_sessions", e);
        }
    }

    @Tool(name = "suggest_outcome_mappings", description = "Suggest which of an agent's actions to map to conversation outcomes "
            + "(healthConfig.outcomes): the actions that most often end engaged sessions and are not mapped yet, how many sessions they "
            + "end, and an outcome suggested from the action's name (RESOLVED, ESCALATED, DEFLECTED, or none). Nothing is applied — map an "
            + "action by updating the agent. Use it when outcome coverage is low or the resolution rate rests mostly on silence.")
    public String suggestOutcomeMappings(@ToolArg(description = "Agent id (required)") String agentId,
                                         @ToolArg(description = "7d, 30d or 90d (default 30d)", required = false) String period,
                                         @ToolArg(description = "Only this agent version", required = false) Integer version,
                                         @ToolArg(description = ORIGINS_ARG, required = false) String origins) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("suggest_outcome_mappings"));
        if (agentId == null || agentId.isBlank()) {
            return errorJson("agentId is required", "BAD_REQUEST", null);
        }
        try {
            return jsonSerialization.serialize(health.suggestOutcomes(agentId.trim(), period, null, null, version, list(origins)));
        } catch (Exception e) {
            return codedFailure(LOGGER, "suggest_outcome_mappings", e);
        }
    }

    @Tool(name = "read_agent_health_profile", description = "Read an agent's health profile — how its health is judged: the preset "
            + "(support, sales, assistant, task), the critical measures (a red one makes the status NEEDS_ATTENTION), band thresholds per "
            + "measure, budgets (costPerResolvedUsd, costPerSessionUsd, tokensPerTurn), the SLO (agentTurnSuccess, apdexTMs, "
            + "minTurnsForBurnAlert) and overrides that leave a measure or section out of the status until a day. stored=false means "
            + "nothing is stored and these are the preset's defaults. Use it to explain why an agent's status is what it is.")
    public String readAgentHealthProfile(@ToolArg(description = "Agent id (required)") String agentId) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("read_agent_health_profile"));
        if (agentId == null || agentId.isBlank()) {
            return errorJson("agentId is required", "BAD_REQUEST", null);
        }
        try {
            return jsonSerialization.serialize(health.readProfile(agentId.trim()));
        } catch (Exception e) {
            return codedFailure(LOGGER, "read_agent_health_profile", e);
        }
    }

    @Tool(name = "list_health_presets", description = "List the Agent Health presets — support, sales, assistant, task — with their "
            + "critical measures and band thresholds. A health profile picks one and overrides any part of it.")
    public String listHealthPresets() {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_health_presets"));
        try {
            return jsonSerialization.serialize(portfolio.listPresets());
        } catch (Exception e) {
            return codedFailure(LOGGER, "list_health_presets", e);
        }
    }

    @McpAudited(target = 0)
    @Tool(name = "update_agent_health_profile", description = "Store an agent's health profile (replaces the stored one; every field is "
            + "optional and falls back to the preset). Changes the bands and the status at once and leaves a PROFILE_CHANGE marker on the "
            + "charts. Needs EDIT on the agent. Invalid fields come back as violations with a dotted path (thresholds.resolutionRate.red, "
            + "overrides[0].reason). Example: {\"preset\":\"support\",\"critical\":[\"agentFailureRate\",\"resolutionRate\"],"
            + "\"thresholds\":{\"resolutionRate\":{\"green\":0.7,\"red\":0.4}},\"budgets\":{\"costPerResolvedUsd\":0.5},"
            + "\"slo\":{\"agentTurnSuccess\":0.99},\"overrides\":[{\"section\":\"business\",\"state\":\"IGNORED\",\"reason\":\"CRM outage\","
            + "\"until\":\"2026-11-14\"}]}. The stored profile is replaced: to change one field of a stored profile, read it and "
            + "send back what is stored with your change, but leave out the fields its 'defaulted' list names - those come from the "
            + "preset, and sending them would pin today's defaults. To return to the preset entirely, the profile is deleted (REST "
            + "DELETE /agents/{agentId}/health/profile).")
    public String updateAgentHealthProfile(@ToolArg(description = "Agent id (required)") String agentId,
                                           @ToolArg(description = "The profile as JSON (required)") String profile) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("update_agent_health_profile"));
        if (agentId == null || agentId.isBlank()) {
            return errorJson("agentId is required", "BAD_REQUEST", null);
        }
        if (profile == null || profile.isBlank()) {
            return errorJson("profile is required", "BAD_REQUEST", null);
        }
        try {
            HealthProfile body = jsonSerialization.deserialize(profile, HealthProfile.class);
            Response response = health.updateProfile(agentId.trim(), body);
            if (response.getStatus() >= 300) {
                return refused(response);
            }
            return jsonSerialization.serialize(response.getEntity());
        } catch (JsonMappingException e) {
            // Valid JSON with a field of the wrong type: name the field (its path, never
            // its value or the parser's text), so the caller can fix it.
            String path = fieldPath(e);
            return errorJson(path.isEmpty()
                    ? "profile does not match the health profile shape"
                    : "profile field '" + path + "' has the wrong type or is not a known field", "BAD_REQUEST", null);
        } catch (IOException e) {
            return errorJson("profile is not valid JSON", "BAD_REQUEST", null);
        } catch (Exception e) {
            return codedFailure(LOGGER, "update_agent_health_profile", e);
        }
    }

    /**
     * The dotted path of the field Jackson rejected
     * ({@code budgets.costPerSessionUsd}, {@code overrides[0].until}) - field names
     * and indexes only, capped and stripped of anything but path characters.
     */
    static String fieldPath(JsonMappingException e) {
        StringBuilder path = new StringBuilder();
        for (JsonMappingException.Reference reference : e.getPath()) {
            if (reference.getFieldName() != null) {
                if (path.length() > 0) {
                    path.append('.');
                }
                path.append(reference.getFieldName());
            } else if (reference.getIndex() >= 0) {
                path.append('[').append(reference.getIndex()).append(']');
            }
        }
        String safe = path.toString().replaceAll("[^A-Za-z0-9_.\\[\\]-]", "?");
        return safe.length() > 120 ? safe.substring(0, 120) : safe;
    }

    /**
     * A refused profile save as an MCP error: {@code error} first (what marks the
     * result as one), the {@code errorCode}, and the {@code violations} with their
     * dotted paths, so the caller can fix the fields named.
     */
    private String refused(Response response) throws IOException {
        Object entity = response.getEntity();
        Map<?, ?> body = entity instanceof Map<?, ?> m ? m : Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", body.get("message") instanceof String message ? message : "The health profile was not stored");
        out.put("errorCode", response.getStatus() == Response.Status.BAD_REQUEST.getStatusCode() ? "BAD_REQUEST" : "HTTP_" + response.getStatus());
        if (body.get("violations") != null) {
            out.put("violations", body.get("violations"));
        }
        return jsonSerialization.serialize(out);
    }

    private static List<String> list(String commaSeparated) {
        if (commaSeparated == null || commaSeparated.isBlank()) {
            return null;
        }
        return Arrays.stream(commaSeparated.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
