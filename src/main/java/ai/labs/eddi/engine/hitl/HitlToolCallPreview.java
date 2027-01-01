/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl;

import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.secrets.sanitize.JsonArgumentRedactor;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * What an approval notification shows of a {@code TOOL_CALL} pause, one line
 * per pending call: {@code "<toolName> — <arguments>"}, at most
 * {@value #MAX_RENDERED_CALLS} calls, then {@code "+N more"}. Shared by the
 * Slack approval card and the email notification, so the two surfaces disclose
 * exactly the same thing.
 * <p>
 * The arguments are {@link #shownArguments}: redacted value by value through
 * the <em>current</em> filter (a message cannot be un-sent if a stored pause
 * predates a filter improvement), so every argument the call has is listed, and
 * truncated to {@value #ARGS_DISPLAY_MAX_CHARS} characters for display. This is
 * a deliberate, approval-surface-only relaxation of the names-only rule: a
 * reviewer cannot responsibly approve {@code transfer_funds} without seeing the
 * amount.
 */
public final class HitlToolCallPreview {

    /** Pending calls listed before collapsing into "+N more". */
    public static final int MAX_RENDERED_CALLS = 5;

    /** Display truncation of the redacted arguments. */
    public static final int ARGS_DISPLAY_MAX_CHARS = 300;

    /**
     * Appended to a call whose arguments were too large to be shown or persisted in
     * full ({@code argsTruncated}). Such a call is never executed on approval, and
     * the approver should know that before choosing.
     */
    public static final String TRUNCATED_NOTICE = " [arguments too large to show in full — approving will not execute this call]";

    /**
     * Appended to a call whose arguments are not one clean JSON object
     * ({@link #NOT_ONE_JSON_OBJECT}); it is not executed on approval either.
     */
    public static final String MALFORMED_NOTICE = " [arguments are not one clean JSON object, so they cannot be shown reliably — approving "
            + "will not execute this call]";

    /** {@link #notShownReason}: the arguments are larger than an approver sees. */
    public static final String TOO_LARGE = "TOO_LARGE";

    /**
     * {@link #notShownReason}: the arguments are not exactly one JSON object (text
     * after it, a key given twice, a secret as a key), so what an approver reads
     * and what the tool reads could differ.
     */
    public static final String NOT_ONE_JSON_OBJECT = "NOT_ONE_JSON_OBJECT";

    /**
     * Appended to a call whose arguments are longer than this card shows. The
     * card's Approve button decides the whole call, so the approver is told the
     * card is not the whole of it and where the whole of it is.
     */
    public static final String SHORTENED_NOTICE = " [arguments shortened on this card — review the full call (Manager approval "
            + "inbox or approval-status) before approving]";

    private HitlToolCallPreview() {
    }

    /**
     * The redacted copy of a call's arguments, and what the same pass found out.
     *
     * @param text
     *            uncapped: every key of the call with its value redacted on its
     *            own, or the redacted text when they are {@code malformed}
     * @param malformed
     *            whether there is no reliable shown copy: the arguments are neither
     *            empty nor exactly one JSON object
     */
    public record RedactedCopy(String text, boolean malformed) {

        /** Whether an approver sees only a part of {@link #text}. */
        public boolean isCut() {
            return redactedCopyIsCut(text);
        }
    }

    /**
     * What an approver is shown of one pending call. Parsing and redacting up to
     * 256 KB is the expensive part, so a caller that needs more than one of these
     * asks {@link #shown} once.
     *
     * @param text
     *            see {@link #shownArguments}
     * @param truncated
     *            see {@link #argsTruncated}
     * @param reason
     *            see {@link #notShownReason}
     */
    public record Shown(String text, boolean truncated, String reason) {
    }

    /** {@code arguments} as an approver may see them, uncapped. */
    public static RedactedCopy redact(String arguments) {
        String structural = JsonArgumentRedactor.redactArguments(arguments);
        if (structural != null) {
            return new RedactedCopy(structural, false);
        }
        boolean malformed = arguments != null && !arguments.isBlank() && !"null".equals(arguments.strip());
        return new RedactedCopy(SecretRedactionFilter.redact(arguments), malformed);
    }

    /** The text of {@link #redact}. */
    public static String redactedCopyOf(String arguments) {
        return redact(arguments).text();
    }

    /**
     * {@code arguments} for a trace, an audit sample or a test record: uncapped,
     * and masked under every name with a credential word, because nobody decides
     * about this copy and it is kept.
     */
    public static String recordedCopyOf(String arguments) {
        String structural = JsonArgumentRedactor.redactArgumentsForRecord(arguments);
        return structural != null ? structural : SecretRedactionFilter.redact(arguments);
    }

    /** What an approver is shown of {@code call}, from one redaction pass. */
    public static Shown shown(PendingToolCallBatch.PendingToolCall call) {
        if (call == null) {
            return new Shown(null, false, null);
        }
        String raw = call.getArgumentsRaw();
        RedactedCopy copy = redact(raw != null ? raw : call.getArgumentsRedacted());
        boolean truncated = call.isArgsTruncated() || raw != null && (copy.malformed() || copy.isCut());
        return new Shown(cut(copy.text()), truncated, truncated ? reason(call, copy) : null);
    }

    private static String reason(PendingToolCallBatch.PendingToolCall call, RedactedCopy copy) {
        String raw = call.getArgumentsRaw();
        if (raw == null && call.getArgsNotShownReason() != null) {
            return call.getArgsNotShownReason(); // a copy served to an approver
        }
        boolean whole = raw != null && raw.getBytes(StandardCharsets.UTF_8).length < PendingToolCallBatch.ARGS_RAW_MAX_BYTES - 4;
        return whole && copy.malformed() && !copy.isCut() ? NOT_ONE_JSON_OBJECT : TOO_LARGE;
    }

    /**
     * What an approver is shown of a pending call's arguments, on every surface.
     * Computed from the arguments the call will run with when the pause still holds
     * them — so a pause written by an earlier release lists all of them too — and
     * from the stored redacted copy otherwise. Capped to
     * {@link PendingToolCallBatch#ARGS_REDACTED_MAX_BYTES}.
     */
    public static String shownArguments(PendingToolCallBatch.PendingToolCall call) {
        return shown(call).text();
    }

    /**
     * Why a pending call cannot be shown completely ({@link #TOO_LARGE},
     * {@link #NOT_ONE_JSON_OBJECT}), or null when it can. Non-null exactly when
     * {@link #argsTruncated} is true.
     */
    public static String notShownReason(PendingToolCallBatch.PendingToolCall call) {
        return shown(call).reason();
    }

    /** Cut to the display cap at a character boundary. */
    private static String cut(String text) {
        if (!redactedCopyIsCut(text)) {
            return text;
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int end = PendingToolCallBatch.ARGS_REDACTED_MAX_BYTES;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    /**
     * Whether the redacted copy an approver is shown of a call's arguments
     * ({@code argumentsRedacted}) had to be cut to
     * {@link PendingToolCallBatch#ARGS_REDACTED_MAX_BYTES} — the approver then did
     * not see the whole call. The one predicate the batch writer and
     * {@link #argsTruncated} share.
     */
    public static boolean redactedCopyIsCut(String redacted) {
        return redacted != null && redacted.getBytes(StandardCharsets.UTF_8).length > PendingToolCallBatch.ARGS_REDACTED_MAX_BYTES;
    }

    /**
     * Whether a pending call counts as truncated — never executed on approval,
     * never amended: its {@code argsTruncated} flag says so, its shown copy was cut
     * although the flag says otherwise, or its arguments are not one JSON object.
     * <p>
     * The later cases are pauses written before the flag covered them: an earlier
     * writer set {@code argsTruncated} only when the <em>raw</em> arguments
     * overflowed, and persisted a cut redacted copy with the flag {@code false} (a
     * node on the old version still does, during a rolling upgrade). Such a pause
     * is still pending after the upgrade, so it is judged again here from the full
     * raw arguments, which that writer kept whole. Only ever widens the flag: a
     * call marked truncated stays truncated.
     */
    public static boolean argsTruncated(PendingToolCallBatch.PendingToolCall call) {
        // The stored flag alone decides when it is set; nothing is parsed for it.
        return call != null && (call.isArgsTruncated() || shown(call).truncated());
    }

    /**
     * The preview lines for {@code batch}; empty when it is null or holds no call.
     */
    public static List<String> lines(PendingToolCallBatch batch) {
        if (batch == null || batch.getCalls() == null || batch.getCalls().isEmpty()) {
            return List.of();
        }
        var calls = batch.getCalls();
        List<String> lines = new ArrayList<>();
        int rendered = Math.min(calls.size(), MAX_RENDERED_CALLS);
        for (int i = 0; i < rendered; i++) {
            var call = calls.get(i);
            Shown shown = shown(call);
            String arguments = shown.text();
            String line = safe(call.getToolName()) + " — " + truncateForDisplay(arguments);
            String notShown = shown.reason();
            if (notShown != null) {
                line += NOT_ONE_JSON_OBJECT.equals(notShown) ? MALFORMED_NOTICE : TRUNCATED_NOTICE;
            } else if (safe(arguments).length() > ARGS_DISPLAY_MAX_CHARS) {
                line += SHORTENED_NOTICE;
            }
            lines.add(line);
        }
        int remaining = calls.size() - rendered;
        if (remaining > 0) {
            lines.add("+" + remaining + " more");
        }
        return lines;
    }

    /**
     * An already-redacted argument string cut to {@value #ARGS_DISPLAY_MAX_CHARS}
     * characters, with an ellipsis when cut.
     */
    public static String truncateForDisplay(String argumentsRedacted) {
        String text = safe(argumentsRedacted);
        if (text.length() <= ARGS_DISPLAY_MAX_CHARS) {
            return text;
        }
        return text.substring(0, ARGS_DISPLAY_MAX_CHARS) + "…";
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
