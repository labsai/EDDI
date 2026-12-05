/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import io.quarkus.security.ForbiddenException;

/**
 * The refusal of an MCP tool's own role gate
 * ({@link McpToolUtils#requireAnyRole}, {@link McpToolUtils#requireRole}),
 * raised before the tool does anything. It is a {@link ForbiddenException}, so
 * every existing handler treats it exactly as before; the distinct type only
 * lets {@link McpAuditInterceptor} tell this refusal apart from a refusal that
 * happened further in — for a REST-backed tool
 * ({@link McpAudited#refusalsOnly()}), the role gate is the one refusal the
 * REST {@code AdminActionAuditFilter} never sees.
 */
class McpRoleRefusedException extends ForbiddenException {

    McpRoleRefusedException(String message) {
        super(message);
    }
}
