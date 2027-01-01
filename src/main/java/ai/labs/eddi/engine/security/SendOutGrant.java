/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.model.Context;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The grant of the {@code sendMail} tool to one mail turn (email plan v3 §10):
 * written by the email channel into the reserved context key
 * {@link #CONTEXT_KEY} when a mail from a sender whose role allows send-out
 * reaches a send-out target of an integration with send-out enabled.
 * <p>
 * Deliberately narrow, unlike the taint and the tool ceiling:
 * <ul>
 * <li><b>Per turn.</b> Read from the current step only, never recorded on the
 * conversation: a later turn no mail started (a self-continuation, a
 * check-back) gets no {@code sendMail}. A HITL resume reads the paused step, so
 * an approved send still finds the grant it was asked under.</li>
 * <li><b>Never inherited.</b> A conversation the turn starts (a delegate, a
 * group member) has its own steps and so no grant.</li>
 * <li><b>Only EDDI writes it.</b> {@link ClientContextGuard} removes it from
 * every client's context, and it is honoured only on a turn tainted
 * {@code origin=email}.</li>
 * <li><b>Never for a recipient.</b> A conversation of a send-out recipient
 * ({@code email-sendout:}) or of an unauthenticated sender
 * ({@code email-anon:}) never holds it, whatever its steps say.</li>
 * </ul>
 */
public final class SendOutGrant {

    /** The reserved context key the email channel puts the grant in. */
    public static final String CONTEXT_KEY = "emailSendOut";

    /** Exact step-data key of {@link #CONTEXT_KEY}. */
    static final String STEP_KEY = "context:" + CONTEXT_KEY;

    /** User-id prefix of a send-out recipient's conversation. */
    public static final String RECIPIENT_PREFIX = "email-sendout:";

    /** User-id prefix of an unauthenticated email sender. */
    static final String ANONYMOUS_PREFIX = "email-anon:";

    /**
     * The gate reason of a paused {@code sendMail} call: such a pause is
     * {@code AUTO_REJECT} after the email gate's expiry, whatever the agent's
     * timeout policy — an unanswered send never goes out.
     */
    public static final String GATE_REASON = "email-sendout:approval";

    static final String FIELD_INTEGRATION = "integrationId";
    static final String FIELD_REQUESTER = "requester";
    static final String FIELD_MAIL_ROW = "mailRowId";
    static final String FIELD_AGENT = "agentId";
    static final String FIELD_RUN = "run";

    private SendOutGrant() {
    }

    /**
     * The grant of one mail turn.
     *
     * @param integrationId
     *            the email integration the mail came in on; the send leaves from it
     * @param requester
     *            the authenticated sender who asked, normalised (the only address
     *            the engine may add as a copy)
     * @param mailRowId
     *            the ledger row of the mail that asked
     * @param agentId
     *            the send-out target's agent the grant is for: no other agent's
     *            turn may use it
     * @param run
     *            names this submission of the mail: a mail submitted again after a
     *            crash gets another one, a HITL resume of the turn keeps it. Null
     *            for a turn that paused before the field existed
     */
    public record Grant(String integrationId, String requester, String mailRowId, String agentId, String run) {
    }

    /** The context value for {@link #CONTEXT_KEY}. */
    public static Context contextValue(String integrationId, String requester, String mailRowId, String agentId, String run) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put(FIELD_INTEGRATION, integrationId);
        value.put(FIELD_REQUESTER, requester);
        value.put(FIELD_MAIL_ROW, mailRowId);
        value.put(FIELD_AGENT, agentId);
        value.put(FIELD_RUN, run);
        return new Context(Context.ContextType.object, value);
    }

    /**
     * The grant of the turn {@code memory} is running, or {@code null}: not a mail
     * turn, no grant on the current step, a recipient's or an unauthenticated
     * sender's conversation, or a value that cannot be read.
     */
    public static Grant of(IConversationMemory memory) {
        if (memory == null) {
            return null;
        }
        try {
            String userId = memory.getUserId();
            if (userId == null || isRecipient(userId) || userId.toLowerCase(Locale.ROOT).startsWith(ANONYMOUS_PREFIX)) {
                return null;
            }
            var step = memory.getCurrentStep();
            if (step == null) {
                return null;
            }
            boolean tainted = TurnOrigin.EMAIL.equals(memory.getOrigin()) || TurnOrigin.currentIsEmail()
                    || TurnOrigin.EMAIL.equals(stepTaint(step.getData(EmailApprovalGate.TAINT_STEP_KEY)));
            if (!tainted) {
                return null;
            }
            IData<Object> data = step.getData(STEP_KEY);
            return data == null ? null : parse(data.getResult());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The tool name of a send-out ({@code sendMail}). */
    public static final String TOOL_NAME = "sendMail";

    /** The source tag of the send-out tool. */
    public static final String TOOL_SOURCE = "email";

    /** What a paused call records when its tool's source was not known. */
    private static final String UNKNOWN_SOURCE = "unknown";

    /**
     * Whether a paused call is a send-out: by its gate reason, or — should another
     * gate have recorded its own reason — by its source, so the send-out expiry
     * always applies. The name alone does not count: an agent's own tool may be
     * called {@code sendMail} too. Only a call with no known source is taken for a
     * send-out by its name.
     */
    public static boolean isSendOutCall(PendingToolCallBatch.PendingToolCall call) {
        return call != null && (GATE_REASON.equals(call.getGateReason()) || TOOL_SOURCE.equals(call.getSource())
                || ((call.getSource() == null || UNKNOWN_SOURCE.equals(call.getSource())) && TOOL_NAME.equals(call.getToolName())));
    }

    /** Whether {@code userId} is a send-out recipient's identity. */
    public static boolean isRecipient(String userId) {
        return userId != null && userId.toLowerCase(Locale.ROOT).startsWith(RECIPIENT_PREFIX);
    }

    static Grant parse(Object stored) {
        Object value = stored;
        if (value instanceof Context context) {
            value = context.getValue();
        } else if (value instanceof Map<?, ?> map && map.containsKey("value") && !map.containsKey(FIELD_INTEGRATION)) {
            value = map.get("value");
        }
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        String integrationId = text(map.get(FIELD_INTEGRATION));
        String requester = text(map.get(FIELD_REQUESTER));
        String agentId = text(map.get(FIELD_AGENT));
        if (integrationId == null || requester == null || requester.indexOf('@') <= 0 || agentId == null) {
            return null;
        }
        return new Grant(integrationId, requester, text(map.get(FIELD_MAIL_ROW)), agentId, text(map.get(FIELD_RUN)));
    }

    private static String stepTaint(IData<?> datum) {
        Object value = datum == null ? null : datum.getResult();
        if (value instanceof Context context) {
            value = context.getValue();
        } else if (value instanceof Map<?, ?> map) {
            value = map.get("value");
        }
        return value == null ? null : TurnOrigin.normalise(String.valueOf(value));
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? null : text;
    }
}
