/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.rest;

import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * The retention jobs bind the default org before they call the
 * {@code @OrgBound} resource, which then keeps that binding instead of
 * resolving one from a request the scheduler thread does not have.
 */
class ConversationRetentionJobsTest {

    private final RestConversationStore store = mock(RestConversationStore.class);
    private final ConversationRetentionJobs jobs = new ConversationRetentionJobs(store);

    @Test
    void theEndedConversationSweepRunsBound() {
        AtomicReference<Optional<OrgId>> bound = new AtomicReference<>();
        doAnswer(i -> {
            bound.set(OrgContext.current());
            return null;
        }).when(store).deleteEndedConversationsOlderThanXDays();

        jobs.deleteEndedConversations();

        assertEquals(Optional.of(OrgId.DEFAULT), bound.get());
        assertEquals(Optional.empty(), OrgContext.current());
    }

    @Test
    void theUserMemorySweepRunsBound() {
        AtomicReference<Optional<OrgId>> bound = new AtomicReference<>();
        doAnswer(i -> {
            bound.set(OrgContext.current());
            return null;
        }).when(store).cleanupOldUserMemories();

        jobs.cleanupOldUserMemories();

        assertEquals(Optional.of(OrgId.DEFAULT), bound.get());
    }
}
