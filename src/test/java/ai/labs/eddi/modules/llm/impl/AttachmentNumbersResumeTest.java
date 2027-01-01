/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.MemorySnapshotService;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolInvocation;
import ai.labs.eddi.modules.llm.tools.impl.*;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemory;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemorySnapshot;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A batch of an ungated {@code listAttachments} and a gated
 * {@code saveToLibrary("2")}, through the real tool loop: pause, stored and
 * loaded conversation, resume. The file saved is the one that was number 2 when
 * the model chose it.
 */
@DisplayName("File numbers across an approval pause")
class AttachmentNumbersResumeTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";
    private static final String NOTES = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String REPORT = "6560a1b2c3d4e5f6a7b8c9d2";
    private static final String AGENDA = "6560a1b2c3d4e5f6a7b8c9d3";

    private final InMemoryAttachmentStore files = new InMemoryAttachmentStore();

    @SuppressWarnings("unchecked")
    private AgentOrchestrator orchestrator() throws Exception {
        var toolExecutionService = mock(ToolExecutionService.class);
        when(toolExecutionService.executeToolWrapped(any(ToolInvocation.class), anyString(), nullable(String.class), any(), any(Supplier.class),
                anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt())).thenAnswer(inv -> ((Supplier<String>) inv.getArgument(4)).get());
        var truncator = mock(ToolResponseTruncator.class);
        when(truncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(2));
        var quota = mock(TenantQuotaService.class);
        when(quota.getDefaultTenantId()).thenReturn("t");
        when(quota.checkCostBudget(any(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        var journal = mock(IHitlToolJournalStore.class);
        when(journal.tryClaim(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        var orchestrator = new AgentOrchestrator(mock(CalculatorTool.class), mock(DateTimeTool.class), mock(WebSearchTool.class),
                mock(DataFormatterTool.class), mock(WebScraperTool.class), mock(TextSummarizerTool.class), mock(PdfReaderTool.class),
                mock(WeatherTool.class), mock(FetchToolResponsePageTool.class), toolExecutionService, mock(McpToolProviderManager.class),
                mock(A2AToolProviderManager.class), mock(IWorkflowStore.class), mock(IResourceClientLibrary.class), mock(IApiCallExecutor.class),
                mock(IJsonSerialization.class), mock(IMemoryItemConverter.class), mock(IUserMemoryStore.class), truncator, quota,
                mock(MemorySnapshotService.class), null, null, null, null, mock(IAgentStore.class), journal, new ConversationHistoryBuilder(),
                new TokenCounterFactory());
        orchestrator.setAttachmentServices(files, new AttachmentTextExtractor(10_000));
        orchestrator.documentLibraryService = new DocumentLibraryService(files, new SimpleMeterRegistry());
        return orchestrator;
    }

    private static LlmConfiguration.Task task() {
        var library = new DocumentsConfig.Library();
        library.setEnabled(true);
        library.setPromote("TOOL");
        var documents = new DocumentsConfig();
        documents.setLibrary(library);
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setEnableBuiltInTools(true);
        task.setBuiltInToolsWhitelist(List.of());
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);
        task.setDocuments(documents);
        return task;
    }

    private static ToolExecutionRequest call(String id, String name, String arguments) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments(arguments).build();
    }

    private void put(ConversationMemory memory, String ref, String name) {
        files.put(ref, name, "text/plain", name.getBytes(StandardCharsets.UTF_8), CONV);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment("text/plain", name, 10, ref))));
    }

    @Test
    @DisplayName("an ungated listAttachments in the same batch, and a file uploaded meanwhile, do not change which file is saved")
    void savesTheFileTheNumberMeant() throws Exception {
        var memory = new ConversationMemory(CONV, AGENT, 1, "alice");
        memory.setResolutionProvenance(Provenance.VERIFIED);
        put(memory, NOTES, "notes.txt");
        files.put(REPORT, "report.txt", "text/plain", "report".getBytes(StandardCharsets.UTF_8), CONV);
        String shown = new ReadAttachmentTool(files, new AttachmentTextExtractor(10_000), memory,
                () -> new WithheldFiles(Set.of(), false)).listAttachments();
        assertTrue(shown.contains("2. report.txt"), shown);
        memory.startNextStep();
        put(memory, AGENDA, "agenda.txt"); // sorts first

        var batch = AiMessage.from(List.of(call("c1", "listAttachments", "{}"), call("c2", "saveToLibrary", "{\"file\":\"2\"}")));
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder().aiMessage(batch).build(),
                ChatResponse.builder().aiMessage(AiMessage.from("saved")).build());
        var approvals = new ToolApprovalsConfig();
        approvals.setRequireApproval(List.of("saveToLibrary"));
        var pause = assertThrows(ToolApprovalRequiredException.class,
                () -> orchestrator().executeIfToolsEnabled(model, "sys", List.of(UserMessage.from("save it")), task(), memory, approvals, 0));
        assertEquals(List.of("saveToLibrary"), pause.getBatch().getCalls().stream().map(c -> c.getToolName()).toList());

        var resumed = (ConversationMemory) convertConversationMemorySnapshot(convertConversationMemory(memory));
        resumed.setResolutionProvenance(Provenance.VERIFIED);
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        decision.setDecidedBy("reviewer-1");
        var result = orchestrator().resumeToolLoop(model, task(), resumed, pause.getBatch(), decision, true);

        assertEquals("saved", result.response());
        assertEquals(Set.of(REPORT), files.libraryEntries().keySet());
    }
}
