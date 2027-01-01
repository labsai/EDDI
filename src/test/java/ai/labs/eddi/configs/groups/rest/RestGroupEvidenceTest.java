/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.rest;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IRestGroupEvidence.ClaimStatusRequest;
import ai.labs.eddi.configs.groups.InMemoryEvidenceSheetStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.groups.evidence.EvidenceService;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.SourceInput;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class RestGroupEvidenceTest {

    private InMemoryEvidenceSheetStore store;
    private ResourceAccessGuard guard;
    private EvidenceService service;
    private RestGroupEvidence rest;
    private String sheetId;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryEvidenceSheetStore();
        var groupStore = mock(IAgentGroupStore.class);
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(groupStore.getCurrentResourceId(anyString())).thenReturn(resourceId);
        guard = mock(ResourceAccessGuard.class);
        service = new EvidenceService(store, groupStore, mock(TeamHandoffService.class), new SimpleMeterRegistry());
        rest = new RestGroupEvidence(service, groupStore, guard);
        sheetId = service.create("owner", "Budget", "u").value().getId();
        service.addClaim("owner", sheetId, "3.2 %", null,
                List.of(new SourceInput("https://example.org", null, null, "PRIMARY", null, null)), null);
    }

    @Test
    void readsNeedViewAndWritesNeedEdit() {
        assertEquals(200, rest.listSheets("owner").getStatus());
        assertEquals(200, rest.readSheet("owner", sheetId).getStatus());
        verify(guard, times(2)).requireAccess("owner", AccessLevel.VIEW, "group");

        doThrow(new ForbiddenException("no")).when(guard).requireAccess("owner", AccessLevel.EDIT, "group");
        assertThrows(ForbiddenException.class, () -> rest.deleteSheet("owner", sheetId));
        assertThrows(ForbiddenException.class,
                () -> rest.setClaimStatus("owner", sheetId, "c1", new ClaimStatusRequest("RETRACTED", null, null)));
    }

    @Test
    void theListReadsOnlyTheGroupsOwnSheets() throws Exception {
        var groupStore = mock(IAgentGroupStore.class);
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(groupStore.getCurrentResourceId("owner")).thenReturn(resourceId);
        var shared = new EvidenceService(store, groupStore, mock(TeamHandoffService.class), new SimpleMeterRegistry());
        var response = new RestGroupEvidence(shared, groupStore, guard).listSheets("owner");

        assertEquals(1, ((List<?>) response.getEntity()).size());
        // only the existence check: the group's readFrom, and with it the sheets
        // other teams share, is not looked up
        verify(groupStore).getCurrentResourceId("owner");
        verifyNoMoreInteractions(groupStore);
    }

    @Test
    void anotherGroupsSheetIsNotFound() {
        assertEquals(404, rest.readSheet("other", sheetId).getStatus());
        assertEquals(404, rest.deleteSheet("other", sheetId).getStatus());
        assertEquals(404, rest.setClaimStatus("other", sheetId, "c1", new ClaimStatusRequest("RETRACTED", null, null)).getStatus());
    }

    @Test
    void statusAndDelete() {
        assertEquals(400, rest.setClaimStatus("owner", sheetId, "c1", new ClaimStatusRequest(null, null, null)).getStatus());
        assertEquals(400, rest.setClaimStatus("owner", sheetId, "c1", new ClaimStatusRequest("MAYBE", null, null)).getStatus());
        assertEquals(409, rest.setClaimStatus("owner", sheetId, "c1", new ClaimStatusRequest("DISPUTED", null, 1L)).getStatus());
        assertEquals(200, rest.setClaimStatus("owner", sheetId, "c1", new ClaimStatusRequest("DISPUTED", "check", 2L)).getStatus());
        assertEquals(204, rest.deleteSheet("owner", sheetId).getStatus());
        assertEquals(404, rest.readSheet("owner", sheetId).getStatus());
    }
}
