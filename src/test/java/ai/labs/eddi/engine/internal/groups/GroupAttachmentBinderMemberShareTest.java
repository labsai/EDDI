/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.model.Context;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Delivery of the files members share with a discussion (WP 3.4): a member
 * started before a share gets the file on its next turn, once; the sharer never
 * gets its own file back; a member's first turn counts as delivery.
 */
@DisplayName("GroupAttachmentBinder — member shares")
class GroupAttachmentBinderMemberShareTest {

    private static final String SHARER = "6560a1b2c3d4e5f6a7b8c901";
    private static final String OTHER = "6560a1b2c3d4e5f6a7b8c902";
    private static final String LATE = "6560a1b2c3d4e5f6a7b8c903";
    private static final String GC_ID = "6560a1b2c3d4e5f6a7b8c9ff";
    private static final String OWNED = "6560a1b2c3d4e5f6a7b8c910";
    private static final String REPORT = "6560a1b2c3d4e5f6a7b8c911";
    private static final String NOTES = "6560a1b2c3d4e5f6a7b8c912";

    private InMemoryAttachmentStore store;
    private GroupAttachmentBinder binder;
    private GroupConversation gc;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryAttachmentStore()
                .put(OWNED, "brief.pdf", "application/pdf", 100, GC_ID)
                .put(REPORT, "report.pdf", "application/pdf", 1_000, SHARER)
                .put(NOTES, "notes.txt", "text/plain", 10, SHARER);
        store.grantAccess(REPORT, GC_ID);
        store.grantAccess(NOTES, GC_ID);
        binder = new GroupAttachmentBinder(store, "t");
        gc = new GroupConversation();
        gc.setId(GC_ID);
        gc.setAttachments(new ArrayList<>(List.of(new Attachment("application/pdf", "brief.pdf", 100, OWNED))));
    }

    private void share(String ref, String name) {
        GroupAttachmentBinder.addMemberShare(gc, AttachmentSelector.wholeFile(ref), name, "application/pdf", 1, SHARER, 1, 1);
    }

    @Test
    @DisplayName("a member already started gets the shared file on its next turn, exactly once")
    void deliveredOnce() {
        share(REPORT, "report.pdf");
        Map<String, Context> context = new LinkedHashMap<>();

        assertEquals(1, binder.deliverMemberShares(gc, OTHER, context, 5));
        @SuppressWarnings("unchecked")
        var value = (Map<String, Object>) context.get("attachment_0").getValue();
        assertEquals(REPORT, value.get("storageRef"));
        assertEquals("report.pdf", value.get("fileName"));
        assertTrue(store.isGranted(REPORT, OTHER));

        Map<String, Context> next = new LinkedHashMap<>();
        assertEquals(0, binder.deliverMemberShares(gc, OTHER, next, 5));
        assertTrue(next.isEmpty());
    }

    @Test
    @DisplayName("the sharer is not sent its own file back")
    void notToSharer() {
        share(REPORT, "report.pdf");
        assertEquals(0, binder.deliverMemberShares(gc, SHARER, new LinkedHashMap<>(), 5));
    }

    @Test
    @DisplayName("a member's first turn takes every discussion file and counts as delivery")
    void firstTurnCounts() {
        share(REPORT, "report.pdf");
        var sharedSoFar = GroupAttachmentBinder.memberShareSnapshot(gc);
        Map<String, Context> first = new LinkedHashMap<>();
        binder.grantAndInjectAttachments(gc, LATE, first);
        // A share landing after the snapshot is not marked: it was not in the files
        // read.
        share(NOTES, "notes.txt");
        GroupAttachmentBinder.markMemberSharesDelivered(gc, LATE, sharedSoFar);

        assertEquals(2, first.size(), "the discussion's own file and the shared one");
        Map<String, Context> next = new LinkedHashMap<>();
        assertEquals(1, binder.deliverMemberShares(gc, LATE, next, 5), "only the share that came after the first turn's files");
        @SuppressWarnings("unchecked")
        var value = (Map<String, Object>) next.get("attachment_0").getValue();
        assertEquals(NOTES, value.get("storageRef"));
    }

    @Test
    @DisplayName("a shared part travels as its pages, on a later turn and on a first turn alike")
    void partTravelsAsPages() {
        var part = new AttachmentSelector(REPORT, "4-7", "u2", "0123456789abcdef");
        GroupAttachmentBinder.addMemberShare(gc, part, "report.pdf", "application/pdf", 1_000, SHARER, 1, 1);

        Map<String, Context> later = new LinkedHashMap<>();
        assertEquals(1, binder.deliverMemberShares(gc, OTHER, later, 5));
        @SuppressWarnings("unchecked")
        var value = (Map<String, Object>) later.get("attachment_0").getValue();
        assertEquals("4-7", value.get("pages"));
        assertEquals("u2", value.get("unit"));

        Map<String, Context> first = new LinkedHashMap<>();
        binder.grantAndInjectAttachments(gc, LATE, first);
        @SuppressWarnings("unchecked")
        var firstValue = (Map<String, Object>) first.get("attachment_1").getValue();
        assertEquals(REPORT, firstValue.get("storageRef"));
        assertEquals("4-7", firstValue.get("pages"));
    }

    @Test
    @DisplayName("at most maxFiles per turn; the rest the turn after")
    void perTurnCap() {
        share(REPORT, "report.pdf");
        share(NOTES, "notes.txt");
        Map<String, Context> context = new LinkedHashMap<>();
        assertEquals(1, binder.deliverMemberShares(gc, OTHER, context, 1));
        assertEquals(1, context.size());
        assertEquals(1, binder.deliverMemberShares(gc, OTHER, new LinkedHashMap<>(), 1));
        assertEquals(0, binder.deliverMemberShares(gc, OTHER, new LinkedHashMap<>(), 1));
    }

    @Test
    @DisplayName("the per-turn cap counts files given: an unreadable one does not use up the slot of a readable one")
    void unreadableDoesNotConsumeCap() {
        GroupAttachmentBinder.addMemberShare(gc, AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c9dd"), "gone.pdf", "application/pdf", 1,
                SHARER, 1, 1);
        share(REPORT, "report.pdf");
        Map<String, Context> context = new LinkedHashMap<>();

        assertEquals(1, binder.deliverMemberShares(gc, OTHER, context, 1));
        assertEquals(1, context.size());
        assertFalse(gc.getMemberShares().get(0).deliveredTo().contains(OTHER), "the unreadable file stays pending");
        assertTrue(gc.getMemberShares().get(1).deliveredTo().contains(OTHER));
    }

    @Test
    @DisplayName("a file the discussion can no longer read is not delivered, and stays pending")
    void unreadableStaysPending() {
        GroupAttachmentBinder.addMemberShare(gc, AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c9dd"), "gone.pdf", "application/pdf", 1,
                SHARER, 1, 1);
        assertEquals(0, binder.deliverMemberShares(gc, OTHER, new LinkedHashMap<>(), 5));
        assertFalse(gc.getMemberShares().getFirst().deliveredTo().contains(OTHER));
    }

    @Test
    @DisplayName("a discussion without stored selectors keeps its own files in them when a member shares")
    void seedsSelectors() {
        share(REPORT, "report.pdf");

        assertEquals(List.of(AttachmentSelector.wholeFile(OWNED), AttachmentSelector.wholeFile(REPORT)), gc.getAttachmentSelectors());
        assertEquals(2, gc.getAttachments().size());
        assertEquals(1, GroupAttachmentBinder.memberShareCount(gc));
        assertTrue(GroupAttachmentBinder.isDiscussionFile(gc, AttachmentSelector.wholeFile(OWNED)));
        assertTrue(GroupAttachmentBinder.isDiscussionFile(gc, AttachmentSelector.wholeFile(REPORT)));
        assertFalse(GroupAttachmentBinder.isDiscussionFile(gc, AttachmentSelector.wholeFile(NOTES)));
    }

    @Test
    @DisplayName("the strictest of the inherited and shared hop state applies; a share without one may go no further")
    void strictestHops() {
        gc.setInheritedShareDepth(2);
        gc.setInheritedShareDepthMax(4);
        GroupAttachmentBinder.addMemberShare(gc, AttachmentSelector.wholeFile(REPORT), "report.pdf", "application/pdf", 1, SHARER, 1, 3);
        assertEquals(new GroupAttachmentBinder.ShareHops(2, 3), GroupAttachmentBinder.shareHops(gc, OTHER));
        assertEquals(new GroupAttachmentBinder.ShareHops(2, 4), GroupAttachmentBinder.shareHops(gc, SHARER),
                "the sharer is not limited by its own share");

        gc.setMemberShares(List.of(new GroupConversation.MemberShare(AttachmentSelector.wholeFile(NOTES), SHARER, List.of(), null, null)));
        assertEquals(new GroupAttachmentBinder.ShareHops(2, 0), GroupAttachmentBinder.shareHops(gc, OTHER));
    }

    @Test
    @DisplayName("marking a delivery keeps the hop state")
    void deliveryKeepsHops() {
        GroupAttachmentBinder.addMemberShare(gc, AttachmentSelector.wholeFile(REPORT), "report.pdf", "application/pdf", 1, SHARER, 2, 3);
        binder.deliverMemberShares(gc, OTHER, new LinkedHashMap<>(), 5);
        assertEquals(2, gc.getMemberShares().getFirst().shareDepth());
        assertEquals(3, gc.getMemberShares().getFirst().shareDepthMax());
    }

    @Test
    @DisplayName("the earlier files of a discussion without a file list are restored before a share")
    void restoresEarlierFiles() {
        gc.setAttachments(null);
        assertTrue(GroupAttachmentBinder.restoreEarlierFiles(gc, store));
        share(REPORT, "report.pdf");
        assertEquals(List.of(AttachmentSelector.wholeFile(OWNED), AttachmentSelector.wholeFile(REPORT)), gc.getAttachmentSelectors());
    }
}
