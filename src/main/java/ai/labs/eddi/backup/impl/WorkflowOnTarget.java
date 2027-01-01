/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration.WorkflowStep;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * A source workflow as a sync would write it over a target workflow: its
 * references point at the target's resources, and the values that belong to the
 * target (see {@link ScrubbedSecrets}) are the target's own.
 * <p>
 * {@link StructuralMatcher} compares this document and {@link UpgradeExecutor}
 * writes it, so the preview and the write cannot disagree.
 */
final class WorkflowOnTarget {

    private WorkflowOnTarget() {
    }

    /**
     * @param source
     *            left as it is: every position that names the same workflow shares
     *            it (IResourceSource#atPosition)
     * @param target
     *            the target's workflow, read unredacted; null when it could not be
     *            read, and then the source's values stay
     * @return a new document with its own steps, maps and lists
     */
    static WorkflowConfiguration of(WorkflowConfiguration source, WorkflowConfiguration target) {
        if (source == null) {
            return null;
        }
        WorkflowConfiguration result = copyOf(source);
        if (target == null) {
            return result;
        }
        repointToReferencesOf(target, result);
        restoreSteps(result, result, target, ScrubbedSecrets::isTargetBound);
        return result;
    }

    /**
     * An imported workflow as a merge would write it over the one stored here: only
     * the export placeholders become the stored values. The references stay,
     * because the import has already pointed them at the versions it wrote.
     *
     * @param existing
     *            read unredacted
     * @return a new document with its own steps, maps and lists
     */
    static WorkflowConfiguration withCredentialsOf(WorkflowConfiguration imported, WorkflowConfiguration existing) {
        WorkflowConfiguration result = copyOf(imported);
        // Compared under the stored references: the new versions would make every step
        // look changed.
        WorkflowConfiguration compared = copyOf(imported);
        repointToReferencesOf(existing, compared);
        restoreSteps(result, compared, existing, ScrubbedSecrets::carriesPlaceholder);
        return result;
    }

    private static void repointToReferencesOf(WorkflowConfiguration target, WorkflowConfiguration workflow) {
        Map<String, URI> targetUris = new HashMap<>();
        WorkflowExtensions.scan(target).forEach(ref -> targetUris.put(ref.key(), ref.extensionUri()));
        for (WorkflowExtensions.ExtensionRef ref : WorkflowExtensions.scan(workflow)) {
            URI targetUri = targetUris.get(ref.key());
            if (targetUri != null) {
                ref.repointTo(targetUri);
            }
        }
    }

    /**
     * @param result
     *            the workflow whose steps get the target's values
     * @param compared
     *            the same workflow under the target's references; may be the same
     *            object
     * @param bound
     *            which texts yield to the target's value
     */
    private static void restoreSteps(WorkflowConfiguration result, WorkflowConfiguration compared, WorkflowConfiguration target,
                                     Predicate<String> bound) {
        Map<URI, List<WorkflowStep>> comparedSteps = stepsByType(compared);
        Map<URI, List<WorkflowStep>> targetSteps = stepsByType(target);
        stepsByType(result).forEach((type, steps) -> restoreSteps(steps, comparedSteps.get(type), targetSteps.getOrDefault(type, List.of()),
                bound));
    }

    /** The lists hold the steps of one type, in the order of their workflow. */
    private static void restoreSteps(List<WorkflowStep> steps, List<WorkflowStep> compared, List<WorkflowStep> targetSteps,
                                     Predicate<String> bound) {
        // All counterparts first: restoring a step changes what the others are compared
        // with.
        List<StepContent> contents = compared.stream().map(step -> StepContent.of(step, bound)).toList();
        List<StepContent> targetContents = targetSteps.stream().map(step -> StepContent.of(step, bound)).toList();
        List<WorkflowStep> counterparts = new ArrayList<>(steps.size());
        for (int i = 0; i < steps.size(); i++) {
            int counterpart = ScrubbedSecrets.containsBound(contents.get(i).withoutReferences().stored(), bound)
                    ? counterpartOf(i, contents, targetContents, bound)
                    : -1;
            counterparts.add(counterpart < 0 ? null : targetSteps.get(counterpart));
        }
        for (int i = 0; i < steps.size(); i++) {
            if (counterparts.get(i) != null) {
                WorkflowStep step = steps.get(i);
                // Each map on its own: every step type keeps a credential next to its
                // destination, so a changed destination in one map says nothing about the
                // other.
                step.setConfig(ScrubbedSecrets.restoreMap(step.getConfig(), counterparts.get(i).getConfig(), bound));
                step.setExtensions(ScrubbedSecrets.restoreMap(step.getExtensions(), counterparts.get(i).getExtensions(), bound));
            }
        }
    }

