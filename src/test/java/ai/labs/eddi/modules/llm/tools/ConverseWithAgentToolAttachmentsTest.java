/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import static org.mockito.Mockito.times;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentAccessDeniedException;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.SharePolicy;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * WP-1.2: {@code converseWithAgent(…, attachments)} hands whole files of the
 * calling conversation to the delegate — only to a conversation the caller
 * started, never a withheld file, never past the share depth — and the delegate
 * receives them as {@code attachment_<n>} stored references it holds a grant
 * for. Realistic 24-hex ids throughout, so a refusal's {@code verify(never())}
 * cannot pass for a null id.
 */
@DisplayName("ConverseWithAgentTool — files through delegation")
class ConverseWithAgentToolAttachmentsTest {

    private static final String CALLER = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String STARTED = "bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String OTHER_OF_SAME_USER = "cccccccccccccccccccccccc";
    private static final String STRANGER = "dddddddddddddddddddddddd";
    private static final String REPORT = "0123456789abcdef01234567";
    private static final String NOTES = "1123456789abcdef01234567";
    private static final String FOREIGN = "f123456789abcdef01234567";

    private IConversationService conversationService;
    private InMemoryAttachmentStore store;
    private ConversationMemory memory;

    @BeforeEach
    void setUp() throws Exception {
        conversationService = mock(IConversationService.class);
        var own = new ConversationMemorySnapshot();
        own.setUserId("user-1");
        own.setAgentId("agent-b");
        lenient().when(conversationService.getConversationMemorySnapshot(anyString())).thenReturn(own);
        lenient().when(conversationService.startConversation(any(), anyString(), any(), any()))
                .thenReturn(new ConversationResult(STARTED, null));
        lenient().doAnswer(invocation -> {
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        store = spy(new InMemoryAttachmentStore()
                .put(REPORT, "report.pdf", "application/pdf", 1_000, CALLER)
                .put(NOTES, "notes.txt", "text/plain", 10, CALLER)
                .put(FOREIGN, "salary.pdf", "application/pdf", 1_000, STRANGER));
        memory = new ConversationMemory(CALLER, "agent-a", 1, "user-1");
    }

    private static DynamicAgentConfig permissive() {
        var config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowDelegation(true);
        return config;
    }

    private SharePolicy policy(int maxFiles, int currentDepth) {
        return policy(maxFiles, currentDepth, 3);
    }

    private SharePolicy policy(int maxFiles, int currentDepth, int maxDepth) {
        return new SharePolicy(maxFiles, 10, maxDepth, currentDepth, Set.of(), TurnCounter.onStep(memory, "documents:shares"));
    }

    private ConverseWithAgentAndFilesTool tool(SharePolicy policy) {
        var binding = new AttachmentShareBinding(memory, new AttachmentShareService(store, null, null), store, policy);
        return new ConverseWithAgentAndFilesTool(
                new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0, null, null, TurnCounter.local(), binding));
    }

    private ConverseWithAgentAndFilesTool tool() {
        return tool(policy(5, 0));
    }

    private InputData sentInput() throws Exception {
        ArgumentCaptor<InputData> captor = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), captor.capture(), anyBoolean(),
                any());
        return captor.getValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> attachmentValue(InputData input, int index) {
        Context context = input.getContext().get(AttachmentContextExtractor.ATTACHMENT_PREFIX + index);
        return context == null ? null : (Map<String, Object>) context.getValue();
    }

    @Test
    @DisplayName("a file shared into a new conversation reaches the delegate's turn, and only the delegate holds a grant")
    void sharesIntoTheConversationItStarts() throws Exception {
        String result = tool().converseWithAgent("agent-b", "please summarise", null, List.of("report.pdf"));

        assertTrue(result.startsWith("📎 Shared with the agent: report.pdf."), result);
        assertTrue(result.contains("✅ Agent response (conversationId: " + STARTED + ")"), result);
        InputData input = sentInput();
        assertEquals(Map.of("storageRef", REPORT, "fileName", "report.pdf"), attachmentValue(input, 0));
        assertNull(attachmentValue(input, 1));
        assertEquals("1", String.valueOf(input.getContext().get(ConverseWithAgentTool.CONTEXT_ATTACHMENT_SHARE_DEPTH).getValue()));
        assertTrue(store.isGranted(REPORT, STARTED));
        assertEquals(1, store.grantCount(REPORT));
        assertEquals(0, store.grantCount(NOTES));
    }

