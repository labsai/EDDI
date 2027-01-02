/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.model;

import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which agent versions each step belongs to, as the step itself records it:
 * <ul>
 * <li>{@link MemoryKeys#AGENT_VERSION} — the one that ran it;</li>
 * <li>{@link MemoryKeys#AGENT_VERSIONS_BEFORE_RERUN} — for a step that was run
 * again on another version, the earlier ones;</li>
 * <li>{@code from} of {@link MemoryKeys#AGENT_VERSION_CHANGE} — for the step a
 * conversation moved on, the version the person was still talking to when they
 * wrote it.</li>
 * </ul>
 * An empty set means "not known": the step records none of these, or something
 * that is not a version. A caller that decides access on it must treat that as
 * a refusal. Each entry counts by itself: a step with only a move would be
 * known by its {@code from}. The engine never writes one — it always records
 * {@link MemoryKeys#AGENT_VERSION} together with the other two.
 */
public final class StepAgentVersions {

    /** The step data keys that name a version the step belongs to. */
    public static final List<String> KEYS = List.of(MemoryKeys.AGENT_VERSION.key(), MemoryKeys.AGENT_VERSIONS_BEFORE_RERUN.key(),
            MemoryKeys.AGENT_VERSION_CHANGE.key());

    /** The entry of {@link MemoryKeys#AGENT_VERSION_CHANGE} that is read. */
    private static final String MOVED_FROM = "from";

    private StepAgentVersions() {
    }

    /** Per step of a live conversation, oldest first, its versions. */
    public static List<Set<Integer>> ofLive(IConversationMemory memory) {
        List<Set<Integer>> versions = new ArrayList<>();
        var steps = memory.getAllSteps();
        // get(0) is the newest step.
        for (int i = steps == null ? -1 : steps.size() - 1; i >= 0; i--) {
            List<Object> recorded = new ArrayList<>();
            for (String key : KEYS) {
                IData<Object> datum = steps.get(i).getData(key);
                if (datum != null) {
                    recorded.add(datum.getResult());
                }
            }
            versions.add(fromRecorded(recorded));
        }
        return versions;
    }

    /** Per step, in step order, its versions. */
    public static List<Set<Integer>> ofSteps(List<ConversationStepSnapshot> steps) {
        List<Set<Integer>> versions = new ArrayList<>();
        if (steps != null) {
            for (ConversationStepSnapshot step : steps) {
                versions.add(of(step));
            }
        }
        return versions;
    }

    /** The versions of one step; empty when not known. */
    public static Set<Integer> of(ConversationStepSnapshot step) {
        List<Object> recorded = new ArrayList<>();
        if (step != null && step.getWorkflows() != null) {
            for (var workflow : step.getWorkflows()) {
                if (workflow == null || workflow.getLifecycleTasks() == null) {
                    continue;
                }
                for (var datum : workflow.getLifecycleTasks()) {
                    // Exact keys: a prefix match would take in unrelated data.
                    if (datum != null && KEYS.contains(datum.getKey())) {
                        recorded.add(datum.getResult());
                    }
                }
            }
        }
        return fromRecorded(recorded);
    }

    /**
     * The versions in the recorded values of one step's {@link #KEYS}: a number, a
     * list of numbers, or a move, whose {@code from} is a number. Anything else
     * makes the whole step unknown.
     */
    public static Set<Integer> fromRecorded(Collection<?> recorded) {
        Set<Integer> versions = new TreeSet<>();
        return recorded != null && collect(recorded, versions) ? versions : Set.of();
    }

    private static boolean collect(Collection<?> values, Set<Integer> into) {
        for (Object value : values) {
            if (value instanceof Collection<?> nested) {
                if (!collect(nested, into)) {
                    return false;
                }
            } else if (value instanceof Map<?, ?> move) {
                if (!(move.get(MOVED_FROM) instanceof Number from)) {
                    return false;
                }
                into.add(from.intValue());
            } else if (value instanceof Number number) {
                into.add(number.intValue());
            } else {
                return false;
            }
        }
        return true;
    }
}
