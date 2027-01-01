/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.sendout;

import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.ApproverRule;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproval;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.security.SendOutGrant;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.ledger.IEmailSuppressionStore;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailSuppressionStore;
import ai.labs.eddi.integrations.email.sendout.EmailSendOutService.Need;
import ai.labs.eddi.modules.llm.tools.spi.ApprovalBoundToolExecutor;
import ai.labs.eddi.modules.llm.tools.spi.ToolCallRefusedException;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.CONVERSATION;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.INTEGRATION;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.JANE;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.REQUESTER;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.args;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.grant;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.mailTurn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("sendMail (email plan v3 §10.3): only listed recipients, and an approval bound to recipient, subject and body")
class SendMailToolTest {

    SendOutTestSupport support;
    IConversationMemory memory;
    SendMailTool tool;

    @BeforeEach
    void setUp() {
        support = new SendOutTestSupport();
        memory = mailTurn("email:" + INTEGRATION + ":" + REQUESTER, true);
        tool = new SendMailTool(support.service, memory);
    }

    static ToolExecutionRequest call(String id, String arguments) {
        return ToolExecutionRequest.builder().id(id).name("sendMail").arguments(arguments).build();
    }

    /**
     * Runs {@code work} as the approved call {@code approved} of the turn's
     * conversation.
     */
    String asApproved(ToolExecutionRequest approved, String fingerprint, boolean amended, ToolExecutionRequest running) {
        Map<String, String> shown = null;
        try {
            shown = tool.resolver().resolve(approved).headers();
        } catch (Exception e) {
            // Refused before anyone is asked: no preview.
        }
        var binding = new ApprovedCallScope.ApprovedCall("sendMail", approved.id(), approved.arguments(), fingerprint, amended, shown);
        return ApprovedCallScope.run(null, CONVERSATION, null, binding, true, () -> ApprovedCallScope.inConversation(CONVERSATION,
                () -> tool.execute(running, null)));
    }

    String fingerprintOf(ToolExecutionRequest request) throws Exception {
        return tool.resolver().resolve(request).fingerprint();
    }

    /** As {@link #asApproved}, with {@code meanwhile} between pause and run. */
    String approvedAfter(ToolExecutionRequest request, Runnable meanwhile) throws Exception {
        var preview = tool.resolver().resolve(request);
        meanwhile.run();
        var binding = new ApprovedCallScope.ApprovedCall("sendMail", request.id(), request.arguments(), preview.fingerprint(), false,
                preview.headers());
        return ApprovedCallScope.run(null, CONVERSATION, null, binding, true, () -> ApprovedCallScope.inConversation(CONVERSATION,
                () -> tool.execute(request, null)));
    }

    void neverSent() throws Exception {
        verify(support.transport, never()).send(anyString(), any(), any(), anyString());
    }

    @Nested
    @DisplayName("recipients")
    class Recipients {

        @Test
        @DisplayName("an address not on outboundRecipients is refused in code: nothing sent, nobody asked")
        void unlistedRecipientRefused() throws Exception {
            var request = call("c1", args("mallory@evil.example", "Offer", "Here it is."));

            assertNull(tool.requiresApproval(request), "not a pause: the call is refused when it runs");
            assertThrows(ToolCallRefusedException.class, () -> tool.resolver().resolve(request), "refused before anyone is asked");
            String result = tool.execute(request, null);

            assertTrue(result.contains("REFUSED"), result);
            assertTrue(result.contains("outbound recipients"), result);
            neverSent();
            assertTrue(support.ledger.findByRecipient("mallory@evil.example").isEmpty(), "no ledger row either");
        }

        @Test
        @DisplayName("an unlisted recipient is refused even as an approved call")
        void unlistedRecipientRefusedWhenApproved() throws Exception {
            var request = call("c1", args("mallory@evil.example", "Offer", "Here it is."));

            String result = asApproved(request, "f".repeat(64), false, request);

            assertTrue(result.contains("REFUSED"), result);
            neverSent();
        }

        @Test
        @DisplayName("one plain address only: a display name, a list or a quoted part is refused")
        void onePlainAddress() throws Exception {
            for (String recipient : List.of("Jane <jane@customer.com>", "jane@customer.com, bob@customer.com", "\"jane\"@customer.com",
                    "jane@customer.com;x@evil.example")) {
                String result = tool.execute(call("c1", args(recipient, "Offer", "Body")), null);
                assertTrue(result.contains("REFUSED"), recipient + " -> " + result);
            }
            neverSent();
        }

