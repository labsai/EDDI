/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

/**
 * A header was refused because a vault value, not the configuration, supplied a
 * {@code ${connection:…}} reference. The vault value may be what a chat user
 * typed as their own key, so this failure has two readers: the message is for
 * whoever maintains the agent (log, revealed task error), and
 * {@link #CHAT_MESSAGE} is what the conversation is told.
 */
public final class StoredReferenceRefusedException extends ConfigReferenceRefusedException {

    private static final long serialVersionUID = 1L;

    /** For the person in the chat, who may have entered the value. */
    public static final String CHAT_MESSAGE = "A saved key could not be used because it is not a real key. If you entered it, "
            + "please enter your own key again. Otherwise ask an administrator, who can see the reason in the server log.";

    private static final int MAX_CAUSE_DEPTH = 16;

    public StoredReferenceRefusedException(String headerName) {
        super("Header '" + headerName + "' receives a ${connection:…} reference from a vault value. Write the reference in the "
                + "header, or in a ${vars:…} variable.");
    }

    /** Whether {@code failure}, or anything that caused it, is this refusal. */
    public static boolean causedBy(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof StoredReferenceRefusedException) {
                return true;
            }
            Throwable cause = current.getCause();
            current = cause == current ? null : cause;
        }
        return false;
    }
}
