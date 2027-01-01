/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DocumentSplitConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.groups.model.SharedTaskList.ChapterTask;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.internal.groups.ChapterSummaryCache;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.modules.llm.impl.AgentModelPrices;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * WP 3.3 at the service: a {@code merge.strategy: CONCATENATE} SYNTHESIS is
 * dispatched to the engine's concatenation and settles as the answer with no
 * model call, and the {@code SUMMARY} cache learns each member's producer.
 */
@DisplayName("GroupConversationService — documentSplit merge and SUMMARY cache producer")
class GroupConversationServiceDocumentMergeTest {

    private IConversationService conversationService;
    private IAgentFactory agentFactory;
    private GroupConversationService service;

    @BeforeEach
    void setUp() {
        conversationService = mock(IConversationService.class);
        agentFactory = mock(IAgentFactory.class);
        service = new GroupConversationService(mock(IAgentGroupStore.class), mock(IGroupConversationStore.class), conversationService,
                agentFactory, mock(ITemplatingEngine.class), mock(IJsonSerialization.class), new SimpleMeterRegistry(),
                mock(AgentSigningService.class), mock(IAgentStore.class), mock(IScheduleStore.class), null, new CallerIdentityContext(null, null),
                "default", 3);
    }

    /** Two completed chapters, filed out of document order (u2 first). */
    private static GroupConversation discussionWithChapters() {
        var list = new SharedTaskList();
        for (String[] t : new String[][]{{"t2", "u2 — Risks", "Risks summary"}, {"t1", "u1 — Intro", "Intro summary"}}) {
            list.addTask(new TaskItem(t[0], t[1], "Summarize", TaskStatus.ASSIGNED, "a", "A", List.of(), null, null, false, 0, Instant.now(), null,
                    null, null));
            list.startTask(t[0]);
            list.completeTask(t[0], t[2]);
        }
        int batch = list.nextChapterBatch();
        list.markChapter("t1", ChapterTask.filed(batch, 0, "u1", "Intro", "1-4", "0123456789abcdef"));
        list.markChapter("t2", ChapterTask.filed(batch, 1, "u2", "Risks", "5-8", "0123456789abcdef"));

        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        gc.setUserId("user-1");
        gc.setState(GroupConversationState.IN_PROGRESS);
        gc.setTaskList(list);
        return gc;
    }

    private static AgentGroupConfiguration concatenatingGroup() {
        var config = new AgentGroupConfiguration();
        config.setModeratorAgentId("mod");
        config.setMembers(new ArrayList<>(List.of(new GroupMember("mod", "Moderator", 0, null), new GroupMember("a", "A", 1, null))));
        config.setDocumentSplit(new DocumentSplitConfig(true, null, null, null, null, null, null,
                new DocumentSplitConfig.Merge("CONCATENATE", null), null, null, null));
        config.setRecordDissents(true);
        return config;
    }

    @Test
    @DisplayName("CONCATENATE: the chapters in document order are the answer, and no member or model is called")
    void concatenate_isTheAnswer_withNoModelCall() throws Exception {
        var phases = List.of(new DiscussionPhase("Synthesis", PhaseType.SYNTHESIS, "MODERATOR", TurnOrder.SEQUENTIAL, ContextScope.FULL, false,
                null, 1));

        var result = service.executeDiscussion(discussionWithChapters(), concatenatingGroup(), phases, "Summarize the report", null, 0);

        String answer = result.getSynthesizedAnswer();
        assertNotNull(answer, "the concatenation is the discussion's answer");
        int u1 = answer.indexOf("[u1 'Intro', p.1–4]\nIntro summary");
        int u2 = answer.indexOf("[u2 'Risks', p.5–8]\nRisks summary");
        assertTrue(u1 >= 0 && u2 > u1, "the chapters in document order:\n" + answer);
        assertEquals(1, result.getTranscript().stream().filter(e -> e.type() == TranscriptEntryType.SYNTHESIS).count(),
                "one engine synthesis, and no dissent round");
        assertEquals("system", result.getTranscript().stream().filter(e -> e.type() == TranscriptEntryType.SYNTHESIS).findFirst().orElseThrow()
                .speakerAgentId());
        verifyNoInteractions(conversationService, agentFactory);
    }

    @SuppressWarnings("unchecked")
    private void prices(String agentId, int version, String pricingModel) {
        var instance = (Instance<AgentModelPrices>) mock(Instance.class);
        var prices = mock(AgentModelPrices.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(prices);
        when(prices.of(agentId, version)).thenReturn(Optional.of(new AgentModelPrices.Prices(null, pricingModel)));
        service.agentModelPrices = instance;
    }

    @Test
    @DisplayName("the producer of a member's turns is its latest ready version and <type>/<model>")
    void memberProducer_versionAndModel() throws Exception {
        var agent = mock(IAgent.class);
        when(agent.getAgentVersion()).thenReturn(4);
        when(agentFactory.getLatestReadyAgent(any(), eq("a"))).thenReturn(agent);
        prices("a", 4, "openai/gpt-4o");

        assertEquals(Optional.of(new ChapterSummaryCache.Producer(4, "openai/gpt-4o")), service.memberProducer("a"));
    }

    @Test
    @DisplayName("an undeployed member, an unknown model or no price lookup has no producer, so nothing is cached")
    void memberProducer_unknown_isEmpty() throws Exception {
        assertEquals(Optional.empty(), service.memberProducer("a"), "no price lookup wired");

        prices("a", 4, "openai/gpt-4o");
        assertEquals(Optional.empty(), service.memberProducer("a"), "the member is not deployed");

        var agent = mock(IAgent.class);
        when(agent.getAgentVersion()).thenReturn(4);
        when(agentFactory.getLatestReadyAgent(any(), eq("a"))).thenReturn(agent);
        prices("a", 4, "  ");
        assertEquals(Optional.empty(), service.memberProducer("a"), "a blank model");
    }
}
