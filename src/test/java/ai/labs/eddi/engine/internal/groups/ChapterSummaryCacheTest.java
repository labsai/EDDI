/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.SharedTaskList.ChapterTask;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.SummaryCacheKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The {@code SUMMARY} cache over a root-keyed store (WP 3.3): a hit needs the
 * same root, producer, model, instruction, split and pages; two roots with the
 * same bytes and different owners never share one.
 */
@DisplayName("ChapterSummaryCache")
class ChapterSummaryCacheTest {

    private static final byte[] PDF = "%PDF-1.7 the same bytes".getBytes(StandardCharsets.UTF_8);
    private static final String ROOT_ALICE = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String ROOT_BOB = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String SPLIT = "0123456789abcdef";

    private final InMemoryAttachmentStore store = new InMemoryAttachmentStore()
            .put(ROOT_ALICE, "report.pdf", "application/pdf", PDF, "conv-alice")
            .put(ROOT_BOB, "report.pdf", "application/pdf", PDF, "conv-bob");

    private final ChapterSummaryCache cache = new ChapterSummaryCache(() -> store,
            id -> Optional.of(new ChapterSummaryCache.Producer(2, "openai/gpt-4o")));

    private static GroupConversation gc(String id) {
        var gc = new GroupConversation();
        gc.setId(id);
        return gc;
    }

    private static TaskItem task(String root, String description) {
        return new TaskItem("t1", "u1 — Intro", description, TaskStatus.ASSIGNED, "a", "A", List.of(), null, null, false, 0, Instant.now(), null,
                null, null, List.of(new AttachmentSelector(root, "1-4", "u1", SPLIT)));
    }

    private static final ChapterTask CHAPTER = ChapterTask.filed(1, 0, "u1", "Intro", "1-4", SPLIT);
    private static final String INPUT = "Question: summarise the risks";
    private static final GroupMember MEMBER = new GroupMember("a", "A", 1, null);

    private SummaryCacheKey key(GroupMember member, TaskItem task) {
        return cache.keyFor(member, CHAPTER, task, INPUT).orElseThrow();
    }

    @Test
    @DisplayName("what is stored for a root is found for it again")
    void storeThenFind() {
        TaskItem task = task(ROOT_ALICE, "Summarize");
        cache.store(gc("conv-alice"), task, key(MEMBER, task), "Alice's summary");

        assertEquals(Optional.of("Alice's summary"), cache.find(gc("conv-alice"), task, key(MEMBER, task)));
        assertEquals(1, store.derivedRefs(ROOT_ALICE, Derivation.Kind.SUMMARY).size());
    }

    @Test
    @DisplayName("two roots with the same bytes and different owners never share a hit")
    void sameBytes_differentOwners_noSharedHit() {
        TaskItem alice = task(ROOT_ALICE, "Summarize");
        cache.store(gc("conv-alice"), alice, key(MEMBER, alice), "Alice's summary");

        TaskItem bob = task(ROOT_BOB, "Summarize");
        assertEquals(key(MEMBER, alice), key(MEMBER, bob), "the key itself is the same: the owner is in the root, not the key");
        assertEquals(Optional.empty(), cache.find(gc("conv-bob"), bob, key(MEMBER, bob)));
        // And Bob cannot reach Alice's root at all: a refusal is a miss, not an error.
        assertEquals(Optional.empty(), cache.find(gc("conv-bob"), alice, key(MEMBER, alice)));
    }

    @Test
    @DisplayName("a different agent, instruction, model or split is a miss")
    void otherProducerOrInput_miss() {
        TaskItem task = task(ROOT_ALICE, "Summarize");
        cache.store(gc("conv-alice"), task, key(MEMBER, task), "Alice's summary");

        assertEquals(Optional.empty(), cache.find(gc("conv-alice"), task, key(new GroupMember("b", "B", 2, null), task)));
        TaskItem otherInstruction = task(ROOT_ALICE, "Summarize briefly");
        assertEquals(Optional.empty(), cache.find(gc("conv-alice"), otherInstruction, key(MEMBER, otherInstruction)));
        var otherModel = new ChapterSummaryCache(() -> store, id -> Optional.of(new ChapterSummaryCache.Producer(2, "openai/gpt-5")));
        assertEquals(Optional.empty(), otherModel.find(gc("conv-alice"), task, otherModel.keyFor(MEMBER, CHAPTER, task, INPUT).orElseThrow()));
        var otherSplit = ChapterTask.filed(1, 0, "u1", "Intro", "1-4", "fedcba9876543210");
        assertEquals(Optional.empty(), cache.find(gc("conv-alice"), task, cache.keyFor(MEMBER, otherSplit, task, INPUT).orElseThrow()));
    }

