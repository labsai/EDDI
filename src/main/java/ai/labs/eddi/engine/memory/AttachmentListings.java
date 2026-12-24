/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationStep;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationStepStack;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.model.Data;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Builds a conversation's {@link ConversationListing} with <b>one numbering per
 * conversation</b>. The listing is built anew on every tool call, but its
 * numbers only ever grow: an entry keeps the number it got first, a new one
 * gets the next number, and the number of an entry that is gone is not given
 * again. A number the model or the user saw therefore never comes to stand for
 * another file.
 * <p>
 * The numbering is kept on the step that extended it
 * ({@link MemoryKeys#ATTACHMENTS_NUMBERING}), and an undo carries it over
 * ({@link #carryNumbering}). A conversation without one, such as one stored by
 * an earlier release, is numbered in listing order at the first use.
 *
 * @since 6.8.0
 */
public final class AttachmentListings {

    private AttachmentListings() {
    }

    /**
     * The files the model may name, with the conversation's numbers. Entries that
     * have no number yet get the next ones.
     *
     * @param withheldRootRefs
     *            what {@link AttachmentContextExtractor#withheldFiles} answered
     */
    public static ConversationListing current(IConversationMemory memory, IAttachmentStore store, Set<String> withheldRootRefs) {
        ConversationListing listing = ConversationListing.of(memory.getConversationId(), store, withheldRootRefs,
                AttachmentContextExtractor.recordedDerived(memory));
        List<String> known = newestNumbering(memory);
        Set<String> numbering = new LinkedHashSet<>(known);
        numbering.addAll(listing.numbering());
        List<String> numbers = List.copyOf(numbering);
        if (numbers.size() > known.size()) {
            keep(memory.getCurrentStep(), numbers);
        }
        return listing.numberedAs(numbers);
    }

    /**
     * Keeps the numbers given on {@code from} when an undo or redo makes {@code to}
     * the current step.
     */
    static void carryNumbering(IConversationStep from, IWritableConversationStep to) {
        List<String> given = numbering(from);
        if (given.size() > numbering(to).size()) {
            keep(to, given);
        }
    }

    /** The numbering of the newest step that has one; empty when none has. */
    private static List<String> newestNumbering(IConversationMemory memory) {
        List<String> newest = numbering(memory.getCurrentStep());
        IConversationStepStack previous = memory.getPreviousSteps();
        for (int i = 0; newest.isEmpty() && previous != null && i < previous.size(); i++) {
            newest = numbering(previous.get(i));
        }
        return newest;
    }

    private static List<String> numbering(IConversationStep step) {
        IData<List<String>> data = step == null ? null : step.getData(MemoryKeys.ATTACHMENTS_NUMBERING);
        return data == null || data.getResult() == null ? List.of() : data.getResult();
    }

    private static void keep(IWritableConversationStep step, List<String> numbering) {
        if (step != null) {
            Data<List<String>> data = new Data<>(MemoryKeys.ATTACHMENTS_NUMBERING.key(), new ArrayList<>(numbering));
            data.setPublic(false);
            step.storeData(data);
        }
    }
}
