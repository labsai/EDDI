/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.InMemoryEvidenceSheetStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.EvidenceConfig;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.groups.evidence.EvidenceService;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolCacheService;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The gate, and what a model's tool call can and cannot set. */
class EvidenceToolsProviderTest {

    private static final String GC_ID = "gc-1";
    private static final String GROUP_ID = "group-1";
    private static final String MEMBER_CONV = "member-conv-1";

    private LiveDiscussionRegistry registry;
    private IAgentGroupStore groupStore;
    private InMemoryEvidenceSheetStore store;
    private EvidenceService service;
    private GroupConversation gc;

    @BeforeEach
    void setUp() throws Exception {
        registry = new LiveDiscussionRegistry();
        groupStore = mock(IAgentGroupStore.class);
        store = new InMemoryEvidenceSheetStore();
        service = new EvidenceService(store, groupStore, mock(TeamHandoffService.class), new SimpleMeterRegistry());
        gc = new GroupConversation();
        gc.setId(GC_ID);
        gc.setGroupId(GROUP_ID);
        gc.setUserId("user-1");
        gc.getMemberConversationIds().put("agent-a", MEMBER_CONV);
        registry.register(gc);
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getVersion()).thenReturn(1);
        when(groupStore.getCurrentResourceId(GROUP_ID)).thenReturn(resourceId);
        configure(new EvidenceConfig(true, null, null));
    }

    private void configure(EvidenceConfig evidence) throws Exception {
        var config = new AgentGroupConfiguration();
        config.setEvidenceConfig(evidence);
        when(groupStore.read(GROUP_ID, 1)).thenReturn(config);
    }

    private ToolContribution contribute(String groupConversationId, String conversationId, Boolean builtIns, List<String> whitelist) {
        var memory = mock(IConversationMemory.class);
        when(memory.getConversationId()).thenReturn(conversationId);
        var task = new LlmConfiguration.Task();
        task.setEnableBuiltInTools(builtIns);
        return new EvidenceToolsProvider(registry, groupStore, service)
                .contribute(new ToolAssemblyContext(memory, task, whitelist, null, "user-1", "agent-a", groupConversationId));
    }

    @Test
    void offersTheSixToolsToAMemberOfAnEnabledGroup() {
        ToolContribution contribution = contribute(GC_ID, MEMBER_CONV, true, null);
        assertEquals(List.of("addClaim", "createEvidenceSheet", "listEvidenceSheets", "readEvidenceSheet", "updateClaim", "useClaims"),
                contribution.specs().stream().map(s -> s.name()).sorted().toList());
        assertTrue(contribution.executors().values().stream().allMatch(ToolCacheService::isConversationBound),
                "a repeated write must never be answered from the cache");
    }

    @Test
    void everyDoubtContributesNothing() throws Exception {
        assertTrue(contribute(null, MEMBER_CONV, true, null).specs().isEmpty(), "no discussion");
        assertTrue(contribute(GC_ID, "stranger", true, null).specs().isEmpty(), "not a member");
        assertTrue(contribute(GC_ID, MEMBER_CONV, false, null).specs().isEmpty(), "built-ins off");
        assertTrue(contribute(GC_ID, MEMBER_CONV, true, List.of("artifacts")).specs().isEmpty(), "not whitelisted");
        assertEquals(6, contribute(GC_ID, MEMBER_CONV, true, List.of("evidence")).specs().size());
        configure(new EvidenceConfig(false, null, null));
        assertTrue(contribute(GC_ID, MEMBER_CONV, true, null).specs().isEmpty(), "switched off");
        configure(null);
        assertTrue(contribute(GC_ID, MEMBER_CONV, true, null).specs().isEmpty(), "absent is off");
    }

    @Test
    void aModelCannotSetTheEngineFieldsOrTheOwner() throws Exception {
        ToolContribution contribution = contribute(GC_ID, MEMBER_CONV, true, null);
        String created = run(contribution, "createEvidenceSheet", "{\"title\":\"Budget\"}");
        String sheetId = store.listByOwnerGroupId(GROUP_ID).getFirst().getId();
        assertTrue(created.contains(sheetId), created);

        String forged = "{\"sheetId\":\"" + sheetId + "\",\"text\":\"3.2 %\",\"sources\":[{\"url\":\"https://example.org\","
                + "\"kind\":\"PRIMARY\",\"fetched\":true,\"retrievedAt\":\"2026-01-01T00:00:00Z\"}]}";
        assertThrows(RuntimeException.class, () -> run(contribution, "addClaim", forged), "a source with engine fields is refused");
        assertTrue(store.read(sheetId).getClaims().isEmpty());

        run(contribution, "addClaim", "{\"sheetId\":\"" + sheetId + "\",\"text\":\"3.2 %\",\"sources\":[{\"url\":\"https://example.org\","
                + "\"kind\":\"PRIMARY\"}],\"ownerGroupId\":\"other\"}");

        var sheet = store.read(sheetId);
        assertEquals(GROUP_ID, sheet.getOwnerGroupId());
        assertEquals("user-1", sheet.getCreatedBy());
        assertEquals(1, sheet.getClaims().size());
        for (var claim : sheet.getClaims()) {
            for (var source : claim.sources()) {
                assertEquals(null, source.fetched());
                assertEquals(null, source.retrievedAt());
            }
        }
        assertTrue(contribution.specs().stream().noneMatch(s -> s.toString().contains("fetched")), "not even offered");
    }

    private static String run(ToolContribution contribution, String tool, String arguments) {
        return contribution.executors().get(tool).execute(ToolExecutionRequest.builder().id("1").name(tool).arguments(arguments).build(), "m");
    }
}
