/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.AttachmentConfig;
import ai.labs.eddi.engine.documents.DocumentBounds;
import ai.labs.eddi.utils.LogSanitizer;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Save-time validation and run-time resolution of a group's
 * {@code attachmentConfig} block (WP 3.4).
 * <p>
 * At save ({@link #validate}, called from {@code AgentGroupStore} on create and
 * update, so REST, MCP and imports are all covered) a
 * {@code maxSharedPerDiscussion} below 1 or above the operator bound
 * {@value DocumentBounds#MAX_SHARED_PER_DISCUSSION_PROPERTY} is refused, naming
 * the field and the bound. At run time ({@link #effectiveMaxShared}) nothing is
 * refused: a stored value above a bound tightened later is clamped with one
 * WARN (I6: bounds never un-deploy).
 *
 * @since 6.7.0
 */
public final class AttachmentConfigValidator {

    private static final Logger LOGGER = Logger.getLogger(AttachmentConfigValidator.class);

    /** The JSON field of the block, for messages. */
    public static final String FIELD = "attachmentConfig";

    private AttachmentConfigValidator() {
    }

    /**
     * @throws IllegalArgumentException
     *             naming every problem, each with its field
     */
    public static void validate(AgentGroupConfiguration config) {
        if (config == null || config.getAttachmentConfig() == null) {
            return; // no block: the operator bound is not even read
        }
        List<String> problems = problems(config.getAttachmentConfig(), DocumentBounds.current());
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", problems));
        }
    }

    /** The whole contract with the bounds supplied. Empty = valid. */
    public static List<String> problems(AttachmentConfig block, DocumentBounds bounds) {
        List<String> problems = new ArrayList<>();
        if (block == null || block.maxSharedPerDiscussion() == null) {
            return problems;
        }
        int value = block.maxSharedPerDiscussion();
        String field = FIELD + ".maxSharedPerDiscussion";
        if (value < 1) {
            problems.add(field + " must be at least 1");
            return problems;
        }
        Optional<BigDecimal> bound = bound(bounds);
        if (bound.isPresent() && BigDecimal.valueOf(value).compareTo(bound.get()) > 0) {
            problems.add(field + " is " + value + ", above the operator bound " + DocumentBounds.format(bound.get()) + " ("
                    + DocumentBounds.MAX_SHARED_PER_DISCUSSION_PROPERTY + ")");
        }
        return problems;
    }

    /**
     * How many files members may share with one discussion under this block: the
     * designer value (default
     * {@value AttachmentConfig#DEFAULT_MAX_SHARED_PER_DISCUSSION}), no higher than
     * the operator bound. A stored value above the bound is clamped with a WARN; a
     * value below 1 (which a save refuses) counts as 0, so nothing is shared.
     *
     * @param groupId
     *            for the WARN only
     */
    public static int effectiveMaxShared(AttachmentConfig block, DocumentBounds bounds, String groupId) {
        Integer designer = block != null ? block.maxSharedPerDiscussion() : null;
        long value = designer != null ? Math.max(0, designer) : AttachmentConfig.DEFAULT_MAX_SHARED_PER_DISCUSSION;
        Optional<BigDecimal> bound = bound(bounds);
        if (bound.isPresent() && BigDecimal.valueOf(value).compareTo(bound.get()) > 0) {
            long clamped = bound.get().min(BigDecimal.valueOf(Integer.MAX_VALUE)).longValue();
            if (designer != null) {
                LOGGER.warnf("Group '%s': %s.maxSharedPerDiscussion %d is above the operator bound %s (%s); %d applies",
                        LogSanitizer.sanitize(groupId), FIELD,
                        designer, DocumentBounds.format(bound.get()), DocumentBounds.MAX_SHARED_PER_DISCUSSION_PROPERTY, clamped);
            }
            value = clamped;
        }
        return (int) value;
    }

    private static Optional<BigDecimal> bound(DocumentBounds bounds) {
        return (bounds != null ? bounds : DocumentBounds.none()).boundFor(DocumentBounds.MAX_SHARED_PER_DISCUSSION_PATH);
    }
}