    @Test
    @DisplayName("a chapter reaches the delegate as the sender's pages, and the grant is on the whole file")
    void aChapterReachesTheDelegateAsItsPages() throws Exception {
        String book = "2123456789abcdef01234567";
        store.put(book, "book.pdf", "application/pdf", PdfFixtures.outlined(4, 3), CALLER);
        var structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        DocumentUnit u3 = structure.manifest(book, CALLER, SplitConfig.defaults()).units().stream().filter(u -> u.id().equals("u3"))
                .findFirst().orElseThrow();
        var binding = new AttachmentShareBinding(memory, new AttachmentShareService(store, null, null, structure), store, policy(5, 0));
        var tool = new ConverseWithAgentAndFilesTool(
                new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0, null, null, TurnCounter.local(), binding));

        String result = tool.converseWithAgent("agent-b", "summarise chapter 3", null, List.of("book.pdf#u3"));

        assertTrue(result.startsWith("📎 Shared with the agent: book.pdf — u3, p."), result);
        Map<String, Object> value = attachmentValue(sentInput(), 0);
        assertEquals(book, value.get(AttachmentContextExtractor.FIELD_STORAGE_REF));
        assertEquals(u3.firstPage() + "-" + u3.lastPage(), value.get(AttachmentContextExtractor.FIELD_PAGES));
        assertEquals("u3", value.get(AttachmentContextExtractor.FIELD_UNIT));
        assertEquals(SplitConfig.defaults().hash(), value.get(AttachmentContextExtractor.FIELD_SPLIT));
        // No part label as a file name: the delegate's intake takes the stored name,
        // the one its readAttachment and share listing know.
        assertNull(value.get("fileName"), value.toString());
        // The delegate's intake reads the same pages back.
        List<Attachment> parsed = AttachmentContextExtractor.extractAttachments(sentInput().getContext());
        assertEquals(u3.firstPage() + "-" + u3.lastPage(), AttachmentSelector.fromAttachment(parsed.get(0)).pages());
        assertTrue(store.isGranted(book, STARTED), "a part is a read grant on the whole file");
    }

    @Test
    @DisplayName("the started conversation and the share are recorded on the caller's step — never a storage reference")
    void recordsTheStartAndTheShare() {
        tool().converseWithAgent("agent-b", "please summarise", null, List.of("report.pdf"));

        IData<List<String>> started = memory.getCurrentStep().getData(MemoryKeys.DELEGATIONS_STARTED);
        assertEquals(List.of(STARTED), started.getResult());
        IData<List<Map<String, String>>> shared = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_SHARED);
        assertEquals(List.of(Map.of("fileName", "report.pdf", "targetAgentId", "agent-b", "reason", "DELEGATION")), shared.getResult());
        assertFalse(shared.getResult().toString().contains(REPORT));
    }

    @Test
    @DisplayName("end to end: the delegate's pipeline parses the context into a stored reference it may read, and a stranger may not")
    void theDelegateCanReadWhatItReceives() throws Exception {
        tool().converseWithAgent("agent-b", "please summarise", null, List.of("report.pdf"));

        List<Attachment> parsed = AttachmentContextExtractor.extractAttachments(sentInput().getContext());
        assertEquals(1, parsed.size());
        assertEquals(REPORT, parsed.get(0).getStorageRef());
        assertNotNull(store.getMetadata(REPORT, STARTED));
        assertThrows(AttachmentAccessDeniedException.class, () -> store.getMetadata(REPORT, OTHER_OF_SAME_USER));
    }

    @Test
    @DisplayName("a same-user conversation this one did not start receives no file, and the message still goes")
    void conversationNotStartedHereGetsNothing() throws Exception {
        String result = tool().converseWithAgent("agent-b", "follow-up", OTHER_OF_SAME_USER, List.of("report.pdf"));

        verify(store, never()).grantAccess(any(), any());
        assertTrue(result.startsWith("⚠️ Not shared: report.pdf (" + AttachmentShareService.Refusal.TARGET.text() + ")."), result);
        assertTrue(result.contains("✅ Agent response (conversationId: " + OTHER_OF_SAME_USER + ")"), result);
        InputData input = sentInput();
        assertNull(attachmentValue(input, 0));
        assertNull(input.getContext().get(ConverseWithAgentTool.CONTEXT_ATTACHMENT_SHARE_DEPTH));
        verify(conversationService, never()).startConversation(any(), anyString(), any(), any());
    }

    @Test
    @DisplayName("a conversation this one started on an earlier turn may receive files later")
    void conversationStartedEarlierMayReceiveFiles() throws Exception {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.DELEGATIONS_STARTED.key(), List.of(OTHER_OF_SAME_USER)));
        memory.startNextStep();

        String result = tool().converseWithAgent("agent-b", "and this one", OTHER_OF_SAME_USER, List.of("notes.txt"));

        assertTrue(result.startsWith("📎 Shared with the agent: notes.txt."), result);
        assertTrue(store.isGranted(NOTES, OTHER_OF_SAME_USER));
        assertEquals(NOTES, attachmentValue(sentInput(), 0).get("storageRef"));
    }

    @Test
    @DisplayName("the hop limit travels with the files: the delegate is told the caller's effective maxDepth")
    void hopLimitTravelsWithTheFiles() throws Exception {
        tool(policy(5, 1, 2)).converseWithAgent("agent-b", "please summarise", null, List.of("report.pdf"));

        InputData input = sentInput();
        assertEquals("2", String.valueOf(input.getContext().get(ConverseWithAgentTool.CONTEXT_ATTACHMENT_SHARE_DEPTH).getValue()));
        assertEquals("2", String.valueOf(input.getContext().get(ConverseWithAgentTool.CONTEXT_ATTACHMENT_SHARE_DEPTH_MAX).getValue()));
    }

    @ParameterizedTest
    @EnumSource(value = ConversationState.class, names = {"IN_PROGRESS", "AWAITING_HUMAN", "ENDED", "EXECUTION_INTERRUPTED"})
    @DisplayName("a continued conversation that cannot take the turn now receives no file: no grant without the turn that carries it")
    void conversationThatCannotTakeTheTurnGetsNoFile(ConversationState state) throws Exception {
        var busy = new ConversationMemorySnapshot();
        busy.setUserId("user-1");
        busy.setAgentId("agent-b");
        busy.setConversationState(state);
        lenient().when(conversationService.getConversationMemorySnapshot(OTHER_OF_SAME_USER)).thenReturn(busy);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.DELEGATIONS_STARTED.key(), List.of(OTHER_OF_SAME_USER)));
        memory.startNextStep();

        String result = tool().converseWithAgent("agent-b", "and this one", OTHER_OF_SAME_USER, List.of("notes.txt"));

        verify(store, never()).grantAccess(any(), any());
        assertTrue(result.startsWith("⚠️ Not shared: notes.txt (the agent's conversation cannot take a message now (" + state + ")"),
                result);
        assertNull(memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_SHARED));
    }

    @Test
    @DisplayName("a conversation started here that no longer runs the named agent receives no file")
    void startedConversationOfAnotherAgentGetsNothing() throws Exception {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.DELEGATIONS_STARTED.key(), List.of(OTHER_OF_SAME_USER)));
        memory.startNextStep();

        String result = tool().converseWithAgent("agent-x", "and this one", OTHER_OF_SAME_USER, List.of("notes.txt"));

        verify(store, never()).grantAccess(any(), any());
        assertTrue(result.contains("is not a conversation with agent 'agent-x'"), result);
        assertNull(memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_SHARED));
    }

    @Test
    @DisplayName("a file of another conversation is not found, and nothing is granted")
    void foreignFileIsNotFound() throws Exception {
        String result = tool().converseWithAgent("agent-b", "hi", null, List.of("salary.pdf", FOREIGN));

        verify(store, never()).grantAccess(any(), any());
        assertTrue(result.startsWith("⚠️ Not shared: salary.pdf (not found); " + FOREIGN + " (not found)."), result);
    }

    @Test
    @DisplayName("a withheld file is neither offered nor shareable")
    void withheldFileIsNotShareable() throws Exception {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "report.pdf", 1_000, REPORT))));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
        memory.startNextStep();

        String result = tool().converseWithAgent("agent-b", "hi", null, List.of("report.pdf"));

        verify(store, never()).grantAccess(eq(REPORT), any());
        assertTrue(result.startsWith("⚠️ Not shared: report.pdf (not found)."), result);
    }

    @Test
    @DisplayName("a file whose input was blocked earlier in this same step is not shareable")
    void fileWithheldInTheCurrentStepIsNotShareable() throws Exception {
        // An earlier LLM task of this turn blocked the input; a later one delegates.
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "report.pdf", 1_000, REPORT))));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_GUARDRAIL_PREFIX + "input:pii",
                List.of(Map.of("phase", "input", "type", "pii", "action", "block"))));

        String result = tool().converseWithAgent("agent-b", "hi", null, List.of("report.pdf"));

        verify(store, never()).grantAccess(eq(REPORT), any());
        assertTrue(result.startsWith("⚠️ Not shared: report.pdf (not found)."), result);
    }

    @Test
    @DisplayName("a file of this step whose input was only redacted stays shareable: the model was given it")
    void fileOfARedactedCurrentStepIsShareable() throws Exception {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "report.pdf", 1_000, REPORT))));
        // The flag a redaction sets too, and its audit record: no block.
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_GUARDRAIL_PREFIX + "input:pii",
                List.of(Map.of("phase", "input", "type", "pii", "action", "redact", "taskId", "t"))));

        String result = tool().converseWithAgent("agent-b", "hi", null, List.of("report.pdf"));

        verify(store).grantAccess(eq(REPORT), any());
        assertTrue(result.startsWith("📎 Shared with the agent: report.pdf."), result);
    }

    @Test
    @DisplayName("a file of this step whose input was withheld without being screened is not shareable")
    void fileOfAnUnscreenedCurrentStepIsNotShareable() throws Exception {
        // An earlier LLM task of this turn was refused its spend: it flagged the input
        // as withheld and screened nothing, so no guardrail record stands beside it.
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "report.pdf", 1_000, REPORT))));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));

        String result = tool().converseWithAgent("agent-b", "hi", null, List.of("report.pdf"));

        verify(store, never()).grantAccess(eq(REPORT), any());
        assertTrue(result.startsWith("⚠️ Not shared: report.pdf (not found)."), result);
    }

    @Test
    @DisplayName("a file withheld on an earlier turn stays withheld when this turn names a part of it")
    void fileWithheldEarlierStaysWithheldWhenThisTurnNamesItAgain() throws Exception {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "report.pdf", 1_000, REPORT))));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
        memory.startNextStep();
        Attachment part = new Attachment("application/pdf", "report.pdf", 1_000, REPORT);
        part.getMetadata().putAll(new AttachmentSelector(REPORT, "1-2", null, null).toMetadata());
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(part)));

        String result = tool().converseWithAgent("agent-b", "hi", null, List.of("report.pdf"));

        verify(store, never()).grantAccess(eq(REPORT), any());
        assertTrue(result.startsWith("⚠️ Not shared: report.pdf (not found)."), result);
    }

    @Test
    @DisplayName("a busy delegate: the result says the shared files did not reach it, so the model names them again")
    void undeliveredShareSaysSo() throws Exception {
        doAnswer(invocation -> {
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onSkipped(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        String result = tool().converseWithAgent("agent-b", "please summarise", null, List.of("report.pdf"));

        assertTrue(result.startsWith("📎 Shared with the agent: report.pdf."), result);
        assertTrue(result.contains("is busy processing another turn"), result);
        assertTrue(result.endsWith("did not reach the agent: name them again in attachments when you retry."), result);
    }

    @Test
    @DisplayName("a delegate that paused before the message's turn came up: the result says the shared files did not reach it")
    void undeliveredShareToAPausedDelegateSaysSo() throws Exception {
        doAnswer(invocation -> {
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            var paused = new SimpleConversationMemorySnapshot();
            paused.setConversationState(ConversationState.AWAITING_HUMAN);
            handler.onSkipped(paused);
            return null;
        }).when(conversationService).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        String result = tool().converseWithAgent("agent-b", "please summarise", null, List.of("report.pdf"));

        assertTrue(result.startsWith("📎 Shared with the agent: report.pdf."), result);
        assertTrue(result.endsWith("did not reach the agent: name them again in attachments when you retry."), result);
    }

    @Test
    @DisplayName("at the share depth limit nothing is passed on")
    void depthAtTheLimitSharesNothing() throws Exception {
        String result = tool(policy(5, 3)).converseWithAgent("agent-b", "hi", null, List.of("report.pdf"));

        verify(store, never()).grantAccess(any(), any());
        assertTrue(result.startsWith("⚠️ Not shared: report.pdf (" + AttachmentShareService.Refusal.DEPTH.text() + ")."), result);
    }

    @Test
    @DisplayName("the files-per-call cap applies, and the result says so")
    void capIsAppliedAndNamed() throws Exception {
        String result = tool(policy(1, 0)).converseWithAgent("agent-b", "hi", null, List.of("report.pdf", "notes.txt"));

        assertTrue(result.startsWith("📎 Shared with the agent: report.pdf.\n⚠️ Not shared: notes.txt ("
                + AttachmentShareService.Refusal.FILES_PER_SHARE.text() + "). At most 1 files can be shared per call."), result);
        assertTrue(store.isGranted(REPORT, STARTED));
        assertFalse(store.isGranted(NOTES, STARTED));
        assertNull(attachmentValue(sentInput(), 1));
    }

    @Test
    @DisplayName("no files asked for: exactly the three-argument call, and the store is never touched")
    void noAttachmentsTouchNoStore() {
        IAttachmentStore untouched = mock(IAttachmentStore.class);
        var binding = new AttachmentShareBinding(memory, new AttachmentShareService(untouched, null, null), untouched, policy(5, 0));
        var config = permissive();
        config.setMaxDelegationsPerTask(10);
        var core = new ConverseWithAgentTool(conversationService, "user-1", config, 0, null, null, TurnCounter.local(), binding);
        var withFiles = new ConverseWithAgentAndFilesTool(core);

        assertTrue(withFiles.converseWithAgent("agent-b", "hi", null, null).startsWith("✅"));
        assertTrue(withFiles.converseWithAgent("agent-b", "hi", null, List.of()).startsWith("✅"));
        assertTrue(withFiles.converseWithAgent("agent-b", "hi", null, List.of(" ")).startsWith("✅"));
        assertTrue(core.converseWithAgent("agent-b", "hi", null).startsWith("✅"));

        verifyNoInteractions(untouched);
    }

    @Test
    @DisplayName("a guardrail refusal shares nothing: the files go only after every check has passed")
    void guardrailRefusalSharesNothing() throws Exception {
        var disabled = permissive();
        disabled.setAllowDelegation(false);
        var binding = new AttachmentShareBinding(memory, new AttachmentShareService(store, null, null), store, policy(5, 0));
        var withFiles = new ConverseWithAgentAndFilesTool(
                new ConverseWithAgentTool(conversationService, "user-1", disabled, 0, null, null, TurnCounter.local(), binding));

        String result = withFiles.converseWithAgent("agent-b", "hi", null, List.of("report.pdf"));

        assertTrue(result.startsWith("⚠️ Delegating to another agent is not enabled"), result);
        verify(store, never()).grantAccess(any(), any());
        verify(store, never()).listAccessible(any());
    }

    @Test
    @DisplayName("while the store cannot say what a refused reference is a view of, no file is shared; once it can, only its root is withheld")
    void unresolvedWithheldFilesAreNotShareable() throws Exception {
        String slice = "2123456789abcdef0123456f";
        store.putDerived(slice, "slice.pdf", "application/pdf", REPORT, Derivation.Kind.TEXT_PART);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "slice.pdf", 1, slice))));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
        memory.startNextStep();
        doThrow(new IAttachmentStore.AttachmentStoreException("down")).when(store).rootOf(eq(slice), any());

        String unresolved = tool().converseWithAgent("agent-b", "hi", null, List.of("report.pdf", "notes.txt"));

        verify(store, never()).grantAccess(any(), any());
        assertTrue(unresolved.startsWith("⚠️ Not shared: report.pdf (" + AttachmentShareBinding.WITHHELD_UNKNOWN + "); notes.txt ("
                + AttachmentShareBinding.WITHHELD_UNKNOWN + ")."), unresolved);

        doReturn(REPORT).when(store).rootOf(eq(slice), any());
        String resolved = tool().converseWithAgent("agent-b", "hi", null, List.of("report.pdf", "notes.txt"));

        verify(store, never()).grantAccess(eq(REPORT), any());
        verify(store).grantAccess(eq(NOTES), any());
        assertTrue(resolved.contains("report.pdf (not found)"), resolved);
    }

    // --- a continuation from a discussion other people take part in ---

    private static ConversationMemorySnapshot startedEarlier(String... handedOverFromPerStep) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setUserId("user-1");
        snapshot.setAgentId("agent-b");
        for (String handedOverFrom : handedOverFromPerStep) {
            var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
            var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
            if (handedOverFrom != null) {
                workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("context:" + DiscussionAudience.CONTEXT_KEY,
                        new Context(Context.ContextType.string, handedOverFrom), null, null, null, false));
                workflow.getLifecycleTasks()
                        .add(new ConversationMemorySnapshot.ResultSnapshot("discussion:sharedWithOtherHumans", true, null, null, null, false));
            }
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);
        }
        return snapshot;
    }

    /**
     * One file per turn, in a discussion other people read, with a conversation
     * started on an earlier turn.
     */
    private ConverseWithAgentAndFilesTool toolInASharedDiscussionWithOneShareLeft() throws Exception {
        return toolInASharedDiscussion(1);
    }

    private ConverseWithAgentAndFilesTool toolInASharedDiscussion(int sharesPerTurn) throws Exception {
        // The conversation such a call starts ran as shared from its first step.
        lenient().doReturn(startedEarlier("gc-1")).when(conversationService).getConversationMemorySnapshot(STARTED);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.DELEGATIONS_STARTED.key(), List.of(OTHER_OF_SAME_USER)));
        memory.startNextStep();
        var policy = new SharePolicy(5, sharesPerTurn, 3, 0, Set.of(), TurnCounter.onStep(memory, "documents:shares"));
        var binding = new AttachmentShareBinding(memory, new AttachmentShareService(store, null, null), store, policy);
        return new ConverseWithAgentAndFilesTool(
                new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0, null, null, TurnCounter.local(), binding)
                        .continueOnlyHandedOverWhen(() -> true, () -> Set.of("gc-1")));
    }

    private InputData lastSentInput(int says) throws Exception {
        ArgumentCaptor<InputData> captor = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService, times(says)).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(),
                captor.capture(), anyBoolean(), any());
        return captor.getValue();
    }

    /**
     * The checks before the turn see handed-over turns only; the turn itself is
     * refused.
     */
    private void thePrivateTurnIsFoundOnlyWhenTheTurnComesUp() throws Exception {
        doReturn(startedEarlier("gc-1")).when(conversationService).getConversationMemorySnapshot(OTHER_OF_SAME_USER);
        doAnswer(invocation -> {
            if (OTHER_OF_SAME_USER.equals(invocation.getArgument(2))) {
                throw new IConversationService.ConversationHistoryAudienceException(OTHER_OF_SAME_USER);
            }
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("the conversation took a private turn before the files were granted: nothing is granted there, the new conversation gets the file")
    void noGrantIntoAConversationThatTookAPrivateTurn() throws Exception {
        // The first check sees only handed-over turns; the read right before the grant
        // sees the private one.
        doReturn(startedEarlier("gc-1"), startedEarlier("gc-1", null)).when(conversationService).getConversationMemorySnapshot(OTHER_OF_SAME_USER);

        String result = toolInASharedDiscussionWithOneShareLeft().converseWithAgent("agent-b", "and this one", OTHER_OF_SAME_USER,
                List.of("notes.txt"));

        assertFalse(store.isGranted(NOTES, OTHER_OF_SAME_USER));
        assertTrue(store.isGranted(NOTES, STARTED), result);
        assertEquals(NOTES, attachmentValue(lastSentInput(1), 0).get("storageRef"));
        assertTrue(result.contains("is not continued from here"), result);
        assertFalse(result.contains("stay readable"), result);
    }

    @Test
    @DisplayName("the private turn is found only when the turn comes up: the new conversation gets the file with the allowance used up, both grants count, and the agent is told where else it is readable")
    void aGrantLeftBehindDoesNotCostTheNewConversationItsFile() throws Exception {
        thePrivateTurnIsFoundOnlyWhenTheTurnComesUp();

        String result = toolInASharedDiscussionWithOneShareLeft().converseWithAgent("agent-b", "and this one", OTHER_OF_SAME_USER,
                List.of("notes.txt"));

        assertTrue(store.isGranted(NOTES, STARTED), "the one share of the turn went to the conversation that got the message: " + result);
        assertEquals(NOTES, attachmentValue(lastSentInput(2), 0).get("storageRef"));
        assertTrue(result.contains("📎 Shared with the agent: notes.txt."), result);
        assertTrue(result.contains("stay readable"), result);
        assertTrue(result.contains(OTHER_OF_SAME_USER), result);
        assertFalse(result.contains("Not shared"), result);
        assertEquals(2, TurnCounter.onStep(memory, "documents:shares").get(), "every committed grant counts");
    }

    @Test
    @DisplayName("the files may be granted again by the retry of that call only: a later call of the turn finds the allowance used up")
    void aLaterCallOfTheTurnSeesEveryGrant() throws Exception {
        thePrivateTurnIsFoundOnlyWhenTheTurnComesUp();
        // Two a turn: one file, granted to both conversations, uses both places.
        var tool = toolInASharedDiscussion(2);
        tool.converseWithAgent("agent-b", "and this one", OTHER_OF_SAME_USER, List.of("notes.txt"));

        String later = tool.converseWithAgent("agent-b", "and the report", null, List.of("report.pdf"));
        String sameFileLater = tool.converseWithAgent("agent-b", "the notes again", null, List.of("notes.txt"));

        assertTrue(later.contains("report.pdf (too many files shared this turn)"), later);
        assertEquals(0, store.grantCount(REPORT));
        assertTrue(sameFileLater.contains("notes.txt (too many files shared this turn)"), sameFileLater);
        assertEquals(2, TurnCounter.onStep(memory, "documents:shares").get());
    }

    @Test
    @DisplayName("a file the first attempt did not grant is not let past the limit by the retry")
    void theRetryLetsNoOtherFilePastTheLimit() throws Exception {
        thePrivateTurnIsFoundOnlyWhenTheTurnComesUp();

        String result = toolInASharedDiscussionWithOneShareLeft().converseWithAgent("agent-b", "both", OTHER_OF_SAME_USER,
                List.of("notes.txt", "report.pdf"));

        assertTrue(store.isGranted(NOTES, STARTED), result);
        assertEquals(0, store.grantCount(REPORT));
        assertTrue(result.contains("report.pdf (too many files shared this turn)"), result);
    }

    @Test
    @DisplayName("the retry cannot start a conversation: the result says where the file is readable and claims no share with a new conversation")
    void aRetryThatCannotStartReportsNoShare() throws Exception {
        thePrivateTurnIsFoundOnlyWhenTheTurnComesUp();
        doThrow(new IllegalStateException("agent not deployed")).when(conversationService).startConversation(any(), anyString(), any(), any());

        String result = toolInASharedDiscussionWithOneShareLeft().converseWithAgent("agent-b", "and this one", OTHER_OF_SAME_USER,
                List.of("notes.txt"));

        assertTrue(result.contains("Failed to start conversation"), result);
        assertTrue(result.contains("stay readable"), result);
        assertFalse(result.contains("shared with the new conversation"), result);
        assertFalse(result.contains("📎 Shared with the agent"), result);
        assertEquals(1, store.grantCount(NOTES));
    }

    @Test
    @DisplayName("a turn from before other people took part is found right before the grant: no grant there")
    void noGrantIntoAConversationWithATurnFromBeforeTheyJoined() throws Exception {
        var ranForTheStarter = startedEarlier("gc-1");
        ranForTheStarter.getConversationSteps().getFirst().getWorkflows().getFirst().getLifecycleTasks().removeLast();
        doReturn(startedEarlier("gc-1"), ranForTheStarter).when(conversationService).getConversationMemorySnapshot(OTHER_OF_SAME_USER);

        String result = toolInASharedDiscussionWithOneShareLeft().converseWithAgent("agent-b", "and this one", OTHER_OF_SAME_USER,
                List.of("notes.txt"));

        assertFalse(store.isGranted(NOTES, OTHER_OF_SAME_USER));
        assertTrue(store.isGranted(NOTES, STARTED), result);
    }
}
