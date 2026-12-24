/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.gdpr.UserDataExport;
import ai.labs.eddi.engine.gdpr.UserErasureParticipant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Joins GDPR erasure and export for the {@code documentJobs}.
 * <p>
 * A job holds the owner snapshot it acts as (user id, teams, tenant) and the id
 * of the user who requested it, so it is personal data of both.
 * <ul>
 * <li>{@link #stopInFlightWork} runs before the erasure cascade and cancels
 * every queued and running job of the user, cluster-wide: the cancel is a write
 * to the shared job record, and a runner on any node stops at its next
 * heartbeat, which is conditional on the job still running.</li>
 * <li>{@link #erase} runs after the cascade and deletes every job row the user
 * acts as or requested, and the user's daily page counts
 * ({@code eddi.documents.processing.max-pages-per-user-per-day}). Jobs on the
 * user's conversation files are mostly gone already: the cascade deletes the
 * files, and {@code DocumentIndexLifecycleListener} deletes their jobs once
 * their index chunks are gone. A job left because an index was busy or
 * unreachable goes here too, and that chunk delete is then only retried by the
 * node that announced the deletion.</li>
 * <li>{@link #export} lists the user's jobs: state, stages, progress and
 * timestamps; no storage references or owner keys — and the user's daily page
 * counts.</li>
 * </ul>
 * The participant works on the store alone, without any conversation lookup.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentJobGdprParticipant implements IGdprParticipant, UserErasureParticipant {

    /** The participant's name in erasure results and exports. */
    public static final String NAME = "documentJobs";

    /** An export carries at most this many jobs. */
    static final int MAX_EXPORTED_JOBS = 1_000;

    private final IDocumentJobStore store;

    @Inject
    public DocumentJobGdprParticipant(IDocumentJobStore store) {
        this.store = store;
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
        if (userId == null || userId.isEmpty()) {
            return 0;
        }
        return store.cancelByUser(userId);
    }

    @Override
    public long erase(String userId) {
        if (userId == null || userId.isEmpty()) {
            return 0L;
        }
        // Cancel again first: a job requested between the early stop and now would
        // otherwise be deleted while a runner still holds it.
        store.cancelByUser(userId);
        return store.deleteByUser(userId);
    }

    @Override
    public Object export(String userId) {
        if (userId == null || userId.isEmpty()) {
            return null;
        }
        // One more than the cap, to know whether the cap cut anything off.
        List<DocumentJob> held = store.findByUser(userId, MAX_EXPORTED_JOBS + 1);
        Map<LocalDate, Long> pages = store.pageCountsOfUser(userId);
        if (held.isEmpty() && pages.isEmpty()) {
            return null;
        }
        boolean truncated = held.size() > MAX_EXPORTED_JOBS;
        List<Map<String, Object>> jobs = new ArrayList<>();
        for (DocumentJob job : truncated ? held.subList(0, MAX_EXPORTED_JOBS) : held) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("state", job.state().name());
            row.put("stages", job.stages().stream().map(Enum::name).toList());
            row.put("actingAsThisUser", userId.equals(job.actingAs().userId()));
            row.put("requestedByThisUser", userId.equals(job.requestedBy()));
            row.put("teams", userId.equals(job.actingAs().userId()) ? job.actingAs().teams() : List.of());
            row.put("pagesDone", job.progress().pagesDone());
            row.put("pagesTotal", job.progress().pagesTotal());
            row.put("costUsd", job.progress().costUsd());
            row.put("attempts", job.attempts());
            row.put("reason", job.reason());
            row.put("createdAt", job.createdAt() == null ? null : job.createdAt().toString());
            row.put("updatedAt", job.updatedAt() == null ? null : job.updatedAt().toString());
            jobs.add(row);
        }
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("jobs", jobs);
        if (!pages.isEmpty()) {
            Map<String, Long> perDay = new LinkedHashMap<>();
            pages.forEach((day, count) -> perDay.put(day.toString(), count));
            section.put("pagesProcessedPerDay", perDay);
        }
        section.put(UserDataExport.SECTION_TRUNCATED, truncated);
        return section;
    }
}
