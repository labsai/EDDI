/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.feedback;

import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.integrations.teams.TeamsUserIdentity;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * The retention sweep of {@link ITeamsReplyStore}, and its part in GDPR erasure
 * and export: a row names the conversation owner. Only {@code teams:…} user ids
 * have rows.
 * <p>
 * The sweep is retention, not enforcement — {@code find} already ignores an
 * expired row — so a failure is a log line.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamsReplyMaintenance implements IGdprParticipant {

    private static final Logger LOGGER = Logger.getLogger(TeamsReplyMaintenance.class);

    private final ITeamsReplyStore store;
    private final ErasureGuard erasureGuard;

    @Inject
    public TeamsReplyMaintenance(ITeamsReplyStore store, ErasureGuard erasureGuard) {
        this.store = store;
        this.erasureGuard = erasureGuard;
    }

    @Scheduled(every = "1h", delayed = "10m", identity = "teams-reply-retention")
    void sweepExpired() {
        OrgJobs.run("job:TeamsReplyMaintenance.sweepExpired", this::sweepExpiredBound);
    }

    private void sweepExpiredBound() {
        try {
            long deleted = store.deleteExpired();
            if (deleted > 0) {
                LOGGER.debugf("Deleted %d expired Teams reply row(s)", deleted);
            }
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Failed to sweep expired Teams reply rows; the next sweep retries");
        }
    }

    @Override
    public String name() {
        return TeamsFeedbackErasureWriter.NAME;
    }

    @Override
    public long erase(String userId) {
        if (!TeamsUserIdentity.isTeamsPrincipal(userId)) {
            return 0;
        }
        long deleted = store.deleteByUser(userId);
        // No row left and no removal pending, or the step fails.
        erasureGuard.verifyUserErased(TeamsFeedbackErasureWriter.NAME, userId, () -> store.countByUser(userId));
        return deleted;
    }

    @Override
    public Object export(String userId) {
        if (!TeamsUserIdentity.isTeamsPrincipal(userId)) {
            return null;
        }
        List<ITeamsReplyStore.TeamsReply> replies = store.findByUser(userId);
        return replies.isEmpty() ? null : replies;
    }
}
