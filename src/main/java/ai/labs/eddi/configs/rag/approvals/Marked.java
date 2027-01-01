/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import java.util.Arrays;
import java.util.List;

/**
 * What {@link AgentChainReader} itself writes into a digest. A document is JSON
 * and holds no such node, so nothing written in one can equal it.
 *
 * @param holds
 *            by position, null included
 */
record Marked(Mark mark, List<?> holds) {

    enum Mark {
        /** Type, id, the rest of its text, whether it follows, what is behind it. */
        REFERENCE,
        /**
         * Behind a reference: a configuration whose own content is being put together
         * further up. Which one is in {@link #CIRCLE}.
         */
        OPEN,
        /** Behind a reference: a personal knowledge base, whatever it holds. */
        BY_ID,
        /**
         * A content with a reference back up, and which configuration each of its
         * references leads to, in the order they were met.
         */
        CIRCLE,
        /** A snippet or a variable: what identifies it, and its value or digest. */
        VALUE,
        /** A content and the values it names. */
        WITH_VALUES
    }

    static Marked of(Mark mark, Object... holds) {
        return new Marked(mark, Arrays.asList(holds));
    }
}
