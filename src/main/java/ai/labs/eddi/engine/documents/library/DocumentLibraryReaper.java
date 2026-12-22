/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.documents.DocumentSettings;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * One maintenance pass over every library, run by the
 * {@value DocumentLibrarySchedules#SCHEDULE_NAME} system schedule through
 * {@code ScheduleFireExecutor} (WP-5a.4). Three independent steps, each in
 * batches of {@value #BATCH}, at most {@value #MAX_BATCHES} batches a pass:
 * <ol>
 * <li><b>Retention:</b> deletes the user-owned documents whose retention ran
 * out ({@link IAttachmentStore#expired}: {@code retentionDays} after the last
 * opening, see {@link LibraryRetention}). A soft-removed document is not among
 * them — the grace period decides for it. A team's document is not among them
 * either: team documents are not expired by schedule yet;</li>
 * <li><b>Purge:</b> deletes the soft-removed documents whose removal is older
 * than {@value LibraryRetention#REMOVAL_GRACE_DAYS_PROPERTY} days
 * ({@link IAttachmentStore#removedBefore});</li>
 * <li><b>Pending bytes:</b> retries the due blob tombstones
 * ({@link IAttachmentStore#sweepTombstones}), so the bytes of a document
 * deleted while its blob backend refused do not wait for another write or
 * delete.</li>
 * </ol>
 * Every deletion goes through {@link IAttachmentStore#deleteLibraryDocument},
 * which takes the lineage, the grants and the bytes with it and announces the
 * root's deletion, so jobs, memory cards and cache entries follow.
 * <p>
 * <b>Only what is still due is deleted.</b> A document is read again just
 * before it is deleted, under the owner key it was listed with: one opened
 * since the listing (its last access moved), restored (no longer removed),
 * removed again, or given another retention is left for the next pass.
 * <p>
 * <b>Idempotent:</b> a document already gone counts as skipped, and an
 * overlapping pass (a lease that ran out mid-pass) deletes nothing twice. A
 * failure on one document is logged and counted, and the step goes on; a batch
 * that deleted nothing ends its step, so a document that keeps failing never
 * makes a pass spin. No step can starve another: each has its own batch budget
 * and its own error handling.
 * <p>
 * Meter: {@value #METER_REAPED}{@code {reason=expired|removed}} counts deleted
 * documents.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentLibraryReaper {

    private static final Logger LOGGER = Logger.getLogger(DocumentLibraryReaper.class);

    /** Library documents deleted by the reaper, by reason. */
    public static final String METER_REAPED = "eddi.document.library.reaped";

    /** Documents read per store call. */
    static final int BATCH = 100;
    /** Most batches one step of a pass reads. */
    static final int MAX_BATCHES = 10;

    /**
     * What one pass did.
     *
     * @param expired
     *            documents deleted because their retention ran out
     * @param purged
     *            soft-removed documents deleted after the grace period
     * @param skipped
     *            documents listed but no longer due (opened, restored, gone) when
     *            read again
     * @param failed
     *            documents whose deletion failed, plus steps that failed; retried
     *            at the next pass
     */
    public record Result(int expired, int purged, int skipped, int failed) {
        /** Whether the pass found nothing to do. */
        public boolean isEmpty() {
            return expired == 0 && purged == 0 && skipped == 0 && failed == 0;
        }
    }

    private final Instance<IAttachmentStore> storeInstance;
    private final IAttachmentStore directStore;
    private final DocumentSettings settings;
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    @Inject
    public DocumentLibraryReaper(Instance<IAttachmentStore> attachmentStore, DocumentSettings settings, MeterRegistry meterRegistry) {
        this.storeInstance = attachmentStore;
        this.directStore = null;
        this.settings = settings;
        this.meterRegistry = meterRegistry;
        this.clock = Clock.systemUTC();
    }

    /** Direct construction, for tests. */
    public DocumentLibraryReaper(IAttachmentStore attachmentStore, DocumentSettings settings, MeterRegistry meterRegistry, Clock clock) {
        this.storeInstance = null;
        this.directStore = attachmentStore;
        this.settings = settings != null ? settings : DocumentSettings.none();
        this.meterRegistry = meterRegistry != null ? meterRegistry : new SimpleMeterRegistry();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    private IAttachmentStore store() {
        if (storeInstance != null) {
            return storeInstance.isResolvable() ? storeInstance.get() : null;
        }
        return directStore;
    }

    /** One pass: retention, then the purge. Never throws. */
    public Result reap() {
        IAttachmentStore store = store();
        if (store == null) {
            return new Result(0, 0, 0, 0);
        }
        Instant now = clock.instant();
        Counts expired = new Counts();
        Counts purged = new Counts();
        try {
            step(store, "expired", offset -> store.expired(now, offset, BATCH), DocumentLibraryReaper::stillExpired, expired);
        } catch (RuntimeException e) {
            LOGGER.warnf("Library retention step failed; retried at the next pass: %s", e.getClass().getSimpleName());
            expired.failed++;
        }
        try {
            Instant cutoff = now.minus(Duration.ofDays(settings.libraryRemovalGraceDays()));
            step(store, "removed", offset -> store.removedBefore(cutoff, offset, BATCH), DocumentLibraryReaper::stillRemoved, purged);
        } catch (RuntimeException e) {
            LOGGER.warnf("Library purge step failed; retried at the next pass: %s", e.getClass().getSimpleName());
            purged.failed++;
        }
        int failedSweeps = sweepPendingBytes(store) ? 0 : 1;
        Result result = new Result(expired.deleted, purged.deleted, expired.skipped + purged.skipped,
                expired.failed + purged.failed + failedSweeps);
        if (!result.isEmpty()) {
            LOGGER.infof("Library reaper: %d expired and %d removed documents deleted, %d skipped, %d failed", result.expired(),
                    result.purged(), result.skipped(), result.failed());
        }
        return result;
    }

    /**
     * Retries the blob deletions earlier passes (or anyone) could not finish. Only
     * tombstones that are due: a failed one backs off, by at most an hour.
     *
     * @return whether the sweep ran; {@code false} when it threw
     */
    private boolean sweepPendingBytes(IAttachmentStore store) {
        try {
            int cleared = 0;
            for (int batch = 0; batch < MAX_BATCHES; batch++) {
                int swept = store.sweepTombstones(BATCH);
                cleared += swept;
                if (swept < BATCH) {
                    break;
                }
            }
            if (cleared > 0) {
                LOGGER.infof("Library reaper: %d pending attachment blob deletions finished", cleared);
            }
            return true;
        } catch (RuntimeException e) {
            LOGGER.warnf("Sweeping pending attachment blob deletions failed; retried at the next pass: %s", e.getClass().getSimpleName());
            return false;
        }
    }

    private static final class Counts {
        int deleted;
        int skipped;
        int failed;
    }

    /**
     * Deletes what {@code due} lists, batch by batch, each document only if
     * {@code stillDue} holds for it when read again. A document that fails stays
     * listed, in front of the ones not tried yet, so the next batch starts after
     * the failures: they cannot keep later due documents from being reached, and
     * the next pass tries them again.
     */
    private void step(IAttachmentStore store, String reason, Function<Integer, List<LibraryEntry>> dueFrom, StillDue stillDue, Counts counts) {
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            List<LibraryEntry> page = dueFrom.apply(counts.failed);
            for (LibraryEntry listed : page) {
                try {
                    Optional<LibraryEntry> current = store.getLibraryEntry(listed.ownerKey(), listed.storageRef());
                    if (current.isEmpty() || !stillDue.test(listed, current.get())) {
                        counts.skipped++;
                        continue;
                    }
                    if (store.deleteLibraryDocument(listed.ownerKey(), listed.storageRef())) {
                        counts.deleted++;
                        meterRegistry.counter(METER_REAPED, "reason", reason).increment();
                    } else {
                        counts.skipped++;
                    }
                } catch (RuntimeException e) {
                    counts.failed++;
                    LOGGER.warnf("Could not delete a %s library document; retried at the next pass: %s", reason,
                            e.getClass().getSimpleName());
                }
            }
            if (page.size() < BATCH) {
                return;
            }
        }
    }

    /**
     * Whether a document listed with {@code listed} is still due when read again.
     */
    @FunctionalInterface
    private interface StillDue {
        boolean test(LibraryEntry listed, LibraryEntry current);
    }

    /** Not opened, removed or re-scoped since it was listed as expired. */
    static boolean stillExpired(LibraryEntry listed, LibraryEntry current) {
        return current.removedAt() == null && Objects.equals(listed.lastAccessedAt(), current.lastAccessedAt())
                && Objects.equals(listed.retentionDays(), current.retentionDays());
    }

    /** Still removed, by the same removal, since it was listed for the purge. */
    static boolean stillRemoved(LibraryEntry listed, LibraryEntry current) {
        return current.removedAt() != null && current.removedAt().equals(listed.removedAt());
    }
}