    /**
     * Which target step this step may take values from, or -1 when nothing proves
     * which one it is. A step has no id, and after the repointing its reference
     * says no more than its place among the steps of its type, so it is:
     * <ol>
     * <li>the step at the same place, when the two are the same apart from the
     * target's values: what is written is then the target's own step;</li>
     * <li>the step at the same place, when both workflows have as many steps of the
     * type and all others are the same, so this is the one that was edited. A type
     * that occurs once on both sides is the plain case of it;</li>
     * <li>the only step of the type with the same content, when no other source
     * step has that content either: the step was moved.</li>
     * </ol>
     */
    private static int counterpartOf(int index, List<StepContent> steps, List<StepContent> targetSteps, Predicate<String> bound) {
        if (index < targetSteps.size() && steps.get(index).sameAs(targetSteps.get(index), bound)) {
            return index;
        }
        if (steps.size() == targetSteps.size()) {
            boolean othersAreTheSame = true;
            for (int i = 0; i < steps.size() && othersAreTheSame; i++) {
                othersAreTheSame = i == index || steps.get(i).sameAs(targetSteps.get(i), bound);
            }
            if (othersAreTheSame) {
                return index;
            }
        }
        int match = -1;
        for (int i = 0; i < targetSteps.size(); i++) {
            if (steps.get(index).sameElsewhere(targetSteps.get(i), bound)) {
                if (match >= 0) {
                    return -1;
                }
                match = i;
            }
        }
        if (match < 0) {
            return -1;
        }
        StepContent matched = targetSteps.get(match);
        return steps.stream().filter(step -> step.sameElsewhere(matched, bound)).count() == 1 ? match : -1;
    }

    /**
     * @param withoutReferences
     *            the content without the step's references, which follow the place
     *            and not the step
     */
    private record StepContent(ScrubbedSecrets.Readable whole, ScrubbedSecrets.Readable withoutReferences) {

        static StepContent of(WorkflowStep step, Predicate<String> bound) {
            return new StepContent(ScrubbedSecrets.Readable.of(contentOf(step), bound),
                    ScrubbedSecrets.Readable.of(WorkflowOnTarget.withoutReferences(step), bound));
        }

        boolean sameAs(StepContent target, Predicate<String> bound) {
            return ScrubbedSecrets.equalApartFrom(whole, target.whole, bound);
        }

        boolean sameElsewhere(StepContent target, Predicate<String> bound) {
            return ScrubbedSecrets.equalApartFrom(withoutReferences, target.withoutReferences, bound);
        }
    }

    private static Map<String, Object> withoutReferences(WorkflowStep step) {
        WorkflowConfiguration alone = new WorkflowConfiguration();
        alone.setWorkflowSteps(List.of(copyOf(step)));
        WorkflowExtensions.scan(alone).forEach(ref -> ref.container().put(WorkflowExtensions.KEY_URI, ""));
        return contentOf(alone.getWorkflowSteps().getFirst());
    }

    private static Map<String, Object> contentOf(WorkflowStep step) {
        // An absent map and an empty one configure the same.
        return Map.of("config", step.getConfig() == null ? Map.of() : step.getConfig(),
                "extensions", step.getExtensions() == null ? Map.of() : step.getExtensions());
    }

    private static Map<URI, List<WorkflowStep>> stepsByType(WorkflowConfiguration workflow) {
        Map<URI, List<WorkflowStep>> byType = new LinkedHashMap<>();
        if (workflow.getWorkflowSteps() != null) {
            for (WorkflowStep step : workflow.getWorkflowSteps()) {
                if (step != null && step.getType() != null) {
                    byType.computeIfAbsent(step.getType(), type -> new ArrayList<>()).add(step);
                }
            }
        }
        return byType;
    }

    static WorkflowConfiguration copyOf(WorkflowConfiguration workflow) {
        WorkflowConfiguration copy = new WorkflowConfiguration();
        List<WorkflowStep> steps = new ArrayList<>();
        if (workflow.getWorkflowSteps() != null) {
            for (WorkflowStep step : workflow.getWorkflowSteps()) {
                steps.add(step == null ? null : copyOf(step));
            }
        }
        copy.setWorkflowSteps(steps);
        return copy;
    }

    private static WorkflowStep copyOf(WorkflowStep step) {
        WorkflowStep copy = new WorkflowStep();
        copy.setType(step.getType());
        copy.setConfig(deepCopy(step.getConfig()));
        copy.setExtensions(deepCopy(step.getExtensions()));
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static <T> T deepCopy(T value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            map.forEach((key, entry) -> copy.put(key, deepCopy(entry)));
            return (T) copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            list.forEach(entry -> copy.add(deepCopy(entry)));
            return (T) copy;
        }
        return value;
    }
}
