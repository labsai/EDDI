/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.DocumentSplitConfigValidator;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DocumentSplitConfig;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A group's {@code documentSplit} block with every value resolved (WP 3.2):
 * designer value, else for the {@code split.*} keys the operator default
 * ({@code eddi.documents.defaults.split.*}, shared with agents), else the
 * built-in group default of the design (D§14); the {@code split.*} values are
 * clamped to the operator bounds an agent's are. A key that is not available in
 * this version ({@link DocumentSplitConfigValidator#LIVE_KEYS}) resolves to its
 * default whatever was stored, with a warning — so a value stored before its
 * behaviour shipped stays inert. Resolution never throws.
 *
 * @param runs
 *            whether the split runs: the block is present and
 *            {@code enabled == true}
 * @param split
 *            how the group cuts its document; also the split the file parts of
 *            the group's configured tasks are resolved under
 * @param perUnitInstruction
 *            the task description template
 * @param assignment
 *            how chapter tasks are handed out
 * @param maxUnitsPerMember
 *            at least 1
 * @param maxParallelUnits
 *            at least 1
 * @param waitForStructure
 *            whether to wait for a structure still being computed
 * @param mergeStrategy
 *            how chapter results are merged (WP 3.3):
 *            {@code MODERATOR_SYNTHESIS} (default) or {@code CONCATENATE};
 *            {@code HIERARCHICAL} is not available yet and resolves to the
 *            default
 * @param mergeMaxInputTokens
 *            for {@code HIERARCHICAL}; always the default until it is available
 * @param maxCostPerUnit
 *            what one chapter may cost over all its attempts, in USD, above 0
 *            (WP 3.3)
 * @param onUnitFailure
 *            what a chapter that fails for good does to the run (WP 3.3)
 * @param retryOnOtherMember
 *            whether a failed chapter is retried once on another member (WP
 *            3.3)
 * @param warnings
 *            what was ignored or clamped, and why
 * @since 6.7.0
 */
public record EffectiveDocumentSplit(boolean runs, SplitConfig split, String perUnitInstruction, Assignment assignment,
        int maxUnitsPerMember, int maxParallelUnits, boolean waitForStructure, MergeStrategy mergeStrategy, int mergeMaxInputTokens,
        double maxCostPerUnit, UnitFailure onUnitFailure, boolean retryOnOtherMember, List<String> warnings) {

    /** The built-in instruction (D§14). */
    public static final String DEFAULT_INSTRUCTION = "Summarize '{unit.title}' (pages {unit.pages}) of {document.name} in at most 200 words.";

    /** The built-in group split: a group fans out to at most 40 chapters. */
    public static final int DEFAULT_MAX_UNITS = 40;
    public static final int DEFAULT_MAX_UNITS_PER_MEMBER = 6;
    public static final int DEFAULT_MAX_PARALLEL_UNITS = 4;
    public static final int DEFAULT_MERGE_MAX_INPUT_TOKENS = 60_000;
    public static final double DEFAULT_MAX_COST_PER_UNIT = 0.40;

    public EffectiveDocumentSplit {
        warnings = List.copyOf(warnings);
    }

    /** How chapter tasks are handed out. */
    public enum AssignmentKind {
        /** Over the members that may take a chapter, in member order. */
        ROUND_ROBIN,
        /** Over the members of one role. */
        ROLE,
        /** Left for the auction (not available yet). */
        BID
    }

    /**
     * @param role
     *            the role name for {@link AssignmentKind#ROLE}, else {@code null}
     */
    public record Assignment(AssignmentKind kind, String role) {
        public static final Assignment ROUND_ROBIN = new Assignment(AssignmentKind.ROUND_ROBIN, null);
    }

    public enum MergeStrategy {
        MODERATOR_SYNTHESIS, CONCATENATE, HIERARCHICAL
    }

    public enum UnitFailure {
        NOTE_GAP, FAIL
    }

    /** No block: the split does not run, and the group has no split of its own. */
    public static EffectiveDocumentSplit off() {
        return resolve(null, DocumentSettings.none());
    }

    /** Resolution against the keys available in this version. */
    public static EffectiveDocumentSplit resolve(DocumentSplitConfig designerOrNull, DocumentSettings settings) {
        return resolve(designerOrNull, settings, DocumentSplitConfigValidator.LIVE_KEYS);
    }

    /** The whole contract, with the live set supplied. */
    static EffectiveDocumentSplit resolve(DocumentSplitConfig d, DocumentSettings settingsOrNull, Set<String> liveKeys) {
        DocumentSettings settings = settingsOrNull != null ? settingsOrNull : DocumentSettings.none();
        List<String> warnings = new ArrayList<>();
        DocumentSplitConfig c = d != null ? d : new DocumentSplitConfig(null, null, null, null, null, null, null, null, null, null, null);

        boolean runs = d != null && Boolean.TRUE.equals(live("enabled", c.enabled(), liveKeys, warnings));
        SplitConfig split = split(c.split(), settings, liveKeys, warnings);

        String instruction = live("perUnitInstruction", c.perUnitInstruction(), liveKeys, warnings);
        if (instruction == null || instruction.isBlank()) {
            instruction = DEFAULT_INSTRUCTION;
        }
        Assignment assignment = assignment(c.assign(), liveKeys, warnings);
        int maxUnitsPerMember = atLeastOne("maxUnitsPerMember", live("maxUnitsPerMember", c.maxUnitsPerMember(), liveKeys, warnings),
                DEFAULT_MAX_UNITS_PER_MEMBER, DocumentSplitConfigValidator.MAX_UNITS_PER_MEMBER, warnings);
        int maxParallelUnits = atLeastOne("maxParallelUnits", live("maxParallelUnits", c.maxParallelUnits(), liveKeys, warnings),
                DEFAULT_MAX_PARALLEL_UNITS, DocumentSplitConfigValidator.MAX_PARALLEL_UNITS, warnings);
        Boolean wait = live("waitForStructure", c.waitForStructure(), liveKeys, warnings);

        // --- WP-3.3: live except merge.strategy=HIERARCHICAL and merge.maxInputTokens,
        // which resolve to their defaults until their follow-up ---
        var merge = c.merge() != null ? c.merge() : new DocumentSplitConfig.Merge(null, null);
        MergeStrategy mergeStrategy = enumValue("merge.strategy", merge.strategy(), MergeStrategy.class, MergeStrategy.MODERATOR_SYNTHESIS,
                liveKeys, warnings);
        Integer mergeMax = live("merge.maxInputTokens", merge.maxInputTokens(), liveKeys, warnings);
        Double costPerUnit = live("maxCostPerUnit", c.maxCostPerUnit(), liveKeys, warnings);
        if (costPerUnit != null && !(Double.isFinite(costPerUnit) && costPerUnit > 0)) {
            warnings.add(DocumentSplitConfigValidator.FIELD + ".maxCostPerUnit must be above 0; the default applies");
            costPerUnit = null;
        }
        UnitFailure onFailure = enumValue("onUnitFailure", c.onUnitFailure(), UnitFailure.class, UnitFailure.NOTE_GAP, liveKeys, warnings);
        Boolean retry = live("retryOnOtherMember", c.retryOnOtherMember(), liveKeys, warnings);

        return new EffectiveDocumentSplit(runs, split, instruction, assignment, maxUnitsPerMember, maxParallelUnits, wait == null || wait,
                mergeStrategy, mergeMax != null && mergeMax > 0 ? mergeMax : DEFAULT_MERGE_MAX_INPUT_TOKENS,
                costPerUnit != null ? costPerUnit : DEFAULT_MAX_COST_PER_UNIT, onFailure,
                retry == null || retry, warnings);
    }

    /**
     * The split through the agent's resolution, so the operator defaults and bounds
     * of {@code split.*} apply to a group exactly as to an agent; only the built-in
     * {@code maxUnits} differs ({@value #DEFAULT_MAX_UNITS}).
     */
    private static SplitConfig split(DocumentSplitConfig.Split designer, DocumentSettings settings, Set<String> liveKeys,
                                     List<String> warnings) {
        var s = designer != null ? designer : new DocumentSplitConfig.Split(null, null, null, null, null);
        var agentSplit = new DocumentsConfig.Split();
        agentSplit.setStrategy(live("split.strategy", s.strategy(), liveKeys, warnings));
        agentSplit.setPagesPerUnit(live("split.pagesPerUnit", s.pagesPerUnit(), liveKeys, warnings));
        agentSplit.setMaxUnitTokens(live("split.maxUnitTokens", s.maxUnitTokens(), liveKeys, warnings));
        agentSplit.setMinUnitTokens(live("split.minUnitTokens", s.minUnitTokens(), liveKeys, warnings));
        Integer maxUnits = live("split.maxUnits", s.maxUnits(), liveKeys, warnings);
        if (maxUnits == null && !defaultFor(settings, "split.maxUnits")) {
            // No designer value and no operator default: the group's own built-in.
            // With an operator default, null lets the agent resolution apply it.
            maxUnits = DEFAULT_MAX_UNITS;
        }
        agentSplit.setMaxUnits(maxUnits);
        var documents = new DocumentsConfig();
        documents.setSplit(agentSplit);
        var effective = EffectiveDocumentsConfig.resolve(documents, settings);
        for (String warning : effective.clampWarnings()) {
            if (warning.startsWith("documents.split.")) {
                warnings.add(DocumentSplitConfigValidator.FIELD + warning.substring("documents".length()));
            }
        }
        return DocumentStructureService.splitConfig(effective.split());
    }

    private static boolean defaultFor(DocumentSettings settings, String path) {
        try {
            return settings.defaultFor(path).isPresent();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Assignment assignment(String designer, Set<String> liveKeys, List<String> warnings) {
        if (designer == null) {
            return Assignment.ROUND_ROBIN;
        }
        String field = DocumentSplitConfigValidator.FIELD + ".assign";
        if (!DocumentSplitConfigValidator.isLive("assign", TextNode.valueOf(designer), liveKeys)) {
            warnings.add(field + " is not available in this version and is ignored");
            return Assignment.ROUND_ROBIN;
        }
        if (designer.startsWith(DocumentSplitConfigValidator.ROLE_PREFIX)) {
            String role = designer.substring(DocumentSplitConfigValidator.ROLE_PREFIX.length()).strip();
            if (!role.isEmpty()) {
                return new Assignment(AssignmentKind.ROLE, role);
            }
        } else {
            for (AssignmentKind kind : AssignmentKind.values()) {
                if (kind != AssignmentKind.ROLE && kind.name().equals(designer)) {
                    return new Assignment(kind, null);
                }
            }
        }
        warnings.add(field + " has an unknown value and is ignored");
        return Assignment.ROUND_ROBIN;
    }

    private static int atLeastOne(String path, Integer value, int builtIn, int ceiling, List<String> warnings) {
        if (value == null) {
            return builtIn;
        }
        String field = DocumentSplitConfigValidator.FIELD + "." + path;
        if (value < 1) {
            warnings.add(field + " must be at least 1; the default applies");
            return builtIn;
        }
        if (value > ceiling) {
            warnings.add(field + " is above the most allowed (" + ceiling + ") and is clamped to it");
            return ceiling;
        }
        return value;
    }

    private static <E extends Enum<E>> E enumValue(String path, String designer, Class<E> type, E builtIn, Set<String> liveKeys,
                                                   List<String> warnings) {
        if (designer == null) {
            return builtIn;
        }
        if (!DocumentSplitConfigValidator.isLive(path, TextNode.valueOf(designer), liveKeys)) {
            warnings.add(DocumentSplitConfigValidator.FIELD + "." + path + " is not available in this version and is ignored");
            return builtIn;
        }
        for (E constant : type.getEnumConstants()) {
            if (constant.name().equals(designer)) {
                return constant;
            }
        }
        warnings.add(DocumentSplitConfigValidator.FIELD + "." + path + " has an unknown value and is ignored");
        return builtIn;
    }

    /**
     * The designer's value when its key is live; {@code null} — the default —
     * otherwise, with a warning.
     */
    private static <T> T live(String path, T designer, Set<String> liveKeys, List<String> warnings) {
        if (designer == null) {
            return null;
        }
        if (liveKeys.contains(path)) {
            return designer;
        }
        if (designer instanceof String text && DocumentSplitConfigValidator.isLive(path, TextNode.valueOf(text), liveKeys)) {
            return designer;
        }
        warnings.add(DocumentSplitConfigValidator.FIELD + "." + path + " is not available in this version and is ignored");
        return null;
    }
}
