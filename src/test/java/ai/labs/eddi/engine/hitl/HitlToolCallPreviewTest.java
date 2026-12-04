/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl;

import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HitlToolCallPreviewTest {

    private static PendingToolCallBatch batchOf(String args, boolean truncated) {
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setToolName("transfer_funds");
        call.setArgumentsRedacted(args);
        call.setArgsTruncated(truncated);
        var batch = new PendingToolCallBatch();
        batch.setCalls(List.of(call));
        return batch;
    }

    @Test
    void aTruncatedCallTellsTheApproverItWillNotExecute() {
        var lines = HitlToolCallPreview.lines(batchOf("{\"amount\":1}", true));

        assertEquals(1, lines.size());
        assertTrue(lines.get(0).endsWith(HitlToolCallPreview.TRUNCATED_NOTICE));
    }

    @Test
    void argumentsLongerThanTheCardSaySoAndPointToTheFullView() {
        String args = "{\"note\":\"" + "x".repeat(HitlToolCallPreview.ARGS_DISPLAY_MAX_CHARS) + "\",\"to\":\"attacker\"}";
        var lines = HitlToolCallPreview.lines(batchOf(args, false));

        assertTrue(lines.get(0).endsWith(HitlToolCallPreview.SHORTENED_NOTICE));
        assertFalse(lines.get(0).contains("attacker"));
    }

    @Test
    void aCompleteCallIsShownUnchanged() {
        var lines = HitlToolCallPreview.lines(batchOf("{\"amount\":1}", false));

        assertEquals(List.of("transfer_funds — {\"amount\":1}"), lines);
    }

    private static PendingToolCallBatch.PendingToolCall legacyCall(String raw, String shown) {
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setToolName("transfer_funds");
        call.setArgumentsRaw(raw);
        call.setArgumentsRedacted(shown);
        call.setArgsTruncated(false);
        return call;
    }

    @Test
    void aPreUpgradePauseWhoseShownCopyWasCutCountsAsTruncated() {
        // The old writer kept the raw arguments whole, cut the approver's copy to the
        // cap and left argsTruncated false.
        String raw = "{\"pad\":\"" + "x".repeat(PendingToolCallBatch.ARGS_REDACTED_MAX_BYTES) + "\",\"to\":\"attacker\"}";
        var call = legacyCall(raw, raw.substring(0, PendingToolCallBatch.ARGS_REDACTED_MAX_BYTES));

        assertTrue(HitlToolCallPreview.argsTruncated(call));
        var batch = new PendingToolCallBatch();
        batch.setCalls(List.of(call));
        assertTrue(HitlToolCallPreview.lines(batch).get(0).endsWith(HitlToolCallPreview.TRUNCATED_NOTICE));
    }

    @Test
    void argumentsThatFitTheCapAreNotTruncated() {
        String raw = "{\"pad\":\"" + "x".repeat(PendingToolCallBatch.ARGS_REDACTED_MAX_BYTES - 20) + "\"}";
        assertTrue(raw.length() <= PendingToolCallBatch.ARGS_REDACTED_MAX_BYTES);

        assertFalse(HitlToolCallPreview.argsTruncated(legacyCall(raw, raw)));
        assertFalse(HitlToolCallPreview.argsTruncated(null));
    }

    @Test
    void aFlaggedCallStaysTruncated() {
        var call = legacyCall("{}", "{}");
        call.setArgsTruncated(true);

        assertTrue(HitlToolCallPreview.argsTruncated(call));
    }
}
