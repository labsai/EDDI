/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.Property.Scope;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.library.DocumentCardWriter;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.ILifecycleManager;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IPropertiesHandler;
import ai.labs.eddi.engine.runtime.IExecutableWorkflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-5a.3: {@code Conversation.init} loads the user's document library cards
 * into the conversation property {@code document_library} — apart from the
 * recalled memories, capped by the agent's {@code maxCardsRecalled}, and only
 * for a user who may have a library.
 */
@DisplayName("Conversation — document library cards at conversation start")
class ConversationDocumentCardRecallTest {

    private static final String USER = "user-1";
    private static final String AGENT = "agent-1";

    private ConversationMemory memory;
    private IUserMemoryStore store;
    private IPropertiesHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        memory = new ConversationMemory("aabbccddeeff112233445566", AGENT, 1, USER);
        store = mock(IUserMemoryStore.class);
        handler = mock(IPropertiesHandler.class);
        when(handler.getUserMemoryStore()).thenReturn(store);
        when(handler.isLibraryUser()).thenReturn(true);
        when(store.getVisibleEntries(any(), any(), any(), any(), anyInt())).thenReturn(List.of());
    }

    private static IExecutableWorkflow workflowRecalling(int cards) {
        IExecutableWorkflow workflow = mock(IExecutableWorkflow.class);
        when(workflow.documentCardsRecalled()).thenReturn(cards);
        when(workflow.getLifecycleManager()).thenReturn(mock(ILifecycleManager.class));
        return workflow;
    }

    private void start(int... cardsPerWorkflow) throws Exception {
        List<IExecutableWorkflow> workflows = new ArrayList<>();
        for (int cards : cardsPerWorkflow) {
            workflows.add(workflowRecalling(cards));
        }
        new Conversation(workflows, memory, handler, (IConversation.IConversationOutputRenderer) null).init(new LinkedHashMap<>());
    }

    private static UserMemoryEntry card(String slug, Visibility visibility, String agent, Instant at) {
        return new UserMemoryEntry("id-" + slug, USER, "doc:" + slug, Map.of("name", "mine/" + slug, "title", slug + ".pdf", "pages", 4),
                "document", visibility, agent, List.of(), null, false, 0, at, at);
    }

    private void storedCards(UserMemoryEntry... cards) throws Exception {
        when(store.getEntriesByCategory(USER, "document")).thenReturn(List.of(cards));
    }

    @Test
    @DisplayName("cards become one conversation-scoped list property, most recent first, never persisted")
    void shape() throws Exception {
        Instant t = Instant.parse("2026-12-01T10:00:00Z");
        storedCards(card("old", Visibility.global, null, t), card("new", Visibility.self, AGENT, t.plusSeconds(60)));

        start(5);

        Property property = memory.getConversationProperties().get(Conversation.KEY_DOCUMENT_LIBRARY);
        assertNotNull(property);
        assertEquals(Scope.conversation, property.getScope());
        assertEquals(
                List.of(Map.of("name", "mine/new", "title", "new.pdf", "pages", 4L), Map.of("name", "mine/old", "title", "old.pdf", "pages", 4L)),
                property.getValueList());
        verify(store, never()).upsert(any(UserMemoryEntry.class));
    }

    @Test
    @DisplayName("at most the largest maxCardsRecalled of the agent's workflows")
    void cap() throws Exception {
        Instant t = Instant.parse("2026-12-01T10:00:00Z");
        storedCards(card("a", Visibility.global, null, t), card("b", Visibility.global, null, t.plusSeconds(1)),
                card("c", Visibility.global, null, t.plusSeconds(2)), card("d", Visibility.global, null, t.plusSeconds(3)));

        start(0, 2, 1);

        assertEquals(2, memory.getConversationProperties().get(Conversation.KEY_DOCUMENT_LIBRARY).getValueList().size());
    }

    @Test
    @DisplayName("no workflow recalls cards: the cards are not even read")
    void notConfigured() throws Exception {
        start(0);
        verify(store, never()).getEntriesByCategory(anyString(), eq("document"));
        assertFalse(memory.getConversationProperties().containsKey(Conversation.KEY_DOCUMENT_LIBRARY));
    }

    @Test
    @DisplayName("a user who may not have a library (self-asserted) is shown no card")
    void selfAsserted() throws Exception {
        when(handler.isLibraryUser()).thenReturn(false);
        storedCards(card("a", Visibility.global, null, Instant.now()));

        start(5);

        verify(store, never()).getEntriesByCategory(anyString(), eq("document"));
        assertFalse(memory.getConversationProperties().containsKey(Conversation.KEY_DOCUMENT_LIBRARY));
    }

    @Test
    @DisplayName("another agent's self card is not shown")
    void otherAgentsSelfCard() throws Exception {
        storedCards(card("theirs", Visibility.self, "agent-2", Instant.now()));
        start(5);
        assertFalse(memory.getConversationProperties().containsKey(Conversation.KEY_DOCUMENT_LIBRARY));
    }

    @Test
    @DisplayName("the memory recall keeps its own window: maxRecallEntries is not reduced by cards")
    void recallWindowUntouched() throws Exception {
        storedCards(card("a", Visibility.global, null, Instant.now()));
        start(5);
        verify(store).getVisibleEntries(eq(USER), eq(AGENT), any(), any(), eq(50));
    }

    @Test
    @DisplayName("a long-term memory named document_library wins; the cards are not exposed")
    void occupant() throws Exception {
        var occupant = new UserMemoryEntry("id-x", USER, Conversation.KEY_DOCUMENT_LIBRARY, "mine", "fact", Visibility.self, AGENT, List.of(),
                null, false, 0, Instant.now(), Instant.now());
        when(store.getVisibleEntries(any(), any(), any(), any(), anyInt())).thenReturn(List.of(occupant));
        storedCards(card("a", Visibility.global, null, Instant.now()));

        start(5);

        Property property = memory.getConversationProperties().get(Conversation.KEY_DOCUMENT_LIBRARY);
        assertEquals(Scope.longTerm, property.getScope());
        assertEquals("mine", property.getValueString());
    }

    @Test
    @DisplayName("a card a mail-started conversation wrote is shown to a tainted conversation only")
    void taintedCard() throws Exception {
        Instant t = Instant.parse("2026-12-01T10:00:00Z");
        String ownerKey = LibraryIdentity.ownerKeyOf(USER);
        UserMemoryEntry mailed = DocumentCardWriter.card(USER, mailedDocument(ownerKey, null));
        storedCards(card("clean", Visibility.global, null, t), new UserMemoryEntry("id-mailed", USER, mailed.key(), mailed.value(), "document",
                Visibility.global, null, List.of(), null, false, 0, t.plusSeconds(60), t.plusSeconds(60)).withOrigin("email"));
        IAttachmentStore library = mock(IAttachmentStore.class);
        when(handler.getAttachmentStore()).thenReturn(library);
        when(library.pageOfLibrary(eq(ownerKey), isNull(), anyInt())).thenReturn(List.of(mailedDocument(ownerKey, null)));

        start(5);
        assertEquals(List.of("mine/clean"), names());

        memory = new ConversationMemory("aabbccddeeff112233445567", AGENT, 1, USER);
        memory.setOrigin("email");
        start(5);
        assertEquals(List.of("mine/mailed", "mine/clean"), names());

        when(library.pageOfLibrary(eq(ownerKey), isNull(), anyInt())).thenReturn(List.of(mailedDocument(ownerKey, t)));
        memory = new ConversationMemory("aabbccddeeff112233445568", AGENT, 1, USER);
        memory.setOrigin("email");
        start(1);
        assertEquals(List.of("mine/clean"), names(), "its document was removed: hidden, and no slot taken");
    }

    private static LibraryEntry mailedDocument(String ownerKey, Instant removedAt) {
        Instant t = Instant.parse("2026-12-01T10:00:00Z");
        return new LibraryEntry("6560a1b2c3d4e5f6a7b8c9d0", "mailed.pdf", "mailed", OwnerScope.USER, ownerKey, null, USER, "mailed.pdf",
                "application/pdf", 10, 4, t, t, removedAt, null);
    }

    private List<Object> names() {
        return memory.getConversationProperties().get(Conversation.KEY_DOCUMENT_LIBRARY).getValueList().stream()
                .map(card -> ((Map<?, ?>) card).get("name")).map(Object.class::cast).toList();
    }

    @Test
    @DisplayName("a failing card read costs the cards, not the conversation")
    void failureIsContained() throws Exception {
        when(store.getEntriesByCategory(USER, "document")).thenThrow(new IllegalStateException("down"));
        start(5);
        assertFalse(memory.getConversationProperties().containsKey(Conversation.KEY_DOCUMENT_LIBRARY));
    }

    @Test
    @DisplayName("a longTerm property named like a card is never persisted: the library owns doc: keys")
    void cardKeyPropertyIsNotPersisted() throws Exception {
        var conversation = new Conversation(List.<IExecutableWorkflow>of(), memory, handler, (IConversation.IConversationOutputRenderer) null);
        memory.getConversationProperties().put("doc:0123456789abcdef", new Property("doc:0123456789abcdef", "forged", Scope.longTerm));
        memory.getConversationProperties().put("color", new Property("color", "teal", Scope.longTerm));

        conversation.say("hello", new LinkedHashMap<>());
        // The long-term write waits for the turn's commit (the step runner runs it once
        // the turn is stored).
        var afterCommit = memory.takeAfterCommit();
        assertNotNull(afterCommit, "the write waits for the committer");
        afterCommit.run();

        verify(store, never()).upsert(argThat((UserMemoryEntry e) -> e.key().startsWith("doc:")));
        verify(store).upsert(argThat((UserMemoryEntry e) -> e.key().equals("color")));
    }
}
