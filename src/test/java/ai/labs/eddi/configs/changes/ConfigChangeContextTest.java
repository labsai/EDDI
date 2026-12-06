/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.Principal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("ConfigChangeContext")
class ConfigChangeContextTest {

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> instance(T value) {
        Instance<T> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(value != null);
        when(instance.get()).thenReturn(value);
        return instance;
    }

    private static ConfigChangeContext context(SecurityIdentity identity, CallerIdentityContext callers) {
        return new ConfigChangeContext(instance((CurrentVertxRequest) null), instance(identity), instance(callers));
    }

    private static SecurityIdentity identity(String name) {
        SecurityIdentity identity = mock(SecurityIdentity.class);
        when(identity.isAnonymous()).thenReturn(name == null);
        if (name != null) {
            Principal principal = () -> name;
            when(identity.getPrincipal()).thenReturn(principal);
        }
        return identity;
    }

    @Test
    void deriveKeepsTheContextInEffectAndReplacesOriginAndVia() {
        ChangeContext api = new ChangeContext("alice", ChangeOrigin.API, "manager", null, "why", "cs-1", 2, true);

        ChangeContext derived = ConfigChangeContext.supply(api, () -> context(null, null).derive(ChangeOrigin.CASCADE, "cascade"));

        assertEquals(new ChangeContext("alice", ChangeOrigin.CASCADE, "manager", "cascade", "why", "cs-1", null, null), derived,
                "restoredFrom names the addressed resource's version, not the derived writes'");
    }

    @Test
    void withNothingInEffectTheActorIsThePrincipalTheBoundCallerOrSystem() {
        assertEquals("alice", context(identity("alice"), null).derive(ChangeOrigin.MCP, "t").actor());

        CallerIdentityContext callers = mock(CallerIdentityContext.class);
        when(callers.current()).thenReturn(new CallerIdentity("tok", "bob", null));
        assertEquals("bob", context(null, callers).derive(ChangeOrigin.MCP, "t").actor());

        assertEquals(ChangeContext.SYSTEM_ACTOR, context(null, null).derive(ChangeOrigin.MCP, "t").actor());
        assertNotNull(context(null, null).derive(ChangeOrigin.MCP, "t").changesetId());
    }

    @Test
    void anAnonymousRequestIsRecordedAsAnonymousNotSystem() {
        assertEquals(ChangeContext.ANONYMOUS_ACTOR, context(identity(null), null).derive(ChangeOrigin.MCP, "update_resource").actor());
    }

    @Test
    void aBindingIsRestoredAfterTheWork() throws Exception {
        ChangeContext outer = ChangeContext.system("outer", null);
        ChangeContext inner = ChangeContext.system("inner", null);

        ConfigChangeContext.run(outer, () -> {
            assertEquals(inner, ConfigChangeContext.supply(inner, ConfigChangeContext::bound));
            assertEquals(outer, ConfigChangeContext.bound());
        });

        assertNull(ConfigChangeContext.bound());
        assertEquals("x", ConfigChangeContext.with(inner, () -> "x"));
        assertNull(ConfigChangeContext.bound());
    }
}
