/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import ai.labs.eddi.connections.ResolvedCredential;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * A save-time proof, made with the integration's live credential, that the
 * application it declares is the one its connection belongs to. Run by
 * {@link ChannelConnectionCredentials#validateForSave} after the caller's use
 * access and the connection's binding, auth type and target were checked, on
 * every create, update and duplicate.
 * <p>
 * For a type whose application id is not its OAuth client id
 * ({@link ChannelTypeDescriptor#applicationIdIsConnectionClientId()} false),
 * this is where ownership is established: Discord asks its API, with the
 * connection's bot token, which application the token belongs to.
 * <p>
 * Kept apart from the {@link ChannelTypeDescriptor} on purpose: descriptors are
 * built eagerly by the registry, and one that made HTTP calls would pull the
 * credential layer into that construction.
 *
 * @since 6.7.0
 */
public interface ChannelApplicationProof {

    /** The channel type this proof is for. */
    String channelType();

    /**
     * The save-time errors of a {@code platformConfig} whose generic checks passed.
     * Empty when the proof holds.
     *
     * @param credential
     *            the connection's credential for one target URI; resolve it per
     *            call and never store it. Throws
     *            {@link ai.labs.eddi.connections.ConnectionException} when the
     *            target is not allowed
     */
    List<String> prove(Map<String, String> platformConfig, Function<URI, ResolvedCredential> credential);
}
