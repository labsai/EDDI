/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.library.DocumentCardWriter;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.hitl.tools.ClearedToolCalls;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolCacheService;
import ai.labs.eddi.modules.llm.tools.impl.LibrarySaveTool;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTools;
import ai.labs.eddi.modules.llm.tools.impl.TeamRunLibraryTools;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * WP-5a.2, I2 / I8 / B7: the library tools exist only when the task's
 * {@code library.enabled} is on and the conversation's user is verified — in
 * any conversation, with or without files — decided without a single store
 * call.
 */
@DisplayName("LibraryToolsProvider — the gate")
class LibraryToolsProviderGateTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";
    private static final List<String> ALL = List.of("listLibraryDocuments", "openLibraryDocument", "removeFromLibrary", "saveToLibrary");
    private static final List<String> NO_SAVE = List.of("listLibraryDocuments", "openLibraryDocument", "removeFromLibrary");

    private IAttachmentStore store;
    private ConversationMemory memory;

    @BeforeEach
    void setUp() {
        store = mock(IAttachmentStore.class);
        memory = new ConversationMemory(CONV, AGENT, 1, "alice");
        memory.setResolutionProvenance(Provenance.VERIFIED);
    }

    private LibraryToolsProvider provider(DocumentSettings settings) {
        return new LibraryToolsProvider(store, new DocumentLibraryService(store, new SimpleMeterRegistry()), settings);
    }

    private static LlmConfiguration.Task task(Boolean enabled, String promote, List<String> scopes) {
        var task = new LlmConfiguration.Task();
        task.setId("t");
        var documents = new DocumentsConfig();
        var library = new DocumentsConfig.Library();
        library.setEnabled(enabled);
        library.setPromote(promote);
        library.setScopes(scopes);
        documents.setLibrary(library);
        task.setDocuments(documents);
        return task;
    }

    private List<String> toolNames(LibraryToolsProvider provider, LlmConfiguration.Task task) {
        ToolContribution contribution = provider.contribute(new ToolAssemblyContext(memory, task, null, null, "alice", AGENT, null));
        return contribution.specs().stream().map(ToolSpecification::name).sorted().toList();
    }

    @Test
    @DisplayName("enabled, verified, no file in the conversation: all four tools, under the built-in source tag, without the store")
    void enabledVerifiedNoFiles() {
        ToolContribution contribution = provider(DocumentSettings.none())
                .contribute(new ToolAssemblyContext(memory, task(true, null, null), null, null, "alice", AGENT, null));

        assertEquals(ALL, contribution.specs().stream().map(ToolSpecification::name).sorted().toList());
        assertTrue(contribution.toolSources().values().stream().allMatch("builtin"::equals), contribution.toolSources().toString());
        ToolSpecification save = contribution.specs().stream().filter(s -> s.name().equals("saveToLibrary")).findFirst().orElseThrow();
        assertEquals(List.of("file", "scope", "title"), new ArrayList<>(save.parameters().properties().keySet()));
        assertEquals(List.of("file"), save.parameters().required(), "no user, conversation or reference argument");
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("a self-asserted user gets no library tool at all — nor does a conversation without provenance")
    void selfAsserted() {
        memory.setResolutionProvenance(Provenance.SELF_ASSERTED);
        assertEquals(List.of(), toolNames(provider(DocumentSettings.none()), task(true, null, null)));
        memory.setResolutionProvenance(null);
        assertEquals(List.of(), toolNames(provider(DocumentSettings.none()), task(true, null, null)));
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("a verified memory without a user id gets none either")
    void noUser() {
        memory = new ConversationMemory(CONV, AGENT, 1, null);
        memory.setResolutionProvenance(Provenance.VERIFIED);
        assertEquals(List.of(), toolNames(provider(DocumentSettings.none()), task(true, null, null)));
    }

    @Test
    @DisplayName("library absent, disabled or the documents block absent: no tools")
    void disabled() {
        var noDocuments = new LlmConfiguration.Task();
        for (LlmConfiguration.Task task : List.of(task(false, null, null), task(null, null, null), noDocuments)) {
            assertEquals(List.of(), toolNames(provider(DocumentSettings.none()), task));
        }
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("the operator default enables the library for agents that leave the key unset")
    void operatorDefault() {
        var settings = DocumentSettings.of(Map.of("library.enabled", "true"), null);
        assertEquals(ALL, toolNames(provider(settings), new LlmConfiguration.Task()));
    }

    @Test
    @DisplayName("promote NEVER: no saveToLibrary, the rest stays")
    void promoteNever() {
        assertEquals(NO_SAVE, toolNames(provider(DocumentSettings.none()), task(true, "NEVER", null)));
    }

    @Test
    @DisplayName("no store or no library service: no tools")
    void noCollaborators() {
        List<Object> tools = new ArrayList<>();
        new LibraryToolsProvider(null, new DocumentLibraryService(store, null), DocumentSettings.none())
                .addLibraryToolsIfEnabled(tools, task(true, null, null), memory);
        new LibraryToolsProvider(store, null, DocumentSettings.none()).addLibraryToolsIfEnabled(tools, task(true, null, null), memory);
        new LibraryToolsProvider(store, new DocumentLibraryService((IAttachmentStore) null, null), DocumentSettings.none())
                .addLibraryToolsIfEnabled(tools, task(true, null, null), memory);
        assertTrue(tools.isEmpty());
    }

    @Test
    @DisplayName("built per turn: never served from the tool result cache")
    void conversationBound() {
        assertTrue(ToolCacheService.isConversationBound(LibraryTools.class));
        assertTrue(ToolCacheService.isConversationBound(LibrarySaveTool.class));
        assertTrue(ToolCacheService.isConversationBound(TeamRunLibraryTools.class));
    }

    @Test
    @DisplayName("requireApproval [\"removeFromLibrary\"] or builtin:removeFromLibrary gates removals; listing stays ungated")
    void removalIsApprovable() {
        ToolContribution contribution = provider(DocumentSettings.none())
                .contribute(new ToolAssemblyContext(memory, task(true, null, null), null, null, "alice", AGENT, null));
        var gate = new ToolApprovalGate();
        for (String pattern : List.of("removeFromLibrary", "builtin:removeFromLibrary")) {
            var cfg = new ToolApprovalsConfig();
            cfg.setRequireApproval(List.of(pattern));
            var result = gate.classify(List.of(call("1", "removeFromLibrary"), call("2", "listLibraryDocuments")),
                    contribution.toolSources(), cfg, ClearedToolCalls.none());
            assertEquals(List.of("removeFromLibrary"), result.gated().stream().map(ToolExecutionRequest::name).toList(), pattern);
            assertEquals(List.of("listLibraryDocuments"), result.allowed().stream().map(ToolExecutionRequest::name).toList(), pattern);
        }
    }

    @Test
    @DisplayName("the memory cards the tools write carry a mail-started conversation's taint, computed at assembly")
    void cardsCarryTheConversationsTaint() throws Exception {
        String file = "6560a1b2c3d4e5f6a7b8c9d0";
        var files = new InMemoryAttachmentStore().put(file, "book.pdf", "application/pdf", 1200, CONV);
        var memories = mock(IUserMemoryStore.class);
        var provider = new LibraryToolsProvider(files,
                new DocumentLibraryService(files, new SimpleMeterRegistry(), new DocumentCardWriter(memories)), DocumentSettings.none());
        memory.setOrigin("email");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment("application/pdf", "book.pdf", 1, file))));
        ToolContribution contribution = provider
                .contribute(new ToolAssemblyContext(memory, task(true, "TOOL", List.of("self", "global")), null, null, "alice", AGENT, null));

        String saved = contribution.executors().get("saveToLibrary").execute(ToolExecutionRequest.builder().id("1").name("saveToLibrary")
                .arguments("{\"file\":\"book.pdf\",\"scope\":\"global\",\"title\":\"Board book\"}").build(), null);
        assertTrue(saved.startsWith("Saved"), saved);
        String opened = contribution.executors().get("openLibraryDocument").execute(
                ToolExecutionRequest.builder().id("2").name("openLibraryDocument").arguments("{\"name\":\"mine/board-book\"}").build(), null);
        assertTrue(opened.startsWith("Opened"), opened);

        var written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(memories, atLeastOnce()).upsert(written.capture());
        assertEquals(2, written.getAllValues().size(), "saved, then rewritten by the open");
        assertTrue(written.getAllValues().stream().allMatch(card -> "email".equals(card.origin())), written.getAllValues().toString());
    }

    private static ToolExecutionRequest call(String id, String name) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments("{\"name\":\"mine/x\"}").build();
    }
}
