/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.security.spaces.SpaceTenants;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.health.HealthPortfolioService.AgentRef;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.NotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("HealthAccess — VIEW for the view, the ratings rule for quality, VIEW-filtered portfolio")
class HealthAccessTest {

    private ResourceAccessGuard guard;
    private IDocumentDescriptorStore descriptors;
    private SecurityIdentity identity;

    @BeforeEach
    void setUp() {
        guard = mock(ResourceAccessGuard.class);
        descriptors = mock(IDocumentDescriptorStore.class);
        identity = mock(SecurityIdentity.class);
    }

    private HealthAccess access(boolean authEnabled, Set<String> roles) {
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.hasRole(anyString())).thenAnswer(inv -> roles.contains(inv.getArgument(0, String.class)));
        return new HealthAccess(guard, descriptors, identity, authEnabled);
    }

    private static DocumentDescriptor descriptor(String id, String name) {
        DocumentDescriptor d = new DocumentDescriptor();
        d.setName(name);
        d.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + id + "?version=1"));
        return d;
    }

    @Test
    @DisplayName("requireView checks VIEW first, then answers the agent's name — or 404 when there is no agent")
    void requireView() throws Exception {
        HealthAccess access = access(true, Set.of("eddi-viewer"));
        when(descriptors.readCurrentDescriptor("a1")).thenReturn(descriptor("a1", "Support"));
        assertEquals("Support", access.requireView("a1"));
        verify(guard).requireAccess("a1", AccessLevel.VIEW, "agent");

        when(descriptors.readCurrentDescriptor("ghost")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        assertThrows(NotFoundException.class, () -> access.requireView("ghost"));

        when(guard.requireAccess("secret", AccessLevel.VIEW, "agent")).thenThrow(new ForbiddenException("Access denied"));
        assertThrows(ForbiddenException.class, () -> access.requireView("secret"));
        verify(descriptors, never()).readCurrentDescriptor("secret");
    }

    @Test
    @DisplayName("requireView answers 404 for the id of a resource that is not an agent, never its name")
    void requireViewOfANonAgent() throws Exception {
        HealthAccess access = access(true, Set.of("eddi-viewer"));
        DocumentDescriptor workflow = new DocumentDescriptor();
        workflow.setName("Order workflow");
        workflow.setResource(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/w1?version=1"));
        when(descriptors.readCurrentDescriptor("w1")).thenReturn(workflow);
        assertThrows(NotFoundException.class, () -> access.requireView("w1"));
    }

    @ParameterizedTest(name = "roles {0}, seesEverything {1}, EDIT {2} -> {3}")
    @CsvSource({"eddi-admin, true, false, true", "eddi-editor, false, true, true", "eddi-editor, false, false, false",
            "eddi-viewer, true, true, false", "eddi-user, true, true, false"})
    @DisplayName("quality follows the ratings rule exactly: admin or editor, and EDIT unless seeing everything; viewers never")
    void ratingsRule(String role, boolean seesEverything, boolean edit, boolean expected) {
        HealthAccess access = access(true, Set.of(role));
        when(guard.seesEverything()).thenReturn(seesEverything);
        when(guard.hasAccess("a1", AccessLevel.EDIT)).thenReturn(edit);
        assertEquals(expected, access.mayReadRatings("a1"));
    }

    @Test
    @DisplayName("marker tenants: default, plus the agent's space tenant; default alone when the descriptor cannot be read")
    void markerTenants() throws Exception {
        HealthAccess access = access(true, Set.of("eddi-viewer"));
        DocumentDescriptor inSpace = descriptor("6740aaaaaaaaaaaaaaaaaaa1", "Support");
        inSpace.setSpaceId("team:eng");
        when(descriptors.readCurrentDescriptor("a1")).thenReturn(inSpace);
        assertEquals(List.of("default", SpaceTenants.tenantFor("team:eng")), access.markerTenants("a1"));
        when(descriptors.readCurrentDescriptor("gone")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        assertEquals(List.of("default"), access.markerTenants("gone"));
    }

    @Test
    @DisplayName("with authorization off the role part admits everybody, as @RolesAllowed does")
    void authOff() {
        HealthAccess access = access(false, Set.of());
        when(guard.seesEverything()).thenReturn(true);
        assertEquals(true, access.mayReadRatings("a1"));
    }

    @Test
    @DisplayName("the portfolio keeps only agents the caller may VIEW, across pages")
    void viewableAgents() throws Exception {
        HealthAccess access = access(true, Set.of("eddi-viewer"));
        DocumentDescriptor visible = descriptor("6740aaaaaaaaaaaaaaaaaaa1", "Support");
        DocumentDescriptor hidden = descriptor("6740aaaaaaaaaaaaaaaaaaa2", "Secret");
        when(descriptors.readDescriptors(eq("ai.labs.agent"), eq(""), anyInt(), anyInt(), anyBoolean(), any()))
                .thenReturn(List.of(visible, hidden));
        when(guard.canAccess(visible, AccessLevel.VIEW)).thenReturn(true);
        when(guard.canAccess(hidden, AccessLevel.VIEW)).thenReturn(false);
        HealthAccess.ViewableAgents viewable = access.viewableAgents();
        assertEquals(List.of(new AgentRef("6740aaaaaaaaaaaaaaaaaaa1", "Support")), viewable.agents());
        assertFalse(viewable.truncated());
    }

    @Test
    @DisplayName("the portfolio looks at MAX_AGENTS agents exactly; truncated only when a viewable agent lies past the cap")
    void viewableAgentsCap() throws Exception {
        HealthAccess access = access(true, Set.of("eddi-viewer"));
        DocumentDescriptor hidden = descriptor("6740aaaaaaaaaaaaaaaaaaa2", "Secret");
        when(guard.canAccess(any(DocumentDescriptor.class), eq(AccessLevel.VIEW))).thenAnswer(inv -> inv.getArgument(0) != hidden);
        List<DocumentDescriptor> fullPage = new ArrayList<>();
        for (int i = 0; i < HealthAccess.PAGE; i++) {
            fullPage.add(descriptor("6740aaaaaaaaaaaaaaaaaaa1", "Support"));
        }
        int pagesAtCap = HealthAccess.MAX_AGENTS / HealthAccess.PAGE;

        // Exactly MAX_AGENTS viewable, then only an agent the caller may not view.
        when(descriptors.readDescriptors(eq("ai.labs.agent"), eq(""), anyInt(), anyInt(), anyBoolean(), any()))
                .thenAnswer(inv -> inv.getArgument(2, Integer.class) < pagesAtCap ? fullPage : List.of(hidden));
        HealthAccess.ViewableAgents atCap = access.viewableAgents();
        assertEquals(HealthAccess.MAX_AGENTS, atCap.agents().size());
        assertFalse(atCap.truncated());

        // One more viewable agent past the cap.
        when(descriptors.readDescriptors(eq("ai.labs.agent"), eq(""), anyInt(), anyInt(), anyBoolean(), any()))
                .thenAnswer(inv -> inv.getArgument(2, Integer.class) < pagesAtCap ? fullPage : List.of(hidden, fullPage.get(0)));
        HealthAccess.ViewableAgents past = access.viewableAgents();
        assertEquals(HealthAccess.MAX_AGENTS, past.agents().size());
        assertTrue(past.truncated());
    }
}
