/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.engine.audit.rest.AdminActionRecorder;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolCallException;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.UnauthorizedException;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InvocationContext;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Records an MCP tool call that changes state in the admin-action ledger, the
 * way {@code AdminActionAuditFilter} records a mutating REST request: who (the
 * caller's principal), what (the tool), on whom (a user argument,
 * pseudonymised), and how it ended — a refusal is on record as well as a
 * success. A REST-backed tool ({@link McpAudited#refusalsOnly()}) is recorded
 * only when its own role gate refuses it; the REST filter records the rest.
 * <p>
 * Runs outside {@link McpErrorResultInterceptor}, so an error result arrives
 * here as the {@link ToolCallException} that interceptor makes of it, and the
 * outcome is read from the error code it carries. Never the arguments, which
 * carry prompts, secrets and configuration. Recording never throws
 * ({@link AdminActionRecorder}): the tool's outcome does not depend on it.
 */
@McpAuditBinding
@Interceptor
@Priority(Interceptor.Priority.APPLICATION)
public class McpAuditInterceptor {

    @Inject
    AdminActionRecorder recorder;

    @Inject
    ConfigChangeContext changeContext;

    /**
     * Binds origin {@code MCP}, with the tool name as {@code via}, for the whole
     * tool call, so every configuration version it writes, through the loopback
     * included, is recorded as an MCP change. A call nested in one that already
     * bound a context keeps the outer one.
     */
    @AroundInvoke
    Object audit(InvocationContext context) throws Exception {
        if (changeContext == null || ConfigChangeContext.bound() != null) {
            return auditCall(context);
        }
        return ConfigChangeContext.with(changeContext.derive(ChangeOrigin.MCP, toolName(context.getMethod())), () -> auditCall(context));
    }

    private Object auditCall(InvocationContext context) throws Exception {
        Method method = context.getMethod();
        if (!method.isAnnotationPresent(McpAudited.class)) {
            return context.proceed();
        }
        Object[] parameters = context.getParameters();
        if (method.getAnnotation(McpAudited.class).refusalsOnly()) {
            return auditRoleRefusal(context, method, parameters);
        }
        try {
            Object result = context.proceed();
            record(method, parameters, result instanceof String text && McpErrorResultInterceptor.isErrorPayload(text) ? statusOf(text) : 200);
            return result;
        } catch (ToolCallException e) {
            record(method, parameters, statusOf(e.getMessage()));
            throw e;
        } catch (UnauthorizedException e) {
            record(method, parameters, 401);
            throw e;
        } catch (ForbiddenException e) {
            record(method, parameters, 403);
            throw e;
        } catch (Exception e) {
            record(method, parameters, 500);
            throw e;
        }
    }

    /**
     * A REST-backed tool ({@link McpAudited#refusalsOnly()}): the REST filter
     * records every call that reaches the endpoint, so only the role gate's
     * refusal, thrown before the request is made, is written here, as a 403. It
     * arrives as the {@link ToolCallException} that
     * {@link McpErrorResultInterceptor} makes of it, with the refusal as its cause,
     * and is told apart by that type, not by its {@code FORBIDDEN} code, which a
     * refusal further in can carry too.
     */
    private Object auditRoleRefusal(InvocationContext context, Method method, Object[] parameters) throws Exception {
        try {
            return context.proceed();
        } catch (McpRoleRefusedException e) {
            record(method, parameters, 403);
            throw e;
        } catch (ToolCallException e) {
            if (e.getCause() instanceof McpRoleRefusedException) {
                record(method, parameters, 403);
            }
            throw e;
        }
    }

    /**
     * Every outcome is recorded, a refusal of an anonymous caller included. When
     * authentication is on, an unauthenticated request never reaches a tool (the
     * HTTP policy on {@code /mcp} answers 401 first), so the only anonymous callers
     * here are those of a deployment that runs without authentication — where an
     * anonymous caller can also succeed, and its refused attempt to mutate (a HITL
     * decision refused by the kill-switch, say) is exactly what the ledger is for.
     * Skipping it would let any refusal pass unrecorded.
     */
    private void record(Method method, Object[] parameters, int status) {
        // The call's change context links the record to the configuration versions it
        // wrote, which carry the same changesetId, and signs their note.
        ChangeContext change = ConfigChangeContext.bound();
        recorder.recordToolCall(toolName(method), subjectOf(method, parameters), targetsOf(method, parameters),
                method.getDeclaringClass().getSimpleName().replaceAll("_.*", "") + "#" + method.getName(), status,
                change != null ? change.changesetId() : null, change != null ? change.note() : null);
    }

    private static List<String> targetsOf(Method method, Object[] parameters) {
        McpAudited audited = method.getAnnotation(McpAudited.class);
        List<String> targets = new ArrayList<>();
        if (audited == null || parameters == null) {
            return targets;
        }
        for (int index : audited.target()) {
            if (index >= 0 && index < parameters.length && parameters[index] instanceof String id) {
                targets.add(id);
            }
        }
        return targets;
    }

    /**
     * The tool's name as the client calls it: {@code @Tool(name)}, else the method
     * name.
     */
    static String toolName(Method method) {
        Tool tool = method.getAnnotation(Tool.class);
        return tool != null && !tool.name().isBlank() && !Tool.ELEMENT_NAME.equals(tool.name()) ? tool.name() : method.getName();
    }

    private static String subjectOf(Method method, Object[] parameters) {
        McpAudited audited = method.getAnnotation(McpAudited.class);
        if (audited == null || audited.subject() < 0 || parameters == null || audited.subject() >= parameters.length) {
            return null;
        }
        return parameters[audited.subject()] instanceof String subject ? subject : null;
    }

    /** The HTTP status an error payload stands for, from its {@code errorCode}. */
    static int statusOf(String errorPayload) {
        String code = errorCode(errorPayload);
        if (code == null) {
            return 400;
        }
        return switch (code) {
            // AGENT_ORIGINATED: the status REST answers for the same refusal
            case "FORBIDDEN", "AGENT_ORIGINATED" -> 403;
            case "NOT_FOUND" -> 404;
            case "CONFLICT", "ALREADY_DECIDED", "STALE" -> 409;
            case "TOO_MANY_PENDING" -> 429;
            case "APPLY_FAILED" -> 500;
            case "BAD_REQUEST" -> 400;
            case "UNAVAILABLE" -> 503;
            case "TIMEOUT" -> 504;
            case "INTERNAL" -> 500;
            default -> 400; // WRONG_STATE, DISABLED, PLAN_CHANGED, ... : the caller's request was refused
        };
    }

    private static String errorCode(String payload) {
        if (payload == null) {
            return null;
        }
        int key = payload.indexOf("\"errorCode\":\"");
        if (key < 0) {
            return null;
        }
        int start = key + "\"errorCode\":\"".length();
        int end = payload.indexOf('"', start);
        return end < 0 ? null : payload.substring(start, end);
    }
}
