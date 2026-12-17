/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.rest;

import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ConvergenceConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.ServiceJudgeConfig;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.parser.IParserStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.engine.security.spaces.SpaceTenants;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.VaultGrantChecker;
import io.quarkus.security.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A group's SERVICE judge resolves the vault references in its parameters with
 * the server's authority. Saving a group that names another space's secret
 * there is refused for a caller who is not a member of that space — checked
 * with the real reference scanner, so a reference nested in a phase's
 * convergence settings is found.
 */
@DisplayName("RestAgentGroupStore — space references in a group are the saver's to use")
class RestAgentGroupStoreSpaceReferenceTest {

    private static final String OWN_SPACE = "team:research";
    private static final String FOREIGN_SPACE = "team:finance";

    private IAgentGroupStore groupStore;
    private RestAgentGroupStore sut;

    @BeforeEach
    void setUp() {
        groupStore = mock(IAgentGroupStore.class);
        var accessGuard = mock(ResourceAccessGuard.class);
        var settings = mock(WorkspaceSettings.class);
        when(accessGuard.settings()).thenReturn(settings);
        when(settings.isEnforcing()).thenReturn(true);
        when(accessGuard.callerSpaces()).thenReturn(new CallerSpaces(Set.of("bob"), Set.of(OWN_SPACE), Set.of()));
        var variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString(), anyString())).thenAnswer(i -> i.getArgument(0));
        var checker = new VaultGrantChecker(mock(ISecretProvider.class), mock(IAgentStore.class),
                mock(IWorkflowStore.class), mock(ILlmStore.class), mock(IApiCallsStore.class),
                mock(IMcpCallsStore.class), mock(IRagStore.class), mock(IParserStore.class), mock(IConnectionStore.class), variables);
        sut = new RestAgentGroupStore(groupStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                mock(IGroupWorkspaceStore.class), mock(IScheduleStore.class), accessGuard);
        sut.spaceReferenceGuard = new SpaceReferenceGuard(checker, accessGuard);
    }

    private static AgentGroupConfiguration judgedWith(String apiKeyReference) {
        var judge = new ConvergenceConfig(true, 2, 0.8, "SERVICE", null,
                new ServiceJudgeConfig("openai", "gpt-4o-mini", Map.of("apiKey", apiKeyReference), null, null, null));
        var phase = new DiscussionPhase("Opinion", PhaseType.OPINION, "ALL", TurnOrder.PARALLEL, null, false, null, 1, false, judge, false,
                null, null);
        var config = new AgentGroupConfiguration();
        config.setName("G");
        config.setMembers(List.of(new GroupMember("a1", "Alice", 1, null)));
        config.setPhases(List.of(phase));
        return config;
    }

    @Test
    @DisplayName("a SERVICE judge naming another space's secret is refused, and nothing is stored")
    void foreignSecretInTheJudgeIsRefused() throws Exception {
        String foreign = SpaceTenants.tenantFor(FOREIGN_SPACE);

        var refused = assertThrows(ForbiddenException.class, () -> sut.createGroup(judgedWith("${vault:" + foreign + "/openai}")));

        assertTrue(refused.getMessage().contains(foreign), refused.getMessage());
        verify(groupStore, never()).create(any());
    }
}
