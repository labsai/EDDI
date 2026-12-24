/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.gdpr.erasure.AsyncErasureWriter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Duration;

/**
 * The {@link SpendOutbox}'s part in the erasure guarantee (see
 * {@link AsyncErasureWriter}).
 * <p>
 * The guarded rows are a user's daily document spend and their charges in the
 * outbox. The barrier waits for charges being posted or stored on this node.
 * Charges waiting in its memory need no wait: they are checked again before
 * anything is written. No row names a conversation, so only a user erasure
 * concerns them ({@code DocumentSpendGdprParticipant} deletes and verifies).
 * <p>
 * Row ids hold no user id, as they are stored in pending removals:
 * {@code outbox:<chargeId>} and {@code day:<epochDay>|<usd>|<chargeId>}.
 */
@ApplicationScoped
public class SpendErasureWriter implements AsyncErasureWriter {

    /**
     * Recorded in pending removals: never rename. Also the name of
     * {@code DocumentSpendGdprParticipant}, whose verification retries them.
     */
    public static final String NAME = "documentSpend";

    private static final String OUTBOX_PREFIX = "outbox:";
    private static final String DAY_PREFIX = "day:";

    private final SpendOutbox outbox;
    private final ISpendOutboxStore outboxStore;
    private final IDocumentSpendStore documentSpend;

    @Inject
    public SpendErasureWriter(SpendOutbox outbox, ISpendOutboxStore outboxStore, IDocumentSpendStore documentSpend) {
        this.outbox = outbox;
        this.outboxStore = outboxStore;
        this.documentSpend = documentSpend;
    }

    static String outboxRowId(SpendCharge charge) {
        return OUTBOX_PREFIX + charge.id();
    }

    static String dayRowId(SpendCharge charge) {
        return DAY_PREFIX + charge.epochDay() + "|" + charge.usd() + "|" + charge.id();
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean awaitDrained(Duration timeout) throws InterruptedException {
        return outbox.awaitDrained(timeout);
    }

    @Override
    public void removeRow(String rowId) {
        if (rowId != null && rowId.startsWith(OUTBOX_PREFIX)) {
            outboxStore.eraseCharge(rowId.substring(OUTBOX_PREFIX.length()));
            return;
        }
        String[] parts = rowId != null && rowId.startsWith(DAY_PREFIX) ? rowId.substring(DAY_PREFIX.length()).split("\\|", 3) : new String[0];
        if (parts.length != 3) {
            throw new IllegalArgumentException("Not a document spend row id: " + rowId);
        }
        documentSpend.removeUserCharge(parts[2], Long.parseLong(parts[0]), Double.parseDouble(parts[1]));
    }

    @Override
    public long eraseConversation(String conversationId) {
        return 0L;
    }

    @Override
    public long countForConversation(String conversationId) {
        return 0L;
    }
}
