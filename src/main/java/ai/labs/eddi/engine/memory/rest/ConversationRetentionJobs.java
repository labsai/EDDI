/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.rest;

import ai.labs.eddi.engine.org.OrgJobs;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Fires the conversation and user-memory retention sweeps on a timer.
 * <p>
 * The jobs live outside {@link RestConversationStore} because that resource is
 * {@code @OrgBound}: its interceptor resolves the org from the request, and a
 * scheduler thread has none (plan §7.4). These jobs bind through
 * {@link OrgJobs}, and the resource then keeps that binding, including in the
 * helpers it calls on itself.
 * <p>
 * Calling the resource bean from background code is one of the plan's §7.3
 * conversions: Phase 3 moves the sweeps to a service the jobs call directly.
 */
@ApplicationScoped
public class ConversationRetentionJobs {

    private final RestConversationStore conversationStore;

    @Inject
    public ConversationRetentionJobs(RestConversationStore conversationStore) {
        this.conversationStore = conversationStore;
    }

    @Scheduled(every = "24h")
    void deleteEndedConversations() {
        OrgJobs.run("job:ConversationRetentionJobs.deleteEndedConversations", conversationStore::deleteEndedConversationsOlderThanXDays);
    }

    @Scheduled(every = "24h", delayed = "2m")
    void cleanupOldUserMemories() {
        OrgJobs.run("job:ConversationRetentionJobs.cleanupOldUserMemories", conversationStore::cleanupOldUserMemories);
    }
}