    @Test
    @DisplayName("a different member input (another question) is a miss, and no input means no key")
    void otherMemberInput_miss() {
        TaskItem task = task(ROOT_ALICE, "Summarize");
        cache.store(gc("conv-alice"), task, key(MEMBER, task), "Alice's summary");

        assertEquals(Optional.empty(),
                cache.find(gc("conv-alice"), task, cache.keyFor(MEMBER, CHAPTER, task, "Question: another question").orElseThrow()));
        assertEquals(Optional.of("Alice's summary"), cache.find(gc("conv-alice"), task, cache.keyFor(MEMBER, CHAPTER, task, INPUT).orElseThrow()));
        assertTrue(cache.keyFor(MEMBER, CHAPTER, task, null).isEmpty());
    }

    @Test
    @DisplayName("a GROUP or HUMAN member, an unknown producer or a chapter without a split hash has no key")
    void noKey() {
        TaskItem task = task(ROOT_ALICE, "Summarize");
        assertTrue(cache.keyFor(new GroupMember("g", "G", 1, null, MemberType.GROUP), CHAPTER, task, INPUT).isEmpty());
        assertTrue(cache.keyFor(new GroupMember("h", "H", 1, null, MemberType.HUMAN), CHAPTER, task, INPUT).isEmpty());
        assertTrue(new ChapterSummaryCache(() -> store, id -> Optional.empty()).keyFor(MEMBER, CHAPTER, task, INPUT).isEmpty());
        assertTrue(cache.keyFor(MEMBER, ChapterTask.filed(1, 0, "u1", "Intro", "1-4", null), task, INPUT).isEmpty());
    }

    @Test
    @DisplayName("a failing store is a miss on lookup and is swallowed on write")
    void storeFailure_neverThrows() throws Exception {
        IAttachmentStore broken = mock(IAttachmentStore.class);
        when(broken.findDerived(any(), any(), any(), any())).thenThrow(new IAttachmentStore.AttachmentStoreException("down"));
        when(broken.storeDerived(any(), any(), any(), any(), any())).thenThrow(new IAttachmentStore.AttachmentStoreException("cap"));
        var failing = new ChapterSummaryCache(() -> broken, id -> Optional.of(new ChapterSummaryCache.Producer(2, "openai/gpt-4o")));
        TaskItem task = task(ROOT_ALICE, "Summarize");
        SummaryCacheKey key = failing.keyFor(MEMBER, CHAPTER, task, INPUT).orElseThrow();

        assertEquals(Optional.empty(), failing.find(gc("conv-alice"), task, key));
        assertDoesNotThrow(() -> failing.store(gc("conv-alice"), task, key, "text"));
    }

    @Test
    @DisplayName("a result that equals an earlier one is found under its own key too")
    void equalResults_eachFound() {
        TaskItem first = task(ROOT_ALICE, "Summarize the risks");
        TaskItem second = task(ROOT_ALICE, "Summarize the costs");
        for (TaskItem task : List.of(first, second)) {
            cache.store(gc("conv-alice"), task, key(MEMBER, task), "Nothing to report.");
        }

        assertEquals(Optional.of("Nothing to report."), cache.find(gc("conv-alice"), first, key(MEMBER, first)));
        assertEquals(Optional.of("Nothing to report."), cache.find(gc("conv-alice"), second, key(MEMBER, second)));
    }

    @Test
    @DisplayName("an entry of an older release, which does not name its key, is still a hit")
    void entryOfAnOlderRelease_found() throws Exception {
        TaskItem task = task(ROOT_ALICE, "Summarize");
        store.storeDerived("Alice's summary".getBytes(StandardCharsets.UTF_8), "text/plain", "chapter-summary.txt",
                Derivation.of(ROOT_ALICE, Derivation.Kind.SUMMARY, key(MEMBER, task).unitId()), "conv-alice");

        assertEquals(Optional.of("Alice's summary"), cache.find(gc("conv-alice"), task, key(MEMBER, task)));
    }
}
