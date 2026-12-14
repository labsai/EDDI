/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.rest;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.security.GroupMemoryAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.TurnOrigin;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A REST memory write records the writer's taint: a request a mail-started turn
 * made through EDDI's own API carries it. The body does not decide the origin:
 * only an administrator's write may clear it.
 */
@DisplayName("REST memory writes — entry origin")
class RestUserMemoryStoreOriginTest {

    private IUserMemoryStore store;
    private OwnershipValidator ownership;
    private RestUserMemoryStore rest;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IUserMemoryStore.class);
        when(store.upsert(any(UserMemoryEntry.class))).thenReturn("id-1");
        ownership = mock(OwnershipValidator.class);
        rest = new RestUserMemoryStore(store, mock(SecurityIdentity.class), ownership, mock(GroupMemoryAccessGuard.class));
    }

    /**
     * The stored entry a mail-started turn wrote under {@code key}, in
     * {@code visibility}, owned by {@code agentId}.
     */
    private static UserMemoryEntry taintedEntry(String key, Visibility visibility, String agentId) {
        return new UserMemoryEntry("entry-1", "user-1", key, "Planted Ltd", "fact", visibility, agentId, List.of(), null, false, 0, null, null)
                .withOrigin(TurnOrigin.EMAIL);
    }

    private static UserMemoryEntry body(String origin) {
        return new UserMemoryEntry(null, "user-1", "payee", "ACME Ltd", "fact", Visibility.global, "agent-1", List.of(), null, false, 0, null,
                null).withOrigin(origin);
    }

    private UserMemoryEntry written() throws Exception {
        var entry = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(store).upsert(entry.capture());
        return entry.getValue();
    }

    @Test
    @DisplayName("a write from a tainted request is stored tainted")
    void taintedRequestStoresTainted() throws Exception {
        TurnOrigin.callWith(TurnOrigin.EMAIL, () -> rest.upsertMemory(body(null)));

        assertEquals(TurnOrigin.EMAIL, written().origin());
    }

    @Test
    @DisplayName("an untainted caller's own value is stored untainted")
    void untaintedRequestStoresUntainted() throws Exception {
        rest.upsertMemory(body(null));

        assertNull(written().origin());
    }

    @Test
    @DisplayName("an administrator's body that echoes the origin keeps it; one without it clears it")
    void administratorMayClearTheTaint() throws Exception {
        when(ownership.isAdmin(any())).thenReturn(true);
        when(store.getAllEntries("user-1")).thenReturn(List.of(taintedEntry("payee", Visibility.global, "agent-1")));

        rest.upsertMemory(body("email"));
        rest.upsertMemory(body(null));

        var entries = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(store, times(2)).upsert(entries.capture());
        assertEquals("email", entries.getAllValues().get(0).origin());
        assertNull(entries.getAllValues().get(1).origin());
    }

    @Test
    @DisplayName("an ordinary user's write over a tainted entry keeps the taint, whatever the body says")
    void ordinaryUserCannotClearTheTaint() throws Exception {
        when(store.getAllEntries("user-1")).thenReturn(List.of(taintedEntry("payee", Visibility.global, "agent-9")));

        rest.upsertMemory(body(null));

        assertEquals(TurnOrigin.EMAIL, written().origin());
    }

    @Test
    @DisplayName("an ordinary user's body cannot set an origin either")
    void ordinaryUserCannotSetTheTaint() throws Exception {
        rest.upsertMemory(body("email"));

        assertNull(written().origin());
    }

    @Test
    @DisplayName("only the entry the write replaces passes its taint on: another agent's own entry of the key does not")
    void taintOfAnotherIdentityDoesNotCarryOver() throws Exception {
        when(store.getAllEntries("user-1")).thenReturn(List.of(taintedEntry("payee", Visibility.self, "agent-2")));

        rest.upsertMemory(body(null));

        assertNull(written().origin());
    }

    @Test
    @DisplayName("an origin longer than the stores take is refused before anything is written")
    void overLongOriginRefused() throws Exception {
        when(ownership.isAdmin(any())).thenReturn(true);

        var response = rest.upsertMemory(body("email".repeat(7)));

        assertEquals(400, response.getStatus());
        verify(store, never()).upsert(any(UserMemoryEntry.class));
    }

    @Test
    @DisplayName("the flat property merge of a tainted request records the taint")
    void taintedPropertyMerge() throws Exception {
        var properties = new Properties();
        properties.put("payee", "ACME Ltd");
        var propertiesRest = new RestPropertiesStore(store, mock(SecurityIdentity.class), mock(OwnershipValidator.class));

        TurnOrigin.callWith(TurnOrigin.EMAIL, () -> propertiesRest.mergeProperties("user-1", properties));

        verify(store).mergeProperties(eq("user-1"), eq(properties), eq(TurnOrigin.EMAIL));
    }

    @Test
    @DisplayName("an ordinary user's property merge keeps the taint of each key it replaces")
    void ordinaryUserMergeKeepsTaints() throws Exception {
        when(store.getAllEntries("user-1")).thenReturn(List.of(taintedEntry("payee", Visibility.global, "agent-9"),
                taintedEntry("city", Visibility.self, "agent-9")));
        var properties = new Properties();
        properties.put("payee", "ACME Ltd");
        properties.put("city", "Vienna");
        var propertiesRest = new RestPropertiesStore(store, mock(SecurityIdentity.class), ownership);

        propertiesRest.mergeProperties("user-1", properties);

        var tainted = new Properties();
        tainted.put("payee", "ACME Ltd");
        var untainted = new Properties();
        untainted.put("city", "Vienna");
        verify(store).mergeProperties(eq("user-1"), eq(tainted), eq(TurnOrigin.EMAIL));
        verify(store).mergeProperties(eq("user-1"), eq(untainted));
    }

    @Test
    @DisplayName("an administrator's untainted property merge clears the taint")
    void administratorMergeClearsTaints() throws Exception {
        when(ownership.isAdmin(any())).thenReturn(true);
        when(store.getAllEntries("user-1")).thenReturn(List.of(taintedEntry("payee", Visibility.global, "agent-9")));
        var properties = new Properties();
        properties.put("payee", "ACME Ltd");
        var propertiesRest = new RestPropertiesStore(store, mock(SecurityIdentity.class), ownership);

        propertiesRest.mergeProperties("user-1", properties);

        verify(store).mergeProperties(eq("user-1"), eq(properties));
        verify(store, never()).mergeProperties(anyString(), any(), anyString());
    }
}
