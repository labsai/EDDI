/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.rest;

import java.util.List;

/**
 * One vault key as an agent author may see it: that it exists and whether it
 * can be used, and nothing else. Which agents hold it, where it may be sent and
 * its checksum stay on the {@code eddi-admin} endpoints.
 *
 * @param keyName
 *            the name to put into <code>${vault:name}</code>
 * @param state
 *            whether the key can be used as it is
 * @param description
 *            the administrator's note, only on an {@link State#AVAILABLE} key:
 *            on a locked one it could say what the lock is there to keep quiet
 */
public record SecretKeyView(String keyName, State state, String description) {

    /** Whether an author can use a key, and what stands in the way if not. */
    public enum State {
        /** Usable as it is for the purpose the caller named. */
        AVAILABLE,
        /** Granted to particular agents, and the asking one is not among them. */
        AGENT_NOT_GRANTED,
        /** May be sent anywhere: an administrator should limit its hosts first. */
        NO_HOST_LIMIT
    }

    /**
     * The answer of the listing.
     *
     * @param keys
     *            the keys, by name
     * @param incomplete
     *            true when keys may exist that are not listed here, so a client
     *            must not report one it does not find as missing
     * @param workspacesEnforced
     *            true when members can store keys of their own in a workspace, so a
     *            client can point there and not only to an administrator
     */
    public record Listing(List<SecretKeyView> keys, boolean incomplete, boolean workspacesEnforced) {
    }
}
