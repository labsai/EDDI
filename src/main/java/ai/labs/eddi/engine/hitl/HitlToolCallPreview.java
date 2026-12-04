/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl;

import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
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
 * The arguments are {@code argumentsRedacted} — already redaction-filtered and
 * size-capped when the batch was built — re-redacted through the
 * <em>current</em> filter (a message cannot be un-sent if a stored pause
 * predates a filter improvement) and truncated to
 * {@value #ARGS_DISPLAY_MAX_CHARS} characters for display. The raw arguments
 * are never read. This is a deliberate, approval-surface-only relaxation of the
 * names-only rule: a reviewer cannot responsibly approve {@code transfer_funds}
 * without seeing the amount.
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
     * Appended to a call whose arguments are longer than this card shows. The
     * card's Approve button decides the whole call, so the approver is told the
     * card is not the whole of it and where the whole of it is.
     */
    public static final String SHORTENED_NOTICE = " [arguments shortened on this card — review the full call (Manager approval "
            + "inbox or approval-status) before approving]";

    private HitlToolCallPreview() {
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
     * never amended: its {@code argsTruncated} flag says so, or its shown copy was
     * cut although the flag says otherwise.
     * <p>
     * The second case is a pause written before the flag covered the shown copy:
     * that writer set {@code argsTruncated} only when the <em>raw</em> arguments
     * overflowed, and persisted a cut redacted copy with the flag {@code false} (a
     * node on the old version still does, during a rolling upgrade). Such a pause
     * is still pending after the upgrade, and its approver was shown only the cut
     * copy, so it is judged again here from the full raw arguments, which that
     * writer kept whole. Only ever widens the flag: a call marked truncated stays
     * truncated.
     */
    public static boolean argsTruncated(PendingToolCallBatch.PendingToolCall call) {
        if (call == null) {
            return false;
        }
        if (call.isArgsTruncated()) {
            return true;
        }
        String raw = call.getArgumentsRaw();
        return raw != null && redactedCopyIsCut(SecretRedactionFilter.redact(raw));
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
            String arguments = SecretRedactionFilter.redact(call.getArgumentsRedacted());
            String line = safe(call.getToolName()) + " — " + truncateForDisplay(arguments);
            if (argsTruncated(call)) {
                line += TRUNCATED_NOTICE;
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
