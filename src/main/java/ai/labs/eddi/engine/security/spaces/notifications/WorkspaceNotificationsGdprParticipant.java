/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces.notifications;

import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.gdpr.ThirdPartyIdentifiers;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Objects;

/**
 * Erases and exports workspace notifications that involve a person — both the
 * ones waiting for them and the ones they caused in somebody else's inbox,
 * which name them.
 * <p>
 * The export names nobody else (GDPR Art. 15(4)): in a notification the person
 * received, the actor who shared or asked, with that actor's name, becomes
 * {@value ThirdPartyIdentifiers#OTHER_PERSON}; in one they caused, so does the
 * recipient. The note an actor wrote with an access request is kept, like other
 * free text addressed to the person.
 */
@ApplicationScoped
public class WorkspaceNotificationsGdprParticipant implements IGdprParticipant {

    private final WorkspaceNotifications notifications;

    @Inject
    public WorkspaceNotificationsGdprParticipant(WorkspaceNotifications notifications) {
        this.notifications = notifications;
    }

    @Override
    public String name() {
        return "workspaceNotifications";
    }

    @Override
    public long erase(String userId) {
        return notifications.erase(userId);
    }

    @Override
    public Object export(String userId) {
        List<WorkspaceNotification> held = notifications.export(userId);
        return held.isEmpty() ? null : held.stream().map(n -> withoutOthers(n, userId)).toList();
    }

    private static WorkspaceNotification withoutOthers(WorkspaceNotification n, String userId) {
        String actor = ThirdPartyIdentifiers.keepOwn(n.actor(), userId);
        // The label is the actor's name: it goes with the actor.
        String actorLabel = Objects.equals(actor, n.actor()) ? n.actorLabel() : ThirdPartyIdentifiers.OTHER_PERSON;
        return new WorkspaceNotification(n.id(), ThirdPartyIdentifiers.keepOwn(n.recipient(), userId), n.type(), n.resourceId(),
                n.resourceUri(), n.resourceName(), actor, actorLabel, n.level(), n.message(), n.createdAt(), n.readAt());
    }
}
