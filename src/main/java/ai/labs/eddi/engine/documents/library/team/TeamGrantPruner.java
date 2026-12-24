/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Withdraws what a conversation still holds of a team its user has left
 * (WP-5b.3). Listing, opening and adding ask the current token each time, but
 * opening a document grants it to the conversation, and a grant asks nobody. So
 * the grants on team documents are checked where the user's own token is at
 * hand: at the start of an LLM task, before any file is read, and before the
 * conversation serves a file for download.
 * <p>
 * <b>Only the user's own token decides.</b> A turn resumed by an approver, a
 * schedule, a request by an administrator or an identity that carries neither a
 * token nor a team says nothing about the user's teams, and withdraws nothing.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamGrantPruner {

    private static final Logger LOGGER = Logger.getLogger(TeamGrantPruner.class);

    private final Instance<IAttachmentStore> attachmentStore;
    private final Instance<CallerIdentityContext> identities;
    private final TeamLibraryEnvironment environment;

    @Inject
    public TeamGrantPruner(Instance<IAttachmentStore> attachmentStore, Instance<CallerIdentityContext> identities,
            TeamLibraryEnvironment environment) {
        this.attachmentStore = attachmentStore;
        this.identities = identities;
        this.environment = environment;
    }

    /**
     * Before an LLM task of the conversation reads any file. Never throws.
     *
     * @return {@code false} when what the conversation holds could not be checked:
     *         no file may then be read
     */
    public boolean beforeTurn(String conversationId, String conversationUserId) {
        return !environment.enabled() || environment.approverBound()
                || prune(conversationId, conversationUserId, environment.identity());
    }

    /**
     * Before the conversation serves a file to the current request. Never throws.
     *
     * @return {@code false} when what the conversation holds could not be checked:
     *         nothing may then be served
     */
    public boolean beforeDownload(String conversationId, String conversationUserId) {
        return !environment.enabled() || !identities.isResolvable()
                || prune(conversationId, conversationUserId, identities.get().capture());
    }

    private boolean prune(String conversationId, String conversationUserId, CallerIdentity identity) {
        if (conversationId == null || identity == null || identity.userId() == null
                || !Objects.equals(identity.userId(), conversationUserId)) {
            return true;
        }
        if (identity.teamSubjects().isEmpty() && !identity.hasToken() && !identity.tokenWithheld()) {
            // No token to read teams from: unknown, not "in no team".
            return true;
        }
        if (!attachmentStore.isResolvable()) {
            return true;
        }
        Set<String> current = identity.teamSubjects().stream().flatMap(subject -> TeamSpace.parse(subject).stream()).map(TeamSpace::ownerKey)
                .collect(Collectors.toSet());
        try {
            long withdrawn = attachmentStore.get().revokeTeamGrants(conversationId, current);
            if (withdrawn > 0) {
                LOGGER.infof("Conversation '%s' lost its access to %d team document(s): its user is no longer a member", sanitize(conversationId),
                        withdrawn);
            }
            return true;
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not check conversation '%s' for documents of teams its user has left; no file is read until that works: %s",
                    sanitize(conversationId), e.getClass().getSimpleName());
            return false;
        }
    }
}
