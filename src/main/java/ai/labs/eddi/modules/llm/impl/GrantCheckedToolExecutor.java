/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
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
     * @return the credential binding the grant was checked for (the bound apiKey,
     *         plus for a {@code ${connection:…}} one the fingerprint of the
     *         connection document the check read), or {@code null} when the call
     *         carries no credential. Key material: the result cache partitions its
     *         entries by a digest of it, so a result obtained with one credential
     *         is never served once the tool is rebound to another (#1179).
     * @throws RuntimeException
     *             when the call would be refused
     */
    String requireGrant();

    /**
     * Whether a result of a call carrying {@code checkedBinding} may be stored in,
     * or served from, the tool-result cache. A credential the caller supplies with
     * each request ({@code CALLER_SUPPLIED}) is not part of the binding the cache
     * partitions by, so a result fetched with it must never answer a later call
     * that presents none: such an executor says no, decided from the same
     * connection snapshot as the binding itself.
     *
     * @param checkedBinding
     *            what {@link #requireGrant()} returned, never null
     */
    default boolean cacheable(String checkedBinding) {
        return true;
    }

    /**
     * Runs the call with the credential binding {@link #requireGrant()} returned
     * for it just before, which the result cache partitioned the call by: an
     * executor whose credential can be rebound between the check and the call
     * resolves exactly that binding, and refuses the call (uncached, like any
     * refusal) when it is not the one in force any more. A result obtained with
     * binding B must not be stored under, and later served from, the partition of
     * binding A (#1179).
     * <p>
     * The default is {@link #execute}, for an executor that resolves nothing the
     * binding names.
     *
     * @param checkedBinding
     *            what {@link #requireGrant()} returned, never null
     */
    default String executeChecked(ToolExecutionRequest request, Object memoryId, String checkedBinding) {
        return execute(request, memoryId);
    }
}
