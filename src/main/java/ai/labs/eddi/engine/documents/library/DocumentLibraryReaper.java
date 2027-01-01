/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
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
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * One maintenance pass over every library, run by the
 * {@value DocumentLibrarySchedules#SCHEDULE_NAME} system schedule through
 * {@code ScheduleFireExecutor} (WP-5a.4). Three independent steps, each in
 * batches of {@value #BATCH}, at most {@value #MAX_BATCHES} batches a pass:
 * <ol>
 * <li><b>Retention:</b> deletes the user-owned documents whose retention ran
 * out ({@link IAttachmentStore#expired}: {@code retentionDays} after the last
 * opening, see {@link LibraryRetention}). A soft-removed document is not among
 * them — the grace period decides for it;</li>
 * <li><b>Teams:</b> the retention of team documents, and the libraries of teams
 * whose space no longer exists ({@link TeamLibraryReaper});</li>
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
 * Meter:
 * {@value #METER_REAPED}{@code {reason=expired|removed|team-expired|orphaned}}
 * counts deleted documents.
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
     *            documents, of users and teams, deleted because their retention ran
     *            out
     * @param purged
     *            soft-removed documents deleted after the grace period
     * @param orphaned
     *            documents deleted because their team's space no longer exists
     * @param skipped
     *            documents listed but no longer due (opened, restored, gone) when
     *            read again
     * @param failed
     *            documents whose deletion failed, plus steps that failed; retried
     *            at the next pass
     */
    public record Result(int expired, int purged, int orphaned, int skipped, int failed) {
        /** Whether the pass found nothing to do. */
        public boolean isEmpty() {
            return expired == 0 && purged == 0 && orphaned == 0 && skipped == 0 && failed == 0;
        }
    }

    private final Instance<IAttachmentStore> storeInstance;
    private final IAttachmentStore directStore;
    private final DocumentSettings settings;
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    /** CDI: the team libraries' part of a pass (WP-5b.3). */
    @Inject
    Instance<TeamLibraryReaper> teamReaperInstance;
    /** Tests: that part, or {@code null} for none. */
    private TeamLibraryReaper directTeamReaper;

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

    /** Tests: with the team libraries' part. */
    public DocumentLibraryReaper withTeams(TeamLibraryReaper teams) {
        this.directTeamReaper = teams;
        return this;
    }

    private TeamLibraryReaper teams() {
        return directTeamReaper != null || teamReaperInstance == null || !teamReaperInstance.isResolvable()
                ? directTeamReaper
                : teamReaperInstance.get();
    }

    private IAttachmentStore store() {
        if (storeInstance != null) {
            return storeInstance.isResolvable() ? storeInstance.get() : null;
        }
        return directStore;
    }

    /** One pass: retention, the purge, the teams. Never throws. */
    public Result reap() {
        IAttachmentStore store = store();
        if (store == null) {
            return new Result(0, 0, 0, 0, 0);
        }
        Instant now = clock.instant();
        Counts expired = new Counts();
        Counts purged = new Counts();
        try {
            step(store, meterRegistry, "expired", offset -> store.expired(now, offset, BATCH), DocumentLibraryReaper::stillExpired, expired,
                    new Budget(MAX_BATCHES), deleted -> {
                    });
        } catch (RuntimeException e) {
            LOGGER.warnf("Library retention step failed; retried at the next pass: %s", e.getClass().getSimpleName());
            expired.failed++;
        }
        try {
            Instant cutoff = now.minus(Duration.ofDays(settings.libraryRemovalGraceDays()));
            step(store, meterRegistry, "removed", offset -> store.removedBefore(cutoff, offset, BATCH), DocumentLibraryReaper::stillRemoved, purged,
                    new Budget(MAX_BATCHES), this::purged);
        } catch (RuntimeException e) {
            LOGGER.warnf("Library purge step failed; retried at the next pass: %s", e.getClass().getSimpleName());
            purged.failed++;
        }
        Counts teamExpired = new Counts();
        Counts orphaned = new Counts();
        TeamLibraryReaper teams = teams();
        if (teams != null) {
            teams.reap(store, now, teamExpired, orphaned);
        }
        int failedSweeps = sweepPendingBytes(store) ? 0 : 1;
        Result result = new Result(expired.deleted + teamExpired.deleted, purged.deleted, orphaned.deleted,
                expired.skipped + purged.skipped + teamExpired.skipped + orphaned.skipped,
                expired.failed + purged.failed + teamExpired.failed + orphaned.failed + failedSweeps);
        if (!result.isEmpty()) {
            LOGGER.infof("Library reaper: %d expired, %d removed and %d orphaned documents deleted, %d skipped, %d failed", result.expired(),
                    result.purged(), result.orphaned(), result.skipped(), result.failed());
        }
        return result;
    }

    /** Records the purge of a team document; a personal library has no audit. */
    private void purged(LibraryEntry deleted) {
        TeamLibraryReaper teams = deleted.scope() == OwnerScope.TEAM ? teams() : null;
        if (teams != null) {
            teams.purged(deleted);
        }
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

    static final class Counts {
        int deleted;
        int skipped;
        int failed;

        void add(Counts other) {
            deleted += other.deleted;
            skipped += other.skipped;
            failed += other.failed;
        }
    }

    /**
     * How many more batches with something in them a step may handle; shared by the
     * teams of one pass.
     */
    static final class Budget {
        private int batches;

        Budget(int batches) {
            this.batches = batches;
        }

        void take() {
            batches--;
        }

        boolean spent() {
            return batches <= 0;
        }
    }

    /**
     * Deletes what {@code due} lists, batch by batch, each document only if
     * {@code stillDue} holds for it when read again. A document that fails stays
     * listed, in front of the ones not tried yet, so the next batch starts after
     * the failures: they cannot keep later due documents from being reached, and
     * the next pass tries them again.
     */
    static void step(IAttachmentStore store, MeterRegistry meterRegistry, String reason, Function<Integer, List<LibraryEntry>> dueFrom,
                     StillDue stillDue, Counts counts, Budget budget, Consumer<LibraryEntry> onDeleted) {
        step(store, meterRegistry, reason, dueFrom, stillDue, entry -> store.deleteLibraryDocument(entry.ownerKey(), entry.storageRef()), counts,
                budget, onDeleted);
    }

    /** As above, with the delete to use: one that carries its own condition. */
    static void step(IAttachmentStore store, MeterRegistry meterRegistry, String reason, Function<Integer, List<LibraryEntry>> dueFrom,
                     StillDue stillDue, Predicate<LibraryEntry> delete, Counts counts, Budget budget, Consumer<LibraryEntry> onDeleted) {
        while (!budget.spent()) {
            List<LibraryEntry> page = dueFrom.apply(counts.failed);
            if (page.isEmpty()) {
                // Costs nothing: most of the teams that share a budget have nothing due.
                return;
            }
            budget.take();
            for (LibraryEntry listed : page) {
                try {
                    Optional<LibraryEntry> current = store.getLibraryEntry(listed.ownerKey(), listed.storageRef());
                    if (current.isEmpty() || !stillDue.test(listed, current.get())) {
                        counts.skipped++;
                        continue;
                    }
                    if (delete.test(listed)) {
                        counts.deleted++;
                        meterRegistry.counter(METER_REAPED, "reason", reason).increment();
                        onDeleted.accept(listed);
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
    interface StillDue {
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
