/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.sendout;

import ai.labs.eddi.configs.channels.model.EmailSendOut;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.security.SendOutGrant;
import ai.labs.eddi.integrations.email.sendout.EmailSendOutService.Decision;
import ai.labs.eddi.integrations.email.sendout.EmailSendOutService.Need;
import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.modules.llm.tools.spi.ApprovalBoundToolExecutor;
import ai.labs.eddi.modules.llm.tools.spi.ToolCallRefusedException;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The {@code sendMail} tool of one send-out turn (email plan v3 §10.3): its
 * spec, its executor and its request resolver.
 * <p>
 * <b>The approval binds the request.</b> A send that needs approval runs only
 * as the approved call itself ({@link ApprovedCallScope#approvedCall}), with a
 * fingerprint pinned when the call paused — SHA-256 over the resolved
 * recipient, subject and body — and only when what is about to be sent hashes
 * the same. The requester's copy leaves only when the preview the approver saw
 * showed it. An approver may edit subject and body, never the recipient: an
 * amended call runs only when its recipient is the approved one, and every
 * check runs again on what is sent. The pause is the first layer; this is the
 * boundary, so a path that never paused (a gate switched off, a
 * {@code readOnlyTools} of {@code *}) still cannot send.
 */
public final class SendMailTool implements ApprovalBoundToolExecutor {

    /** The preview's line for the requester's copy; absent when there is none. */
    static final String HEADER_COPY = "Cc (the requester)";
    /** The preview's line for a mail another run may have sent already. */
    static final String HEADER_REPEAT = "Possible repeat";

    private final EmailSendOutService service;
    private final IConversationMemory memory;

    public SendMailTool(EmailSendOutService service, IConversationMemory memory) {
        this.service = service;
        this.memory = memory;
    }

    /** What the model is offered. */
    public static ToolSpecification specification() {
        return ToolSpecification.builder().name(EmailSendOut.TOOL_NAME)
                .description("Send one email to one person outside this conversation, from this mailbox. Only addresses the administrator "
                        + "allowed can be mailed; anything else is refused. A person usually approves the exact recipient, subject and body "
                        + "before it goes out, so say what you sent only once the result says SENT. The requester gets a copy automatically: "
                        + "never add anyone yourself.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("recipient", "Exactly one plain email address, such as jane@customer.com (no name, no list)")
                        .addStringProperty("subject", "The subject, one line")
                        .addStringProperty("body", "The plain-text body of the mail")
                        .required("recipient", "subject", "body").build())
                .build();
    }

    @Override
    public Boolean requiresApproval(ToolExecutionRequest request) {
        Decision decision = service.check(SendOutGrant.of(memory), memory.getAgentId(), request.arguments());
        return switch (decision.need()) {
            case APPROVAL -> Boolean.TRUE;
            case DIRECT -> Boolean.FALSE;
            case REFUSED -> null;
        };
    }

    @Override
    public String gateReason() {
        return SendOutGrant.GATE_REASON;
    }

    /**
     * Pins the call at pause time: what the approver is shown (recipient, the
     * requester's copy, subject, body) and the fingerprint the send is checked
     * against. A call that would be refused is refused here, before anyone is
     * asked.
     */
    public ToolRequestResolver resolver() {
        return request -> {
            SendOutGrant.Grant grant = SendOutGrant.of(memory);
            Decision decision = service.check(grant, memory.getAgentId(), request.arguments());
            if (decision.need() == Need.REFUSED) {
                throw new ToolCallRefusedException(decision.refusal());
            }
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("To", decision.recipient());
            if (grant != null && decision.copyRequester()) {
                headers.put(HEADER_COPY, grant.requester());
            }
            headers.put("Subject", decision.subject());
            headers.put("Recipient is", decision.internal() ? "internal" : "external");
            if (decision.repeated()) {
                headers.put(HEADER_REPEAT, "this request ran more than once, and another run of it already attempted a mail to this "
                        + "address");
            }
            // The body as the approver reads it: bidirectional overrides written out.
            // The fingerprint covers the body as it is sent.
            return new ResolvedRequest("SENDMAIL", "mailto:" + decision.recipient(), Map.of(), headers,
                    EmailSendOutService.escapeForApprover(decision.body()), decision.hash());
        };
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        SendOutGrant.Grant grant = SendOutGrant.of(memory);
        Decision decision = service.check(grant, memory.getAgentId(), request.arguments());
        if (decision.need() == Need.REFUSED) {
            return service.result("REFUSED", decision.refusal());
        }
        // An approver's amendment never changes the recipient, whatever the need: a
        // send that would need no approval of its own is held to it too.
        ApprovedCallScope.ApprovedCall approved = approvedCall(request);
        if (approved != null && approved.amended()) {
            String approvedRecipient = service.recipientOf(approved.approvedArguments());
            if (approvedRecipient == null || !approvedRecipient.equals(decision.recipient())) {
                return service.result("NOT_APPROVED", "The recipient of an approved mail cannot be changed; it was not sent.");
            }
        }
        if (decision.need() == Need.APPROVAL) {
            String refusal = approvalRefusal(approved, decision);
            if (refusal != null) {
                return service.result("NOT_APPROVED", refusal);
            }
        }
        // A person who approves is told of a possible repeat. One that arose while the
        // approval waited was not in the preview, so a new call has to ask again.
        if (decision.repeated() && !approved.showed(HEADER_REPEAT)) {
            return service.result("NOT_APPROVED", "Since this mail was approved, another run of this request attempted a mail to this "
                    + "address, which the approver was not shown; it was not sent. Call sendMail again to ask for a new approval.");
        }
        // Only a copy the approver was shown leaves; without a preview that is not
        // known, so none does. One switched off since is not in the decision.
        if (approved != null && !approved.showed(HEADER_COPY)) {
            decision = decision.withoutCopy();
        }
        return service.send(grant, memory.getAgentId(), memory.getConversationId(), request.id(), decision,
                approved != null && approved.showed(HEADER_REPEAT), approved != null && approved.showed(HEADER_COPY));
    }

    /** The approved call {@code request} runs as, or null when it runs as none. */
    private ApprovedCallScope.ApprovedCall approvedCall(ToolExecutionRequest request) {
        ApprovedCallScope.ApprovedCall approved = ApprovedCallScope.approvedCall(memory.getConversationId());
        return approved != null && EmailSendOut.TOOL_NAME.equals(approved.toolName()) && Objects.equals(approved.callId(), request.id())
                ? approved
                : null;
    }

    /**
     * Why this call may not send as {@code approved}, or null when it sends what
     * was approved.
     */
    private String approvalRefusal(ApprovedCallScope.ApprovedCall approved, Decision decision) {
        if (approved == null) {
            return "This mail needs a person's approval before it is sent; it was not sent.";
        }
        String pinned = approved.requestFingerprint();
        if (pinned == null || !pinned.equals(service.hashOf(approved.approvedArguments()))) {
            return "The approval is not bound to this mail; it was not sent.";
        }
        if (!approved.amended()) {
            // Unamended: exactly the approved recipient, subject and body.
            return pinned.equals(decision.hash()) ? null : "The mail changed after it was approved; it was not sent.";
        }
        // Amended by the approver: subject and body may change, the recipient never.
        String approvedRecipient = service.recipientOf(approved.approvedArguments());
        return approvedRecipient != null && approvedRecipient.equals(decision.recipient())
                ? null
                : "The recipient of an approved mail cannot be changed; it was not sent.";
    }
}
