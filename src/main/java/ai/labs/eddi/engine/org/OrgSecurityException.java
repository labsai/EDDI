/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

/**
 * The base of the org layer's fail-closed defects:
 * {@link OrgContextMissingException}, {@link OrgBindingException} and
 * {@link OrgCollisionException}.
 * <p>
 * It extends {@link RuntimeException} directly, deliberately not
 * {@code IllegalStateException}. EDDI has many
 * {@code catch (IllegalStateException e)} blocks that degrade gracefully (an
 * unsequenced audit entry, a skipped step). A missing or wrong org binding
 * caught there would turn a fail-closed refusal into a silent fallback. No code
 * may catch this type except to log and rethrow.
 * <p>
 * No EDDI exception mapper handles it, so on a request it surfaces as a generic
 * 500. A caller that catches every exception may still pass the message on, so
 * a message must not name another org or its records.
 */
public abstract class OrgSecurityException extends RuntimeException {

    protected OrgSecurityException(String message) {
        super("[SECURITY] " + message);
    }

    /**
     * For a type whose message may reach a client: the mark alone would tell it
     * that the org layer refused.
     */
    OrgSecurityException(String message, boolean marked) {
        super(marked ? "[SECURITY] " + message : message);
    }
}