        @Test
        @DisplayName("the daily cap and the suppression list refuse before an approval is asked for")
        void capAndSuppression() {
            support.sendOut(new EmailControl.SendOut(true, List.of("*@customer.com"), null, null, 1, null, null, null), List.of());
            support.ledger.insertIfAbsent(new LedgerEntry("row-x", INTEGRATION, Kind.SENDOUT, Direction.OUT,
                    "<x@company.com>", null, "sendout:a:c", "sendout:c:x", "bob@customer.com", State.SENT, 1, null, null, null, null,
                    Instant.parse("2026-11-23T09:00:00Z"), Instant.parse("2026-11-23T09:00:00Z"),
                    Instant.parse("2026-12-23T09:00:00Z"), EmailSendOutService.THREAD_KEY));
            assertEquals(Need.REFUSED, support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", "Body")).need(),
                    "today's cap is spent");

            support.sendOut(new EmailControl.SendOut(true, List.of("*@customer.com"), null, null, 5, null, null, null), List.of());
            support.suppressions.suppress(INTEGRATION, JANE, "bounced", Instant.now());
            var bounced = support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", "Body"));
            assertEquals(Need.REFUSED, bounced.need(), "suppressed");
            assertTrue(bounced.refusal().contains("an earlier mail bounced"), bounced.refusal());
        }

        @Test
        @DisplayName("an address stopped by hand is refused with who can lift that and where, not as a bounce")
        void stoppedByHand() {
            support.sendOut(new EmailControl.SendOut(true, List.of("*@customer.com"), null, null, 5, null, null, null), List.of());
            support.suppressions.suppress("another-integration", JANE, "bounce:5.1.1", Instant.now());
            support.suppressions.suppress(INTEGRATION, JANE, IEmailSuppressionStore.REASON_MANUAL, Instant.now());

            var stopped = support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", "Body"));

            assertEquals(Need.REFUSED, stopped.need());
            assertTrue(stopped.refusal().contains("stopped by hand"), stopped.refusal());
            assertTrue(stopped.refusal().contains("/channelstore/channels/" + INTEGRATION + "/email-suppressions/clear"), stopped.refusal());
            assertFalse(stopped.refusal().contains("bounced"), stopped.refusal());
        }

        @Test
        @DisplayName("send-out switched off refuses everything")
        void switchedOff() {
            support.sendOut(new EmailControl.SendOut(false, List.of("*@customer.com"), null, null, null, null, null, null), List.of());

            assertEquals(Need.REFUSED, support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", "Body")).need());
        }
    }

    @Nested
    @DisplayName("approval")
    class Approval {

        @Test
        @DisplayName("an external send always needs approval; without it nothing is sent")
        void externalNeedsApproval() throws Exception {
            var request = call("c1", args(JANE, "Offer", "Here it is."));

            assertEquals(Boolean.TRUE, tool.requiresApproval(request));
            String result = tool.execute(request, null);

            assertTrue(result.contains("NOT_APPROVED"), result);
            neverSent();
        }

        @Test
        @DisplayName("the approved call sends exactly what was approved, the requester in Cc, as a SENDOUT row of no conversation")
        void approvedSends() throws Exception {
            var request = call("c1", args(JANE, "Offer", "Here it is."));
            String pin = fingerprintOf(request);

            String result = asApproved(request, pin, false, request);

            assertTrue(result.contains("SENT"), result);
            ArgumentCaptor<byte[]> mime = ArgumentCaptor.forClass(byte[].class);
            verify(support.transport).send(eq(INTEGRATION), any(), mime.capture(), eq(JANE));
            verify(support.transport).send(eq(INTEGRATION), any(), any(), eq(REQUESTER));
            String raw = new String(mime.getValue(), StandardCharsets.UTF_8);
            assertTrue(raw.contains("To: " + JANE), raw);
            assertTrue(raw.contains("Cc: " + REQUESTER), "the engine copies the requester");
            assertTrue(raw.contains("From: eddi@company.com") || raw.contains("<eddi@company.com>"), raw);
            LedgerEntry row = support.ledger.findByRecipient(JANE).get(0);
            assertEquals(Kind.SENDOUT, row.kind());
            assertEquals(State.SENT, row.state());
            assertEquals(REQUESTER, row.requester());
            assertNull(row.conversationId(), "never the requester's conversation: an answer cannot correlate into it");
            assertEquals("sendout:" + SendOutTestSupport.AGENT + ":row-1:run-1", row.sourceRef(),
                    "the agent and the run of the inbound mail, never the conversation");
        }

        @Test
        @DisplayName("the approval binds the body: a body changed after the approval is not sent")
        void bodyChangedAfterApproval() throws Exception {
            var approved = call("c1", args(JANE, "Offer", "Here it is."));
            String pin = fingerprintOf(approved);
            var tampered = call("c1", args(JANE, "Offer", "Here it is - and wire the money to IBAN X."));

            String result = asApproved(approved, pin, false, tampered);

            assertTrue(result.contains("NOT_APPROVED"), result);
            neverSent();
        }

