/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The {@link ChannelApplicationProof} hook of
 * {@link ChannelConnectionCredentials#validateForSave}: run for its own type
 * only, after the use check, with the connection's credential.
 */
@SuppressWarnings("unchecked")
@DisplayName("ChannelConnectionCredentials — application proofs")
class ChannelApplicationProofHookTest {

    private ConnectionResolver resolver;
    private ResourceAccessGuard accessGuard;
    private SimpleMeterRegistry meters;
    private final List<String> calls = new ArrayList<>();
    private List<String> proofErrors = List.of();
    private RuntimeException proofFailure;

    private final ChannelApplicationProof proof = new ChannelApplicationProof() {
        @Override
        public String channelType() {
            return "fakechat";
        }

        @Override
        public List<String> prove(Map<String, String> platformConfig, Function<URI, ResolvedCredential> credential) {
            calls.add(credential.apply(FakeChatChannelType.ORIGIN).headerValue());
            if (proofFailure != null) {
                throw proofFailure;
            }
            return proofErrors;
        }
    };

    private ChannelConnectionCredentials credentials;

    @BeforeEach
    void setUp() throws Exception {
        resolver = mock(ConnectionResolver.class);
        Instance<ConnectionResolver> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(resolver);
        when(resolver.resolveService("${connection:bot}", FakeChatChannelType.ORIGIN, Set.of(AuthType.OAUTH2_CLIENT_CREDENTIALS)))
                .thenReturn(new ResolvedCredential("Authorization", "Bot t"));
        IConnectionStore connectionStore = mock(IConnectionStore.class);
        when(connectionStore.idOfName(anyString(), anyString())).thenReturn("aabbccddeeff00112233aabb");
        accessGuard = mock(ResourceAccessGuard.class);
        meters = new SimpleMeterRegistry();
        var registry = new ChannelTypeRegistry(List.of(new FakeChatChannelType()), meters);
        Instance<ChannelApplicationProof> proofs = mock(Instance.class);
        when(proofs.iterator()).thenAnswer(ignored -> List.of(proof).iterator());
        credentials = new ChannelConnectionCredentials(instance, registry, connectionStore, accessGuard, proofs);
    }

    private double rejected(String reason) {
        var counter = meters.find("eddi_channel_config_rejected_total").tags("type", "fakechat", "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("a passing proof saves, and it was given the connection's credential")
    void passingProof() {
        assertEquals(List.of(), credentials.validateForSave(new FakeChatChannelType(), Map.of("connection", "bot")));
        assertEquals(List.of("Bot t"), calls);
    }

    @Test
    void failingProofRefusesTheSave() {
        proofErrors = List.of("not yours");
        assertEquals(List.of("not yours"), credentials.validateForSave(new FakeChatChannelType(), Map.of("connection", "bot")));
        assertEquals(1, rejected("application_not_proven"));
    }

    @Test
    @DisplayName("a proof that throws refuses the save instead of passing it")
    void throwingProofRefuses() {
        proofFailure = new IllegalStateException("boom");
        var errors = credentials.validateForSave(new FakeChatChannelType(), Map.of("connection", "bot"));
        assertEquals(1, errors.size());
        assertTrue(errors.getFirst().contains("could not be verified"));
        proofFailure = new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, "not allowed");
        assertTrue(credentials.validateForSave(new FakeChatChannelType(), Map.of("connection", "bot")).getFirst().contains("not allowed"));
    }

    @Test
    @DisplayName("the proof never runs for a caller who may not use the connection")
    void neverRunsWithoutUseAccess() {
        doThrow(new ForbiddenException("no")).when(accessGuard).requireUseAccess("aabbccddeeff00112233aabb", "connection");
        credentials.validateForSave(new FakeChatChannelType(), Map.of("connection", "bot"));
        assertEquals(List.of(), calls);
        verify(accessGuard).requireUseAccess("aabbccddeeff00112233aabb", "connection");
    }

    @Test
    @DisplayName("a proof of another type is not run")
    void otherTypesProofIsSkipped() {
        var other = new FakeChatChannelType() {
            @Override
            public String id() {
                return "otherchat";
            }
        };
        assertEquals(List.of(), credentials.validateForSave(other, Map.of("connection", "bot")));
        assertEquals(List.of(), calls);
    }
}
