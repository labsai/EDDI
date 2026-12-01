/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import ai.labs.eddi.engine.agenttests.model.AgentTestRun.ApprovalRecord;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.ExpectationFailure;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.GatedCall;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.ToolCallDetail;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.TurnResult;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The last step before a turn's result enters the run record: every free-text
 * field — input, output, tool-call and gated-call arguments, captured values,
 * expectation values, refusal messages — is
 * <ol>
 * <li>cleaned of every secret value this attempt resolved (as it is, and in its
 * JSON-escaped forms): a resolved {@code ${vault:...}} value can come back in a
 * tool argument the model chose, an answer, a capture, and no name-based
 * redaction would catch it under an innocent key; and</li>
 * <li>charged to the run's byte budget (UTF-8), past which it is replaced by a
 * short marker, so the record stays well under the 16 MB a document may
 * hold.</li>
 * </ol>
 *
 * @since 6.8.0
 */
final class RunRecordSanitizer {

    static final String REDACTED = "<redacted: resolved secret>";
    static final String OVER_BUDGET = "(not recorded: the run's record budget is spent)";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Set<String> forms = new LinkedHashSet<>();
    private final AtomicLong bytesLeft;

    /**
     * @param resolvedSecrets
     *            the plaintext values resolved for this attempt
     * @param bytesLeft
     *            the run's remaining budget, shared by its attempts
     */
    RunRecordSanitizer(Collection<String> resolvedSecrets, AtomicLong bytesLeft) {
        this.bytesLeft = bytesLeft;
        for (String secret : resolvedSecrets) {
            if (secret != null && !secret.isEmpty()) {
                forms.add(secret);
                forms.add(jsonEscaped(secret));
                forms.add(asciiEscaped(secret, "\\u%04x"));
                forms.add(asciiEscaped(secret, "\\u%04X"));
            }
        }
    }

    /** The text with every resolved secret replaced; no budget charged. */
    String scrub(String text) {
        if (text == null || forms.isEmpty()) {
            return text;
        }
        String result = text;
        for (String form : forms) {
            if (!form.isEmpty() && result.contains(form)) {
                result = result.replace(form, REDACTED);
            }
        }
        return result;
    }

    /** Scrubbed, then charged to the budget; the marker when it does not fit. */
    String text(String text) {
        String scrubbed = scrub(text);
        if (scrubbed == null) {
            return null;
        }
        return charge(scrubbed.getBytes(StandardCharsets.UTF_8).length) ? scrubbed : OVER_BUDGET;
    }

    /** Strings inside maps and lists cleaned and charged; other values kept. */
    Object value(Object value) {
        if (value instanceof String text) {
            return text(text);
        }
        if (value instanceof Map<?, ?> map) {
            var result = new LinkedHashMap<Object, Object>();
            map.forEach((k, v) -> result.put(k, value(v)));
            return result;
        }
        if (value instanceof List<?> list) {
            var result = new ArrayList<Object>(list.size());
            list.forEach(v -> result.add(value(v)));
            return result;
        }
        return value;
    }

    TurnResult apply(TurnResult r) {
        List<ExpectationFailure> failures = r.failures() == null
                ? null
                : r.failures().stream().map(f -> new ExpectationFailure(f.expectation(), value(f.expected()), value(f.actual()))).toList();
        List<ToolCallDetail> details = r.toolCallDetails() == null
                ? null
                : r.toolCallDetails().stream().map(d -> new ToolCallDetail(d.tool(), text(d.arguments()), d.argumentsTruncated(), d.outcome()))
                        .toList();
        List<ApprovalRecord> approvals = r.approvals() == null ? null : r.approvals().stream().map(this::approval).toList();
        Map<String, String> captured = null;
        if (r.captured() != null) {
            captured = new LinkedHashMap<>();
            for (var entry : r.captured().entrySet()) {
                captured.put(entry.getKey(), text(entry.getValue()));
            }
        }
        return new TurnResult(r.index(), text(r.input()), r.passed(), r.costUsd(), r.durationMs(), r.actions(), text(r.output()), r.toolCalls(),
                r.conversationState(), failures, details, approvals, captured);
    }

    private ApprovalRecord approval(ApprovalRecord a) {
        List<GatedCall> calls = a.calls() == null
                ? null
                : a.calls().stream()
                        .map(c -> new GatedCall(c.callId(), c.tool(), text(c.arguments()), c.argumentsTruncated(), c.decision()))
                        .toList();
        return new ApprovalRecord(a.pauseType(), a.pauseId(), calls, a.decision(), a.timeoutPolicy(), a.stateAfter(), text(a.error()));
    }

    private boolean charge(long bytes) {
        while (true) {
            long left = bytesLeft.get();
            if (left < bytes) {
                return false;
            }
            if (bytesLeft.compareAndSet(left, left - bytes)) {
                return true;
            }
        }
    }

    /** As it appears inside a JSON string, the way Jackson writes it. */
    private static String jsonEscaped(String value) {
        try {
            String quoted = MAPPER.writeValueAsString(value);
            return quoted.substring(1, quoted.length() - 1);
        } catch (Exception e) {
            return value;
        }
    }

    /** As it appears in JSON written with every non-ASCII character escaped. */
    private static String asciiEscaped(String value, String escape) {
        var out = new StringBuilder();
        for (char c : jsonEscaped(value).toCharArray()) {
            if (c < 0x80) {
                out.append(c);
            } else {
                out.append(String.format(escape, (int) c));
            }
        }
        return out.toString();
    }
}