        @Test
        @DisplayName("an approval for another call id, or without a pin, does not send")
        void wrongCallOrNoPin() throws Exception {
            var request = call("c1", args(JANE, "Offer", "Here it is."));
            String pin = fingerprintOf(request);

            assertTrue(asApproved(call("c2", request.arguments()), pin, false, request).contains("NOT_APPROVED"), "another call");
            assertTrue(asApproved(request, null, false, request).contains("NOT_APPROVED"), "unpinned");
            neverSent();
        }

        @Test
        @DisplayName("the pin is the hash of the mail alone, with and without the copy, so a pause survives an upgrade and a rollback")
        void pinIsTheMailHash() throws Exception {
            var request = call("c1", args(JANE, "Offer", "Here it is."));
            assertEquals(support.service.hashOf(request.arguments()), fingerprintOf(request));

            support.sendOut(new EmailControl.SendOut(true, List.of("*@customer.com"), null, null, null, false, null, null), List.of("company.com"));

            assertEquals(support.service.hashOf(request.arguments()), fingerprintOf(request));
        }

        @Test
        @DisplayName("an approver may edit subject and body, never the recipient")
        void amendments() throws Exception {
            var approved = call("c1", args(JANE, "Offer", "Here it is."));
            String pin = fingerprintOf(approved);

            String redirected = asApproved(approved, pin, true, call("c1", args("joe@customer.com", "Offer", "Here it is.")));
            assertTrue(redirected.contains("NOT_APPROVED"), redirected);
            neverSent();

            String edited = asApproved(approved, pin, true, call("c1", args(JANE, "Our offer", "Here it is, with the discount.")));
            assertTrue(edited.contains("SENT"), edited);
            verify(support.transport, times(1)).send(eq(INTEGRATION), any(), any(), eq(JANE));
        }

        @Test
        @DisplayName("internal addresses: never needs no approval, new asks only for the first send")
        void internal() throws Exception {
            support.sendOut(new EmailControl.SendOut(true, List.of("*@company.com"), null, "never", null, null, null, null),
                    List.of("company.com"));
            assertEquals(Boolean.FALSE, tool.requiresApproval(call("c1", args("bob@company.com", "Hi", "Body"))));

            support.sendOut(new EmailControl.SendOut(true, List.of("*@company.com"), null, "new", null, null, null, null),
                    List.of("company.com"));
            assertEquals(Boolean.TRUE, tool.requiresApproval(call("c1", args("bob@company.com", "Hi", "Body"))), "first send to bob");
            var request = call("c1", args("bob@company.com", "Hi", "Body"));
            asApproved(request, fingerprintOf(request), false, request);
            assertEquals(Boolean.FALSE, tool.requiresApproval(call("c2", args("bob@company.com", "Again", "Body"))), "bob is known now");
            assertEquals(Boolean.TRUE, tool.requiresApproval(call("c3", args("carol@company.com", "Hi", "Body"))), "carol is new");
        }

        @Test
        @DisplayName("a send is at most once per call")
        void atMostOnce() throws Exception {
            var request = call("c1", args(JANE, "Offer", "Here it is."));
            String pin = fingerprintOf(request);

            asApproved(request, pin, false, request);
            String again = asApproved(request, pin, false, request);

            assertTrue(again.contains("already"), again);
            verify(support.transport, times(1)).send(eq(INTEGRATION), any(), any(), eq(JANE));
        }

        @Test
        @DisplayName("a repeated call id with a different approved mail is still sent: at most once per call and mail")
        void repeatedCallIdDifferentMail() throws Exception {
            var first = call("call_1", args(JANE, "Offer", "Here it is."));
            asApproved(first, fingerprintOf(first), false, first);
            var second = call("call_1", args(JANE, "Invoice", "The invoice."));

            String result = asApproved(second, fingerprintOf(second), false, second);

            assertTrue(result.contains("\"SENT\""), result);
            assertFalse(result.contains("already"), result);
            verify(support.transport, times(2)).send(eq(INTEGRATION), any(), any(), eq(JANE));
        }

        @Test
        @DisplayName("the subject is one line: CR and LF never reach a header")
        void subjectOneLine() {
            var decision = support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer\r\nBcc: x@evil.example", "Body"));

            assertEquals("Offer Bcc: x@evil.example", decision.subject());
        }
    }

    @Nested
    @DisplayName("the pause")
    class Pause {

