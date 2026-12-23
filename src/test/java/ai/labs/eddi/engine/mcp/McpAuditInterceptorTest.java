/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import java.util.concurrent.atomic.AtomicReference;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.engine.audit.rest.AdminActionRecorder;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolCallException;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.UnauthorizedException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.interceptor.InvocationContext;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.NotFoundException;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("McpAuditInterceptor")
class McpAuditInterceptorTest {

    /** A stand-in for a tool class. */
    static class Fixture {
        @Tool(name = "erase_things", description = "x")
        @McpAudited(subject = 1, target = {0, 2})
        public String erase(String groupId, String userId, String itemId) {
            return "ok";
        }

        @Tool(description = "x")
        @McpAudited
        public String unnamed() {
            return "ok";
        }

        @Tool(description = "x")
        public String notMarked() {
            return "ok";
        }
    }

    private AdminActionRecorder recorder;
    private McpAuditInterceptor interceptor;

    @BeforeEach
    void setUp() {
        recorder = mock(AdminActionRecorder.class);
        interceptor = new McpAuditInterceptor();
        interceptor.recorder = recorder;
    }

    private InvocationContext context(String method, Object... parameters) throws Exception {
        Method target = Fixture.class.getMethod(method,
                method.equals("erase") ? new Class<?>[]{String.class, String.class, String.class} : new Class<?>[0]);
        InvocationContext context = mock(InvocationContext.class);
        when(context.getMethod()).thenReturn(target);
        when(context.getParameters()).thenReturn(parameters);
        return context;
    }

    @Test
    @DisplayName("a successful call is recorded as 200 with the tool, the target ids, the subject and the Class#method")
    void success() throws Exception {
        var context = context("erase", "group-9", "user-1", "item-3");
        when(context.proceed()).thenReturn("{\"status\":\"deleted\"}");

        assertEquals("{\"status\":\"deleted\"}", interceptor.audit(context));

        verify(recorder).recordToolCall(eq("erase_things"), eq("user-1"), eq(List.of("group-9", "item-3")), eq("Fixture#erase"), eq(200), any(),
                any());
    }

    @Test
    @DisplayName("the call runs with origin MCP and the tool as via, and the binding is gone afterwards")
    void theCallIsBoundAsAnMcpChange() throws Exception {
        ConfigChangeContext changes = mock(ConfigChangeContext.class);
        ChangeContext mcp = new ChangeContext("alice", ChangeOrigin.MCP, null, "erase_things", "why", "cs", null, null);
        when(changes.derive(ChangeOrigin.MCP, "erase_things")).thenReturn(mcp);
        interceptor.changeContext = changes;
        var context = context("erase", "group-9", "user-1", "item-3");
        AtomicReference<ChangeContext> seen = new AtomicReference<>();
        when(context.proceed()).thenAnswer(invocation -> {
            seen.set(ConfigChangeContext.bound());
            return "ok";
        });

        interceptor.audit(context);

        assertEquals(mcp, seen.get());
        assertNull(ConfigChangeContext.bound(), "restored in a finally");
        // The record links to the versions the call wrote and signs their note.
        verify(recorder).recordToolCall(eq("erase_things"), eq("user-1"), eq(List.of("group-9", "item-3")), eq("Fixture#erase"), eq(200),
                eq("cs"), eq("why"));
    }

    @Test
    @DisplayName("a nested call keeps the outer tool's binding")
    void aNestedCallKeepsTheOuterBinding() throws Exception {
        ConfigChangeContext changes = mock(ConfigChangeContext.class);
        interceptor.changeContext = changes;
        ChangeContext outer = new ChangeContext("bob", ChangeOrigin.MCP, null, "apply_agent_changes", null, "cs", null, null);
        var context = context("erase", "group-9", "user-1", "item-3");
        AtomicReference<ChangeContext> seen = new AtomicReference<>();
        when(context.proceed()).thenAnswer(invocation -> {
            seen.set(ConfigChangeContext.bound());
            return "ok";
        });

        ConfigChangeContext.with(outer, () -> interceptor.audit(context));

        assertEquals(outer, seen.get());
        verify(changes, never()).derive(any(), any());
    }

    @Test
    @DisplayName("a tool without an explicit name is recorded under its method name, with no subject and no target")
    void unnamedTool() throws Exception {
        var context = context("unnamed");
        when(context.proceed()).thenReturn("ok");

        interceptor.audit(context);

        verify(recorder).recordToolCall(eq("unnamed"), isNull(), eq(List.of()), anyString(), eq(200), any(), any());
    }

    @Test
    @DisplayName("a method without the marker is not recorded")
    void unmarkedMethodIsSkipped() throws Exception {
        var context = context("notMarked");
        when(context.proceed()).thenReturn("ok");

        assertEquals("ok", interceptor.audit(context));

        // Not never().recordToolCall(anyString(), anyString(), …): an unmarked method
        // has no subject, so a wrong record would pass null there, which anyString()
        // never matches — that assertion could not fail.
        verifyNoInteractions(recorder);
    }

