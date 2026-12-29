/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import ai.labs.eddi.configs.rag.approvals.IKnowledgeBaseApprovalStore;
import ai.labs.eddi.configs.rag.approvals.InMemoryKnowledgeBaseApprovalStore;
import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApproval;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.WaitsFor;

import java.net.URI;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PersonalKnowledgeBaseGdprParticipantTest {

    private static final String ALICES = "aabbccddee11223344550001";
    private static final String BOBS = "aabbccddee11223344550002";

    private final IRagStore store = mock(IRagStore.class);
    private final RagSourceIngestionService sources = mock(RagSourceIngestionService.class);
    private final RagConfiguration alices = PersonalKnowledgeBases.ownedBy("alice");
    private final DocumentDescriptor listed = new DocumentDescriptor();
    private PersonalKnowledgeBaseGdprParticipant participant;
    private final IDocumentDescriptorStore descriptors = mock(IDocumentDescriptorStore.class);

    @BeforeEach
    void setUp() throws Exception {
        when(descriptors.readDescriptors(eq("ai.labs.rag"), any(), eq(0), anyInt(), eq(true)))
                .thenReturn(List.of(descriptor(ALICES), descriptor(BOBS)));
        when(store.readNewestIncludingDeleted(ALICES)).thenReturn(alices);
        when(store.readNewestIncludingDeleted(BOBS)).thenReturn(PersonalKnowledgeBases.ownedBy("bob"));
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(4);
        when(descriptors.getCurrentResourceId(ALICES)).thenReturn(current);
        when(descriptors.readDescriptor(ALICES, 4)).thenReturn(listed);
        listed.setName("Alice's private notes");
        participant = new PersonalKnowledgeBaseGdprParticipant(store, descriptors, sources);
    }

    private static DocumentDescriptor descriptor(String id) {
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.rag/ragstore/rags/" + id + "?version=1"));
        return descriptor;
    }

    @Test
    @DisplayName("holds the knowledge base before anything is removed or recorded, then removes and blanks; other people's stay")
    void erases() throws Exception {
        assertEquals(new IGdprParticipant.Erased(1, List.of()), participant.eraseReporting("alice"));
        var order = inOrder(store, sources);
        order.verify(store).holdForErasure(ALICES, "alice");
        order.verify(sources).eraseContent(ALICES, alices);
        order.verify(store).blankForErasure(ALICES);
        assertEquals("Erased personal knowledge base", listed.getName());
        verify(store, never()).blankForErasure(BOBS);
        verify(sources, never()).eraseContent(eq(BOBS), any());
        verify(sources, times(1)).eraseContent(eq(ALICES), any());
    }

    @Test
    @DisplayName("a knowledge base that could not be held loses nothing and has no removal on record")
    void nothingIsRemovedWithoutTheHold() throws Exception {
        doThrow(new IResourceStore.ResourceStoreException("down")).when(store).holdForErasure(ALICES, "alice");

        assertThrows(IGdprParticipant.PartlyErasedException.class, () -> participant.eraseReporting("alice"));

        verify(sources, never()).eraseContent(anyString(), any());
    }

    @Test
    @DisplayName("a removal on record without a link to its owner is up for review, with what an administrator has to do")
    void unlinkedRemovalIsListedForReview() throws Exception {
        when(sources.knowledgeBasesOwedUnlinked()).thenReturn(List.of(BOBS));

        List<String> review = participant.reviewItems("alice");

        assertEquals(1, review.size());
        assertTrue(review.get(0).contains(BOBS) && review.get(0).contains("allowedAgents") && review.get(0).contains("restore"),
                review.get(0));
    }

    @Test
    @DisplayName("vectors the vault grant withholds do not fail the erasure: it finishes, and the knowledge base is listed for review")
    void refusedGrantFinishesAndIsListed() throws Exception {
        when(sources.eraseContent(anyString(), any())).thenReturn(Set.of(RagSourceIngestionService.OwedAt.ITS_STORE));
        when(sources.knowledgeBasesOwedARemoval()).thenReturn(List.of(ALICES));
        when(sources.owedRemovalsWaitFor(ALICES)).thenReturn(Set.of(WaitsFor.GRANT));
        when(sources.knowledgeBasesOwedTo("alice")).thenReturn(Map.of(ALICES, Set.of(WaitsFor.GRANT)));

        var erased = participant.eraseReporting("alice");

        assertEquals(1, erased.removed());
        assertEquals(1, erased.outstanding().size(), "said in this erasure's own answer");
        assertTrue(erased.outstanding().get(0).contains(ALICES) && erased.outstanding().get(0).contains("allowedAgents"),
                erased.outstanding().get(0));
        assertFalse(erased.outstanding().get(0).contains("alice"), "no person in it");
        var order = inOrder(sources, store);
        order.verify(sources).linkOwedRemovalsTo(ALICES, "alice");
        order.verify(store).blankForErasure(ALICES);
        List<String> review = participant.reviewItems("alice");
        assertEquals(1, review.size());
        assertTrue(review.get(0).contains(ALICES) && review.get(0).contains("allowedAgents"), review.get(0));
        assertFalse(review.get(0).contains("alice"), "no person in a review item");
    }

    @Test
    @DisplayName("a grant that could not be checked: nobody is asked to open it, an administrator looks at the access list if it stays so")
    void uncheckedGrantAsksToLookAtTheAccessList() throws Exception {
        when(sources.eraseContent(anyString(), any())).thenReturn(Set.of(RagSourceIngestionService.OwedAt.UNKNOWN));
        when(sources.knowledgeBasesOwedARemoval()).thenReturn(List.of(ALICES));
        when(sources.owedRemovalsWaitFor(ALICES)).thenReturn(Set.of(WaitsFor.RETRY));
        when(sources.knowledgeBasesOwedTo("alice")).thenReturn(Map.of(ALICES, Set.of(WaitsFor.RETRY)));

        var erased = participant.eraseReporting("alice");

        assertEquals(1, erased.removed());
        for (List<String> said : List.of(erased.outstanding(), participant.reviewItems("alice"))) {
            assertEquals(1, said.size());
            assertTrue(said.get(0).contains("access list") && said.get(0).contains("retries"), said.get(0));
            assertFalse(said.get(0).contains("allowedAgents"), said.get(0));
        }
    }

    @Test
    @DisplayName("a knowledge base whose removals wait for several things is one review item with a sentence for each")
    void reviewItemNamesEveryReason() throws Exception {
        when(sources.knowledgeBasesOwedARemoval()).thenReturn(List.of(ALICES, BOBS));
        when(sources.owedRemovalsWaitFor(ALICES)).thenReturn(EnumSet.of(WaitsFor.GRANT, WaitsFor.RETRY));

        List<String> review = participant.reviewItems("alice");

        assertEquals(1, review.size(), "none for the one whose removal was made meanwhile");
        String item = review.get(0);
        assertTrue(item.contains("Open the grant") && item.contains("Narrow the grant again") && item.contains("retries it by itself")
                && item.contains("access list"), item);
        assertFalse(item.contains("alice"), item);

        when(sources.owedRemovalsWaitFor(ALICES)).thenReturn(EnumSet.of(WaitsFor.RETRY));
        String unreachable = participant.reviewItems("alice").get(0);
        assertFalse(unreachable.contains("Open the grant") || unreachable.contains("Narrow the grant"), unreachable);
    }

    @Test
    @DisplayName("a repeated erasure, which finds no knowledge base any more, names the vectors until they are gone")
    void repeatedErasureNamesWhatIsOwed() throws Exception {
        when(store.readNewestIncludingDeleted(ALICES)).thenReturn(PersonalKnowledgeBases.ownedBy(null));
        when(sources.knowledgeBasesOwedTo("alice")).thenReturn(Map.of(ALICES, Set.of(WaitsFor.GRANT)));

        var repeated = participant.eraseReporting("alice");

        assertEquals(0, repeated.removed());
        assertEquals(1, repeated.outstanding().size());
        assertTrue(repeated.outstanding().get(0).contains(ALICES), repeated.outstanding().get(0));

        when(sources.knowledgeBasesOwedTo("alice")).thenReturn(Map.of());
        assertEquals(new IGdprParticipant.Erased(0, List.of()), participant.eraseReporting("alice"));
    }

    @Test
    @DisplayName("vectors a permanent delete had to leave are outstanding and up for review, with the step that clears them")
    void vectorsOwedByHandNameTheStep() throws Exception {
        when(store.readNewestIncludingDeleted(ALICES)).thenReturn(null);
        when(sources.knowledgeBasesOwedTo("alice")).thenReturn(Map.of(ALICES, Set.of(WaitsFor.PERMITTED_CALLER)));
        when(sources.knowledgeBasesOwedByHand()).thenReturn(List.of(ALICES));

        List<String> outstanding = participant.eraseReporting("alice").outstanding();
        List<String> review = participant.reviewItems("alice");

        for (List<String> said : List.of(outstanding, review)) {
            assertEquals(1, said.size());
            assertTrue(said.get(0).contains(ALICES) && said.get(0).contains("an administrator repeats the permanent delete")
                    && !said.get(0).contains("alice"), said.get(0));
        }
    }

    @Test
    @DisplayName("whatever a removal waits for, the item asks to repeat the erasure afterwards")
    void everyItemAsksToRepeatTheErasure() throws Exception {
        when(sources.knowledgeBasesOwedTo("alice")).thenReturn(Map.of(ALICES, EnumSet.allOf(WaitsFor.class)));

        List<String> outstanding = participant.eraseReporting("alice").outstanding();

        assertEquals(WaitsFor.values().length, outstanding.size());
        for (String item : outstanding) {
            assertTrue(item.endsWith("this item is done; then repeat the erasure to complete it."), item);
            assertFalse(item.contains("need not be repeated"), item);
            assertEquals(item.contains("allowedAgents"), item.contains("Narrow the grant again"), item);
        }
    }

    @Test
    @DisplayName("while what is owed cannot be linked to the person, the knowledge base keeps them and the erasure is to be repeated")
    void unlinkedDebtKeepsTheOwner() throws Exception {
        when(sources.eraseContent(anyString(), any())).thenReturn(Set.of(RagSourceIngestionService.OwedAt.ITS_STORE));
        doThrow(new IllegalStateException("database down")).when(sources).linkOwedRemovalsTo(ALICES, "alice");

        assertThrows(IllegalStateException.class, () -> participant.eraseReporting("alice"));
        verify(store, never()).blankForErasure(anyString());
    }

    @Test
    @DisplayName("a failed knowledge base does not hide what an earlier erasure still owes")
    void failureKeepsWhatIsOutstanding() throws Exception {
        doThrow(new IllegalStateException("store down")).when(sources).eraseContent(anyString(), any());
        when(sources.knowledgeBasesOwedTo("alice")).thenReturn(Map.of(BOBS, Set.of(WaitsFor.GRANT)));

        var failed = assertThrows(IGdprParticipant.PartlyErasedException.class, () -> participant.eraseReporting("alice"));

        assertEquals(1, failed.outstanding().size());
        assertTrue(failed.outstanding().get(0).contains(BOBS), failed.outstanding().get(0));
    }

    @Test
    @DisplayName("content that could not be removed keeps its owner, so the erasure can be repeated")
    void failureKeepsTheOwner() throws Exception {
        doThrow(new IllegalStateException("store down")).when(sources).eraseContent(anyString(), any());
        assertThrows(IllegalStateException.class, () -> participant.erase("alice"));
        verify(store, never()).blankForErasure(anyString());
    }

    @Test
    @DisplayName("earlier descriptor versions lose the name and description too; a missing version is skipped")
    void blanksEveryDescriptorVersion() throws Exception {
        var first = new DocumentDescriptor();
        first.setName("Alice's notes");
        first.setDescription("about Alice");
        var third = new DocumentDescriptor();
        third.setName("Alice's notes, renamed");
        when(descriptors.readDescriptor(ALICES, 1)).thenReturn(first);
        when(descriptors.readDescriptor(ALICES, 2)).thenThrow(new IResourceStore.ResourceNotFoundException("gap"));
        when(descriptors.readDescriptor(ALICES, 3)).thenReturn(third);

        assertEquals(1, participant.erase("alice"));

        for (DocumentDescriptor blanked : List.of(first, third, listed)) {
            assertEquals("Erased personal knowledge base", blanked.getName());
            assertEquals("", blanked.getDescription());
        }
        verify(descriptors).setDescriptor(ALICES, 1, first, ChangeKind.NONE);
    }

    @Test
    @DisplayName("an earlier descriptor version that cannot be rewritten leaves the erasure incomplete")
    void descriptorFailureIsIncomplete() throws Exception {
        var first = new DocumentDescriptor();
        when(descriptors.readDescriptor(ALICES, 1)).thenReturn(first);
        doThrow(new IResourceStore.ResourceStoreException("down")).when(descriptors).setDescriptor(ALICES, 1, first, ChangeKind.NONE);

        assertThrows(IllegalStateException.class, () -> participant.erase("alice"));
        verify(store, never()).blankForErasure(anyString());
    }

    @Test
    @DisplayName("the removal sweeps what is stored once nobody owns it, not what was stored before")
    void sweepsWhatIsStoredAfterTheHold() throws Exception {
        RagConfiguration later = PersonalKnowledgeBases.ownedBy("alice");
        when(store.readNewestIncludingDeleted(ALICES)).thenReturn(alices, later);

        participant.erase("alice");

        var order = inOrder(store, sources);
        order.verify(store).holdForErasure(ALICES, "alice");
        order.verify(sources).eraseContent(eq(ALICES), same(later));
    }

    @Test
    @DisplayName("a descriptor version a save writes while the content is removed loses the name too")
    void blanksADescriptorWrittenDuringTheSweep() throws Exception {
        var late = new DocumentDescriptor();
        late.setName("Alice's private notes");
        var fifth = mock(IResourceStore.IResourceId.class);
        when(fifth.getVersion()).thenReturn(5);
        RagConfiguration held = PersonalKnowledgeBases.ownedBy("alice");
        when(store.readNewestIncludingDeleted(ALICES)).thenReturn(alices, held);
        doAnswer(inv -> {
            when(descriptors.getCurrentResourceId(ALICES)).thenReturn(fifth);
            when(descriptors.readDescriptor(ALICES, 5)).thenReturn(late);
            return Set.of();
        }).when(sources).eraseContent(eq(ALICES), same(held));

        participant.erase("alice");

        assertEquals("Erased personal knowledge base", late.getName());
    }

    @Test
    @DisplayName("exports what the person owns")
    void exports() throws Exception {
        assertEquals(1, ((List<?>) participant.export("alice")).size());
        assertNull(participant.export("carol"));
    }

    @Test
    @DisplayName("exports and erases which agents the person approved, of a knowledge base long gone too")
    void approvals() throws Exception {
        var approvals = new InMemoryKnowledgeBaseApprovalStore();
        participant.useApprovals(approvals);
        for (String knowledgeBase : List.of(ALICES, "gone")) {
            approvals.approve(new KnowledgeBaseApproval(knowledgeBase, "alice", "agent-1", 3, "digest", "", Instant.EPOCH));
        }
        approvals.approve(new KnowledgeBaseApproval(BOBS, "bob", "agent-1", 3, "digest", "", Instant.EPOCH));

        List<?> held = (List<?>) participant.export("alice");
        assertEquals(2, held.size());
        assertEquals(List.of(Map.of("agentId", "agent-1", "agentVersion", 3, "approvedAt", "1970-01-01T00:00:00Z")),
                ((Map<?, ?>) held.getFirst()).get("approvedAgents"));
        assertEquals("gone", ((Map<?, ?>) held.getLast()).get("knowledgeBaseId"));

        participant.erase("alice");
        assertEquals(List.of(), approvals.findByOwner("alice", 10));
        assertEquals(1, approvals.findByOwner("bob", 10).size());
    }

    @Test
    @DisplayName("the export says when the person gave more approvals than it lists")
    void moreApprovalsThanListed() throws Exception {
        var approvals = mock(IKnowledgeBaseApprovalStore.class);
        participant.useApprovals(approvals);
        int listed = PersonalKnowledgeBaseGdprParticipant.MAX_EXPORTED_APPROVALS;
        var approval = new KnowledgeBaseApproval(ALICES, "alice", "agent-1", 3, "digest", "", Instant.EPOCH);
        when(approvals.findByOwner(eq("alice"), anyInt()))
                .thenAnswer(call -> Collections.nCopies(Math.min(listed + 5, call.getArgument(1)), approval));

        List<?> held = (List<?>) participant.export("alice");
        assertEquals(listed, ((List<?>) ((Map<?, ?>) held.getFirst()).get("approvedAgents")).size());
        assertTrue(String.valueOf(((Map<?, ?>) held.getLast()).get("moreApprovedAgents")).contains("there are more"));

        when(approvals.findByOwner(eq("alice"), anyInt())).thenReturn(Collections.nCopies(listed, approval));
        assertFalse(String.valueOf(participant.export("alice")).contains("moreApprovedAgents"));
    }
}
