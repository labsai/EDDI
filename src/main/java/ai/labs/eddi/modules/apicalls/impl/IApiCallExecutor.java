/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;

import java.util.Map;
import java.util.Set;

/**
 * Interface for executing HTTP calls configured in EDDI. This abstraction
 * allows reuse of HTTP call execution logic across different tasks (e.g.,
 * ApiCallsTask, Agent tools).
 */
public interface IApiCallExecutor {
    /**
     * Executes a configured HTTP call.
     *
     * @param httpCall
     *            The HTTP call configuration
     * @param memory
     *            The conversation memory for templating and state
     * @param templateDataObjects
     *            The template data objects for variable substitution
     * @param targetServerUrl
     *            The target server URL
     * @return the call's outcome as a map: {@code httpCode}, plus {@code body}
     *         (parsed JSON or text) and {@code headers} when they are kept; empty
     *         for a fire-and-forget call
     * @throws LifecycleException
     *             if execution fails
     */
    Map<String, Object> execute(ApiCall httpCall, IConversationMemory memory, Map<String, Object> templateDataObjects, String targetServerUrl)
            throws LifecycleException;

    /**
     * {@link #execute(ApiCall, IConversationMemory, Map, String)} for an LLM tool
     * call whose model-supplied arguments are in {@code templateDataObjects}: the
     * request body is rendered through {@code guard}, so no argument can change the
     * JSON around it, and every rendered header is checked for control characters.
     *
     * @param guard
     *            the tool call's guard, {@code null} for none
     * @throws ToolArgumentBodyEscaper.ArgumentRefusedException
     *             (unchecked) when the arguments cannot be placed in the request;
     *             nothing was sent and the message is safe to give the model
     */
    Map<String, Object> execute(ApiCall httpCall, IConversationMemory memory, Map<String, Object> templateDataObjects, String targetServerUrl,
                                ToolArgumentBodyEscaper.Guard guard)
            throws LifecycleException;

    /**
     * Resolves what this call <em>would</em> send, without sending it.
     * <p>
     * Exists so a human approving a gated tool call can be shown the actual request
     * — method, target, query, body — rather than the tool's name and the model's
     * raw arguments, and so the approved request can be pinned to a fingerprint
     * that is re-checked immediately before execution.
     * <p>
     * <b>Side-effect free, and deliberately weaker than {@link #execute} because of
     * it.</b> {@code execute} first runs the call's pre-request property
     * instructions, which write to conversation memory; running those here would
     * apply them twice — once to preview a call and again to make it. So they are
     * skipped, and a call that has them cannot be resolved to the same request
     * {@code execute} will build. Such a call comes back with a null
     * {@link ResolvedRequest#fingerprint()}: the preview is still useful, but
     * nothing is pinned and the pre-execution check has nothing to compare. Tools
     * generated from an OpenAPI spec never carry pre-request instructions, so they
     * are always pinned.
     *
     * @return the resolved request with every credential redacted — never the live
     *         header values
     * @throws ConfigReferenceRefusedException
     *             (unchecked) when the request carries a credential reference that
     *             came from conversation data — {@code execute} would refuse the
     *             same request, so the approval gate refuses the call before asking
     *             a human. Thrown only for a call whose resolution is what
     *             {@code execute} builds; any other failure is a
     *             {@link LifecycleException}.
     */
    ResolvedRequest resolve(ApiCall httpCall, IConversationMemory memory, Map<String, Object> templateDataObjects, String targetServerUrl)
            throws LifecycleException;

    /**
     * {@link #resolve(ApiCall, IConversationMemory, Map, String)} through the same
     * {@code guard} execution will use, so the pinned request is the one that is
     * sent.
     *
     * @throws ToolArgumentBodyEscaper.ArgumentRefusedException
     *             (unchecked) when execution would refuse the same arguments — for
     *             a call whose resolution is what execution builds, as with
     *             {@link ConfigReferenceRefusedException}
     */
    ResolvedRequest resolve(ApiCall httpCall, IConversationMemory memory, Map<String, Object> templateDataObjects, String targetServerUrl,
                            ToolArgumentBodyEscaper.Guard guard)
            throws LifecycleException;

    /**
     * The top-level names the conversation fills in for the templates. A model's
     * argument of the same name never replaces one.
     */
    Set<String> CONVERSATION_TEMPLATE_KEYS = Set.of("context", "properties", "memory", "snippets", "vars", "userInfo", "conversationInfo",
            "conversationLog");

    /**
     * The {@code httpCode} of a {@code forEach} call at least one item of which
     * failed, and the step code postResponse runs with then — HTTP's own
     * "Multi-Status". Instructions gated on the default codes (200, 201) do not run
     * on a partial result unless the author adds it.
     */
    int FOR_EACH_PARTIAL_HTTP_CODE = 207;

    /** Whose later calls the answer of a call may be kept for. */
    enum ResultAudience {
        /** Nothing in the request is one person's: whoever the cache scope says. */
        AS_SCOPED,
        /**
         * The request carries, or may carry, one person's credential, or it reads the
         * conversation it runs in: no later call, not even the same user's.
         */
        NOBODY
    }

    /**
     * Whose later calls the answer of this call may serve, judged from the
     * configured request with its global variables expanded. Nothing is sent.
     * <p>
     * {@link ResultAudience#NOBODY} for
     * <ul>
     * <li>a {@code ${caller:…}} value or {@code ${context:…}} secret, also inside
     * the value of a vault secret the request names; a connection that is not a
     * {@code SERVICE} one;</li>
     * <li>any part of the request whose template reads something else than the
     * call's declared arguments and {@code {vars.…}}, and a call repeated for
     * elements of the conversation ({@code forEach}, {@code batchRequests}). The
     * cache key holds the arguments and not the values the conversation has at the
     * time, so an earlier answer may be another request's. Those values are not
     * known before the call: its own {@code preRequest} can still change them;</li>
     * <li>a property of this conversation that holds a secret vaulted for its user,
     * anywhere in the request;</li>
     * <li>whatever cannot be told.</li>
     * </ul>
     * An argument the model may leave out counts as conversation data while the
     * turn has a context entry of its name.
     */
    ResultAudience resultAudience(ApiCall httpCall, String targetServerUrl, IConversationMemory memory);

    /**
     * Refuses a target URL whose host or port is a template when the deployment
     * does not validate rendered hosts (SSRF protection off). Called at deploy time
     * so the agent fails to deploy with a clear message instead of failing every
     * turn; {@link #execute} applies the same check.
     *
     * @throws IllegalArgumentException
     *             when the target is refused
     */
    default void rejectTemplatedAuthority(String targetDestination) {
    }

    /**
     * Refuses a target URL whose literal host the SSRF check {@link #execute}
     * applies would refuse: a cloud instance-metadata address always, and, with
     * {@code eddi.security.ssrf-protection.enabled=true}, a loopback, private or
     * internal host that is not on
     * {@code eddi.security.ssrf-protection.allowed-hosts}. Called at deploy time
     * with the same decision logic, so the agent fails to deploy with a message
     * naming the host and the fix instead of failing the first conversation. A
     * templated or {@code ${vars:...}} host, and a host that does not resolve at
     * deploy, are left to the check at execution.
     *
     * @throws IllegalArgumentException
     *             when the target is refused
     */
    default void rejectRefusedLiteralTarget(String targetDestination) {
    }
}
