/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;

/**
 * What the library tools need to know, beyond configuration and memory, to
 * decide a turn's team libraries ({@link TeamLibraryTurn}): whether team
 * libraries exist, which space a resource is filed in, the discussion of a
 * group member turn, and who is calling.
 * <p>
 * Every lookup fails closed: a descriptor or a discussion that cannot be read
 * yields "not filed" / an unverifiable discussion, never an admission.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamLibraryEnvironment {

    private static final Logger LOGGER = Logger.getLogger(TeamLibraryEnvironment.class);

    private final Instance<TeamLibrarySettingsService> settings;
    private final Instance<IDocumentDescriptorStore> descriptors;
    private final Instance<IGroupConversationStore> groupConversations;
    private final Instance<CallerIdentityContext> identities;

    @Inject
    public TeamLibraryEnvironment(Instance<TeamLibrarySettingsService> settings, Instance<IDocumentDescriptorStore> descriptors,
            Instance<IGroupConversationStore> groupConversations, Instance<CallerIdentityContext> identities) {
        this.settings = settings;
        this.descriptors = descriptors;
        this.groupConversations = groupConversations;
        this.identities = identities;
    }

    /** For tests: no CDI. Subclasses override what they need. */
    protected TeamLibraryEnvironment() {
        this(null, null, null, null);
    }

    /** Whether team libraries exist on this deployment. */
    public boolean enabled() {
        try {
            return settings != null && settings.isResolvable() && settings.get().enabled();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The space the resource's current descriptor is filed in. */
    public Optional<String> spaceOf(String resourceId) {
        if (resourceId == null || resourceId.isBlank() || descriptors == null || !descriptors.isResolvable()) {
            return Optional.empty();
        }
        try {
            DocumentDescriptor descriptor = descriptors.get().readCurrentDescriptor(resourceId);
            String space = descriptor == null ? null : descriptor.getSpaceId();
            return space == null || space.isBlank() ? Optional.empty() : Optional.of(space);
        } catch (Exception e) {
            LOGGER.debugf("Could not read a descriptor for the team library check: %s", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * The facts of a group member turn's discussion; empty when it cannot be read
     * (the caller then treats the discussion as unverifiable).
     */
    public Optional<GroupFacts> group(String groupConversationId) {
        if (groupConversationId == null || groupConversationId.isBlank() || groupConversations == null
                || !groupConversations.isResolvable()) {
            return Optional.empty();
        }
        try {
            GroupConversation discussion = groupConversations.get().read(groupConversationId);
            if (discussion == null) {
                return Optional.empty();
            }
            List<String> humans = discussion.getHumanMemberIds() == null ? List.of() : List.copyOf(discussion.getHumanMemberIds());
            return Optional.of(new GroupFacts(discussion.getUserId(), spaceOf(discussion.getGroupId()).orElse(null), humans,
                    discussion.isRequiresGroupLease()));
        } catch (Exception e) {
            LOGGER.debugf("Could not read a group discussion for the team library check: %s", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** The identity bound to this thread, or {@code null}. */
    public CallerIdentity identity() {
        return identities != null && identities.isResolvable() ? identities.get().current() : null;
    }

    /**
     * Whether an approver is bound — the turn resumes after an approval, and the
     * identity is not the user's own.
     */
    public boolean approverBound() {
        return identities != null && identities.isResolvable() && identities.get().approver() != null;
    }
}
