/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.model;

import ai.labs.eddi.engine.hitl.tools.ToolApprovalPatterns;
import ai.labs.eddi.modules.llm.model.ToolContextConfig.ResultDigest;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Save-time validation of {@link ToolContextConfig}. A value below a field's
 * minimum, a malformed tool pattern or a malformed field pattern is refused
 * with its field path, as an {@link IllegalArgumentException} the store layer
 * answers with a 400. A value above a field's maximum is legal and clamped at
 * run time, so an already stored configuration never fails to load.
 */
public final class ToolContextConfigValidator {

    private static final Logger LOGGER = Logger.getLogger(ToolContextConfigValidator.class);

    /** A field-name glob: JSON key characters plus the {@code *} wildcard. */
    private static final Pattern FIELD_PATTERN = Pattern.compile("[A-Za-z0-9_\\-.$@*]{1,64}");

    private ToolContextConfigValidator() {
    }

    /**
     * @param config
     *            the task's {@code toolContext}; null is valid (off)
     * @param fieldPath
     *            where it sits, e.g. {@code langchain.task[0].toolContext}
     */
    public static void validate(ToolContextConfig config, String fieldPath) {
        validate(config, null, fieldPath);
    }

    /**
     * As above, and warns (without refusing) when {@code maxTokens} is more than
     * half of the task's token-aware {@code maxContextTokens}: the block is capped
     * at that half at run time, so the configured value is not what applies.
     *
     * @param maxContextTokens
     *            the task's {@code maxContextTokens}; null or not positive is
     *            step-count windowing, which has no such cap
     */
    public static void validate(ToolContextConfig config, Integer maxContextTokens, String fieldPath) {
        if (config == null) {
            return;
        }
        if (maxContextTokens != null && maxContextTokens > 0 && config.getMaxTokens() != null && config.getMaxTokens() > maxContextTokens / 2) {
            LOGGER.warnf("%s.maxTokens is %d, more than half of maxContextTokens (%d): the block is capped at %d tokens, so the conversation "
                    + "history keeps room", fieldPath, config.getMaxTokens(), maxContextTokens, maxContextTokens / 2);
        }
        atLeast(config.getMaxTurns(), 1, fieldPath + ".maxTurns");
        atLeast(config.getMaxTokens(), ToolContextConfig.MIN_MAX_TOKENS, fieldPath + ".maxTokens");
        atLeast(config.getMaxPinned(), 0, fieldPath + ".maxPinned");
        toolPatterns(config.getExclude(), fieldPath + ".exclude");
        toolPatterns(config.getArgumentsOnly(), fieldPath + ".argumentsOnly");
        toolPatterns(config.getPin(), fieldPath + ".pin");
        ResultDigest result = config.getResult();
        if (result != null) {
            String path = fieldPath + ".result";
            atLeast(result.getMaxChars(), ResultDigest.MIN_MAX_CHARS, path + ".maxChars");
            atLeast(result.getMaxArrayItems(), 1, path + ".maxArrayItems");
            atLeast(result.getMaxStringChars(), ResultDigest.MIN_MAX_STRING_CHARS, path + ".maxStringChars");
            atLeast(result.getMaxDepth(), 1, path + ".maxDepth");
            fieldPatterns(result.getItemFields(), path + ".itemFields");
            fieldPatterns(result.getDropFields(), path + ".dropFields");
        }
    }

    private static void atLeast(Integer value, int min, String path) {
        if (value != null && value < min) {
            throw new IllegalArgumentException(path + " is " + value + "; it must be at least " + min + " (larger values are capped)");
        }
    }

    private static void toolPatterns(List<String> patterns, String path) {
        if (patterns == null) {
            return;
        }
        if (patterns.size() > ToolContextConfig.MAX_PATTERNS) {
            throw new IllegalArgumentException(
                    path + " has " + patterns.size() + " patterns; at most " + ToolContextConfig.MAX_PATTERNS + " are allowed");
        }
        for (String pattern : patterns) {
            ToolApprovalPatterns.validate(pattern).ifPresent(problem -> {
                throw new IllegalArgumentException(path + ": " + problem);
            });
        }
    }

    private static void fieldPatterns(List<String> patterns, String path) {
        if (patterns == null) {
            return;
        }
        if (patterns.size() > ResultDigest.MAX_FIELD_PATTERNS) {
            throw new IllegalArgumentException(path + " has " + patterns.size() + " patterns; at most " + ResultDigest.MAX_FIELD_PATTERNS
                    + " are allowed");
        }
        for (String pattern : patterns) {
            if (pattern == null || !FIELD_PATTERN.matcher(pattern).matches()) {
                throw new IllegalArgumentException(path + " has an invalid field pattern '" + pattern
                        + "': use a JSON field name of at most 64 characters, with * as the only wildcard");
            }
        }
    }
}
