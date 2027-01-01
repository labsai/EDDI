/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.secrets.VaultGrantChecker;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("which agents act with people's own accounts, and whether they may")
class PersonalAccountAgentsTest {

    private static final String AGENT = "0000000000000000000000a1";

    private final VaultGrantChecker references = mock(VaultGrantChecker.class);
    private final IConnectionStore connections = mock(IConnectionStore.class);
    private final CallerTokenChainPolicy policy = mock(CallerTokenChainPolicy.class);
    private PersonalAccountAgents agents;

    @BeforeEach
    void setUp() throws Exception {
        when(policy.isActive()).thenReturn(true);
        agents = new PersonalAccountAgents(references, connections, policy);
        when(references.referencedConnections(AGENT, 3)).thenReturn(new LinkedHashSet<>(List.of(new ConnectionReference("default", "crm"),
                new ConnectionReference("default", "personal-mail"), new ConnectionReference("default", "caller-key"),
                new ConnectionReference("default", "no-such"))));
        connection("crm", Binding.SERVICE);
        connection("personal-mail", Binding.PER_USER);
        connection("caller-key", Binding.CALLER_SUPPLIED);
    }

    private void connection(String name, Binding binding) throws Exception {
        var connection = new ConnectionConfiguration();
        connection.setName(name);
        connection.setBinding(binding);
        when(connections.readByName("default", name)).thenReturn(connection);
    }

    @Test
    @DisplayName("an agent that names personal-account connections in a version no author saved needs approval, and is told how")
    void needsApproval() {
        when(policy.personalAccountBlockers(AGENT, 3)).thenReturn(List.of("agent " + AGENT + " version 3 was saved without an author role"));

        PersonalAccountAgents.Assessment assessment = agents.assess(AGENT, 3);

        assertTrue(assessment.needsApproval());
        assertEquals(List.of("caller-key", "personal-mail"), assessment.connections(), "service and missing connections are not listed");
        assertEquals(1, assessment.notSavedByAnAuthor().size());
        assertTrue(assessment.message().contains("'caller-key', 'personal-mail'") && assessment.message().contains("administrator")
                && assessment.message().contains("/agentstore/agents/" + AGENT + "/personal-accounts/approval?version=3"), assessment.message());
    }

    @Test
    @DisplayName("one whose agent and workflows an author saved needs nothing, and neither does one that names only service connections")
    void nothingToApprove() throws Exception {
        when(policy.personalAccountBlockers(AGENT, 3)).thenReturn(List.of());
        PersonalAccountAgents.Assessment approved = agents.assess(AGENT, 3);
        assertFalse(approved.needsApproval());
        assertEquals(List.of("caller-key", "personal-mail"), approved.connections());
        assertNull(approved.message());

        connection("personal-mail", Binding.SERVICE);
        connection("caller-key", Binding.SERVICE);
        PersonalAccountAgents.Assessment serviceOnly = agents.assess(AGENT, 3);
        assertFalse(serviceOnly.needsApproval());
        assertEquals(List.of(), serviceOnly.connections());
    }

    @Test
    @DisplayName("an agent that also forwards the sign-in token is assessed as such, and the message says the approval covers it")
    void signInTokenIsNamed() {
        when(policy.personalAccountBlockers(AGENT, 3)).thenReturn(List.of("agent " + AGENT + " version 3 was saved without an author role"));
        assertFalse(agents.assess(AGENT, 3).alsoForwardsSignInToken());
        assertFalse(agents.assess(AGENT, 3).message().contains("sign-in token"));

        when(policy.forwardsCallerToken(AGENT, 3)).thenReturn(true);

        PersonalAccountAgents.Assessment assessment = agents.assess(AGENT, 3);
        assertTrue(assessment.alsoForwardsSignInToken());
        assertTrue(assessment.message().contains("sign-in token") && assessment.message().contains("same approval"), assessment.message());
    }

    @Test
    @DisplayName("saving a configuration that names such a connection warns a saver without an author role, and never refuses")
    void saveWarnsANonAuthor() {
        Object document = Map.of("headers", Map.of("Authorization", "${connection:personal-mail}"));
        when(references.referencedConnectionsOf(document)).thenReturn(new LinkedHashSet<>(List.of(new ConnectionReference("default", "crm"),
                new ConnectionReference("default", "personal-mail"))));
        when(policy.authorMark()).thenReturn(Boolean.FALSE);

        Response saved = agents.withSaveNotice(Response.ok().build(), document);

        assertEquals(200, saved.getStatus());
        assertEquals(PersonalAccountAgents.SAVED_NEEDS_APPROVAL, saved.getHeaderString("X-Eddi-Warnings"));
        String body = String.valueOf(saved.getEntity());
        assertTrue(body.contains("'personal-mail'") && body.contains("administrator") && !body.contains("crm"), body);
    }

    @Test
    @DisplayName("an author's save, a service connection, a failed save and an unreadable reference say nothing")
    void saveIsSilentOtherwise() {
        Object document = Map.of("x", "${connection:personal-mail}");
        when(references.referencedConnectionsOf(document))
                .thenReturn(new LinkedHashSet<>(List.of(new ConnectionReference("default", "personal-mail"))));
        when(policy.authorMark()).thenReturn(Boolean.TRUE);
        assertNull(agents.saveNotice(document));

        when(policy.authorMark()).thenReturn(Boolean.FALSE);
        assertEquals(400, agents.withSaveNotice(Response.status(400).build(), document).getStatus());
        assertNull(agents.withSaveNotice(Response.status(400).build(), document).getHeaderString("X-Eddi-Warnings"));

        Object service = Map.of("x", "${connection:crm}");
        when(references.referencedConnectionsOf(service)).thenReturn(new LinkedHashSet<>(List.of(new ConnectionReference("default", "crm"))));
        assertNull(agents.saveNotice(service));

        when(references.referencedConnectionsOf(document)).thenThrow(new VaultGrantChecker.UnverifiableReferencesException("variable x"));
        assertNull(agents.saveNotice(document));
    }

    @Test
    @DisplayName("nothing is judged while the author rule is inactive")
    void inactiveWithoutAuthorization() {
        when(policy.isActive()).thenReturn(false);

        assertFalse(agents.assess(AGENT, 3).needsApproval());
        verify(references, never()).referencedConnections(anyString(), anyInt());
    }
}
