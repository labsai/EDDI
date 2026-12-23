/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.spend;

import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.DaySpend;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.gdpr.UserDataExport;
import ai.labs.eddi.engine.gdpr.UserErasureParticipant;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.pricing.SpendCharge;
import ai.labs.eddi.engine.pricing.SpendErasureWriter;
import ai.labs.eddi.engine.pricing.SpendOutbox;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Joins GDPR erasure and export for the {@code documentSpend} counters.
 * <p>
 * A user's daily document spend buckets are keyed by their user id, so they are
 * personal data: erasure deletes every {@link SubjectKind#USER} bucket of the
 * erased id. Team buckets hold a team space id and dollar amounts, no user id,
 * and stay. The participant works on the store alone, without any conversation
 * lookup, because it runs after the conversation cascade.
 * <p>
 * {@link #stopInFlightWork} signals nothing: a charge being posted is waited
 * for by the erasure's drain barrier, and one that waits for a retry, on any
 * node, is checked against the erasure before it is written
 * ({@link SpendErasureWriter}). The erasure step fails when a row or a pending
 * removal is left.
 * <p>
 * The export carries the user's buckets — UTC day, dollars, calls — under
 * {@code days}, and the user's charges that still wait in the
 * {@link SpendOutbox} under {@code pendingCharges}, each at most
 * {@link #MAX_EXPORTED_DAYS}; past that the section is marked
 * {@link UserDataExport#SECTION_TRUNCATED}.
 */
@ApplicationScoped
public class DocumentSpendGdprParticipant implements IGdprParticipant, UserErasureParticipant {

    /** The participant's name in erasure results and exports. */
    public static final String NAME = SpendErasureWriter.NAME;

    /** An export carries at most this many day buckets. */
    static final int MAX_EXPORTED_DAYS = 1_000;

    private final IDocumentSpendStore store;
    private final SpendOutbox outbox;
    private final ErasureGuard erasureGuard;

    /** Without charges still waiting to be posted (tests). */
    public DocumentSpendGdprParticipant(IDocumentSpendStore store) {
        this(store, null, null);
    }

    @Inject
    public DocumentSpendGdprParticipant(IDocumentSpendStore store, SpendOutbox outbox, ErasureGuard erasureGuard) {
        this.store = store;
        this.outbox = outbox;
        this.erasureGuard = erasureGuard;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String erasureStepName() {
        return NAME;
    }

    @Override
    public int stopInFlightWork(String userId) {
        return 0;
    }

    @Override
    public long erase(String userId) {
        if (userId == null || userId.isEmpty()) {
            return 0L;
        }
        // The waiting charges first: posted after the buckets are gone, one would
        // create
        // a bucket for the erased user again.
        long pending = outbox != null ? outbox.eraseUser(userId) : 0L;
        long erased = pending + store.deleteBySubject(SubjectKind.USER, userId);
        if (erasureGuard != null) {
            erasureGuard.verifyUserErased(SpendErasureWriter.NAME, userId,
                    () -> store.findBySubject(SubjectKind.USER, userId, 1).size() + (outbox != null ? outbox.findByUser(userId, 1).size() : 0));
        }
        return erased;
    }

    @Override
    public Object export(String userId) {
        if (userId == null || userId.isEmpty()) {
            return null;
        }
        // One more than the cap, to know whether the cap cut anything off.
        List<DaySpend> held = store.findBySubject(SubjectKind.USER, userId, MAX_EXPORTED_DAYS + 1);
        List<SpendCharge> pending = outbox != null ? outbox.findByUser(userId, MAX_EXPORTED_DAYS + 1) : List.of();
        if (held.isEmpty() && pending.isEmpty()) {
            return null;
        }
        boolean truncated = held.size() > MAX_EXPORTED_DAYS;
        List<Map<String, Object>> days = new ArrayList<>();
        for (DaySpend day : truncated ? held.subList(0, MAX_EXPORTED_DAYS) : held) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("day", LocalDate.ofEpochDay(day.epochDay()).toString());
            row.put("spentUsd", day.spentUsd());
            row.put("calls", day.calls());
            days.add(row);
        }
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("days", days);
        if (!pending.isEmpty()) {
            section.put("pendingCharges", pending.stream().limit(MAX_EXPORTED_DAYS).map(DocumentSpendGdprParticipant::pendingRow).toList());
            truncated |= pending.size() > MAX_EXPORTED_DAYS;
        }
        section.put(UserDataExport.SECTION_TRUNCATED, truncated);
        return section;
    }

    private static Map<String, Object> pendingRow(SpendCharge charge) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("counter", charge.target().name());
        row.put("incurredAt", charge.incurredAt().toString());
        row.put("usd", charge.usd());
        return row;
    }
}
