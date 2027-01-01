/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.model;

import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which agent versions ran each stored step, as the step itself records it:
 * {@link MemoryKeys#AGENT_VERSION}, plus — for a step that was run again on
 * another version — {@link MemoryKeys#AGENT_VERSIONS_BEFORE_RERUN}.
 * <p>
 * An empty set means "not known": the step records no version, or something
 * that is not one. A caller that decides access on it must treat that as a
 * refusal.
 */
public final class StepAgentVersions {

    /** The step data keys that name a version the step ran on. */
    public static final List<String> KEYS = List.of(MemoryKeys.AGENT_VERSION.key(), MemoryKeys.AGENT_VERSIONS_BEFORE_RERUN.key());

    private StepAgentVersions() {
    }

    /** Per step, in step order, the versions it ran on. */
    public static List<Set<Integer>> ofSteps(List<ConversationStepSnapshot> steps) {
        List<Set<Integer>> versions = new ArrayList<>();
        if (steps != null) {
            for (ConversationStepSnapshot step : steps) {
                versions.add(of(step));
            }
        }
        return versions;
    }

    /** The versions one step ran on; empty when not known. */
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
     * The versions in the recorded values of one step's {@link #KEYS}: a number, or
     * a list of numbers. Anything else makes the whole step unknown.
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
            } else if (value instanceof Number number) {
                into.add(number.intValue());
            } else {
                return false;
            }
        }
        return true;
    }
}
