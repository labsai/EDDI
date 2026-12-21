/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ConverseWithAgentAndFilesTool;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.DocumentTools;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * WP-2a.6, end to end with fakes: agent A, whose task cuts PDFs with split X,
 * reads and hands {@code book.pdf#u3} to agent B, whose conversation resolves
 * parts with split Y. B receives <em>A's</em> pages: unit ids are labels of one
 * split, pages are authoritative. Everything A uses — the describe and read
 * tools and {@code converseWithAgent}'s share policy — is assembled by the
 * providers from one {@code documents} block, so they agree on what {@code u3}
 * is.
 */
@DisplayName("A chapter handed to a delegate with another split arrives as the sender's pages")
class DocumentUnitDelegationTest {

    private static final String A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String B = "bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String BOOK = "0123456789abcdef01234567";

    /** A's split: two-page windows. */
    private static final SplitConfig X = new SplitConfig(SplitStrategy.PAGES, 2, 12_000, 0, 60);
    /** B's split at intake: the deployment's (the outline). */
    private static final SplitConfig Y = SplitConfig.defaults();

    private IConversationService conversationService;
    private InMemoryAttachmentStore store;
    private DocumentStructureService structure;
    private ConversationMemory memory;

    @BeforeEach
    void setUp() throws Exception {
        conversationService = mock(IConversationService.class);
        lenient().when(conversationService.startConversation(any(), anyString(), any(), any())).thenReturn(new ConversationResult(B, null));
        lenient().doAnswer(invocation -> {
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        store = new InMemoryAttachmentStore().put(BOOK, "book.pdf", "application/pdf", PdfFixtures.outlined(4, 3), A);
        structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        memory = new ConversationMemory(A, "agent-a", 1, "user-1");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "book.pdf", 1_000, BOOK))));
    }

    /** A's documents block: tools on, two-page units, delegation sharing on. */
    private static LlmConfiguration.Task taskOfA() {
        var split = new DocumentsConfig.Split();
        split.setStrategy("PAGES");
        split.setPagesPerUnit(2);
        split.setMinUnitTokens(0);
        var sharing = new DocumentsConfig.Sharing();
        sharing.setDelegation(true);
        var documents = new DocumentsConfig();
        documents.setStructure("ON_DEMAND");
        documents.setSplit(split);
        documents.setSharing(sharing);
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setDocuments(documents);
        return task;
    }

    private DocumentTools documentToolsOfA(LlmConfiguration.Task task) {
        List<Object> tools = new ArrayList<>();
        new DocumentToolsProvider(store, structure, new AttachmentTextExtractor(50_000), DocumentSettings.none())
                .addDocumentToolsIfEnabled(tools, task, memory);
        // the document tools, and exportTable (WP-8.3) beside them
        assertEquals(2, tools.size(), tools.toString());
        return (DocumentTools) tools.get(0);
    }

    private ConverseWithAgentAndFilesTool converseOfA(LlmConfiguration.Task task) {
        var sharing = new DynamicAgentToolsProvider.FileSharing(new AttachmentShareService(store, null, null, structure), store,
                DocumentSettings.none(), 5);
        var provider = new DynamicAgentToolsProvider(mock(AgentSetupService.class), mock(CapabilityRegistryService.class),
                conversationService, mock(IAgentFactory.class), mock(IAgentStore.class), mock(IDeploymentStore.class),
                new LiveDiscussionRegistry(), mock(IAgentGroupStore.class), null, sharing);
        List<Object> tools = new ArrayList<>();
        provider.addDynamicAgentTools(tools, List.of("converse_with_agent"), memory, null, task.getId(), task.getDocuments());
        assertEquals(1, tools.size(), tools.toString());
        return (ConverseWithAgentAndFilesTool) tools.get(0);
    }

    private DocumentUnit unit(String id, SplitConfig split) {
        return structure.manifest(BOOK, A, split).units().stream().filter(u -> u.id().equals(id)).findFirst().orElseThrow();
    }

    /** What B's turn intake makes of the context A's tool sent. */
    private AttachmentSelector receivedByB() throws Exception {
        ArgumentCaptor<InputData> captor = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), captor.capture(), anyBoolean(),
                any());
        List<Attachment> parsed = AttachmentContextExtractor.extractAttachments(captor.getValue().getContext());
        var intake = AttachmentContextExtractor.resolveAndGuard(parsed, store, B, 5, structure.partResolver(Y));
        assertTrue(intake.errors().isEmpty(), intake.errors().toString());
        assertEquals(1, intake.attachments().size());
        return AttachmentSelector.fromAttachment(intake.attachments().get(0));
    }

    @Test
    @DisplayName("describe, read and share agree on u3 under A's split, and B receives A's pages under its own")
    void namedByUnit() throws Exception {
        DocumentUnit ofA = unit("u3", X);
        DocumentUnit ofB = unit("u3", Y);
        // Not vacuous: the two splits put u3 on different pages.
        assertNotEquals(ofA.firstPage() + "-" + ofA.lastPage(), ofB.firstPage() + "-" + ofB.lastPage());
        LlmConfiguration.Task task = taskOfA();

        String described = documentToolsOfA(task).describeDocument("book.pdf");
        assertTrue(described.contains("- u3 \"" + ofA.title() + "\" — pages " + ofA.firstPage() + "–" + ofA.lastPage()), described);

        String result = converseOfA(task).converseWithAgent("agent-b", "summarise chapter 3", null, List.of("book.pdf#u3"));
        assertTrue(result.startsWith("📎 Shared with the agent: book.pdf — u3, p." + ofA.firstPage() + "–" + ofA.lastPage()), result);

        AttachmentSelector atB = receivedByB();
        assertEquals(new AttachmentSelector(BOOK, ofA.firstPage() + "-" + ofA.lastPage(), "u3", X.hash()), atB);
        assertTrue(store.isGranted(BOOK, B), "a part is a read grant on the whole file");
    }

    @Test
    @DisplayName("a part read with readDocumentUnit is handed on by the name the tool reported")
    void namedAsRecorded() throws Exception {
        DocumentUnit ofA = unit("u3", X);
        LlmConfiguration.Task task = taskOfA();
        String read = documentToolsOfA(task).readDocumentUnit("book.pdf", "u3");
        String recordedName = "book.pdf — u3, p." + ofA.firstPage() + "–" + ofA.lastPage();
        assertTrue(read.contains("\"" + recordedName + "\""), read);

        String result = converseOfA(task).converseWithAgent("agent-b", "summarise this", null, List.of(recordedName));

        assertTrue(result.startsWith("📎 Shared with the agent: " + recordedName), result);
        assertEquals(ofA.firstPage() + "-" + ofA.lastPage(), receivedByB().pages());
    }
}
