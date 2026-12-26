/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

/** What prompt snippets and global variables hold, at one moment. */
@FunctionalInterface
public interface NamedValues {

    /**
     * @return the value, or null when there is none of that name
     * @throws ChainUnreadableException
     *             when that cannot be told
     */
    String of(NamedValue name);
}