    @Test
    @DisplayName("a store's 404 or 409 that a tool answers through toolFailure is recorded as 404 or 409, another 4xx as 400")
    void toolFailureOfAClientErrorIsRecordedWithItsStatus() throws Exception {
        Logger log = Logger.getLogger(McpAuditInterceptorTest.class);
        var context = context("erase", "g", "user-1", "i");
        when(context.proceed()).thenReturn(McpToolUtils.toolFailure(log, "erase_things", "Failed", new NotFoundException("gone")),
                McpToolUtils.toolFailure(log, "erase_things", new ClientErrorException("stale", 409)),
                McpToolUtils.toolFailure(log, "erase_things", "Failed", new ClientErrorException("bad shape", 422)));

        interceptor.audit(context);
        interceptor.audit(context);
        interceptor.audit(context);

        verify(recorder).recordToolCall(anyString(), anyString(), anyList(), anyString(), eq(404), any(), any());
        verify(recorder).recordToolCall(anyString(), anyString(), anyList(), anyString(), eq(409), any(), any());
        verify(recorder).recordToolCall(anyString(), anyString(), anyList(), anyString(), eq(400), any(), any());
    }

    @Test
    @DisplayName("an error payload is recorded with the status its error code stands for")
    void errorPayload() throws Exception {
        var context = context("erase", "g", "user-1", "i");
        when(context.proceed()).thenReturn(McpToolUtils.errorJson("nope", "FORBIDDEN", null));

        interceptor.audit(context);

        verify(recorder).recordToolCall(anyString(), anyString(), anyList(), anyString(), eq(403), any(), any());
    }

    @Test
    @DisplayName("the ToolCallException the error interceptor makes of a failure is recorded and rethrown")
    void toolCallException() throws Exception {
        var context = context("erase", "g", "user-1", "i");
        when(context.proceed()).thenThrow(new ToolCallException(McpToolUtils.errorJson("gone", "NOT_FOUND", null)));

        assertThrows(ToolCallException.class, () -> interceptor.audit(context));

        verify(recorder).recordToolCall(anyString(), anyString(), anyList(), anyString(), eq(404), any(), any());
    }

    @Test
    @DisplayName("a plain error is 400, a refused request with another code 400, INTERNAL and a thrown exception 500; all rethrown or returned")
    void otherOutcomes() throws Exception {
        var plain = context("erase", "g", "u", "i");
        when(plain.proceed()).thenReturn(McpToolUtils.errorJson("userId is required"));
        interceptor.audit(plain);
        verify(recorder).recordToolCall(anyString(), anyString(), anyList(), anyString(), eq(400), any(), any());

        var disabled = context("erase", "g", "u", "i");
        when(disabled.proceed()).thenReturn(McpToolUtils.errorJson("off", "DISABLED", null));
        interceptor.audit(disabled);

        var broken = context("erase", "g", "u", "i");
        when(broken.proceed()).thenThrow(new IllegalStateException("boom"));
        assertThrows(IllegalStateException.class, () -> interceptor.audit(broken));
        verify(recorder).recordToolCall(anyString(), anyString(), anyList(), anyString(), eq(500), any(), any());
    }

    @Test
    @DisplayName("every refusal is recorded — a thrown role refusal and a FORBIDDEN result alike, whoever the caller is "
            + "(an anonymous caller exists only where authentication is off, and there it can also succeed)")
    void everyRefusalIsRecorded() throws Exception {
        var thrown = context("erase", "g", "u", "i");
        when(thrown.proceed()).thenThrow(new ForbiddenException("no"));
        assertThrows(ForbiddenException.class, () -> interceptor.audit(thrown));

        var returned = context("erase", "g", "u", "i");
        when(returned.proceed()).thenReturn(McpToolUtils.errorJson("no", "FORBIDDEN", null));
        interceptor.audit(returned);

        verify(recorder, times(2)).recordToolCall(anyString(), anyString(), anyList(), anyString(), eq(403), any(), any());

        var unauthenticated = context("erase", "g", "u", "i");
        when(unauthenticated.proceed()).thenThrow(new UnauthorizedException());
        assertThrows(UnauthorizedException.class, () -> interceptor.audit(unauthenticated));
        verify(recorder).recordToolCall(anyString(), anyString(), anyList(), anyString(), eq(401), any(), any());
    }

