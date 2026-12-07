/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import dev.langchain4j.service.tool.ToolExecutor;

/**
 * A tool executor whose call carries a vault-backed credential and reads the
 * calling agent's grant of it again on every call: an MCP server's or an A2A
 * peer's tool.
 * <p>
 * The tool-result cache answers a call opted into {@code toolCacheScopes}
 * before the executor runs, so a success cached while the agent was granted the
 * secret would still be served after the grant was revoked.
 * {@link ToolLoopRunner} therefore asks {@link #requireGrant()} before it lets
 * the cache answer: a refusal bypasses the cache, and the executor then refuses
 * the call itself, uncached, exactly as it does without caching (#1179).
 */
interface GrantCheckedToolExecutor extends ToolExecutor {

    /**
     * Reads the calling agent's grant of the credential the call would carry,
     * sending nothing and resolving no secret.
     *
     * @throws RuntimeException
     *             when the call would be refused
     */
    void requireGrant();
}
