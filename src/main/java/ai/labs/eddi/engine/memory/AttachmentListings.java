/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.model.Data;

import java.util.List;
import java.util.Set;

/**
 * Builds a conversation's {@link ConversationListing} with <b>one numbering per
 * turn</b>. The listing is built anew on every tool call, but its numbers are
 * those of the turn's first listing, or of the last {@code listAttachments}
 * call: a part recorded or a file granted in between does not make a number the
 * model was shown stand for another file.
 * <p>
 * The numbering is kept on the current step
 * ({@link MemoryKeys#ATTACHMENTS_NUMBERING}), so it is shared by all tools of
 * the turn and still there when the turn resumes after a human approval.
 *
 * @since 6.8.0
 */
public final class AttachmentListings {

    private AttachmentListings() {
    }

    /**
     * The files the model may name, with the turn's numbers: for a tool that takes
     * a file name or number. The first call of a turn sets the numbers.
     *
     * @param withheldRootRefs
     *            what {@link AttachmentContextExtractor#withheldFiles} answered
     */
    public static ConversationListing current(IConversationMemory memory, IAttachmentStore store, Set<String> withheldRootRefs) {
        ConversationListing listing = build(memory, store, withheldRootRefs);
        List<String> numbering = numbering(memory.getCurrentStep());
        if (!numbering.isEmpty()) {
            return listing.numberedAs(numbering);
        }
        keep(memory.getCurrentStep(), listing);
        return listing;
    }

    /**
     * The files the model may name, numbered anew: for {@code listAttachments},
     * which shows the whole list.
     */
    public static ConversationListing renumbered(IConversationMemory memory, IAttachmentStore store, Set<String> withheldRootRefs) {
        ConversationListing listing = build(memory, store, withheldRootRefs);
        keep(memory.getCurrentStep(), listing);
        return listing;
    }

    private static ConversationListing build(IConversationMemory memory, IAttachmentStore store, Set<String> withheldRootRefs) {
        return ConversationListing.of(memory.getConversationId(), store, withheldRootRefs, AttachmentContextExtractor.recordedDerived(memory));
    }

    private static List<String> numbering(IWritableConversationStep step) {
        IData<List<String>> data = step == null ? null : step.getData(MemoryKeys.ATTACHMENTS_NUMBERING);
        return data == null || data.getResult() == null ? List.of() : data.getResult();
    }

    /** An empty listing is not kept: it may be a store that did not answer. */
    private static void keep(IWritableConversationStep step, ConversationListing listing) {
        if (step != null && !listing.isEmpty()) {
            Data<List<String>> data = new Data<>(MemoryKeys.ATTACHMENTS_NUMBERING.key(), listing.numbering());
            data.setPublic(false);
            step.storeData(data);
        }
    }
}
