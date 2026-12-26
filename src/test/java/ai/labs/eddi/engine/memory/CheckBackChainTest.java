/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.modules.llm.tools.GroupDiscussionLauncher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("CheckBackChain — the check-back chain a discussion is started in")
class CheckBackChainTest {

    @Test
    @DisplayName("callStartedAt binds the depth for the call, restores the outer one, and ignores none")
    void callStartedAt() throws Exception {
        assertNull(CheckBackChain.startedAt());
        Integer[] seen = CheckBackChain.callStartedAt(3, () -> new Integer[]{CheckBackChain.startedAt(),
                CheckBackChain.callStartedAt(null, CheckBackChain::startedAt), CheckBackChain.callStartedAt(0, CheckBackChain::startedAt)});

        assertEquals(List.of(3, 3, 3), List.of(seen));
        assertNull(CheckBackChain.startedAt());
    }

    @Test
    @DisplayName("put writes the reserved context key, and nothing without a chain")
    void put() {
        Map<String, Context> context = new HashMap<>();
        CheckBackChain.put(context, null);
        CheckBackChain.put(context, 0);
        assertTrue(context.isEmpty());

        CheckBackChain.put(context, 3);
        assertEquals("3", context.get("followUpDepth").getValue());
    }

    @Test
    @DisplayName("a launcher for a turn in a check-back chain starts its discussions in that chain")
    void launcherInCheckBackChain() throws Exception {
        AtomicReference<Integer> seen = new AtomicReference<>();
        GroupDiscussionLauncher launcher = new GroupDiscussionLauncher() {
            @Override
            public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                       GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                       String sourceConversationId) {
                return () -> {
                    seen.set(CheckBackChain.startedAt());
                    return new GroupConversation();
                };
            }

            @Override
            public int maxDepth() {
                return 3;
            }
        };
        assertSame(launcher, launcher.inCheckBackChain(0));

        var inChain = launcher.startedFrom("gc-1").inCheckBackChain(3);
        inChain.prepare("g", "q", "u", 1, null, List.of(), "conv").call();
        assertEquals(3, seen.get());
        seen.set(null);
        inChain.prepare("g", "q", "u", 1, null, List.of(), "conv", 1, 2).call();
        assertEquals(3, seen.get());
        assertEquals(3, inChain.maxDepth());
        assertNull(CheckBackChain.startedAt());
    }
}
