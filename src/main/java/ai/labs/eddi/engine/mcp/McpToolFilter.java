/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.org.OrgNeutral;
import io.quarkiverse.mcp.server.FilterContext;
import io.quarkiverse.mcp.server.McpMethod;
import io.quarkiverse.mcp.server.ToolFilter;
import io.quarkiverse.mcp.server.ToolManager.ToolInfo;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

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
 * <p>
 * <b>A listing shows a caller the tools of their own roles.</b> With
 * authorization on, {@code tools/list} leaves out every tool whose tier
 * ({@link McpToolTiers}) the caller's roles do not reach, so a client is not
 * offered tools that would only answer {@code FORBIDDEN}. This narrows the list
 * and nothing else: a {@code tools/call} is still judged here by name alone and
 * then by the tool's own role gate, so calling a tool that was not listed
 * answers {@code FORBIDDEN}, exactly as before, and a mistake in this filter
 * cannot lock anybody out of a tool they may call. With authorization off every
 * caller holds every tier and the listing is unchanged.
 * <p>
 * <b>This filter never throws.</b> The MCP server treats a filter that throws
 * as one that said yes, for listing and for calling. A caller whose roles
 * cannot be read is therefore shown no role-gated tool, instead of all of them.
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

    /** Whether a listing is narrowed to the caller's roles. */
    private final boolean roleAwareListing;

    /** The caller of the current request; consulted only for a listing. */
    private final Supplier<SecurityIdentity> caller;

    /** Every whitelisted tool, the library tools included. Test seam. */
    public McpToolFilter() {
        this(() -> true);
    }

    /** Test seam: library availability as given, listings not narrowed. */
    McpToolFilter(BooleanSupplier libraryAvailable) {
        this(libraryAvailable, false, () -> null);
    }

    /** Test seam: every part as given. */
    McpToolFilter(BooleanSupplier libraryAvailable, boolean roleAwareListing, Supplier<SecurityIdentity> caller) {
        this.libraryAvailable = libraryAvailable;
        this.roleAwareListing = roleAwareListing;
        this.caller = caller;
    }

    @Inject
    public McpToolFilter(Instance<IAttachmentStore> attachmentStore, DocumentSettings documentSettings,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authEnabled,
            @ConfigProperty(name = "eddi.mcp.role-aware-tool-list", defaultValue = "true") boolean roleAwareToolList, SecurityIdentity identity) {
        this(() -> libraryAvailable(attachmentStore.isResolvable(), authEnabled, documentSettings.libraryAllowSelfAsserted()),
                authEnabled && roleAwareToolList, () -> identity);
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
        if (McpDocumentLibraryTools.TOOLS.contains(name) && !libraryAvailable.getAsBoolean()) {
            return false;
        }
        if (roleAwareListing && filterContext != null && filterContext.method() == McpMethod.TOOLS_LIST) {
            return callerReaches(McpToolTiers.TIERS.get(name));
        }
        return true;
    }

    /**
     * Whether the caller of this request holds one of {@code tier}'s roles. False
     * whenever that cannot be established, and never an exception: see the class
     * comment.
     */
    private boolean callerReaches(List<String> tier) {
        try {
            SecurityIdentity identity = caller.get();
            if (tier == null || identity == null || identity.isAnonymous()) {
                return false;
            }
            for (String role : tier) {
                if (identity.hasRole(role)) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
