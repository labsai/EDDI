/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

/**
 * One team library's own settings, as an administrator stored them (D§12.5).
 * Each value only <b>tightens</b> the operator's (plan I6); {@code null} means
 * "the operator's value".
 *
 * @param spaceId
 *            the team space, {@code team:<path>}
 * @param maxDocuments
 *            documents the team library holds at most, or {@code null}
 * @param maxTotalBytes
 *            bytes it holds at most (documents and their media views), or
 *            {@code null}
 * @param retentionDays
 *            days a document is kept after it was last opened, or {@code null}
 * @param allowExternalShare
 *            whether the team's files may leave the deployment at all;
 *            effective only together with the operator's
 *            {@code eddi.documents.team-library.allow-external-share}
 * @param maxConcurrentJobs
 *            the team's background jobs that run at once, or {@code null}
 * @since 6.8.0
 */
public record TeamLibrarySettings(String spaceId, Integer maxDocuments, Long maxTotalBytes, Integer retentionDays, boolean allowExternalShare,
        Integer maxConcurrentJobs) {

    /**
     * No setting of its own: every operator value applies, nothing is shared out.
     */
    public static TeamLibrarySettings none(String spaceId) {
        return new TeamLibrarySettings(spaceId, null, null, null, false, null);
    }

    /** The same settings, filed under {@code spaceId}. */
    public TeamLibrarySettings withSpaceId(String spaceId) {
        return new TeamLibrarySettings(spaceId, maxDocuments, maxTotalBytes, retentionDays, allowExternalShare, maxConcurrentJobs);
    }
}
