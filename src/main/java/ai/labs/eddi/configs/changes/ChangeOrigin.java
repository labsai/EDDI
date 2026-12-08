/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

/**
 * How a configuration change reached EDDI. Established by the server, never
 * taken from a client: an inner loopback request inherits its origin only
 * through the signed {@code X-EDDI-Change-Context} header
 * ({@link ChangeContextCodec}).
 */
public enum ChangeOrigin {
    /** A REST request from outside this process. */
    API,
    /** An MCP tool call. */
    MCP,
    /** {@code AgentCascadeService}: one action writing several versions. */
    CASCADE,
    /** A ZIP import. */
    IMPORT,
    /** A sync from another EDDI instance. */
    SYNC,
    /** An agent writing configuration, such as a dynamic sub-agent. */
    AGENT,
    /**
     * EDDI itself: a migration, a startup task, or a write with no context bound.
     */
    SYSTEM
}
