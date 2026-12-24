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
 * ({@link #carryNumbering}). Two turns that ran at once on two nodes cut off
 * from each other ({@code eddi.cluster.degraded.turns=local}) can both be
 * stored and can have given one number to two files. The steps then disagree
 * ({@link #merged}): that number is refused from then on. A file left without a
 * number by that gets a new one; a file the longer numbering also has under a
 * number no other step contradicts keeps that one. A conversation without a
 * numbering, such as one stored by an earlier release, is numbered in listing
 * order at the first use.
 *
 * @since 6.8.0
 */
public final class AttachmentListings {

    /** Holds the place of a number two files got; the key of no entry. */
    private static final String AMBIGUOUS = "";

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
        List<String> known = numbering(memory);
        List<String> numbers = new ArrayList<>(known);
        listing.numbering().stream().filter(key -> !known.contains(key)).forEach(numbers::add);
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
        List<String> held = numbering(to);
        List<String> both = merged(held, numbering(from));
        if (!both.equals(held)) {
            keep(to, both);
        }
    }

    /** What the numbers stand for on all steps together. */
    private static List<String> numbering(IConversationMemory memory) {
        List<String> all = numbering(memory.getCurrentStep());
        IConversationStepStack previous = memory.getPreviousSteps();
        for (int i = 0; previous != null && i < previous.size(); i++) {
            all = merged(all, numbering(previous.get(i)));
        }
        return all;
    }

    /**
     * Two numberings as one. In a conversation whose turns ran one after the other
     * one is the start of the other. Where they differ, the number was given twice
     * and stands for {@link #AMBIGUOUS}.
     */
    private static List<String> merged(List<String> one, List<String> other) {
        List<String> longer = one.size() >= other.size() ? one : other;
        List<String> shorter = longer == one ? other : one;
        if (longer.subList(0, shorter.size()).equals(shorter)) {
            return longer;
        }
        List<String> both = new ArrayList<>(longer);
        for (int i = 0; i < shorter.size(); i++) {
            if (!shorter.get(i).equals(longer.get(i))) {
                both.set(i, AMBIGUOUS);
            }
        }
        return both;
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
