/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskAttachmentRef;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.utils.LogSanitizer;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Turns the {@link TaskAttachmentRef}s of a pre-configured task into the
 * selectors its member turn carries (WP 3.1), once, when the task is created.
 * <p>
 * A ref names a file by its position among the discussion's attachments; the
 * result holds that file's storage reference and the authoritative
 * {@code pages}, with the {@code unit} and the split hash they came from. A
 * unit becomes pages here, through {@link DocumentStructureService#resolve} —
 * the only place a unit label becomes pages — under the group's split: its
 * {@code documentSplit.split} (WP 3.2) when the group has that block, else the
 * deployment's default split. The member renders by the pages whatever its own
 * agent's split configuration is.
 * <p>
 * Every refusal fails the task, with a reason that names no storage reference:
 * an index past the last attachment, a file that is not stored (a hosted URL,
 * or an inline file that could not be stored), a part of a file that is not a
 * PDF, an unknown unit, pages outside the document, a unit and pages that
 * disagree, more parts than a member turn takes, or no document service. The
 * whole file is never sent in place of a part.
 *
 * @since 6.7.0
 */
public class TaskAttachmentResolver {

    private static final Logger LOGGER = Logger.getLogger(TaskAttachmentResolver.class);

    /** What a member turn takes when the deployment setting cannot be read. */
    static final int DEFAULT_MAX_PER_TURN = 5;

    private final Supplier<DocumentStructureService> structure;
    private final IntSupplier maxPerTurn;

    /**
     * @param structure
     *            the document structure service, read lazily; may supply
     *            {@code null}, in which case every task with parts fails
     * @param maxPerTurn
     *            {@code eddi.attachments.max-per-turn}, read lazily; a value of 0
     *            or below means {@link #DEFAULT_MAX_PER_TURN}
     */
    public TaskAttachmentResolver(Supplier<DocumentStructureService> structure, IntSupplier maxPerTurn) {
        this.structure = Objects.requireNonNull(structure, "structure");
        this.maxPerTurn = Objects.requireNonNull(maxPerTurn, "maxPerTurn");
    }

    /**
     * The outcome for one task: its selectors, or why it cannot run.
     *
     * @param selectors
     *            the resolved parts, in the order of the refs; empty when
     *            {@code failure} is set
     * @param failure
     *            why the task fails before it runs, or {@code null}
     */
    public record Resolution(List<AttachmentSelector> selectors, String failure) {

        public Resolution {
            selectors = selectors == null ? List.of() : List.copyOf(selectors);
        }

        static Resolution failed(String reason) {
            return new Resolution(List.of(), reason);
        }

        public boolean failed() {
            return failure != null;
        }
    }

    /**
     * The outcome when no resolver is configured: a task with refs fails, a task
     * without refs has none.
     */
    public static Resolution unavailable(List<TaskAttachmentRef> refs) {
        return refs == null || refs.isEmpty()
                ? new Resolution(List.of(), null)
                : Resolution.failed("its file parts could not be prepared: no document service is available");
    }

    /**
     * Resolves a task's refs against the discussion's attachments.
     *
     * @param gc
     *            the discussion — its attachments are what an index names, and its
     *            id is the conversation the store authorizes against
     * @param refs
     *            the task's refs; {@code null} or empty yields no selectors
     */
    public Resolution resolve(GroupConversation gc, List<TaskAttachmentRef> refs) {
        return resolve(gc, refs, null);
    }

    /**
     * As {@link #resolve(GroupConversation, List)}, with units resolved under
     * {@code groupSplit}.
     *
     * @param groupSplit
     *            the group's split ({@code documentSplit.split}); {@code null} for
     *            the deployment's default split
     */
    public Resolution resolve(GroupConversation gc, List<TaskAttachmentRef> refs, SplitConfig groupSplit) {
        if (refs == null || refs.isEmpty()) {
            return new Resolution(List.of(), null);
        }
        int cap = maxPerTurn.getAsInt();
        if (cap <= 0) {
            cap = DEFAULT_MAX_PER_TURN;
        }
        if (refs.size() > cap) {
            return Resolution.failed("it names %d file parts, but a member turn takes at most %d (eddi.attachments.max-per-turn)"
                    .formatted(refs.size(), cap));
        }
        DocumentStructureService service = structure.get();
        List<Attachment> attachments = gc.getAttachments() != null ? gc.getAttachments() : List.of();
        List<AttachmentSelector> selectors = new ArrayList<>(refs.size());
        for (int i = 0; i < refs.size(); i++) {
            TaskAttachmentRef ref = refs.get(i);
            String label = "file part " + (i + 1);
            if (ref == null || ref.attachmentIndex() == null) {
                return Resolution.failed(label + " names no attachment");
            }
            int index = ref.attachmentIndex();
            if (index < 0 || index >= attachments.size()) {
                return Resolution.failed("%s names attachment %d, but the discussion has %d attachment%s".formatted(label, index,
                        attachments.size(), attachments.size() == 1 ? "" : "s"));
            }
            Attachment attachment = attachments.get(index);
            if (attachment == null || isBlank(attachment.getStorageRef())) {
                return Resolution.failed("%s names attachment %d, which is not a stored file and cannot be sent in parts"
                        .formatted(label, index));
            }
            if (service == null) {
                return unavailable(refs);
            }
            try {
                selectors.add(
                        resolveOne(service, gc.getId(), attachment.getStorageRef(), ref, AttachmentSelector.fromAttachment(attachment), groupSplit));
            } catch (SelectorException e) {
                // The message is model-safe: it names no reference and quotes nothing
                // from the document.
                LOGGER.debugf("A task's file part was refused for group conversation '%s': %s", LogSanitizer.sanitize(gc.getId()),
                        e.reason().tag());
                return Resolution.failed("%s (attachment %d): %s".formatted(label, index, e.getMessage()));
            } catch (RuntimeException e) {
                LOGGER.warnf("A task's file part could not be resolved for group conversation '%s': %s",
                        LogSanitizer.sanitize(gc.getId()), e.getClass().getSimpleName());
                return Resolution.failed("%s (attachment %d) could not be read".formatted(label, index));
            }
        }
        return new Resolution(selectors, null);
    }

    private static AttachmentSelector resolveOne(DocumentStructureService service, String gcId, String storageRef, TaskAttachmentRef ref,
                                                 AttachmentSelector inherited, SplitConfig groupSplit) {
        SplitConfig split = groupSplit != null ? groupSplit : service.deploymentSplit();
        String unit = blankToNull(ref.unit());
        String pages = blankToNull(ref.pages());
        if (inherited == null || inherited.pages() == null) {
            return resolvePart(service, gcId, storageRef, unit, pages, split);
        }
        // The attachment is itself a part handed down by a parent task: the child
        // gets those pages and never the whole file, and may narrow them but not
        // widen them.
        if (unit == null && pages == null) {
            return inherited;
        }
        AttachmentSelector chosen = resolvePart(service, gcId, storageRef, unit, pages, split);
        if (!within(chosen.pages(), inherited.pages())) {
            throw new SelectorException(SelectorException.Reason.PAGES_OUT_OF_RANGE,
                    "pages %s lie outside the pages %s this file was passed down with".formatted(chosen.pages(), inherited.pages()));
        }
        return chosen;
    }

    /**
     * Whether range {@code inner} lies inside range {@code outer}; unreadable
     * ranges never do.
     */
    private static boolean within(String inner, String outer) {
        int[] in = range(inner);
        int[] out = range(outer);
        return in != null && out != null && in[0] >= out[0] && in[1] <= out[1];
    }

    private static int[] range(String pages) {
        if (pages == null) {
            return null;
        }
        String[] bounds = pages.strip().split("-", 2);
        try {
            int from = Integer.parseInt(bounds[0].strip());
            int to = bounds.length == 2 ? Integer.parseInt(bounds[1].strip()) : from;
            return from <= to ? new int[]{from, to} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static AttachmentSelector resolvePart(DocumentStructureService service, String gcId, String storageRef, String unit, String pages,
                                                  SplitConfig split) {
        if (unit != null && pages != null) {
            // Both named: the unit is resolved under the group's split and must cover
            // exactly the pages the task names. A disagreement is a configuration
            // mistake, never settled by picking one.
            AttachmentSelector byUnit = service.resolve(storageRef, gcId, unit, null, split);
            AttachmentSelector byPages = service.resolve(storageRef, gcId, null, pages, split);
            if (!Objects.equals(byUnit.pages(), byPages.pages())) {
                throw new SelectorException(SelectorException.Reason.UNKNOWN_UNIT, "chapter %s is pages %s of this file, not %s"
                        .formatted(unit, byUnit.pages(), byPages.pages()));
            }
            return byUnit;
        }
        return service.resolve(storageRef, gcId, unit, pages, split);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
