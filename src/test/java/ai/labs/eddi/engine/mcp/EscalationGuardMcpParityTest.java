/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.engine.security.EscalationGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MCP side of {@code EscalationGuardEndpointCoverageTest}: every EDDI tool
 * that an end user ({@code eddi-user}) may not call and that is not a read is
 * refused to a turn an email started ({@link EscalationGuard#GUARDED_TOOLS},
 * {@link EscalationGuard#CONFIG_TOOLS}), or listed here with the reason why
 * not.
 */
@DisplayName("EscalationGuard — no admin or editor MCP tool is left unguarded by accident")
class EscalationGuardMcpParityTest {

    /**
     * The tools above the end-user tier that change nothing. By hand, not by name:
     * a {@code get_…} tool that writes must not pass for a read.
     */
    private static final Set<String> READS = Set.of(
            "list_agents", "list_agent_configs", "get_agent", "get_deployment_status", "list_workflows", "read_workflow", "read_resource",
            "list_agent_resources", "list_agent_triggers", "list_channel_integrations", "read_channel_integration", "list_email_senders",
            "list_email_roles", "list_email_send_out", "read_email_policy", "list_prompt_snippets", "read_prompt_snippet", "list_groups",
            "read_group", "list_team_backlog", "list_group_templates", "list_team_handoffs", "list_team_cadences",
            "read_lesson_consolidation", "get_agent_test_run", "list_agent_test_runs", "list_conversation_ratings",
            "summarize_conversation_ratings", "count_ratings_needing_attention", "list_alert_events", "read_model_prices",
            "get_eddi_version", "list_schedules", "read_schedule", "read_tenant_quota", "list_spend_control_changes", "list_vault_keys",
            "read_agent_logs", "read_audit_trail", "summarize_approvals", "list_autonomy_recommendations", "get_autonomy_state",
            "count_pending_audit_samples", "read_team_budget", "list_team_budgets", "read_agent_health", "list_agent_health",
            "compare_agent_versions_health", "list_agent_health_sessions", "suggest_outcome_mappings", "read_agent_health_profile",
            "list_health_presets");

    private static final String TAINTS = "what it books or starts carries the origin taint, so it runs tainted";
    private static final String STOPS_OWN_ONLY = "the resource behind it refuses a tainted call for a schedule no mail booked "
            + "(TurnOrigin.mayStopSchedule)";
    private static final String TEAM_WORKSPACE = "a team's workspace: what a tainted turn files there is tainted itself";

    private static final Map<String, String> REACHABLE = reachable();

    private static Map<String, String> reachable() {
        Map<String, String> reachable = new LinkedHashMap<>();
        reachable.put("create_schedule", TAINTS);
        reachable.put("delete_schedule", STOPS_OWN_ONLY);
        reachable.put("fire_schedule_now", TAINTS);
        reachable.put("retry_failed_schedule", TAINTS);
        reachable.put("run_agent_tests", TAINTS);
        reachable.put("cancel_agent_test_run", "stops a test run; nothing outlives it");
        reachable.put("add_team_task", TEAM_WORKSPACE);
        reachable.put("create_team_cadence", TEAM_WORKSPACE);
        reachable.put("delete_team_cadence", STOPS_OWN_ONLY);
        reachable.put("schedule_lesson_consolidation",
                "the resource behind it wants a person's approval to replace a schedule no mail booked (EscalationGuard.mayEditSchedule)");
        reachable.put("unschedule_lesson_consolidation", STOPS_OWN_ONLY);
        reachable.put("review_conversation_rating", "a reviewer's mark on user feedback; it can be set again");
        reachable.put("upsert_user_memory", "the entry is stored with the origin taint, and untainted conversations are not shown it");
        return reachable;
    }

    @Test
    @DisplayName("every writing tool above the end-user tier is guarded, or listed as reachable with a reason")
    void everyControlToolIsGuardedOrListed() {
        Set<String> unguarded = new TreeSet<>();
        McpToolTiers.TIERS.forEach((tool, tier) -> {
            if (!tier.contains(McpRoles.USER) && !READS.contains(tool) && !EscalationGuard.isGuardedTool(tool)
                    && !EscalationGuard.isConfigTool(tool)) {
                unguarded.add(tool);
            }
        });
        Set<String> missing = new TreeSet<>(unguarded);
        missing.removeAll(REACHABLE.keySet());
        Set<String> stale = new TreeSet<>(REACHABLE.keySet());
        stale.removeAll(unguarded);
        READS.stream().filter(tool -> !McpToolTiers.TIERS.containsKey(tool)).forEach(stale::add);
        assertTrue(missing.isEmpty() && stale.isEmpty(), "A turn that an email started can call these admin/editor tools: " + missing
                + ". Add each to EscalationGuard.GUARDED_TOOLS or CONFIG_TOOLS, or to REACHABLE here with a reason. Listed as reachable, but "
                + "guarded or gone — remove them: " + stale);
    }

    @Test
    @DisplayName("a tool whose REST twin is refused is refused too")
    void twinsOfGuardedEndpoints() {
        for (String tool : Set.of("transfer_team_budget", "update_tenant_quota", "update_model_prices", "withdraw_spend_control_change",
                "register_discord_commands", "run_email_self_test")) {
            assertTrue(EscalationGuard.isGuardedTool(tool), tool);
        }
        for (String tool : Set.of("update_prompt_snippet", "upgrade_conversations", "delete_user_data", "export_user_data",
                "delete_all_user_memories", "update_agent")) {
            assertTrue(EscalationGuard.isConfigTool(tool), tool);
        }
    }
}
