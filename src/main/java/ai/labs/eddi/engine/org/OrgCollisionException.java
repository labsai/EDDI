/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * A write whose key is held by another org's record. The unique keys are still
 * global until the org-including ones (plan B.2), so the row a write collides
 * with may belong to anyone; the write is refused and nothing is changed.
 * <p>
 * The message is the same for every collision and says nothing about the other
 * record. Several REST and MCP paths return an exception's message to the
 * client (the import service does), and a client must not learn that the key
 * exists in another org. What was refused goes to the log only, as
 * {@code [SECURITY]}: create the exception with {@link #refused}.
 * <p>
 * Not for a key a user picks, such as a trigger intent: those stores answer
 * "already exists", exactly as they do for the caller's own record.
 */
public class OrgCollisionException extends OrgSecurityException {

    private static final Logger LOGGER = Logger.getLogger(OrgCollisionException.class);

    static final String MESSAGE = "the record could not be written";

    private OrgCollisionException() {
        super(MESSAGE, false);
    }

    /**
     * Logs what was refused and returns the exception to throw.
     *
     * @param refused
     *            the refused write, for the log only; it may name ids and keys,
     *            never a secret value
     */
    public static OrgCollisionException refused(String refused) {
        LOGGER.errorf("[SECURITY] Refused a write on a key another org's record holds: %s", sanitize(refused));
        return new OrgCollisionException();
    }
}
