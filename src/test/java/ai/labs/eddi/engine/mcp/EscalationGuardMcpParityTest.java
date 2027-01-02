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
import java.util.regex.Pattern;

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

    /** Tools named for a read. Anything else counts as a write. */
    private static final Pattern READ = Pattern.compile("(read|list|get|count|summarize|compare|search|suggest|describe|export)_.*");

    private static final String TAINTS = "what it books or starts carries the origin taint, so it runs tainted";
    private static final String TEAM_WORKSPACE = "a team's workspace: what a tainted turn files there is tainted itself";
    private static final String MEMORY = "a memory a tainted turn writes is tainted; the REST twin is open to eddi-user";

    private static final Map<String, String> REACHABLE = reachable();

    private static Map<String, String> reachable() {
        Map<String, String> reachable = new LinkedHashMap<>();
        reachable.put("create_schedule", TAINTS);
        reachable.put("delete_schedule", "a check-back has to be cancellable; the REST twin is reachable too");
        reachable.put("fire_schedule_now", TAINTS);
        reachable.put("retry_failed_schedule", TAINTS);
        reachable.put("run_agent_tests", TAINTS);
        reachable.put("cancel_agent_test_run", "stops a test run; nothing outlives it");
        reachable.put("add_team_task", TEAM_WORKSPACE);
        reachable.put("create_team_cadence", TEAM_WORKSPACE);
        reachable.put("delete_team_cadence", TEAM_WORKSPACE);
        reachable.put("schedule_lesson_consolidation", TEAM_WORKSPACE);
        reachable.put("unschedule_lesson_consolidation", TEAM_WORKSPACE);
        reachable.put("review_conversation_rating", "a reviewer's mark on user feedback; it can be set again");
        reachable.put("upsert_user_memory", MEMORY);
        reachable.put("delete_user_memory", MEMORY);
        reachable.put("delete_all_user_memories", MEMORY);
        return reachable;
    }

    @Test
    @DisplayName("every writing tool above the end-user tier is guarded, or listed as reachable with a reason")
    void everyControlToolIsGuardedOrListed() {
        Set<String> unguarded = new TreeSet<>();
        McpToolTiers.TIERS.forEach((tool, tier) -> {
            if (!tier.contains(McpRoles.USER) && !READ.matcher(tool).matches() && !EscalationGuard.isGuardedTool(tool)
                    && !EscalationGuard.isConfigTool(tool)) {
                unguarded.add(tool);
            }
        });
        Set<String> missing = new TreeSet<>(unguarded);
        missing.removeAll(REACHABLE.keySet());
        Set<String> stale = new TreeSet<>(REACHABLE.keySet());
        stale.removeAll(unguarded);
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
        for (String tool : Set.of("update_prompt_snippet", "upgrade_conversations", "delete_user_data", "update_agent")) {
            assertTrue(EscalationGuard.isConfigTool(tool), tool);
        }
    }
}
