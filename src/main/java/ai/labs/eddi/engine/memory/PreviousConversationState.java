/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.memory.model.ConversationState;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Reads the state {@link IConversationMemoryStore#swapConversationState}
 * replaced. The swap has already written by the time this runs, so it must not
 * throw: a value this build does not know (one a newer version wrote during a
 * rolling deploy, say) is logged at WARN with the raw value and reported as
 * {@code null}, which callers treat as "not a state this build acts on".
 */
public final class PreviousConversationState {

    private static final Logger LOGGER = Logger.getLogger(PreviousConversationState.class);

    private PreviousConversationState() {
    }

    /**
     * @return the state, or {@code null} for no value and for one this build does
     *         not know
     */
    public static ConversationState parse(String raw, String conversationId, ConversationState written) {
        if (raw == null) {
            return null;
        }
        try {
            return ConversationState.valueOf(raw);
        } catch (IllegalArgumentException e) {
            warnUnknown(raw, conversationId, written);
            return null;
        }
    }

    private static final String UNKNOWN_CONSTANT = "No enum constant " + ConversationState.class.getCanonicalName() + ".";

    /**
     * The raw value when {@code failure} is {@link ConversationState#valueOf}
     * refusing a name it does not know, else {@code null}.
     */
    public static String unknownStateIn(IllegalArgumentException failure) {
        String message = failure == null ? null : failure.getMessage();
        return message != null && message.startsWith(UNKNOWN_CONSTANT) ? message.substring(UNKNOWN_CONSTANT.length()) : null;
    }

    /** Logs a previous state this build cannot interpret. */
    public static void warnUnknown(String raw, String conversationId, ConversationState written) {
        LOGGER.warnf("Conversation %s held state '%s', which this version does not know; it was replaced by %s and is treated as"
                + " not awaiting approval, so no approval clean-up ran for it", sanitize(conversationId), sanitize(raw), written);
    }
}
