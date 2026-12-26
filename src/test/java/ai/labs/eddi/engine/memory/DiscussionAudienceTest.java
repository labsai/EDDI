/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.modules.llm.tools.GroupDiscussionLauncher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DiscussionAudience — the discussion that reads what a conversation produces")
class DiscussionAudienceTest {

    private static ConversationMemory turn(String key, String value) {
        var memory = new ConversationMemory("conv-1", "agent-1", 1, "alice");
        if (key != null) {
            memory.getCurrentStep().storeData(new Data<>("context:" + key, new Context(Context.ContextType.string, value)));
        }
        return memory;
    }

    @Test
    @DisplayName("a member's turn answers into its own discussion; a callee's into the one its work came from")
    void idOfATurn() {
        assertNull(DiscussionAudience.idOf(turn(null, null)));
        assertEquals("gc-1", DiscussionAudience.idOf(turn("groupConversationId", "gc-1")));
        assertEquals("gc-1", DiscussionAudience.idOf(turn("originGroupConversationId", "gc-1")));

        var both = turn("groupConversationId", "gc-member");
        both.getCurrentStep().storeData(new Data<>("context:originGroupConversationId", new Context(Context.ContextType.string, "gc-origin")));
        assertEquals("gc-member", DiscussionAudience.idOf(both));
    }

    @Test
    @DisplayName("only the current step counts: a later turn the user sends themselves has no audience but them")
    void aLaterTurnWithoutTheContextHasNoAudience() {
        var memory = turn("originGroupConversationId", "gc-1");
        memory.startNextStep();

        assertNull(DiscussionAudience.idOf(memory));
    }

    @Test
    @DisplayName("a key that merely starts like the reserved one is not read")
    void exactKeyOnly() {
        assertNull(DiscussionAudience.idOf(turn("originGroupConversationIdX", "gc-1")));
    }

    @Test
    @DisplayName("mark writes the hand-over key and nothing for no discussion")
    void mark() {
        Map<String, Context> context = new HashMap<>();
        DiscussionAudience.mark(context, " ");
        DiscussionAudience.mark(context, null);
        assertTrue(context.isEmpty());

        DiscussionAudience.mark(context, "gc-1");
        assertEquals("gc-1", context.get(DiscussionAudience.CONTEXT_KEY).getValue());
        assertEquals("gc-1", DiscussionAudience.idOf(context));
    }

    @Test
    @DisplayName("callStartedFrom binds the discussion for the call, restores the outer one, and ignores none")
    void callStartedFrom() throws Exception {
        assertNull(DiscussionAudience.startedFrom());
        String[] seen = DiscussionAudience.callStartedFrom("gc-outer", () -> new String[]{DiscussionAudience.startedFrom(),
                DiscussionAudience.callStartedFrom("gc-inner", DiscussionAudience::startedFrom),
                DiscussionAudience.callStartedFrom(null, DiscussionAudience::startedFrom), DiscussionAudience.startedFrom()});

        assertEquals(List.of("gc-outer", "gc-inner", "gc-outer", "gc-outer"), List.of(seen));
        assertNull(DiscussionAudience.startedFrom());
    }

    @Test
    @DisplayName("a launcher for a turn in a discussion starts its discussions from that one")
    void launcherStartedFrom() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        GroupDiscussionLauncher launcher = new GroupDiscussionLauncher() {
            @Override
            public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                       GroupDiscussionEventListener listener,
                                                       List<Attachment> attachments,
                                                       String sourceConversationId) {
                return () -> {
                    seen.set(DiscussionAudience.startedFrom());
                    return new GroupConversation();
                };
            }

            @Override
            public int maxDepth() {
                return 3;
            }
        };
        assertSame(launcher, launcher.startedFrom(null));

        var bound = launcher.startedFrom("gc-1");
        bound.prepare("g", "q", "u", 1, null, List.of(), "conv").call();
        assertEquals("gc-1", seen.get());
        bound.prepare("g", "q", "u", 1, null, List.of(), "conv", 1, 2).call();
        assertEquals("gc-1", seen.get());
        assertEquals(3, bound.maxDepth());
        assertNull(DiscussionAudience.startedFrom());
    }

    @Test
    @DisplayName("only a discussion started from another one claims the schema version that says so")
    void schemaVersionOfAStartedDiscussion() {
        var plain = new GroupConversation();
        assertEquals(GroupConversation.UNGATED_SCHEMA_VERSION, plain.requiredSchemaVersion());

        var started = new GroupConversation();
        started.setOriginGroupConversationId(" ");
        assertNull(started.getOriginGroupConversationId(), "blank is none");
        started.setOriginGroupConversationId("gc-parent");
        assertEquals(GroupConversation.ORIGIN_DISCUSSION_SCHEMA_VERSION, started.requiredSchemaVersion());
        assertEquals(GroupConversation.CURRENT_SCHEMA_VERSION, started.requiredSchemaVersion());
    }

    private static boolean sharedWith(ConversationMemory memory, String... discussions) {
        return DiscussionAudience.everyTurnSharedWith(ConversationMemoryUtilities.convertConversationMemory(memory), Set.of(discussions));
    }

    @Test
    @DisplayName("a turn counts for a discussion when it was handed over from it and recorded shared, never otherwise")
    void everyTurnSharedWith() {
        var memory = turn("originGroupConversationId", "gc-1");
        assertFalse(sharedWith(memory, "gc-1"), "nothing recorded");

        DiscussionAudience.markShared(memory, true);
        assertTrue(sharedWith(memory, "gc-1", "gc-parent"));
        assertFalse(sharedWith(memory, "gc-other"));
        assertFalse(sharedWith(memory));

        DiscussionAudience.markShared(memory, false);
        DiscussionAudience.markShared(memory, true);
        assertFalse(sharedWith(memory, "gc-1"), "part of it ran for the starter alone");

        var direct = turn(null, null);
        DiscussionAudience.markShared(direct, true);
        assertFalse(sharedWith(direct, "gc-1"), "not handed over");
    }

    private static boolean memberSharedWith(ConversationMemory memory, String discussion) {
        return DiscussionAudience.everyMemberTurnSharedWith(ConversationMemoryUtilities.convertConversationMemory(memory), Set.of(discussion));
    }

    @Test
    @DisplayName("a member's conversation goes on in a shared discussion while every turn was that discussion's and ran as shared")
    void everyMemberTurnSharedWith() {
        var memory = turn("groupConversationId", "gc-1");
        assertFalse(memberSharedWith(memory, "gc-1"), "stored before turns recorded who reads them");

        DiscussionAudience.markShared(memory, true);
        assertTrue(memberSharedWith(memory, "gc-1"));
        assertFalse(memberSharedWith(memory, "gc-other"));
        assertFalse(sharedWith(memory, "gc-1"), "a member's turn is not one handed over");

        memory.startNextStep();
        memory.getCurrentStep().storeData(new Data<>("context:groupConversationId", new Context(Context.ContextType.string, "gc-1")));
        DiscussionAudience.markShared(memory, false);
        assertFalse(memberSharedWith(memory, "gc-1"), "one turn ran for the starter alone");
    }
}
