/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.org.OrgNeutral;
import io.quarkiverse.mcp.server.FilterContext;
import io.quarkiverse.mcp.server.ToolFilter;
import io.quarkiverse.mcp.server.ToolManager.ToolInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Filters MCP tool visibility to only expose the intended EDDI MCP tools.
 * <p>
 * By default the quarkus-mcp-server extension also picks up
 * {@code dev.langchain4j.agent.tool.Tool} annotations from EDDI's built-in
 * Agent tools (calculator, datetime, websearch, etc.), which are meant ONLY for
 * internal Agent workflow use — not for external MCP clients. That discovery is
 * switched off
 * ({@code quarkus.mcp.server.support-langchain4j-annotations=false}), and this
 * filter stays as the second line of defence should it ever be switched back
 * on.
 * <p>
 * This whitelist ensures only the intended MCP tools are visible.
 * <p>
 * <b>The document library tools</b> ({@link McpDocumentLibraryTools#TOOLS}) are
 * listed only where a document library can exist for an MCP caller at all: an
 * attachment store is deployed, and the caller can be a verified user
 * (authorization enforced) — or the operator let a self-asserted user have a
 * library ({@code eddi.documents.library.allow-self-asserted=true}). Elsewhere
 * every call would answer the library's one "not found", so the five tools
 * would only cost every client prompt tokens.
 *
 * @author ginccc
 */
@ApplicationScoped
@OrgNeutral("filters MCP tool names against a fixed whitelist; reads no org data")
public class McpToolFilter implements ToolFilter {

    /**
     * Whitelist of MCP tool names that should be exposed to external clients: the
     * key set of {@link McpToolTiers#TIERS}, so a tool is exposed exactly when it
     * has a role tier. All other tools (built-in langchain4j Agent tools) are
     * hidden.
     * <p>
     * <b>A tool missing from that map is invisible, silently.</b>
     * {@code ToolFilter} sees only a name, so a newly added {@code @Tool} that
     * nobody adds to the map still compiles and never appears in {@code tools/list}
     * (its own role gate would also fail on the missing tier).
     * {@code McpToolFilterCoverageTest} pins both directions — every {@code @Tool}
     * is listed, and every listed name exists — so that failure mode cannot recur.
     * Package-visible for exactly that test.
     */
    static final Set<String> MCP_TOOLS = McpToolTiers.TIERS.keySet();

    /**
     * Whether a document library can exist for an MCP caller, asked per listing.
     */
    private final BooleanSupplier libraryAvailable;

    /** Every whitelisted tool, the library tools included. Test seam. */
    public McpToolFilter() {
        this(() -> true);
    }

    /** Test seam: library availability as given. */
    McpToolFilter(BooleanSupplier libraryAvailable) {
        this.libraryAvailable = libraryAvailable;
    }

    @Inject
    public McpToolFilter(Instance<IAttachmentStore> attachmentStore, DocumentSettings documentSettings,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authEnabled) {
        this(() -> libraryAvailable(attachmentStore.isResolvable(), authEnabled, documentSettings.libraryAllowSelfAsserted()));
    }

    /**
     * Whether a library can exist for an MCP caller: a store, and a caller who can
     * be verified or may be self-asserted — the conditions without which
     * {@code RestDocumentLibrary} answers every caller with its one 404.
     */
    static boolean libraryAvailable(boolean storeDeployed, boolean authEnabled, boolean allowSelfAsserted) {
        return storeDeployed && (authEnabled || allowSelfAsserted);
    }

    @Override
    public boolean test(ToolInfo toolInfo, FilterContext filterContext) {
        String name = toolInfo.name();
        if (!MCP_TOOLS.contains(name)) {
            return false;
        }
        return !McpDocumentLibraryTools.TOOLS.contains(name) || libraryAvailable.getAsBoolean();
    }
}
