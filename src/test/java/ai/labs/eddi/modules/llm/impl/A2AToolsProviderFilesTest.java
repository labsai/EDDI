/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.attachments.EgressGate;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.ApproverRule;
import ai.labs.eddi.engine.hitl.tools.ClearedToolCalls;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproval;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRule;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovals;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard.Protection;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.PeerBinding;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.RemoteDialect;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.RemoteEndpoint;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AFilesConfig;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Files to A2A peers: the {@code attachments} argument exists only when the
 * designer opted in and the effective approval config has an active gate, every
 * file-carrying call is mandatorily gated, and only what {@link EgressGate}
 * clears is sent.
 */
class A2AToolsProviderFilesTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String PDF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String OTHER_PDF = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final byte[] PDF_BYTES = "%PDF-1.7 body".getBytes(StandardCharsets.US_ASCII);
    private static final String TOOL = "partner_review";
    private static final String URL = "https://partner.example.com/a2a/agents/reviewer";

    private A2AToolProviderManager manager;
    private ToolExecutor plainExecutor;
    private IConversationMemory memory;
    private EgressGate gate;
    private InMemoryAttachmentStore store;
    private A2AAgentConfig peerConfig;
    private LlmConfiguration.Task task;

    @BeforeEach
    void setUp() {
        manager = mock(A2AToolProviderManager.class);
        plainExecutor = mock(ToolExecutor.class);
        when(plainExecutor.execute(any(), any())).thenReturn("text reply");

        peerConfig = new A2AAgentConfig();
        peerConfig.setUrl(URL);
        A2AFilesConfig files = new A2AFilesConfig();
        files.setAllow(true);
        peerConfig.setFiles(files);
        discovered(RemoteDialect.V1_0);
        when(manager.filePolicy(any())).thenReturn(new EgressGate.Policy(true, Set.of(), 5, 10_485_760L));
        when(manager.executeWithFiles(any(), anyString(), anyList())).thenReturn(new A2AToolProviderManager.FileCallResult("peer reply", true));

        memory = mock(IConversationMemory.class);
        when(memory.getConversationId()).thenReturn(CONV);
        when(memory.getUserId()).thenReturn("user-1");
        when(memory.getAgentToolApprovalsConfig()).thenReturn(approvals(List.of("a2a:*"), List.of()));

        store = new InMemoryAttachmentStore().put(PDF, "report.pdf", "application/pdf", PDF_BYTES, CONV);
        gate = new EgressGate(store, null, null, true);

        task = new LlmConfiguration.Task();
        task.setA2aAgents(List.of(peerConfig));
    }

    private void discovered(RemoteDialect dialect) {
        var spec = ToolSpecification.builder().name(TOOL).description("Reviews documents")
                .parameters(JsonObjectSchema.builder().addStringProperty("message", "The message to send to the agent").build()).build();
        var peer = new PeerBinding(new RemoteEndpoint(URL, dialect), peerConfig);
        when(manager.discoverTools(any(), any())).thenReturn(
                new A2AToolProviderManager.A2AToolsResult(List.of(spec), Map.of(TOOL, plainExecutor), Map.of(), Map.of(TOOL, peer)));
    }

    private static ToolApprovalsConfig approvals(List<String> require, List<String> exempt) {
        ToolApprovalsConfig config = new ToolApprovalsConfig();
        config.setRequireApproval(require);
        config.setExempt(exempt);
        return config;
    }

    private ToolAssemblyContext ctx(String groupConversationId) {
        return new ToolAssemblyContext(memory, task, null, null, "user-1", "agent-1", groupConversationId);
    }

    private static ToolExecutionRequest call(String arguments) {
        return ToolExecutionRequest.builder().id("call-1").name(TOOL).arguments(arguments).build();
    }

    private static boolean hasAttachments(ToolContribution contribution) {
        JsonObjectSchema params = contribution.specs().get(0).parameters();
        return params != null && params.properties().containsKey(A2AFileArguments.ATTACHMENTS);
    }

    /** The approved execution of {@code call}, as its pause pinned it. */
    private <T> T approved(ToolExecutionRequest call, Supplier<T> work) {
        return approved(call, pinOf(call), false, work);
    }

    private static <T> T approved(ToolExecutionRequest call, String pinned, boolean amended, Supplier<T> work) {
        return ApprovedCallScope.run(Protection.ofAgent("agent-1"), CONV,
                new MandatoryApprovalAttribution("approver-1", null, MandatoryApprovalAttribution.ActingAs.APPROVER),
                new ApprovedCallScope.ApprovedCall(call.name(), call.id(), call.arguments(), pinned, amended), true, work);
    }

    private ResolvedRequest resolved(ToolExecutionRequest call) {
        try {
            return new A2AToolsProvider(manager, gate).contribute(ctx(null)).toolRequestResolvers().get(TOOL).resolve(call);
        } catch (LifecycleException e) {
            throw new AssertionError(e);
        }
    }

    private String pinOf(ToolExecutionRequest call) {
        return resolved(call).fingerprint();
    }

    /** Another file under the same name, as a delete and an upload make it. */
    private void swapReport() throws Exception {
        store.delete(PDF, CONV);
        store.put(OTHER_PDF, "report.pdf", "application/pdf", "%PDF-1.7 other".getBytes(StandardCharsets.US_ASCII), CONV);
    }

    @Nested
    @DisplayName("whether the argument exists")
    class Offered {

        @Test
        @DisplayName("no active approval gate → the argument is absent and no rule is attached")
        void noGateNoArgument() {
            when(memory.getAgentToolApprovalsConfig()).thenReturn(null);
            var provider = new A2AToolsProvider(manager, gate);

            ToolContribution contribution = provider.contribute(ctx(null));

            assertFalse(hasAttachments(contribution));
            assertEquals(Set.of("message"), contribution.specs().get(0).parameters().properties().keySet());
            assertTrue(provider.mandatoryApprovals(ctx(null)).isEmpty());
        }

        @Test
        @DisplayName("a gate made only of exemptions is no gate")
        void exemptOnlyIsNoGate() {
            when(memory.getAgentToolApprovalsConfig()).thenReturn(approvals(List.of(), List.of(TOOL)));

            assertFalse(hasAttachments(new A2AToolsProvider(manager, gate).contribute(ctx(null))));
        }

        @Test
        @DisplayName("gate present and the peer opted in → the argument is offered, beside the message")
        void offered() {
            ToolContribution contribution = new A2AToolsProvider(manager, gate).contribute(ctx(null));

            assertTrue(hasAttachments(contribution));
            assertTrue(contribution.specs().get(0).parameters().properties().containsKey("message"));
        }

        @Test
        @DisplayName("the peer did not opt in → absent")
        void notOptedIn() {
            peerConfig.getFiles().setAllow(false);

            assertFalse(hasAttachments(new A2AToolsProvider(manager, gate).contribute(ctx(null))));
            peerConfig.setFiles(null);
            assertFalse(hasAttachments(new A2AToolsProvider(manager, gate).contribute(ctx(null))));
        }

        @Test
        @DisplayName("a group member's turn, which no human sees pause → absent")
        void groupTurn() {
            assertFalse(hasAttachments(new A2AToolsProvider(manager, gate).contribute(ctx("group-1"))));
        }

        @Test
        @DisplayName("a pre-0.2 peer, which carries no files from here → absent")
        void legacyPeer() {
            discovered(RemoteDialect.LEGACY);

            assertFalse(hasAttachments(new A2AToolsProvider(manager, gate).contribute(ctx(null))));
        }

        @Test
        @DisplayName("no egress gate wired → absent")
        void noEgressGate() {
            assertFalse(hasAttachments(new A2AToolsProvider(manager).contribute(ctx(null))));
        }
    }

    @Nested
    @DisplayName("the mandatory approval")
    class Approval {

        private List<MandatoryApprovalRule> rules() {
            var provider = new A2AToolsProvider(manager, gate);
            provider.contribute(ctx(null));
            return provider.mandatoryApprovals(ctx(null));
        }

        @Test
        @DisplayName("a call carrying a file needs file-egress approval from any permitted approver; a call without does not")
        void gatesFileCalls() {
            List<MandatoryApprovalRule> rules = rules();

            MandatoryApproval approval = MandatoryApprovals.evaluate(rules, call("{\"message\":\"hi\",\"attachments\":[\"report.pdf\"]}"));
            assertNotNull(approval);
            assertEquals(A2AToolsProvider.REASON_FILE_EGRESS, approval.reasonCode());
            assertEquals(ApproverRule.ANY_PERMITTED_APPROVER, approval.approver());
            assertTrue(approval.summaryForApprover().contains("partner.example.com"), approval.summaryForApprover());
            assertTrue(approval.summaryForApprover().contains("1 file"), approval.summaryForApprover());
            assertFalse(approval.summaryForApprover().contains("report.pdf"), "the summary is server text, not the model's");

            assertNull(MandatoryApprovals.evaluate(rules, call("{\"message\":\"hi\"}")));
            assertNull(MandatoryApprovals.evaluate(rules, call("{\"message\":\"hi\",\"attachments\":[]}")));
        }

        @Test
        @DisplayName("arguments the parser cannot read are gated, never let through")
        void unreadableIsGated() {
            List<MandatoryApprovalRule> rules = rules();

            assertNotNull(MandatoryApprovals.evaluate(rules, call("{\"attachments\":\"report.pdf\"}")));
            assertNotNull(MandatoryApprovals.evaluate(rules, call("{\"attachments\":[],\"attachments\":[\"report.pdf\"]}")));
            assertNotNull(MandatoryApprovals.evaluate(rules, call("not json")));
        }

        @Test
        @DisplayName("the call pauses even when the agent exempts the tool")
        void exemptDoesNotApply() {
            List<MandatoryApprovalRule> rules = rules();
            ToolApprovalsConfig exempting = approvals(List.of("a2a:*"), List.of(TOOL, "a2a:*"));
            var withFile = call("{\"message\":\"hi\",\"attachments\":[\"report.pdf\"]}");
            var withoutFile = ToolExecutionRequest.builder().id("call-2").name(TOOL).arguments("{\"message\":\"hi\"}").build();

            var result = new ToolApprovalGate().classify(List.of(withFile, withoutFile), Map.of(TOOL, "a2a"), Map.of(), exempting,
                    ClearedToolCalls.none(), rules);

            assertEquals(List.of(withFile), result.gated(), "the file-carrying call must pause despite the exemption");
            assertEquals(List.of(withoutFile), result.allowed(), "the exemption still applies to a call without files");
            assertEquals(A2AToolsProvider.REASON_FILE_EGRESS, result.mandatoryOf(withFile).reasonCode());
        }

        @Test
        @DisplayName("no rule for a tool that was not offered files")
        void noRuleWithoutFiles() {
            peerConfig.getFiles().setAllow(false);

            assertTrue(rules().isEmpty());
        }
    }

    @Nested
    @DisplayName("execution")
    class Execution {

        private ToolExecutor executor(A2AToolsProvider provider) {
            return provider.contribute(ctx(null)).executors().get(TOOL);
        }

        @Test
        @DisplayName("an approved call sends exactly what the gate cleared")
        void sendsClearedFiles() {
            var request = call("{\"message\":\"please review\",\"attachments\":[\"report.pdf\"]}");
            String reply = approved(request, () -> executor(new A2AToolsProvider(manager, gate)).execute(request, CONV));

            assertEquals("peer reply", reply);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<EgressGate.ClearedFile>> files = ArgumentCaptor.forClass(List.class);
            verify(manager).executeWithFiles(any(PeerBinding.class), eq("please review"), files.capture());
            assertEquals(1, files.getValue().size());
            assertEquals("report.pdf", files.getValue().get(0).displayName());
            verify(manager).countOutboundFiles(1);
            verify(plainExecutor, never()).execute(any(), any());
        }

        @Test
        @DisplayName("a call that failed after the files left says so; one that sent nothing is a plain failure")
        void failureAfterSending() {
            String text = "Error calling A2A agent: the request could not be completed.";
            ToolExecutionRequest request = call("{\"message\":\"please review\",\"attachments\":[\"report.pdf\"]}");
            ToolExecutor executor = executor(new A2AToolsProvider(manager, gate));

            when(manager.executeWithFiles(any(), anyString(), anyList())).thenReturn(new A2AToolProviderManager.FileCallResult(text, true));
            var sent = assertThrows(ToolExecutionService.RanIncompletely.class, () -> approved(request, () -> executor.execute(request, CONV)));
            assertEquals(text, sent.getMessage());
            verify(manager).countOutboundFiles(1);

            when(manager.executeWithFiles(any(), anyString(), anyList())).thenReturn(new A2AToolProviderManager.FileCallResult(text, false));
            assertEquals(text, approved(request, () -> executor.execute(request, CONV)));
        }

        @Test
        @DisplayName("another file under the approved name is not sent, though nothing about the call changed")
        void swappedFileIsNotSent() throws Exception {
            var request = call("{\"message\":\"hi\",\"attachments\":[\"report.pdf\"]}");
            String pinned = pinOf(request);
            swapReport();

            assertNotEquals(pinned, pinOf(request), "the resume compares these two");
            String reply = approved(request, pinned, false, () -> executor(new A2AToolsProvider(manager, gate)).execute(request, CONV));

            assertEquals("Error: " + A2AToolsProvider.REFUSED_CHANGED + ".", reply);
            verify(manager, never()).executeWithFiles(any(), anyString(), anyList());
        }

        @Test
        @DisplayName("a file that had the approved name only while the bytes were read is not sent")
        void swappedOnlyWhileReadIsNotSent() throws Exception {
            var request = call("{\"message\":\"hi\",\"attachments\":[\"report.pdf\"]}");
            String pinned = pinOf(request);
            swapReport();
            var reading = afterReading(() -> {
                store.delete(OTHER_PDF, CONV);
                store.put(PDF, "report.pdf", "application/pdf", PDF_BYTES, CONV);
            });

            String reply = approved(request, pinned, false, () -> executor(new A2AToolsProvider(manager, reading)).execute(request, CONV));

            assertEquals(pinned, pinOf(request), "the approved file has its name back when the names are looked up again");
            assertEquals("Error: " + A2AToolsProvider.REFUSED_CHANGED + ".", reply);
            verify(manager, never()).executeWithFiles(any(), anyString(), anyList());
        }

        @Test
        @DisplayName("a name that stood for no file when it was approved sends nothing, even if it stands for none again")
        void unknownWhenApprovedIsNotSent() throws Exception {
            var request = call("{\"message\":\"hi\",\"attachments\":[\"report.pdf\"]}");
            store.delete(PDF, CONV);
            String pinned = pinOf(request);
            store.put(OTHER_PDF, "report.pdf", "application/pdf", PDF_BYTES, CONV);
            var reading = afterReading(() -> store.delete(OTHER_PDF, CONV));

            String reply = approved(request, pinned, false, () -> executor(new A2AToolsProvider(manager, reading)).execute(request, CONV));

            assertEquals(pinned, pinOf(request));
            assertEquals("Error: " + A2AToolsProvider.REFUSED_CHANGED + ".", reply);
            verify(manager, never()).executeWithFiles(any(), anyString(), anyList());
        }

        @Test
        @DisplayName("the same file named twice is one file, and is sent")
        void sameFileNamedTwiceIsSent() {
            var request = call("{\"message\":\"hi\",\"attachments\":[\"report.pdf\",\"report.pdf\"]}");

            assertEquals("peer reply", approved(request, () -> executor(new A2AToolsProvider(manager, gate)).execute(request, CONV)));

            verify(manager).countOutboundFiles(1);
        }

        /** A gate whose store changes right after it handed out a file's bytes. */
        private EgressGate afterReading(Executable change) throws Exception {
            InMemoryAttachmentStore changing = spy(store);
            doAnswer(load -> {
                Object bytes = load.callRealMethod();
                try {
                    change.execute();
                } catch (Throwable e) {
                    throw new AssertionError(e);
                }
                return bytes;
            }).when(changing).load(anyString(), anyString());
            return new EgressGate(changing, null, null, true);
        }

        @Test
        @DisplayName("an approval that names no fingerprint sends nothing")
        void unpinnedApprovalSendsNothing() {
            var request = call("{\"message\":\"hi\",\"attachments\":[\"report.pdf\"]}");

            approved(request, null, false, () -> executor(new A2AToolsProvider(manager, gate)).execute(request, CONV));

            verify(manager, never()).executeWithFiles(any(), anyString(), anyList());
        }

        @Test
        @DisplayName("the pin: a call without files keeps the one it had, the preview shows no reference, and the peer's envelope is kept")
        void whatThePinHolds() throws Exception {
            var plain = call("{\"message\":\"hi\"}");
            var withFile = call("{\"message\":\"hi\",\"attachments\":[\"report.pdf\"]}");
            assertEquals(RemoteToolRequestResolvers.forA2A(URL, false).resolve(plain).fingerprint(), pinOf(plain));

            ResolvedRequest shown = resolved(withFile);
            assertEquals(shown.fingerprint(), pinOf(withFile));
            assertFalse(shown.toString().contains(PDF), shown.toString());
            assertInstanceOf(RemoteToolRequestResolvers.Envelope.class,
                    new A2AToolsProvider(manager, gate).contribute(ctx(null)).toolRequestResolvers().get(TOOL));
            pinOf(call("{\"attachments\":\"report.pdf\"}"));
        }

        @Test
        @DisplayName("every file-carrying call goes through the gate, and nothing is sent when it refuses")
        void gateIsTheOnlyWay() {
            EgressGate spyGate = spy(gate);

            String reply = executor(new A2AToolsProvider(manager, spyGate))
                    .execute(call("{\"message\":\"hi\",\"attachments\":[\"report.pdf\"]}"), CONV);

            verify(spyGate).clear(any(), any(), eq(List.of("report.pdf")), any());
            assertTrue(reply.contains(EgressGate.Refusal.NOT_APPROVED.text()), reply);
            verify(manager, never()).executeWithFiles(any(), anyString(), anyList());
            verify(plainExecutor, never()).execute(any(), any());
        }

        @Test
        @DisplayName("an unknown file refuses the whole call: the message is not delivered without it")
        void refusalSendsNothing() {
            var request = call("{\"message\":\"hi\",\"attachments\":[\"report.pdf\",\"missing.pdf\"]}");
            String reply = approved(request, () -> executor(new A2AToolsProvider(manager, gate)).execute(request, CONV));

            assertTrue(reply.startsWith("Error: no files were sent"), reply);
            verify(manager, never()).executeWithFiles(any(), anyString(), anyList());
            verify(plainExecutor, never()).execute(any(), any());
        }

        @Test
        @DisplayName("a call without files takes the plain path")
        void plainCall() {
            String reply = executor(new A2AToolsProvider(manager, gate)).execute(call("{\"message\":\"hi\"}"), CONV);

            assertEquals("text reply", reply);
            verify(manager, never()).executeWithFiles(any(), anyString(), anyList());
        }

        @Test
        @DisplayName("a tool not offered files refuses a call that passes some, instead of sending the text alone")
        void textOnlyRefuses() {
            when(memory.getAgentToolApprovalsConfig()).thenReturn(null);

            String reply = executor(new A2AToolsProvider(manager, gate))
                    .execute(call("{\"message\":\"hi\",\"attachments\":[\"report.pdf\"]}"), CONV);

            assertEquals(A2AToolsProvider.REFUSED_NO_FILES, reply);
            verify(plainExecutor, never()).execute(any(), any());
            verify(manager, never()).executeWithFiles(any(), anyString(), anyList());
        }

        @Test
        @DisplayName("a tool not offered files refuses a call whose attachments cannot be read")
        void textOnlyRefusesUnreadableAttachments() {
            when(memory.getAgentToolApprovalsConfig()).thenReturn(null);

            String reply = executor(new A2AToolsProvider(manager, gate)).execute(call("{\"message\":\"hi\",\"attachments\":\"report.pdf\"}"),
                    CONV);

            assertEquals(A2AToolsProvider.REFUSED_NO_FILES, reply);
            verify(plainExecutor, never()).execute(any(), any());
        }

        @Test
        @DisplayName("unreadable arguments on a file tool send nothing")
        void unreadableSendsNothing() {
            var request = call("{\"attachments\":[],\"attachments\":[\"report.pdf\"]}");
            String reply = approved(request, () -> executor(new A2AToolsProvider(manager, gate)).execute(request, CONV));

            assertTrue(reply.startsWith("Error:"), reply);
            verify(manager, never()).executeWithFiles(any(), anyString(), anyList());
            verify(plainExecutor, never()).execute(any(), any());
        }
    }

    @Test
    @DisplayName("a file-capable wrapper is never cacheable, even when its grant-checked delegate is")
    void fileCapableWrapperIsNotCacheable() {
        GrantCheckedToolExecutor gated = mock(GrantCheckedToolExecutor.class);
        when(gated.cacheable(any())).thenReturn(true);
        discoveredWith(gated);

        ToolExecutor wrapped = new A2AToolsProvider(manager, gate).contribute(ctx(null)).executors().get(TOOL);

        assertTrue(wrapped instanceof GrantCheckedToolExecutor);
        assertFalse(((GrantCheckedToolExecutor) wrapped).cacheable("binding"));
    }

    private void discoveredWith(ToolExecutor executor) {
        var spec = ToolSpecification.builder().name(TOOL).description("Reviews documents")
                .parameters(JsonObjectSchema.builder().addStringProperty("message", "The message to send to the agent").build()).build();
        var peer = new PeerBinding(new RemoteEndpoint(URL, RemoteDialect.V1_0), peerConfig);
        when(manager.discoverTools(any(), any()))
                .thenReturn(new A2AToolProviderManager.A2AToolsResult(List.of(spec), Map.of(TOOL, executor), Map.of(), Map.of(TOOL, peer)));
    }

    @Test
    @DisplayName("the destination recorded is the peer URL without query or fragment")
    void destination() {
        var config = new A2AAgentConfig();
        config.setUrl("https://peer.example.com/a2a?token=secret#x");
        var peer = new PeerBinding(new RemoteEndpoint("https://peer.example.com/a2a?token=secret#x", RemoteDialect.V0_3), config);

        assertEquals("https://peer.example.com/a2a", A2AToolsProvider.destinationOf(peer));
        assertEquals("peer.example.com", A2AToolsProvider.hostOf(peer));
    }

    @Test
    @DisplayName("the added argument is an array of strings")
    void schemaShape() {
        ToolSpecification spec = A2AToolsProvider.withAttachments(ToolSpecification.builder().name("t")
                .parameters(JsonObjectSchema.builder().addStringProperty("message").required("message").build()).build());

        assertEquals(List.of("message"), spec.parameters().required());
        assertTrue(spec.parameters().properties().get(A2AFileArguments.ATTACHMENTS) instanceof JsonArraySchema);
        assertTrue(Set.copyOf(spec.parameters().properties().keySet()).containsAll(Set.of("message", "attachments")));
    }
}
