/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.documents.library.DocumentLibraryReaper.Budget;
import ai.labs.eddi.engine.documents.library.DocumentLibraryReaper.Counts;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.DeletionReason;
import ai.labs.eddi.engine.documents.library.team.ITeamLibrarySettingsStore;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryRecord;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettingsService;
import ai.labs.eddi.engine.documents.library.team.TeamLifecycleSettings;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.documents.library.team.TeamSpaceLookup;
import ai.labs.eddi.engine.documents.library.team.TeamSpaceLookup.State;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntSupplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The team libraries' part of a {@link DocumentLibraryReaper} pass (WP-5b.3),
 * for every library in the register, with the team library on:
 * <ul>
 * <li><b>Orphans.</b> A library whose space is {@link State#GONE} gets a stored
 * start of its grace period, and every conversation loses its access; only
 * administrators reach the documents from then on. After
 * {@value TeamLifecycleSettings#ORPHAN_GRACE_DAYS} days they are deleted,
 * soft-removed ones included. A space that is back ends the period, and a later
 * loss starts a new one.</li>
 * <li><b>Retention.</b> Active documents unopened for longer than the team's
 * effective {@code retentionDays} (the operator's, or the team's own shorter
 * one) are deleted.</li>
 * </ul>
 * <b>Only a positive "gone" deletes.</b> The space is looked up again before
 * every batch, and the stored start read again: {@link State#UNKNOWN} — the
 * directory is off, unreadable or empty — neither starts, ends nor completes a
 * grace period. The purge deletes only what was in the library when the period
 * started, a condition of the delete itself
 * ({@link IAttachmentStore#deleteLibraryDocumentSavedBy}); what is left starts
 * a period of its own. The team's retention rests while a period runs.
 * <p>
 * One node runs a pass (the system schedule's lease); should two overlap, the
 * stored start is written once and a deletion counts once. A pass is bounded:
 * {@value #TEAMS_PER_PASS} libraries, those looked at longest ago first, and
 * one batch budget per reason for all of them. A library is marked as looked at
 * whatever happened to it, so one that keeps failing cannot hold up the others.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamLibraryReaper {

    private static final Logger LOGGER = Logger.getLogger(TeamLibraryReaper.class);

    /** Grace periods started and ended, and lookups that could not tell. */
    public static final String METER_ORPHANS = "eddi.document.library.orphans";

    /** Libraries looked at in one pass. */
    static final int TEAMS_PER_PASS = 500;

    private final TeamLibrarySettingsService settings;
    private final TeamSpaceLookup spaces;
    private final DocumentLibraryAudit audit;
    private final MeterRegistry meterRegistry;
    private final IntSupplier graceDays;

    @Inject
    public TeamLibraryReaper(TeamLibrarySettingsService settings, TeamSpaceLookup spaces, DocumentLibraryAudit audit, MeterRegistry meterRegistry) {
        this(settings, spaces, audit, meterRegistry, () -> TeamLifecycleSettings.orphanGraceDays(ConfigProvider.getConfig()));
    }

    /** For tests: with the grace period. */
    public TeamLibraryReaper(TeamLibrarySettingsService settings, TeamSpaceLookup spaces, DocumentLibraryAudit audit, MeterRegistry meterRegistry,
            IntSupplier graceDays) {
        this.settings = settings;
        this.spaces = spaces;
        this.audit = audit;
        this.meterRegistry = meterRegistry;
        this.graceDays = graceDays;
    }

    /** One pass over the register. Never throws. */
    void reap(IAttachmentStore store, Instant now, Counts expired, Counts orphaned) {
        if (!settings.enabled()) {
            return;
        }
        List<TeamLibraryRecord> libraries;
        Duration grace;
        try {
            libraries = settings.register().leastRecentlyChecked(TEAMS_PER_PASS);
            grace = Duration.ofDays(graceDays.getAsInt());
        } catch (RuntimeException e) {
            LOGGER.warnf("The register of team libraries could not be read; retried at the next pass: %s", e.getClass().getSimpleName());
            orphaned.failed++;
            return;
        }
        Budget expiry = new Budget(DocumentLibraryReaper.MAX_BATCHES);
        Budget purge = new Budget(DocumentLibraryReaper.MAX_BATCHES);
        for (TeamLibraryRecord library : libraries) {
            if (expiry.spent() || purge.spent()) {
                // The rest was looked at longest ago, so the next pass starts with it.
                return;
            }
            Counts orphans = new Counts();
            boolean orphanStateKnown = true;
            try {
                orphans(store, library, now, grace, purge, orphans);
            } catch (RuntimeException e) {
                LOGGER.warnf("The orphan check of team library %s failed; retried at the next pass: %s", sanitize(library.spaceId()),
                        e.getClass().getSimpleName());
                orphans.failed++;
                orphanStateKnown = false;
            }
            orphaned.add(orphans);
            Counts retention = new Counts();
            try {
                if (orphanStateKnown) {
                    expire(store, library, now, expiry, retention);
                }
            } catch (RuntimeException e) {
                LOGGER.warnf("The retention step of team library %s failed; retried at the next pass: %s", sanitize(library.spaceId()),
                        e.getClass().getSimpleName());
                retention.failed++;
            }
            expired.add(retention);
            try {
                settings.register().checked(library.ownerKey(), now);
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not record the check of a team library: %s", e.getClass().getSimpleName());
                orphaned.failed++;
            }
        }
    }

    /**
     * Records that a removed team document was deleted for good. The document is
     * gone by then, so nothing here may fail the pass: a library that cannot be
     * looked up is recorded without its team.
     */
    void purged(LibraryEntry deleted) {
        String spaceId = null;
        try {
            spaceId = settings.register().record(deleted.ownerKey()).map(TeamLibraryRecord::spaceId).orElse(null);
        } catch (RuntimeException e) {
            LOGGER.warnf("The team of a purged library document could not be read: %s", e.getClass().getSimpleName());
        }
        audit.deleted(spaceId, deleted.storageRef(), DeletionReason.REMOVED);
    }

    private void orphans(IAttachmentStore store, TeamLibraryRecord library, Instant now, Duration grace, Budget budget, Counts counts) {
        String ownerKey = library.ownerKey();
        String spaceId = library.spaceId();
        ITeamLibrarySettingsStore register = settings.register();
        switch (spaces.lookup(spaceId)) {
            case UNKNOWN -> count("unknown");
            case EXISTS -> {
                if (library.orphanedSince() != null && register.clearOrphaned(ownerKey)) {
                    count("returned");
                    audit.returned(spaceId);
                    LOGGER.infof("The space of team library %s exists again; its documents are kept", sanitize(spaceId));
                }
            }
            case GONE -> {
                if (library.orphanedSince() == null && register.markOrphaned(ownerKey, now)) {
                    count("orphaned");
                    audit.orphaned(spaceId);
                    LOGGER.warnf("The space of team library %s no longer exists: its documents are for administrators only and are deleted "
                            + "after %d days unless the space comes back", sanitize(spaceId), grace.toDays());
                }
                // At every pass, not only at the first: a withdrawal that failed is made up
                // for.
                store.revokeGrantsOfTeam(ownerKey);
                if (library.orphanedSince() != null && !library.orphanedSince().plus(grace).isAfter(now)) {
                    Instant since = library.orphanedSince();
                    // What is skipped stays listed, so the next batch starts after it too.
                    DocumentLibraryReaper.step(store, meterRegistry, "orphaned", offset -> stillGone(library)
                            ? store.listByOwner(ownerKey, null, true, offset + counts.skipped, DocumentLibraryReaper.BATCH)
                            : List.of(), (listed, current) -> true,
                            entry -> store.deleteLibraryDocumentSavedBy(ownerKey, entry.storageRef(), since), counts, budget,
                            deleted -> audit.deleted(spaceId, deleted.storageRef(), DeletionReason.ORPHANED));
                    // Put in since the period started, and nothing started it over: it gets a
                    // whole one now, rather than staying for good.
                    if (counts.failed == 0 && !budget.spent() && stillGone(library)
                            && !store.listByOwner(ownerKey, null, true, 0, 1).isEmpty()) {
                        register.restartOrphaned(ownerKey, now);
                    }
                }
            }
        }
    }

    /** Asked again before every batch of deletions. */
    private boolean stillGone(TeamLibraryRecord library) {
        return spaces.lookup(library.spaceId()) == State.GONE && settings.register().record(library.ownerKey())
                .map(current -> Objects.equals(current.orphanedSince(), library.orphanedSince())).orElse(false);
    }

    private void expire(IAttachmentStore store, TeamLibraryRecord library, Instant now, Budget budget, Counts counts) {
        Optional<TeamSpace> team = TeamSpace.parse(library.spaceId()).filter(t -> t.ownerKey().equals(library.ownerKey()));
        if (team.isEmpty()) {
            return;
        }
        // Read after the orphan step, which may just have started the grace period:
        // nobody can open these documents then, so none of them runs out.
        if (settings.register().record(library.ownerKey()).map(TeamLibraryRecord::orphanedSince).isPresent()) {
            return;
        }
        // Throws when the team's own setting cannot be read: nothing is deleted by a
        // guess.
        int days = settings.effective(team.get()).retentionDays();
        DocumentLibraryReaper.step(store, meterRegistry, "team-expired",
                offset -> store.expiredOfTeam(library.ownerKey(), days, now, offset, DocumentLibraryReaper.BATCH),
                DocumentLibraryReaper::stillExpired,
                counts, budget, deleted -> audit.expired(library.spaceId(), deleted.storageRef()));
    }

    private void count(String transition) {
        meterRegistry.counter(METER_ORPHANS, "transition", transition).increment();
    }
}
