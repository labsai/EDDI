/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.org.PlatformPlane;
import ai.labs.eddi.engine.runtime.BuildInfo;
import io.quarkiverse.mcp.server.Tool;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;

import static ai.labs.eddi.engine.mcp.McpToolUtils.requireAnyRole;
import static ai.labs.eddi.engine.mcp.McpToolUtils.toolFailure;

/**
 * MCP tool answering which build of EDDI is running. Same source as
 * {@code GET /administration/version}: {@link BuildInfo}.
 *
 * @since 6.5.0
 */
@McpErrorResults
@ApplicationScoped
@PlatformPlane("build metadata only; reads no data")
public class McpVersionTools {

    private static final Logger LOGGER = Logger.getLogger(McpVersionTools.class);

    private final BuildInfo buildInfo;
    private final IJsonSerialization jsonSerialization;
    private final SecurityIdentity identity;
    private final boolean authEnabled;

    @Inject
    public McpVersionTools(BuildInfo buildInfo, IJsonSerialization jsonSerialization, SecurityIdentity identity,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authEnabled) {
        this.buildInfo = buildInfo;
        this.jsonSerialization = jsonSerialization;
        this.identity = identity;
        this.authEnabled = authEnabled;
    }

    @Tool(name = "get_eddi_version", description = "Get the version and git commit of the running EDDI. "
            + "Read live from the process, so it is correct right after an upgrade. commit is 'unknown' if the build recorded none.")
    public String getEddiVersion() {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("get_eddi_version"));
        try {
            return jsonSerialization.serialize(buildInfo.get());
        } catch (IOException e) {
            return toolFailure(LOGGER, "get_eddi_version", "Failed to serialize build info", e);
        }
    }
}
