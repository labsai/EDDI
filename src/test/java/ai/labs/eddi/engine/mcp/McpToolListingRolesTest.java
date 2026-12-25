/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import io.quarkiverse.mcp.server.FilterContext;
import io.quarkiverse.mcp.server.McpMethod;
import io.quarkiverse.mcp.server.ToolManager.ToolInfo;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What {@code tools/list} shows a caller, and that it decides nothing about
 * {@code tools/call}.
 */
class McpToolListingRolesTest {

    private static final String ADMIN_TOOL = "get_eddi_version";
    private static final String AUTHOR_TOOL = "deploy_agent";
    private static final String CONVERSE_TOOL = "talk_to_agent";

    private static ToolInfo tool(String name) {
        ToolInfo info = mock(ToolInfo.class);
        when(info.name()).thenReturn(name);
        return info;
    }

    private static FilterContext request(McpMethod method) {
        FilterContext context = mock(FilterContext.class);
        when(context.method()).thenReturn(method);
        return context;
    }

    private static SecurityIdentity caller(String... roles) {
        SecurityIdentity identity = mock(SecurityIdentity.class);
        when(identity.isAnonymous()).thenReturn(false);
        Set<String> held = Set.of(roles);
        when(identity.hasRole(anyString())).thenAnswer(call -> held.contains(call.<String>getArgument(0)));
        return identity;
    }

    private static McpToolFilter filter(Supplier<SecurityIdentity> identity) {
        return new McpToolFilter(() -> true, true, identity);
    }

    @Test
    @DisplayName("a listing leaves out the tools the caller's roles do not reach")
    void listingFollowsRoles() {
        McpToolFilter filter = filter(() -> caller(McpRoles.VIEWER));

        assertTrue(filter.test(tool(CONVERSE_TOOL), request(McpMethod.TOOLS_LIST)));
        assertFalse(filter.test(tool(AUTHOR_TOOL), request(McpMethod.TOOLS_LIST)));
        assertFalse(filter.test(tool(ADMIN_TOOL), request(McpMethod.TOOLS_LIST)));
    }

    @Test
    @DisplayName("an administrator is shown every tool")
    void adminSeesEverything() {
        McpToolFilter filter = filter(() -> caller(McpRoles.ADMIN));

        for (String name : McpToolFilter.MCP_TOOLS) {
            assertTrue(filter.test(tool(name), request(McpMethod.TOOLS_LIST)), name);
        }
    }

    @Test
    @DisplayName("each role is shown exactly the tools whose tier names it")
    void everyRoleSeesItsTiers() {
        for (String role : McpRoles.DOCS) {
            McpToolFilter filter = filter(() -> caller(role));
            for (var tier : McpToolTiers.TIERS.entrySet()) {
                assertEquals(tier.getValue().contains(role), filter.test(tool(tier.getKey()), request(McpMethod.TOOLS_LIST)),
                        role + " / " + tier.getKey());
            }
        }
    }

    @Test
    @DisplayName("a call is judged by name only, so a tool that was not listed still reaches its own role gate")
    void callIsNotFilteredByRole() {
        McpToolFilter filter = filter(() -> caller(McpRoles.VIEWER));

        assertTrue(filter.test(tool(ADMIN_TOOL), request(McpMethod.TOOLS_CALL)));
        assertFalse(filter.test(tool("calculator"), request(McpMethod.TOOLS_CALL)));
    }

    @Test
    @DisplayName("a caller whose roles cannot be read is shown no tool, and the filter does not throw")
    void unreadableIdentityShowsNothing() {
        McpToolFilter filter = filter(() -> {
            throw new IllegalStateException("no request context");
        });

        assertFalse(filter.test(tool(CONVERSE_TOOL), request(McpMethod.TOOLS_LIST)));
        // The name whitelist must survive the failure too.
        assertFalse(filter.test(tool("calculator"), request(McpMethod.TOOLS_LIST)));
        assertTrue(filter.test(tool(CONVERSE_TOOL), request(McpMethod.TOOLS_CALL)));
    }

    @Test
    @DisplayName("a role check that throws hides the tool")
    void throwingRoleCheckHides() {
        SecurityIdentity broken = mock(SecurityIdentity.class);
        when(broken.isAnonymous()).thenThrow(new IllegalStateException("context not active"));

        assertFalse(filter(() -> broken).test(tool(CONVERSE_TOOL), request(McpMethod.TOOLS_LIST)));
    }

    @Test
    @DisplayName("an anonymous or absent caller is shown no tool")
    void anonymousSeesNothing() {
        SecurityIdentity anonymous = mock(SecurityIdentity.class);
        when(anonymous.isAnonymous()).thenReturn(true);

        assertFalse(filter(() -> anonymous).test(tool(CONVERSE_TOOL), request(McpMethod.TOOLS_LIST)));
        assertFalse(filter(() -> null).test(tool(CONVERSE_TOOL), request(McpMethod.TOOLS_LIST)));
    }

    @Test
    @DisplayName("with the narrowing off, every caller is shown every tool")
    void narrowingOffListsEverything() {
        McpToolFilter open = new McpToolFilter(() -> true, false, () -> {
            throw new IllegalStateException("must not be asked");
        });

        assertTrue(open.test(tool(ADMIN_TOOL), request(McpMethod.TOOLS_LIST)));
    }

    @Test
    @DisplayName("a role does not bring back a tool the deployment cannot serve")
    void libraryToolsStayHidden() {
        McpToolFilter filter = new McpToolFilter(() -> false, true, () -> caller(McpRoles.ADMIN));
        String libraryTool = McpDocumentLibraryTools.TOOLS.iterator().next();

        assertFalse(filter.test(tool(libraryTool), request(McpMethod.TOOLS_LIST)));
    }
}