    /**
     * The REST-backed tools of {@link McpAdminTools} — the real methods, so a tool
     * that loses its marker fails here, not only in the coverage test.
     */
    private static List<Method> restBackedTools() {
        List<Method> tools = Arrays.stream(McpAdminTools.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Tool.class) && m.isAnnotationPresent(McpAudited.class)
                        && m.getAnnotation(McpAudited.class).refusalsOnly())
                .toList();
        assertTrue(tools.stream().anyMatch(m -> "create_agent".equals(McpAuditInterceptor.toolName(m))), "create_agent is REST-backed");
        return tools;
    }

    private static InvocationContext toolContext(Method method) {
        Object[] parameters = new Object[method.getParameterCount()];
        for (int i = 0; i < parameters.length; i++) {
            parameters[i] = method.getParameterTypes()[i] == String.class ? "arg-" + i : null;
        }
        InvocationContext context = mock(InvocationContext.class);
        when(context.getMethod()).thenReturn(method);
        when(context.getParameters()).thenReturn(parameters);
        return context;
    }

    /**
     * The refusal exactly as it reaches this interceptor: thrown by the real role
     * gate, turned into a {@link ToolCallException} by the real error interceptor.
     */
    private static ToolCallException roleRefusal() {
        SecurityIdentity anonymous = mock(SecurityIdentity.class);
        when(anonymous.isAnonymous()).thenReturn(true);
        InvocationContext inner = mock(InvocationContext.class);
        try {
            when(inner.getMethod()).thenReturn(McpAdminTools.class.getMethod("createAgent", String.class, String.class, String.class));
            when(inner.proceed()).thenAnswer(invocation -> {
                McpToolUtils.requireAnyRole(anonymous, true, McpToolTiers.of("create_agent"));
                return "unreachable";
            });
            new McpErrorResultInterceptor().toToolError(inner);
        } catch (ToolCallException e) {
            return e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("the role gate did not refuse");
    }

    @Test
    @DisplayName("a REST-backed tool refused by its own role gate is recorded as 403 — the REST filter never sees that call")
    void restBackedRoleRefusalIsRecorded() throws Exception {
        for (Method method : restBackedTools()) {
            var context = toolContext(method);
            ToolCallException refusal = roleRefusal();
            when(context.proceed()).thenThrow(refusal);

            assertSame(refusal, assertThrows(ToolCallException.class, () -> interceptor.audit(context)));

            McpAudited marker = method.getAnnotation(McpAudited.class);
            List<String> targets = Arrays.stream(marker.target()).mapToObj(i -> "arg-" + i).toList();
            verify(recorder).recordToolCall(eq(McpAuditInterceptor.toolName(method)), isNull(), eq(targets),
                    eq("McpAdminTools#" + method.getName()), eq(403), any(), any());
        }
    }

    @Test
    @DisplayName("a REST-backed tool that gets past its role gate is not recorded here: success, a REST refusal and a failure are the filter's")
    void restBackedCallThatReachesRestIsNotRecorded() throws Exception {
        for (Method method : restBackedTools()) {
            var success = toolContext(method);
            when(success.proceed()).thenReturn("{\"status\":\"created\"}");
            assertEquals("{\"status\":\"created\"}", interceptor.audit(success));

            // A FORBIDDEN code alone is not the role gate: a refusal further in can carry
            // it.
            var refusedFurtherIn = toolContext(method);
            when(refusedFurtherIn.proceed()).thenThrow(new ToolCallException(McpToolUtils.errorJson("no", "FORBIDDEN", null)));
            assertThrows(ToolCallException.class, () -> interceptor.audit(refusedFurtherIn));

            var restFailure = toolContext(method);
            when(restFailure.proceed()).thenThrow(new ToolCallException(McpToolUtils.errorJson("gone", "NOT_FOUND", null)));
            assertThrows(ToolCallException.class, () -> interceptor.audit(restFailure));

            var broken = toolContext(method);
            when(broken.proceed()).thenThrow(new IllegalStateException("boom"));
            assertThrows(IllegalStateException.class, () -> interceptor.audit(broken));
        }
        verifyNoInteractions(recorder);
    }

    @Test
    @DisplayName("statusOf maps the error codes the tools emit")
    void statusMapping() {
        assertEquals(409, McpAuditInterceptor.statusOf(McpToolUtils.errorJson("m", "CONFLICT", null)));
        assertEquals(500, McpAuditInterceptor.statusOf(McpToolUtils.errorJson("m", "INTERNAL", null)));
        assertEquals(400, McpAuditInterceptor.statusOf(McpToolUtils.errorJson("m", "WRONG_STATE", null)));
        assertEquals(400, McpAuditInterceptor.statusOf(McpToolUtils.errorJson("m")));
        assertEquals(429, McpAuditInterceptor.statusOf(McpToolUtils.errorJson("m", "TOO_MANY_PENDING", null)));
        assertEquals(409, McpAuditInterceptor.statusOf(McpToolUtils.errorJson("m", "STALE", null)));
        assertEquals(403, McpAuditInterceptor.statusOf(McpToolUtils.errorJson("m", "AGENT_ORIGINATED", null)));
    }

    @Test
    @DisplayName("a message that quotes an errorCode does not decide the status: only the payload's own member does")
    void quotedErrorCodeInMessage() {
        assertEquals(400, McpAuditInterceptor.statusOf(McpToolUtils.errorJson("x \"errorCode\":\"INTERNAL\" y")));
    }
}