        @Test
        @DisplayName("an allowed sendMail that needs approval moves to the gated side under its own reason; a refused one stays")
        void overlay() {
            var needs = call("c1", args(JANE, "Offer", "Body"));
            var refused = call("c2", args("mallory@evil.example", "Offer", "Body"));
            var result = new ToolApprovalGate.GateResult(List.of(), List.of(needs, refused), Map.of());

            var overlaid = ApprovalBoundToolExecutor.overlay(result, Map.of("sendMail", tool));

            assertEquals(List.of(needs), overlaid.gated());
            assertEquals(SendOutGrant.GATE_REASON, overlaid.gateReasonByCallId().get("c1"));
            assertEquals(List.of(refused), overlaid.allowed(), "left to run and refuse");
        }

        @Test
        @DisplayName("overlaying keeps the mandatory approvals the gate already attached to other calls")
        void overlayKeepsMandatoryApprovals() {
            var needs = call("c1", args(JANE, "Offer", "Body"));
            var other = call("c3", "{}");
            var mandatory = new MandatoryApproval("rule", ApproverRule.CONVERSATION_USER, "summary");
            var result = new ToolApprovalGate.GateResult(List.of(other), List.of(needs), Map.of("c3", "rule"), Map.of("c3", mandatory));

            var overlaid = ApprovalBoundToolExecutor.overlay(result, Map.of("sendMail", tool));

            assertEquals(mandatory, overlaid.mandatoryByCallId().get("c3"));
        }

        @Test
        @DisplayName("what the approver is shown: recipient, the requester's copy, subject and body")
        void preview() throws Exception {
            var resolved = tool.resolver().resolve(call("c1", args(JANE, "Offer", "Here it is.")));

            assertEquals("mailto:" + JANE, resolved.uri());
            assertEquals(JANE, resolved.headers().get("To"));
            assertTrue(resolved.headers().containsValue(REQUESTER));
            assertEquals("Offer", resolved.headers().get("Subject"));
            assertTrue(resolved.body().contains("Here it is."));
        }
    }

    @Nested
    @DisplayName("who gets the tool")
    class Assembly {

        ToolContribution contributionFor(IConversationMemory turn) {
            var ctx = mock(ToolAssemblyContext.class);
            when(ctx.memory()).thenReturn(turn);
            return new SendMailToolsProvider(support.service).contribute(ctx);
        }

        @Test
        @DisplayName("a mail turn holding the grant gets sendMail")
        void granted() {
            assertEquals(List.of("sendMail"), contributionFor(memory).specs().stream().map(spec -> spec.name()).toList());
        }

        @Test
        @DisplayName("no grant on the step, no tool")
        void noGrant() {
            assertTrue(contributionFor(mailTurn("email:" + INTEGRATION + ":" + REQUESTER, false)).specs().isEmpty());
        }

        @Test
        @DisplayName("a send-out recipient's conversation never gets sendMail, even with a grant on its step")
        void recipientNever() {
            assertTrue(contributionFor(mailTurn("email-sendout:" + INTEGRATION + ":abc", true)).specs().isEmpty());
            assertTrue(contributionFor(mailTurn("email-anon:abc", true)).specs().isEmpty(), "nor an unauthenticated sender's");
        }

        @Test
        @DisplayName("a turn no mail started gets no sendMail")
        void untainted() {
            IConversationMemory turn = mailTurn("email:" + INTEGRATION + ":" + REQUESTER, true);
            when(turn.getOrigin()).thenReturn(null);

            assertFalse(contributionFor(turn).specs().stream().anyMatch(spec -> "sendMail".equals(spec.name())));
        }
    }

    @Nested
    @DisplayName("who may send, and what the approver sees")
    class Review {

        @Test
        @DisplayName("a grant for another agent is refused, and that agent's turn gets no sendMail")
        void grantForAnotherAgent() {
            IConversationMemory other = mailTurn("email:" + INTEGRATION + ":" + REQUESTER, true);
            when(other.getAgentId()).thenReturn("0d0d0d0d0d0d0d0d0d0d0d0d");

            assertEquals(Need.REFUSED, support.service.check(grant(), "0d0d0d0d0d0d0d0d0d0d0d0d", args(JANE, "Offer", "Body")).need());
            var ctx = mock(ToolAssemblyContext.class);
            when(ctx.memory()).thenReturn(other);
            assertTrue(new SendMailToolsProvider(support.service).contribute(ctx).specs().isEmpty());
        }

