/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Flags the descriptor of a resource that was permanently deleted in-process,
 * past the REST layer, and records the {@link ChangeKind#DELETE_PERMANENT}.
 * <p>
 * {@code RestVersionInfo} does the same for a REST delete: the descriptor is
 * flagged rather than removed, so listings stop showing the resource and the
 * change log names who deleted it. Writers that call
 * {@code deleteAllPermanently} on a store directly (the teardown tool, a
 * group's ephemeral cleanup) left the descriptor saying {@code deleted=false}
 * and recorded nothing.
 */
public final class DescriptorRetirement {

    private static final Logger LOGGER = Logger.getLogger(DescriptorRetirement.class);

    private DescriptorRetirement() {
    }

    /**
     * Best effort: the resource is already gone, so a descriptor that cannot be
     * flagged is logged, never thrown.
     *
     * @param descriptors
     *            the descriptor store; {@code null} does nothing (hand-built
     *            instances in tests)
     */
    public static void retirePermanentlyDeleted(IDocumentDescriptorStore descriptors, String resourceId) {
        if (descriptors == null || resourceId == null) {
            return;
        }
        try {
            var current = descriptors.getCurrentResourceId(resourceId);
            DocumentDescriptor descriptor = descriptors.readDescriptorWithHistory(resourceId, current.getVersion());
            descriptor.setDeleted(true);
            descriptors.setDescriptor(resourceId, current.getVersion(), descriptor, ChangeKind.DELETE_PERMANENT);
        } catch (Exception e) {
            LOGGER.warnf("Permanently deleted '%s' but could not flag its descriptor: %s", sanitize(resourceId), sanitize(e.getMessage()));
        }
    }
}
