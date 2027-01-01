/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * The record a save leaves on an integration after its application proof
 * passed: a digest of the exact platform configuration that was proven, and
 * when. Written by the server on every save and never taken from the request;
 * an integration whose current configuration no longer digests to
 * {@link #getBinding()} (a different key, application, connection, channel or
 * server list) carries no proof, so intake does not have to ask Discord again
 * for a binding that was saved, and does for one that was not.
 *
 * @since 6.7.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ChannelKeyProof {

    private String binding;
    private Instant provenAt;

    public ChannelKeyProof() {
    }

    public ChannelKeyProof(String binding, Instant provenAt) {
        this.binding = binding;
        this.provenAt = provenAt;
    }

    /** SHA-256 (hex) of the proven platform configuration. */
    public String getBinding() {
        return binding;
    }

    public void setBinding(String binding) {
        this.binding = binding;
    }

    public Instant getProvenAt() {
        return provenAt;
    }

    public void setProvenAt(Instant provenAt) {
        this.provenAt = provenAt;
    }
}