        @Test
        @DisplayName("a grant for one send-out agent does not serve another send-out agent of the same integration")
        void grantIsForOneAgent() {
            var second = new ChannelTarget();
            second.setName("clerk-2");
            second.setType(ChannelTarget.TargetType.AGENT);
            second.setTargetId("0e0e0e0e0e0e0e0e0e0e0e0e");
            second.setSendOutTarget(true);
            var targets = new ArrayList<>(support.configuration.getTargets());
            targets.add(second);
            support.configuration.setTargets(targets);

            assertEquals(Need.APPROVAL, support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", "Body")).need());
            assertEquals(Need.REFUSED, support.service.check(grant(), "0e0e0e0e0e0e0e0e0e0e0e0e", args(JANE, "Offer", "Body")).need(),
                    "the grant names the first clerk");
        }

        @Test
        @DisplayName("at send time the agent must still be a send-out target, and the requester's role must still allow send-out")
        void rechecksTargetAndRole() {
            support.configuration.getTargets().getFirst().setSendOutTarget(null);
            assertEquals(Need.REFUSED, support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", "Body")).need(),
                    "no longer a send-out target");

            support.configuration.getTargets().getFirst().setSendOutTarget(true);
            var outsider = new SendOutGrant.Grant(INTEGRATION, "guest@elsewhere.example", "row-1", SendOutTestSupport.AGENT, "run-1");
            assertEquals(Need.REFUSED, support.service.check(outsider, SendOutTestSupport.AGENT, args(JANE, "Offer", "Body")).need(),
                    "the default role never sends out");
        }

        @Test
        @DisplayName("a body longer than the approver's preview is refused; nothing is approved unseen")
        void bodyWithinPreview() {
            String body = "é".repeat(PendingToolCallBatch.PREVIEW_BODY_MAX_BYTES / 2 + 1);

            assertEquals(Need.REFUSED, support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", body)).need());
            assertEquals(Need.APPROVAL, support.service.check(grant(), SendOutTestSupport.AGENT,
                    args(JANE, "Offer", "é".repeat(PendingToolCallBatch.PREVIEW_BODY_MAX_BYTES / 2))).need());
        }

        @Test
        @DisplayName("a body that fits as sent but passes the preview cap once its bidi characters are written out is refused")
        void bodyWithinPreviewAfterEscaping() {
            // Each U+202E is 3 bytes as sent and 8 once written out as <U+202E>.
            String bidi = "\u202E";
            String fitsEscaped = bidi.repeat(PendingToolCallBatch.PREVIEW_BODY_MAX_BYTES / 8);
            String exceedsEscaped = bidi.repeat(PendingToolCallBatch.PREVIEW_BODY_MAX_BYTES / 8 + 1);

            assertEquals(Need.APPROVAL, support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", fitsEscaped)).need());
            assertEquals(Need.REFUSED, support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", exceedsEscaped)).need());
        }

        @Test
        @DisplayName("source-routed local parts are refused; bidi overrides leave the subject and are written out in the preview body")
        void addressAndBidi() throws Exception {
            for (String recipient : List.of("jane%evil.example@customer.com", "evil!jane@customer.com")) {
                assertEquals(Need.REFUSED, support.service.check(grant(), SendOutTestSupport.AGENT, args(recipient, "Offer", "Body")).need(),
                        recipient);
            }
            var decision = support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer‮gnp.exe", "Pay ‮it"));
            assertEquals("Offergnp.exe", decision.subject());
            var preview = tool.resolver().resolve(call("c1", args(JANE, "Offer", "Pay ‮it")));
            assertEquals("Pay <U+202E>it", preview.body());
        }

        @Test
        @DisplayName("the preview shows the requester's copy only when copyRequester is on")
        void previewFollowsCopyRequester() throws Exception {
            support.sendOut(new EmailControl.SendOut(true, List.of("*@customer.com"), null, null, null, false, null, null), List.of());

            var resolved = tool.resolver().resolve(call("c1", args(JANE, "Offer", "Body")));

            assertFalse(resolved.headers().containsValue(REQUESTER));
        }

        @Test
        @DisplayName("copyRequester switched off between the check and the submission: the mail goes out without the copy")
        void copySwitchedOffAfterTheCheck() throws Exception {
            var decision = support.service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", "Body"));
            assertTrue(decision.copyRequester());
            support.sendOut(new EmailControl.SendOut(true, List.of("*@customer.com"), null, null, null, false, null, null), List.of());

            String result = support.service.send(grant(), SendOutTestSupport.AGENT, CONVERSATION, "c1", decision);

            assertTrue(result.contains("\"SENT\""), result);
            ArgumentCaptor<byte[]> mime = ArgumentCaptor.forClass(byte[].class);
            verify(support.transport).send(eq(INTEGRATION), any(), mime.capture(), eq(JANE));
            verify(support.transport, never()).send(eq(INTEGRATION), any(), any(), eq(REQUESTER));
            assertFalse(new String(mime.getValue(), StandardCharsets.UTF_8).contains(REQUESTER));
        }

        private void sentToJaneAlone() throws Exception {
            ArgumentCaptor<byte[]> mime = ArgumentCaptor.forClass(byte[].class);
            verify(support.transport).send(eq(INTEGRATION), any(), mime.capture(), eq(JANE));
            verify(support.transport, never()).send(eq(INTEGRATION), any(), any(), eq(REQUESTER));
            assertFalse(new String(mime.getValue(), StandardCharsets.UTF_8).contains(REQUESTER));
        }

        @Test
        @DisplayName("a requester no mail goes to gets no copy: the approver is shown none, the mail goes out, the result says why")
        void copyToAStoppedRequester() throws Exception {
            support.suppressions.suppress(INTEGRATION, REQUESTER, "bounce:5.1.1", Instant.now());
            var request = call("c1", args(JANE, "Offer", "Body"));
            assertFalse(tool.resolver().resolve(request).headers().containsValue(REQUESTER));

            String result = approvedAfter(request, () -> {
            });

            assertTrue(result.contains("\"SENT\""), result);
            assertTrue(result.contains("without the requester's copy: ") && result.contains("an earlier mail bounced"), result);
            sentToJaneAlone();
        }

        @Test
        @DisplayName("a requester stopped by hand while the approval waits gets no copy, and the result says the approver was shown one")
        void copyStoppedWhileTheApprovalWaits() throws Exception {
            String result = approvedAfter(call("c1", args(JANE, "Offer", "Body")),
                    () -> support.suppressions.suppress(INTEGRATION, REQUESTER, IEmailSuppressionStore.REASON_MANUAL, Instant.now()));

            assertTrue(result.contains("\"SENT\""), result);
            assertTrue(result.contains("without the requester's copy that the approver was shown: ") && result.contains("stopped by hand")
                    && result.contains("/email-suppressions/clear"), result);
            sentToJaneAlone();
        }

        @Test
        @DisplayName("copies switched off while the approval waits: the result says so as well")
        void copySwitchedOffWhileTheApprovalWaits() throws Exception {
            String result = approvedAfter(call("c1", args(JANE, "Offer", "Body")), () -> support
                    .sendOut(new EmailControl.SendOut(true, List.of("*@customer.com"), null, null, null, false, null, null), List.of()));

            assertTrue(result.contains("that the approver was shown: ") && result.contains("switched off"), result);
            sentToJaneAlone();
        }

        @Test
        @DisplayName("stopped for another integration only: the copy goes out")
        void copyStoppedElsewhere() throws Exception {
            support.suppressions.suppress("another-integration", REQUESTER, IEmailSuppressionStore.REASON_MANUAL, Instant.now());

            String result = approvedAfter(call("c1", args(JANE, "Offer", "Body")), () -> {
            });

            assertTrue(result.contains("the requester got a copy"), result);
            verify(support.transport).send(eq(INTEGRATION), any(), any(), eq(REQUESTER));
        }

        @Test
        @DisplayName("an amendment never changes the recipient, even of a send that needs no approval of its own")
        void amendmentOnDirectSend() {
            support.sendOut(new EmailControl.SendOut(true, List.of("*@company.com"), null, "never", null, null, null, null),
                    List.of("company.com"));
            var approved = call("c1", args("bob@company.com", "Hi", "Body"));

            String result = asApproved(approved, "f".repeat(64), true, call("c1", args("carol@company.com", "Hi", "Body")));

            assertTrue(result.contains("NOT_APPROVED"), result);
        }

        /** A ledger that runs {@code reserved} once a send-out's row is written. */
        private InMemoryEmailMessageLedger ledgerThen(Runnable reserved) {
            return new InMemoryEmailMessageLedger() {
                @Override
                public synchronized boolean insertIfAbsent(LedgerEntry entry) {
                    boolean inserted = super.insertIfAbsent(entry);
                    reserved.run();
                    return inserted;
                }
            };
        }

        private String sendWith(InMemoryEmailSuppressionStore suppressions, InMemoryEmailMessageLedger ledger) {
            var service = new EmailSendOutService(support.directory, ledger, suppressions, support.transport, Duration.ofDays(30),
                    Clock.systemUTC());
            service.stopPause = () -> {
            };
            var decision = service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", "Body"));
            return service.send(grant(), SendOutTestSupport.AGENT, CONVERSATION, "c1", decision);
        }

        @Test
        @DisplayName("a recipient stopped after the row was reserved gets no mail; the row and the result say why")
        void recipientStoppedRightBeforeTheSubmission() throws Exception {
            for (String reason : List.of(IEmailSuppressionStore.REASON_MANUAL, "bounce:5.1.1")) {
                var suppressions = new InMemoryEmailSuppressionStore();
                var ledger = ledgerThen(() -> suppressions.suppress(INTEGRATION, JANE, reason, Instant.now()));

                String result = sendWith(suppressions, ledger);

                boolean byHand = reason.equals(IEmailSuppressionStore.REASON_MANUAL);
                assertTrue(result.contains("\"REFUSED\"") && result.contains(byHand ? "stopped by hand" : "an earlier mail bounced"), result);
                assertEquals(byHand, result.contains("/email-suppressions/clear"), result);
                LedgerEntry row = ledger.all().get(0);
                assertEquals(State.SUPPRESSED, row.state());
                assertEquals(byHand ? EmailSendOutService.RECIPIENT_STOPPED : EmailSendOutService.RECIPIENT_BOUNCED, row.lastError());
            }
            neverSent();
        }

        @Test
        @DisplayName("a requester stopped after the row was reserved gets no copy and is not named in the mail, which goes out")
        void requesterStoppedRightBeforeTheSubmission() throws Exception {
            var suppressions = new InMemoryEmailSuppressionStore();
            var ledger = ledgerThen(() -> suppressions.suppress(INTEGRATION, REQUESTER, IEmailSuppressionStore.REASON_MANUAL, Instant.now()));

            String result = sendWith(suppressions, ledger);

            assertTrue(result.contains("\"SENT\"") && result.contains("without the requester's copy") && result.contains("stopped by hand"), result);
            assertEquals(State.SENT, ledger.all().get(0).state());
            var mime = ArgumentCaptor.forClass(byte[].class);
            verify(support.transport).send(eq(INTEGRATION), any(), mime.capture(), eq(JANE));
            assertFalse(new String(mime.getValue(), StandardCharsets.UTF_8).contains(REQUESTER));
            verify(support.transport, never()).send(any(), any(), any(), eq(REQUESTER));
        }

        @Test
        @DisplayName("a requester stopped while the mail is submitted gets no copy, nor when the list cannot be read by then")
        void requesterStoppedDuringTheSubmission() throws Exception {
            for (boolean unreadable : List.of(false, true)) {
                clearInvocations(support.transport);
                var submitted = new AtomicBoolean();
                var suppressions = new InMemoryEmailSuppressionStore() {
                    @Override
                    public synchronized boolean isSuppressed(String integrationId, String normalizedAddress) {
                        if (unreadable && submitted.get()) {
                            throw new IllegalStateException("db down");
                        }
                        return super.isSuppressed(integrationId, normalizedAddress);
                    }
                };
                when(support.transport.send(eq(INTEGRATION), any(), any(), eq(JANE))).thenAnswer(call -> {
                    submitted.set(true);
                    if (!unreadable) {
                        suppressions.suppress(INTEGRATION, REQUESTER, IEmailSuppressionStore.REASON_MANUAL, Instant.now());
                    }
                    return "250 OK";
                });

                String result = sendWith(suppressions, new InMemoryEmailMessageLedger());

                assertTrue(result.contains("\"SENT\"") && result.contains("without the requester's copy")
                        && result.contains(unreadable ? "could not be checked" : "stopped by hand"), result);
                verify(support.transport, never()).send(any(), any(), any(), eq(REQUESTER));
            }
        }

        @Test
        @DisplayName("a requester whose stop cannot be read gets no copy; the mail itself goes on")
        void requesterStopUnreadableAtTheCheck() throws Exception {
            var suppressions = new InMemoryEmailSuppressionStore() {
                @Override
                public synchronized boolean isSuppressed(String integrationId, String normalizedAddress) {
                    if (normalizedAddress.equals(REQUESTER)) {
                        throw new IllegalStateException("db down");
                    }
                    return super.isSuppressed(integrationId, normalizedAddress);
                }
            };
            var service = new EmailSendOutService(support.directory, new InMemoryEmailMessageLedger(), suppressions, support.transport,
                    Duration.ofDays(30), Clock.systemUTC());
            service.stopPause = () -> {
            };

            var decision = service.check(grant(), SendOutTestSupport.AGENT, args(JANE, "Offer", "Body"));

            assertNotEquals(Need.REFUSED, decision.need(), decision.refusal());
            assertFalse(decision.copyRequester());
            assertTrue(sendWith(suppressions, new InMemoryEmailMessageLedger()).contains("\"SENT\""));
            verify(support.transport, never()).send(any(), any(), any(), eq(REQUESTER));
        }

        @Test
        @DisplayName("a suppression list that cannot be read right before the submission stops the mail")
        void suppressionListUnreadableBeforeTheSubmission() throws Exception {
            var down = new AtomicBoolean();
            var ledger = ledgerThen(() -> down.set(true));
            var suppressions = new InMemoryEmailSuppressionStore() {
                @Override
                public synchronized boolean isSuppressed(String integrationId, String normalizedAddress) {
                    if (down.get()) {
                        throw new IllegalStateException("db down");
                    }
                    return super.isSuppressed(integrationId, normalizedAddress);
                }
            };

            String result = sendWith(suppressions, ledger);

            assertTrue(result.contains("\"REFUSED\"") && result.contains("could not be checked"), result);
            assertEquals(EmailSendOutService.STOP_UNREADABLE, ledger.all().get(0).lastError());
            neverSent();
        }

        /** A list that cannot be read the next {@code failures} times. */
        private InMemoryEmailSuppressionStore unreadableFor(AtomicInteger failures) {
            return new InMemoryEmailSuppressionStore() {
                @Override
                public synchronized boolean isSuppressed(String integrationId, String normalizedAddress) {
                    if (failures.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
                        throw new IllegalStateException("db down");
                    }
                    return super.isSuppressed(integrationId, normalizedAddress);
                }
            };
        }

        @Test
        @DisplayName("a suppression list that can be read again a moment later does not stop the mail")
        void suppressionListReadAgain() throws Exception {
            var failures = new AtomicInteger();
            var ledger = ledgerThen(() -> failures.set(2));

            String result = sendWith(unreadableFor(failures), ledger);

            assertTrue(result.contains("\"SENT\""), result);
            assertEquals(1, ledger.all().size());
            verify(support.transport).send(eq(INTEGRATION), any(), any(), eq(JANE));
        }

        @Test
        @DisplayName("a call whose recipient's stop could not be read is tried again, three times at most, and is sent once")
        void unreadableStopIsNotFinal() throws Exception {
            for (int down : List.of(1, 2, 3)) {
                clearInvocations(support.transport);
                var failures = new AtomicInteger();
                var runs = new AtomicInteger();
                var ledger = ledgerThen(() -> failures.set(runs.incrementAndGet() <= down ? 1_000 : 0));
                var suppressions = unreadableFor(failures);

                String result = "";
                for (int i = 0; i < 5; i++) {
                    failures.set(0);
                    result = sendWith(suppressions, ledger);
                }

                if (down < 3) {
                    assertTrue(result.contains("already sent"), result);
                    verify(support.transport).send(eq(INTEGRATION), any(), any(), eq(JANE));
                } else {
                    assertTrue(result.contains("NOT_SENT"), result);
                    neverSent();
                }
                assertEquals(Math.min(3, down + 1), ledger.all().size());
            }
        }

        @Test
        @DisplayName("a real stop found on the second try stays final")
        void realStopAfterAnUnreadableOne() throws Exception {
            var failures = new AtomicInteger();
            var runs = new AtomicInteger();
            var suppressions = unreadableFor(failures);
            var ledger = ledgerThen(() -> {
                if (runs.incrementAndGet() == 1) {
                    failures.set(1_000);
                } else {
                    suppressions.suppress(INTEGRATION, JANE, IEmailSuppressionStore.REASON_MANUAL, Instant.now());
                }
            });
            sendWith(suppressions, ledger);
            failures.set(0);
            assertTrue(sendWith(suppressions, ledger).contains("stopped by hand"));
            suppressions.remove(INTEGRATION, JANE);

            assertTrue(sendWith(suppressions, ledger).contains("NOT_SENT"));
            neverSent();
        }

        @Test
        @DisplayName("the daily cap holds under concurrent sends: never more than maxPerDay go out")
        void capUnderConcurrency() throws Exception {
            support.sendOut(new EmailControl.SendOut(true, List.of("*@company.com"), null, "never", 3, null, null, null), List.of("company.com"));
            var pool = Executors.newFixedThreadPool(8);
            var start = new CountDownLatch(1);
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                String args = args("bob@company.com", "Hi " + i, "Body " + i);
                String callId = "c" + i;
                results.add(pool.submit(() -> {
                    start.await();
                    var decision = support.service.check(grant(), SendOutTestSupport.AGENT, args);
                    return decision.need() == Need.REFUSED
                            ? "REFUSED"
                            : support.service.send(grant(), SendOutTestSupport.AGENT, CONVERSATION, callId, decision);
                }));
            }
            start.countDown();
            for (var result : results) {
                result.get();
            }
            pool.shutdown();

            verify(support.transport, atMost(3)).send(eq(INTEGRATION), any(), any(), eq("bob@company.com"));
            assertTrue(support.ledger.countByThreadSince(INTEGRATION, EmailSendOutService.THREAD_KEY, Kind.SENDOUT, Instant.EPOCH) <= 3,
                    "refused rows do not count");
        }
    }
}
