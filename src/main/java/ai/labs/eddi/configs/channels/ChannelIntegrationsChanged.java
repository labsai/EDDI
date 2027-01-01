/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels;

/**
 * A channel integration was created, updated or deleted on this node — fired by
 * the store after the write, whichever path made it (REST, MCP, import, sync,
 * migration), so that caches of the integrations ({@code ChannelTargetRouter})
 * pick the change up at once instead of after their refresh interval.
 * <p>
 * Local to this node: other nodes of a cluster still pick the change up at
 * their next refresh.
 *
 * @param id
 *            the integration's resource id, or {@code null} when not known
 */
public record ChannelIntegrationsChanged(String id) {
}
