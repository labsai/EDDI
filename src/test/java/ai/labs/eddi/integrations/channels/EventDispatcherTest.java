/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.internal.TurnNotStored;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.tenancy.QuotaAccountingUnavailableException;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.channels.EventDispatcher.AgentTurn;
import ai.labs.eddi.integrations.channels.EventDispatcher.Category;
import ai.labs.eddi.integrations.channels.EventDispatcher.Origin;
import ai.labs.eddi.integrations.channels.EventDispatcher.Outcome;
import ai.labs.eddi.integrations.channels.EventDispatcher.Refusal;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.quarkus.qute.Engine;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EventDispatcherTest {

    private static final String AGENT_ID = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String GROUP_ID = "bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String CONV_1 = "111111111111111111111111";
    private static final String CONV_2 = "222222222222222222222222";
    private static final String USER = "watch:i1";
    private static final String INTENT = "watch:i1:key";
    private static final Origin ORIGIN = new Origin("watch", "watchIntegration", "i1");
    private static final Map<String, Object> EVENT = Map.of("type", "item");

    private IConversationService conversationService;
    private IGroupConversationService groupService;
    private IUserConversationStore userConversationStore;
    private ITemplatingEngine templating;
    private EventDispatcher dispatcher;
    private final List<String> callbacks = new ArrayList<>();
    private final EventDispatcher.TurnCallback callback = new EventDispatcher.TurnCallback() {
        @Override
        public void onCompleted(String conversationId, SimpleConversationMemorySnapshot snapshot) {
            callbacks.add("completed " + conversationId);
        }

        @Override
        public void onNotStored(String conversationId, SimpleConversationMemorySnapshot snapshot) {
            callbacks.add("notStored " + conversationId);
        }

        @Override
        public void onSkipped(String conversationId, SimpleConversationMemorySnapshot snapshot) {
            callbacks.add("skipped " + conversationId);
        }
    };

    @BeforeEach
    void setUp() throws Exception {
        conversationService = mock(IConversationService.class);
        groupService = mock(IGroupConversationService.class);
        userConversationStore = mock(IUserConversationStore.class);
        templating = mock(ITemplatingEngine.class);
        dispatcher = new EventDispatcher(conversationService, groupService, userConversationStore, templating);
        when(conversationService.startConversation(any(), anyString(), anyString(), anyMap()))
                .thenReturn(new IConversationService.ConversationResult(CONV_1, URI.create("eddi://c/" + CONV_1)),
                        new IConversationService.ConversationResult(CONV_2, URI.create("eddi://c/" + CONV_2)));
    }

    private AgentTurn turn(String correlationIntent) {
        return new AgentTurn(AGENT_ID, USER, "hello", EVENT, ORIGIN, correlationIntent, callback);
    }

    private void sayThrows(Exception e) throws Exception {
        doThrow(e).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
    }

    private void sayAnswers(Consumer<IConversationService.ConversationResponseHandler> answer) throws Exception {
        doAnswer(inv -> {
            answer.accept(inv.getArgument(6));
            return null;
        }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Nested
    class AgentTurns {

        @Test
        @SuppressWarnings("unchecked")
        void acceptedTurnCarriesEventAndIntegrationContext() throws Exception {
            Outcome outcome = dispatcher.startAgentTurn(turn(null));

            assertTrue(outcome.accepted());
            assertEquals(CONV_1, outcome.conversationId());
            assertNull(outcome.groupConversationId());
            assertNull(outcome.cause());

            ArgumentCaptor<Map<String, Context>> start = ArgumentCaptor.forClass(Map.class);
            verify(conversationService).startConversation(eq(Deployment.Environment.production), eq(AGENT_ID), eq(USER), start.capture());
            assertEquals(List.of("watchIntegration"), List.copyOf(start.getValue().keySet()));
            assertEquals("i1", start.getValue().get("watchIntegration").getValue());

            ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(eq(CONV_1), any(), any(), any(), input.capture(), eq(false), any());
            assertEquals("hello", input.getValue().getInput());
            assertEquals(Context.ContextType.object, input.getValue().getContext().get("event").getType());
            assertEquals(EVENT, input.getValue().getContext().get("event").getValue());
            assertEquals("i1", input.getValue().getContext().get("watchIntegration").getValue());
        }

        @Test
        @SuppressWarnings("unchecked")
        void taintedOriginRidesOnTheStartAndTheTurn() throws Exception {
            var tainted = new AgentTurn(AGENT_ID, USER, "hello", EVENT,
                    new EventDispatcher.Origin("watch", "watchIntegration", "i1", TurnOrigin.FEED), null, turn(null).callback());

            assertTrue(dispatcher.startAgentTurn(tainted).accepted());

            ArgumentCaptor<Map<String, Context>> start = ArgumentCaptor.forClass(Map.class);
            verify(conversationService).startConversation(eq(Deployment.Environment.production), eq(AGENT_ID), eq(USER), start.capture());
            assertEquals(TurnOrigin.FEED, TurnOrigin.fromContext(start.getValue()));
            ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(eq(CONV_1), any(), any(), any(), input.capture(), eq(false), any());
            assertEquals(TurnOrigin.FEED, TurnOrigin.fromContext(input.getValue().getContext()));
        }

        @Test
        void agentNotDeployed() throws Exception {
            when(conversationService.startConversation(any(), anyString(), anyString(), anyMap()))
                    .thenThrow(new IConversationService.AgentNotReadyException("no"));
            assertRefused(dispatcher.startAgentTurn(turn(null)), Refusal.AGENT_NOT_DEPLOYED, Category.TEMPORARY);
            verify(conversationService, never()).endConversation(anyString(), anyString());
        }

        @Test
        void targetMissing() throws Exception {
            when(conversationService.startConversation(any(), anyString(), anyString(), anyMap()))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            assertRefused(dispatcher.startAgentTurn(turn(null)), Refusal.TARGET_UNAVAILABLE, Category.PERMANENT);
        }

        @Test
        void storeFailureIsUnexpected() throws Exception {
            var failure = new IResourceStore.ResourceStoreException("db");
            when(conversationService.startConversation(any(), anyString(), anyString(), anyMap())).thenThrow(failure);
            Outcome outcome = dispatcher.startAgentTurn(turn(null));
            assertRefused(outcome, Refusal.UNEXPECTED, Category.UNEXPECTED);
            assertNull(outcome.conversationId());
            assertSame(failure, outcome.cause());
        }

        @Test
        void refusedTurnEndsTheOrphanConversation() throws Exception {
            sayThrows(new QuotaExceededException("api calls"));
            Outcome outcome = dispatcher.startAgentTurn(turn(null));
            assertRefused(outcome, Refusal.QUOTA_EXCEEDED, Category.TEMPORARY);
            assertEquals(CONV_1, outcome.conversationId(), "its start may have cost something");
            verify(conversationService).endConversation(CONV_1, "system:watch-turn-refused");
        }

        @Test
        void failureToEndTheOrphanKeepsTheRefusal() throws Exception {
            sayThrows(new QuotaExceededException("api calls"));
            doThrow(new IllegalStateException("x")).when(conversationService).endConversation(anyString(), anyString());
            assertRefused(dispatcher.startAgentTurn(turn(null)), Refusal.QUOTA_EXCEEDED, Category.TEMPORARY);
        }

        @Test
        void refusalsOfTheTurnItself() throws Exception {
            assertSayRefusal(new RejectedExecutionException("shutting down"), Refusal.CAPACITY, Category.TEMPORARY);
            assertSayRefusal(new QuotaAccountingUnavailableException("store down"), Refusal.CAPACITY, Category.TEMPORARY);
            assertSayRefusal(new IConversationService.ConversationAwaitingApprovalException("paused"), Refusal.AWAITING_APPROVAL,
                    Category.TEMPORARY);
            assertSayRefusal(new IConversationService.InputTooLargeException(10, 5), Refusal.INPUT_TOO_LARGE, Category.PERMANENT);
            assertSayRefusal(new ProcessingRestrictedException("restricted"), Refusal.PROCESSING_RESTRICTED, Category.PERMANENT);
            assertSayRefusal(new IllegalStateException("boom"), Refusal.UNEXPECTED, Category.UNEXPECTED);
        }

        private void assertSayRefusal(Exception e, Refusal refusal, Category category) throws Exception {
            sayThrows(e);
            Outcome outcome = dispatcher.startAgentTurn(turn(null));
            assertRefused(outcome, refusal, category);
            assertSame(e, outcome.cause());
        }
    }

    @Nested
    class CorrelatedTurns {

        private UserConversation mapped(String conversationId) {
            return new UserConversation(INTENT, USER, Deployment.Environment.production, AGENT_ID, conversationId);
        }

        @Test
        void liveConversationIsReused() throws Exception {
            when(userConversationStore.readUserConversation(INTENT, USER)).thenReturn(mapped(CONV_2));
            when(conversationService.getConversationState(CONV_2)).thenReturn(ConversationState.READY);
            assertEquals(CONV_2, dispatcher.startAgentTurn(turn(INTENT)).conversationId());
            verify(conversationService, never()).startConversation(any(), anyString(), anyString(), anyMap());
        }

        @Test
        void endedConversationIsReplaced() throws Exception {
            when(userConversationStore.readUserConversation(INTENT, USER)).thenReturn(mapped(CONV_2), (UserConversation) null);
            when(conversationService.getConversationState(CONV_2)).thenReturn(ConversationState.ENDED);
            assertEquals(CONV_1, dispatcher.startAgentTurn(turn(INTENT)).conversationId());
            verify(userConversationStore).deleteUserConversationIfMatches(INTENT, USER, CONV_2);
            verify(userConversationStore).createUserConversation(any());
        }

        @Test
        void conversationEndedBeforeTheTurnIsReplacedOnce() throws Exception {
            when(userConversationStore.readUserConversation(INTENT, USER)).thenReturn(mapped(CONV_2), (UserConversation) null);
            when(conversationService.getConversationState(CONV_2)).thenReturn(ConversationState.READY);
            doThrow(new IConversationService.ConversationEndedException("ended")).when(conversationService)
                    .say(eq(CONV_2), any(), any(), any(), any(), anyBoolean(), any());
            assertEquals(CONV_1, dispatcher.startAgentTurn(turn(INTENT)).conversationId());
            verify(conversationService, times(1)).say(eq(CONV_1), any(), any(), any(), any(), anyBoolean(), any());
        }

        @Test
        void lostCreateRaceUsesTheStoredConversation() throws Exception {
            when(userConversationStore.readUserConversation(INTENT, USER)).thenReturn(null, mapped(CONV_2));
            doThrow(new IResourceStore.ResourceAlreadyExistsException("race")).when(userConversationStore).createUserConversation(any());
            assertEquals(CONV_2, dispatcher.startAgentTurn(turn(INTENT)).conversationId());
            verify(conversationService).endConversation(CONV_1, "system:lost-create-race");
        }

        @Test
        void refusedTurnKeepsTheCorrelatedConversation() throws Exception {
            sayThrows(new QuotaExceededException("api calls"));
            assertRefused(dispatcher.startAgentTurn(turn(INTENT)), Refusal.QUOTA_EXCEEDED, Category.TEMPORARY);
            verify(conversationService, never()).endConversation(anyString(), anyString());
        }
    }

    @Nested
    class Callbacks {

        @Test
        void completed() throws Exception {
            sayAnswers(handler -> handler.onComplete(new SimpleConversationMemorySnapshot()));
            dispatcher.startAgentTurn(turn(null));
            assertEquals(List.of("completed " + CONV_1), callbacks);
        }

        @Test
        void completedWithoutSnapshot() throws Exception {
            sayAnswers(handler -> handler.onComplete(null));
            dispatcher.startAgentTurn(turn(null));
            assertEquals(List.of("completed " + CONV_1), callbacks);
        }

        @Test
        void notStored() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setError(new TurnError(TurnNotStored.ERROR_CODE, true, null, "not stored", null, null, "conflict"));
            sayAnswers(handler -> handler.onComplete(snapshot));
            dispatcher.startAgentTurn(turn(null));
            assertEquals(List.of("notStored " + CONV_1), callbacks);
        }

        @Test
        void skipped() throws Exception {
            sayAnswers(handler -> handler.onSkipped(new SimpleConversationMemorySnapshot()));
            dispatcher.startAgentTurn(turn(null));
            assertEquals(List.of("skipped " + CONV_1), callbacks);
        }
    }

    @Nested
    class GroupDiscussions {

        @Test
        void accepted() throws Exception {
            var gc = new GroupConversation();
            gc.setId(CONV_2);
            when(groupService.startAndDiscussAsync(eq(GROUP_ID), eq("why?"), eq(USER), isNull())).thenReturn(gc);
            Outcome outcome = dispatcher.startGroupDiscussion(GROUP_ID, "why?", USER);
            assertTrue(outcome.accepted());
            assertEquals(CONV_2, outcome.groupConversationId());
            assertNull(outcome.conversationId());
        }

        @Test
        void taintIsBoundWhileTheDiscussionIsCreated() throws Exception {
            var bound = new ArrayList<String>();
            when(groupService.startAndDiscussAsync(eq(GROUP_ID), eq("why?"), eq(USER), isNull())).thenAnswer(invocation -> {
                bound.add(TurnOrigin.current());
                var gc = new GroupConversation();
                gc.setId(CONV_2);
                return gc;
            });

            assertTrue(dispatcher.startGroupDiscussion(GROUP_ID, "why?", USER, TurnOrigin.FEED).accepted());
            assertTrue(dispatcher.startGroupDiscussion(GROUP_ID, "why?", USER).accepted());

            assertEquals(Arrays.asList(TurnOrigin.FEED, null), bound, "webhooks stay untainted, and the binding ends with the call");
        }

        @Test
        void refused() throws Exception {
            assertGroupRefusal(new IGroupConversationService.GroupDiscussionException("no phases"), Refusal.TARGET_UNAVAILABLE);
            assertGroupRefusal(new IResourceStore.ResourceNotFoundException("gone"), Refusal.TARGET_UNAVAILABLE);
            assertGroupRefusal(new QuotaExceededException("q"), Refusal.QUOTA_EXCEEDED);
            assertGroupRefusal(new RejectedExecutionException("shutting down"), Refusal.CAPACITY);
            assertGroupRefusal(new IResourceStore.ResourceStoreException("db"), Refusal.UNEXPECTED);
        }

        private void assertGroupRefusal(Exception e, Refusal refusal) throws Exception {
            var group = mock(IGroupConversationService.class);
            when(group.startAndDiscussAsync(anyString(), anyString(), anyString(), isNull())).thenThrow(e);
            Outcome outcome = new EventDispatcher(conversationService, group, userConversationStore, templating)
                    .startGroupDiscussion(GROUP_ID, "why?", USER);
            assertRefused(outcome, refusal, refusal.category());
            assertSame(e, outcome.cause());
        }
    }

    @Nested
    class Rendering {

        private final List<Exception> failures = new ArrayList<>();

        private String render(String template) {
            return dispatcher.renderInput(template, EVENT, "fallback", failures::add);
        }

        @Test
        @DisplayName("the input template of docs/source-watch.md gives a group the delivery id and the summaries")
        void documentedWatchTemplateForAGroup() {
            var real = new EventDispatcher(conversationService, groupService, userConversationStore,
                    new TemplatingEngine(Engine.builder().addDefaults().build()));
            String template = """
                    Delivery {event.id}
                    {#for item in event.data.items}
                    - {item.title} {item.url}
                    {item.summary}
                    {/for}""";
            Map<String, Object> event = Map.of("id", "d-1", "data",
                    Map.of("items", List.of(Map.of("title", "Budget", "url", "https://example.org/b", "summary", "Passed."))));

            String input = real.renderInput(template, event, "fallback", failures::add);

            assertTrue(failures.isEmpty(), failures.toString());
            assertEquals("Delivery d-1\n- Budget https://example.org/b\nPassed.", input.strip());
        }

        @Test
        void noTemplateGivesTheFallback() {
            assertEquals("fallback", render(null));
        }

        @Test
        void templateIsRenderedWithTheEventAsItsOnlyData() throws Exception {
            when(templating.processTemplate("t", Map.of("event", EVENT), ITemplatingEngine.TemplateMode.TEXT)).thenReturn("out");
            assertEquals("out", render("t"));
        }

        @Test
        void blankResultGivesTheFallback() throws Exception {
            when(templating.processTemplate(anyString(), anyMap(), any())).thenReturn("  ");
            assertEquals("fallback", render("t"));
            assertTrue(failures.isEmpty());
        }

        @Test
        void failureIsReportedAndGivesTheFallback() throws Exception {
            var failure = new ITemplatingEngine.TemplateEngineException("bad", new RuntimeException());
            when(templating.processTemplate(anyString(), anyMap(), any())).thenThrow(failure);
            assertEquals("fallback", render("t"));
            assertEquals(List.of(failure), failures);
        }
    }

    private static void assertRefused(Outcome outcome, Refusal refusal, Category category) {
        assertFalse(outcome.accepted());
        assertEquals(refusal, outcome.refusal());
        assertEquals(category, outcome.refusal().category());
        assertNull(outcome.groupConversationId());
    }
}
