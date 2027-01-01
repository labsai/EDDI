/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

/**
 * How much of one agent version is read at most, over all its configurations.
 * Counts work, not time, so the answer is the same on every machine.
 */
final class ReadBudget {

    /** Characters of configurations, as JSON; far more than people write. */
    static final long MAX_LOADED = 20_000_000;
    /** Characters of templates, each as often as it is parsed. */
    static final long MAX_PARSED = 4_000_000;

    private long loaded;
    private long parsed;

    /**
     * @throws ChainUnreadableException
     *             when that is too much
     */
    void load(long characters) {
        loaded += characters;
        if (loaded > MAX_LOADED) {
            throw tooMuch("its configurations hold more than " + MAX_LOADED + " characters");
        }
    }

    /**
     * @throws ChainUnreadableException
     *             when that is too much
     */
    void parse(String template) {
        int depth = 0;
        int deepest = 0;
        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);
            if (c == '(') {
                deepest = Math.max(deepest, ++depth);
            } else if (c == ')' && depth > 0) {
                depth--;
            }
        }
        // The parser reads what is in parentheses once more for each level.
        parsed += template.length() * (1L + deepest / 10);
        if (parsed > MAX_PARSED) {
            throw tooMuch("its texts with expressions such as {context.name} are longer than can be checked");
        }
    }

    private static ChainUnreadableException tooMuch(String what) {
        return new ChainUnreadableException(what + ". Shorten them, or split the agent up", null);
    }
}
