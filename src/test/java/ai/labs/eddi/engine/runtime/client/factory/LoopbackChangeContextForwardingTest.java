/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.client.factory;

import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.changes.ChangeContextCodec;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("LoopbackCallerAuthFilter: forwarding the change context")
class LoopbackChangeContextForwardingTest {

    private static final ChangeContext MCP = new ChangeContext("alice", ChangeOrigin.MCP, null, "update_resource", "why", "cs-1", null, null);

    private static ClientRequestContext requestWith(MultivaluedMap<String, Object> headers) {
        ClientRequestContext context = mock(ClientRequestContext.class);
        when(context.getHeaders()).thenReturn(headers);
        return context;
    }

    @Test
    void theContextInEffectIsForwardedSignedEvenWhenAnAuthorizationHeaderIsSet() {
        ConfigChangeContext changes = mock(ConfigChangeContext.class);
        when(changes.current()).thenReturn(MCP);
        ChangeContextCodec codec = new ChangeContextCodec();
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        headers.putSingle(HttpHeaders.AUTHORIZATION, "Bearer explicit");

        new LoopbackCallerAuthFilter(mock(CallerIdentityContext.class), changes, codec).filter(requestWith(headers));

        String forwarded = (String) headers.getFirst(ChangeContextCodec.HEADER);
        assertEquals(Optional.of(MCP), codec.decode(forwarded), "the inner request of this process can verify it");
        assertEquals("Bearer explicit", headers.getFirst(HttpHeaders.AUTHORIZATION));
    }

    @Test
    void nothingIsForwardedWithoutAContext() {
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();

        new LoopbackCallerAuthFilter(mock(CallerIdentityContext.class), mock(ConfigChangeContext.class), new ChangeContextCodec())
                .filter(requestWith(headers));

        assertFalse(headers.containsKey(ChangeContextCodec.HEADER));
    }

    @Test
    void aFailingContextLookupNeverFailsTheCall() {
        ConfigChangeContext changes = mock(ConfigChangeContext.class);
        when(changes.current()).thenThrow(new IllegalStateException("no context"));
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();

        new LoopbackCallerAuthFilter(mock(CallerIdentityContext.class), changes, new ChangeContextCodec()).filter(requestWith(headers));

        assertFalse(headers.containsKey(ChangeContextCodec.HEADER));
    }
}
