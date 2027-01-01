/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.groups.model.SharedTaskList.ChapterView;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.engine.internal.groups.EffectiveDocumentSplit.MergeStrategy;

import java.util.ArrayList;
import java.util.List;

/**
 * The chapter results of a {@code documentSplit} run as the merge reads them
 * (WP 3.3): the latest batch of chapter tasks, each with its result as the
 * reader may be shown it ({@link TaskRecordView}), or the engine's reason it
 * has none. Feeds {@link DocumentMergeBuilder}.
 *
 * @since 6.7.0
 */
final class ChapterResults {

    /** A chapter whose result the reader may not take as written. */
    static final String GAP_UNVERIFIED = "its result could not be verified";
    /** A chapter VERIFY did not pass (and no rework fixed). */
    static final String GAP_REJECTED = "its result was not accepted in verification";
    /** A chapter whose result waits for a person's approval. */
    static final String GAP_AWAITING_APPROVAL = "its result is still awaiting approval";
    /** A chapter whose task never ran. */
    static final String GAP_NOT_RUN = "it did not run before the turn or cost budget ran out";

    private ChapterResults() {
    }

    /** Whether the discussion's latest round of chapter tasks exists. */
    static boolean present(GroupConversation gc) {
        SharedTaskList list = gc != null ? gc.getTaskList() : null;
        return list != null && !list.latestChapterTasks().isEmpty();
    }

    /** The merge strategy the group asks for. */
    static MergeStrategy strategy(AgentGroupConfiguration config) {
        return EffectiveDocumentSplit.resolve(config != null ? config.getDocumentSplit() : null, null).mergeStrategy();
    }

    /** The task records as {@code readerId} may be shown them. */
    static TaskRecordView forReader(GroupSigningGuard signingGuard, GroupConversation gc, AgentGroupConfiguration config, String readerId) {
        GroupSigningGuard guard = GroupHumanTasks.isHumanAssignee(config, readerId) ? null : signingGuard;
        return TaskRecordView.of(GroupSigningGuard.viewOf(guard, readerId, gc), readerId, gc, config);
    }

    /**
     * The records as the engine may count them for every reader of the discussion:
     * what goes into the transcript as the engine's own text.
     */
    static TaskRecordView forAllReaders(GroupSigningGuard signingGuard, GroupConversation gc, AgentGroupConfiguration config) {
        return TaskRecordView.of(GroupSigningGuard.recordView(signingGuard, gc, GroupSigningGuard.readersOf(config, gc)), null, gc, config);
    }

    /** The latest batch's chapters, in document order. */
    static List<DocumentMergeBuilder.Unit> units(GroupConversation gc, TaskRecordView records) {
        List<DocumentMergeBuilder.Unit> units = new ArrayList<>();
        if (gc == null || gc.getTaskList() == null) {
            return units;
        }
        for (ChapterView view : gc.getTaskList().latestChapterTasks()) {
            TaskItem task = view.task();
            var chapter = view.chapter();
            String result = null;
            String gap;
            if (task.status() == TaskStatus.COMPLETED || task.status() == TaskStatus.VERIFIED) {
                TaskItem seen = records != null ? records.seen(task) : task;
                result = seen.result();
                gap = TaskRecordView.WITHHELD.equals(result) ? GAP_UNVERIFIED : chapter.gapReason();
                if (TaskRecordView.WITHHELD.equals(result)) {
                    result = null;
                }
            } else if (chapter.gapReason() != null) {
                gap = chapter.gapReason();
            } else if (task.status() == TaskStatus.FAILED) {
                gap = GAP_REJECTED;
            } else if (task.status() == TaskStatus.AWAITING_APPROVAL) {
                gap = GAP_AWAITING_APPROVAL;
            } else {
                gap = GAP_NOT_RUN;
            }
            units.add(new DocumentMergeBuilder.Unit(chapter.order(), chapter.label(), chapter.title(), chapter.pages(), result, gap));
        }
        return units;
    }

    /**
     * The input of a SYNTHESIS turn when the discussion holds chapter results to
     * merge under {@code MODERATOR_SYNTHESIS}: with no {@code inputTemplate} of the
     * author's, the ordered merge prompt replaces the default (which would quote
     * the results a second time, in completion order); with one, the ordered
     * results follow the author's rendered text. Any other phase, or a discussion
     * without chapters, keeps {@code rendered} — and so does a phase whose
     * {@code contextScope} is {@code NONE}: its author withheld earlier content.
     */
    static String synthesisInput(String rendered, DiscussionPhase phase, String question, GroupConversation gc,
                                 AgentGroupConfiguration config, GroupSigningGuard signingGuard, String readerId) {
        if (phase == null || phase.type() != PhaseType.SYNTHESIS || !present(gc) || strategy(config) != MergeStrategy.MODERATOR_SYNTHESIS) {
            return rendered;
        }
        if (phase.contextScope() == ContextScope.NONE) {
            // The phase author withheld earlier contributions from this phase; the chapter
            // results are earlier contributions too.
            return rendered;
        }
        List<DocumentMergeBuilder.Unit> units = units(gc, forReader(signingGuard, gc, config, readerId));
        if (phase.inputTemplate() != null) {
            return rendered + "\n\nThe chapter results, in document order:\n\n" + DocumentMergeBuilder.orderedResults(units);
        }
        String prompt = DocumentMergeBuilder.synthesisPrompt(question, units);
        return AbstentionDetector.isEnabledFor(phase) ? prompt + AbstentionDetector.ABSTENTION_INSTRUCTION : prompt;
    }
}
