/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.attachments.LibraryStoreSupport;
import ai.labs.eddi.engine.documents.job.DocumentJobLimits;
import org.eclipse.microprofile.config.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * The values a team library runs with — the operator's, or a team's after its
 * settings tightened them — and the rule that a team setting may only tighten
 * (plan I6). Pure: no store, no CDI.
 * <p>
 * Zero or less on a count or byte limit, and on a retention, means "no limit"
 * (the stores and the retention rules read them so); a team setting is never
 * allowed to say that, so it can never loosen an operator limit by turning it
 * off.
 *
 * @param maxDocuments
 *            documents a team library holds; zero or less: no limit
 * @param maxTotalBytes
 *            bytes it holds; zero or less: no limit
 * @param retentionDays
 *            days a document is kept after it was last opened; zero or less:
 *            until it is removed
 * @param allowExternalShare
 *            whether the team's files may leave the deployment at all
 * @param maxConcurrentJobs
 *            the team's background jobs that run at once
 * @since 6.8.0
 */
public record TeamLibraryLimits(long maxDocuments, long maxTotalBytes, int retentionDays, boolean allowExternalShare, int maxConcurrentJobs) {

    /** Whether the team library is on; it also needs workspaces enforced. */
    public static final String ENABLED = "eddi.documents.team-library.enabled";
    public static final String MAX_PER_TEAM = "eddi.documents.team-library.max-per-team";
    public static final String MAX_TOTAL_BYTES_PER_TEAM = "eddi.documents.team-library.max-total-bytes-per-team";
    public static final String ALLOW_EXTERNAL_SHARE = "eddi.documents.team-library.allow-external-share";
    /** The retention bound a team shares with the personal library. */
    public static final String RETENTION_DAYS = "eddi.documents.library.retention-days";

    /** The built-in operator values. */
    public static TeamLibraryLimits defaults() {
        return new TeamLibraryLimits(LibraryStoreSupport.DEFAULT_MAX_PER_TEAM, LibraryStoreSupport.DEFAULT_MAX_TOTAL_BYTES_PER_TEAM,
                LibraryStoreSupport.DEFAULT_RETENTION_DAYS, false, DocumentJobLimits.DEFAULT_MAX_CONCURRENT_PER_TEAM);
    }

    /**
     * The operator's values from {@code config}; a value that does not parse reads
     * as its built-in default, so one typo never stops the library.
     */
    public static TeamLibraryLimits operator(Config config) {
        TeamLibraryLimits d = defaults();
        return new TeamLibraryLimits(read(config, MAX_PER_TEAM, Long.class, d.maxDocuments()),
                read(config, MAX_TOTAL_BYTES_PER_TEAM, Long.class, d.maxTotalBytes()), read(config, RETENTION_DAYS, Integer.class, d.retentionDays()),
                config.getOptionalValue(ALLOW_EXTERNAL_SHARE, String.class).map(v -> "true".equalsIgnoreCase(v.strip())).orElse(false),
                read(config, DocumentJobLimits.MAX_CONCURRENT_PER_TEAM, Integer.class, d.maxConcurrentJobs()));
    }

    private static <T> T read(Config config, String property, Class<T> type, T fallback) {
        try {
            return config.getOptionalValue(property, type).orElse(fallback);
        } catch (IllegalArgumentException malformed) {
            return fallback;
        }
    }

    /**
     * These values, tightened by a team's settings: each value is the stricter of
     * the two, a missing one is this one, and external sharing needs both.
     *
     * @param team
     *            the team's settings, or {@code null}
     */
    public TeamLibraryLimits tightenedBy(TeamLibrarySettings team) {
        if (team == null) {
            return this;
        }
        return new TeamLibraryLimits(tighten(maxDocuments, team.maxDocuments() == null ? null : team.maxDocuments().longValue()),
                tighten(maxTotalBytes, team.maxTotalBytes()),
                (int) tighten(retentionDays, team.retentionDays() == null ? null : team.retentionDays().longValue()),
                allowExternalShare && team.allowExternalShare(),
                team.maxConcurrentJobs() == null ? maxConcurrentJobs : Math.min(maxConcurrentJobs, team.maxConcurrentJobs()));
    }

    /** The stricter of an operator value (zero or less: none) and a team value. */
    private static long tighten(long operator, Long team) {
        if (team == null || team <= 0) {
            return operator;
        }
        return operator <= 0 ? team : Math.min(operator, team);
    }

    /**
     * Why {@code team} cannot be saved against these operator values: one message
     * per value that is below 1 or above the operator's bound, naming the bound.
     * Empty when it can.
     */
    public List<String> violations(TeamLibrarySettings team) {
        List<String> problems = new ArrayList<>();
        if (team == null) {
            return problems;
        }
        check(problems, "maxDocuments", team.maxDocuments(), Number::longValue, maxDocuments, MAX_PER_TEAM);
        check(problems, "maxTotalBytes", team.maxTotalBytes(), Number::longValue, maxTotalBytes, MAX_TOTAL_BYTES_PER_TEAM);
        check(problems, "retentionDays", team.retentionDays(), Number::longValue, retentionDays, RETENTION_DAYS);
        Integer jobs = team.maxConcurrentJobs();
        if (jobs != null) {
            if (jobs < 1) {
                problems.add("maxConcurrentJobs must be at least 1.");
            } else if (jobs > maxConcurrentJobs) {
                problems.add("maxConcurrentJobs must be at most " + maxConcurrentJobs + " (" + DocumentJobLimits.MAX_CONCURRENT_PER_TEAM + ").");
            }
        }
        return problems;
    }

    private static <N extends Number> void check(List<String> problems, String field, N value, Function<N, Long> asLong, long operator,
                                                 String property) {
        if (value == null) {
            return;
        }
        long v = asLong.apply(value);
        if (v < 1) {
            problems.add(field + " must be at least 1.");
        } else if (operator > 0 && v > operator) {
            problems.add(field + " must be at most " + operator + " (" + property + ").");
        }
    }

    /** These values as the stores' library limits. */
    public LibraryStoreSupport.Limits asStoreLimits(int maxGrantsPerDocument) {
        return new LibraryStoreSupport.Limits(maxDocuments, maxTotalBytes, retentionDays, maxGrantsPerDocument);
    }
}
