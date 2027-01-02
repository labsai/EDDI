/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.groups.evidence;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.InMemoryEvidenceSheetStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.EvidenceConfig;
import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.configs.groups.model.EvidenceSheet.ClaimStatus;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.Actor;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.ClaimPatch;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.SourceInput;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.Status;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffRequest;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffResult;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EvidenceServiceTest {

    private static final String OWNER = "research";
    private static final String READER = "newsroom";

    private InMemoryEvidenceSheetStore store;
    private IAgentGroupStore groupStore;
    private TeamHandoffService handoffs;
    private SimpleMeterRegistry meters;
    private EvidenceService service;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryEvidenceSheetStore();
        groupStore = mock(IAgentGroupStore.class);
        handoffs = mock(TeamHandoffService.class);
        meters = new SimpleMeterRegistry();
        service = new EvidenceService(store, groupStore, handoffs, meters);
        when(handoffs.file(any())).thenReturn(HandoffResult.of(HandoffResult.Outcome.FILED, "filed"));
        group(OWNER, List.of(READER), List.of());
        group(READER, List.of(), List.of(OWNER));
    }

    private void group(String id, List<String> sharedWith, List<String> readFrom) throws Exception {
        var config = new AgentGroupConfiguration();
        config.setEvidenceConfig(new EvidenceConfig(true, sharedWith, readFrom));
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getVersion()).thenReturn(1);
        when(groupStore.getCurrentResourceId(id)).thenReturn(resourceId);
        when(groupStore.read(id, 1)).thenReturn(config);
    }

    private static SourceInput source() {
        return new SourceInput("https://example.org/budget", null, "Ministry", "primary", "2026-12-28", "3.2 %");
    }

    private String sheet() {
        return service.create(OWNER, "Budget", "user-1").value().getId();
    }

    private String sheetWithClaim() {
        String id = sheet();
        assertEquals(Status.OK, service.addClaim(OWNER, id, "Deficit 3.2 %", null, List.of(source()), null).status());
        return id;
    }

    private EvidenceSheet stored(String id) throws Exception {
        return store.read(id);
    }

    @Test
    void aClaimGetsAnEngineIdAndUnknownFetchFields() throws Exception {
        String id = sheetWithClaim();
        var claim = stored(id).getClaims().getFirst();
        assertEquals("c1", claim.id());
        assertEquals(ClaimStatus.UNVERIFIED, claim.status());
        assertNull(claim.sources().getFirst().fetched());
        assertNull(claim.sources().getFirst().retrievedAt());
        assertEquals("user-1", stored(id).getCreatedBy());
    }

    @Test
    void aSheetOfADeletedGroupIsNotKeptAndNotWritten() throws Exception {
        String id = sheetWithClaim();
        when(groupStore.getCurrentResourceId(OWNER)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        assertEquals(Status.NOT_FOUND, service.create(OWNER, "Late", "user-1").status());
        assertEquals(1, store.listByOwnerGroupId(OWNER).size());
        assertEquals(Status.NOT_FOUND, service.addClaim(OWNER, id, "late", null, List.of(source()), null).status());
        assertEquals(1, stored(id).getClaims().size());
    }

    @Test
    void invalidInputIsRefused() {
        String id = sheet();
        assertEquals(Status.INVALID, service.addClaim(OWNER, id, "x", null, List.of(), null).status());
        assertEquals(Status.INVALID, service.addClaim(OWNER, id, "x".repeat(1001), null, List.of(source()), null).status());
        var noUrlOrReference = new SourceInput(null, null, "p", "PRIMARY", null, null);
        var fileUrl = new SourceInput("file:///etc/passwd", null, "p", "PRIMARY", null, null);
        var noKind = new SourceInput("https://a.example", null, "p", null, null, null);
        var longExcerpt = new SourceInput("https://a.example", null, "p", "PRIMARY", null, "x".repeat(501));
        for (var bad : List.of(noUrlOrReference, fileUrl, noKind, longExcerpt)) {
            assertEquals(Status.INVALID, service.addClaim(OWNER, id, "x", null, List.of(bad), null).status(), bad.toString());
        }
        var referenceOnly = new SourceInput(null, "Report 7, page 2", null, "SECONDARY", null, null);
        assertEquals(Status.OK, service.addClaim(OWNER, id, "x", "CONFIRMED", List.of(referenceOnly), null).status());
    }

    @Test
    void capsAreEnforced() throws Exception {
        String id = sheet();
        EvidenceSheet full = stored(id);
        for (int i = 0; i < EvidenceSheet.MAX_CLAIMS; i++) {
            full.getClaims().add(new EvidenceSheet.Claim("c" + i, "t" + i, ClaimStatus.UNVERIFIED, List.of(), null, null, null, 0));
        }
        full.setRevision(2);
        store.updateIfRevision(full, 1);
        assertEquals(Status.CAPPED, service.addClaim(OWNER, id, "one more", null, List.of(source()), null).status());

        for (int i = 1; i < EvidenceSheet.MAX_SHEETS_PER_GROUP; i++) {
            assertEquals(Status.OK, service.create(OWNER, "s" + i, "u").status());
        }
        assertEquals(Status.CAPPED, service.create(OWNER, "too many", "u").status());
        assertEquals(Status.CONFLICT, service.create(OWNER, "BUDGET", "u").status());
    }

    @Test
    void aStaleVersionIsRefusedAndAUsageDoesNotMakeItStale() {
        String id = sheetWithClaim();
        long version = 2;
        assertEquals(Status.OK, service.useClaims(READER, id, List.of("c1"), 2, "Article").status());
        assertEquals(Status.OK,
                service.updateClaim(OWNER, id, "c1", version, new ClaimPatch(null, "CONFIRMED", null, null), Actor.NONE).status());
        var stale = service.updateClaim(OWNER, id, "c1", version, new ClaimPatch("other", null, null, null), Actor.NONE);
        assertEquals(Status.STALE, stale.status());
        assertTrue(stale.message().contains("v3"));
    }

    @Test
    void readingNeedsBothSides() throws Exception {
        String id = sheetWithClaim();
        assertEquals(Status.OK, service.read(READER, id).status());
        assertEquals(1, service.list(READER).value().shared().size());

        group(OWNER, List.of(), List.of());
        assertEquals(Status.NOT_FOUND, service.read(READER, id).status(), "owner consent withdrawn");
        assertEquals(List.of(OWNER), service.list(READER).value().notShared());

        group(OWNER, List.of(READER), List.of());
        group(READER, List.of(), List.of());
        assertEquals(Status.NOT_FOUND, service.read(READER, id).status(), "reader does not ask for it");
        assertEquals(Status.NOT_FOUND, service.useClaims(READER, id, List.of("c1"), 2, "a").status());
    }

    @Test
    void onlyTheOwnerWrites() {
        String id = sheetWithClaim();
        assertEquals(Status.NOT_FOUND, service.addClaim(READER, id, "y", null, List.of(source()), null).status());
        assertEquals(Status.NOT_FOUND,
                service.updateClaim(READER, id, "c1", null, new ClaimPatch("y", null, null, null), Actor.NONE).status());
        assertEquals(Status.NOT_FOUND, service.delete(READER, id).status());
        assertEquals(Status.NOT_FOUND, service.read(OWNER, "../etc").status());
    }

    @Test
    void aClosedSheetRefusesWrites() throws Exception {
        String id = sheetWithClaim();
        EvidenceSheet sheet = stored(id);
        sheet.setStatus(EvidenceSheet.SheetStatus.CLOSED);
        long revision = sheet.getRevision();
        sheet.setRevision(revision + 1);
        store.updateIfRevision(sheet, revision);

        assertEquals(Status.CLOSED, service.addClaim(OWNER, id, "y", null, List.of(source()), null).status());
        assertEquals(Status.CLOSED, service.useClaims(OWNER, id, List.of("c1"), 2, "a").status());
        assertEquals(Status.CLOSED,
                service.updateClaim(OWNER, id, "c1", null, new ClaimPatch("y", null, null, null), Actor.NONE).status());
    }

    @Test
    void retractingAUsedClaimFilesOneTaskPerUsingTeamAndSkipsTheOwner() throws Exception {
        String id = sheetWithClaim();
        service.useClaims(READER, id, List.of("c1"), 2, "Article A");
        service.useClaims(READER, id, List.of("c1"), 2, "Article B");
        service.useClaims(OWNER, id, List.of("c1"), 2, "Own brief");

        service.updateClaim(OWNER, id, "c1", null, new ClaimPatch(null, "RETRACTED", null, "Wrong figure"),
                new Actor("user-1", "agent-a", "gc-1"));

        ArgumentCaptor<HandoffRequest> filed = ArgumentCaptor.forClass(HandoffRequest.class);
        verify(handoffs, times(1)).file(filed.capture());
        HandoffRequest request = filed.getValue();
        assertEquals(READER, request.targetGroupId());
        assertEquals(OWNER, request.sourceId());
        assertEquals("group:" + OWNER, request.sourceKey());
        assertEquals(WorkspaceHandoffs.Trigger.CORRECTION, request.trigger());
        assertTrue(request.dedupeKey().matches("evidence:[0-9a-f]{64}"), request.dedupeKey());
        assertTrue(request.subject().contains("c1") && request.subject().contains("v3"));
        assertTrue(request.description().contains("Article A; Article B"));
        for (var usage : stored(id).getUsages()) {
            assertEquals(usage.groupId().equals(READER) ? 1 : 0, usage.notices().size(), usage.reference());
        }
        assertEquals(1.0, meters.counter(EvidenceService.CORRECTION_METRIC, "outcome", "filed").count());
    }

    @Test
    void aRefusedCorrectionIsRecordedAndTheUpdateStillSucceeds() throws Exception {
        when(handoffs.file(any())).thenReturn(HandoffResult.of(HandoffResult.Outcome.NOT_ACCEPTED, "no"));
        String id = sheetWithClaim();
        service.useClaims(READER, id, List.of("c1"), 2, "Article");

        var result = service.updateClaim(OWNER, id, "c1", null, new ClaimPatch("Deficit 3.4 %", null, null, null), Actor.NONE);

        assertEquals(Status.OK, result.status());
        assertEquals("NOT_ACCEPTED", stored(id).getUsages().getFirst().notices().getFirst().outcome());
        assertEquals("Deficit 3.4 %", stored(id).getClaims().getFirst().text());
    }

    @Test
    void anUnavailableHandoffIsRetriedAFewTimes() {
        when(handoffs.file(any())).thenReturn(HandoffResult.of(HandoffResult.Outcome.UNAVAILABLE, "down"));
        String id = sheetWithClaim();
        service.useClaims(READER, id, List.of("c1"), 2, "Article");
        service.updateClaim(OWNER, id, "c1", null, new ClaimPatch("changed", null, null, null), Actor.NONE);
        verify(handoffs, times(EvidenceService.MAX_CORRECTION_ATTEMPTS)).file(any());
    }

    @Test
    void confirmingOrEditingANoteOrAnUnusedClaimNotifiesNobody() {
        String id = sheetWithClaim();
        service.addClaim(OWNER, id, "unused", null, List.of(source()), null);
        service.useClaims(READER, id, List.of("c1"), 2, "Article");

        service.updateClaim(OWNER, id, "c1", null, new ClaimPatch(null, "CONFIRMED", null, "checked"), Actor.NONE);
        service.updateClaim(OWNER, id, "c2", null, new ClaimPatch("still unused", null, null, null), Actor.NONE);

        verify(handoffs, never()).file(any());
    }

    @Test
    void aTeamThatLostAccessIsToldWithoutAnythingFromTheSheet() throws Exception {
        String id = sheetWithClaim();
        service.useClaims(READER, id, List.of("c1"), 2, "Article A");
        group(OWNER, List.of(), List.of());

        service.updateClaim(OWNER, id, "c1", null, new ClaimPatch("Secret new figure", "RETRACTED", null, "secret note"), Actor.NONE);

        ArgumentCaptor<HandoffRequest> filed = ArgumentCaptor.forClass(HandoffRequest.class);
        verify(handoffs).file(filed.capture());
        HandoffRequest request = filed.getValue();
        // The key is stored with the task in the receiving team's workspace.
        String sent = request.subject() + "\n" + request.description() + "\n" + request.reference() + "\n" + request.dedupeKey();
        assertTrue(sent.contains("Article A") && sent.contains("no longer has access"), sent);
        for (String leak : List.of("Budget", "Deficit", "Secret", "secret", id)) {
            assertFalse(sent.contains(leak), leak + " in " + sent);
        }
    }

    @Test
    void theSameCorrectionKeepsOneKey() {
        String id = sheetWithClaim();
        service.useClaims(READER, id, List.of("c1"), 2, "Article");
        when(handoffs.file(any())).thenReturn(HandoffResult.of(HandoffResult.Outcome.UNAVAILABLE, "down"));
        service.updateClaim(OWNER, id, "c1", null, new ClaimPatch("changed", null, null, null), Actor.NONE);

        ArgumentCaptor<HandoffRequest> filed = ArgumentCaptor.forClass(HandoffRequest.class);
        verify(handoffs, times(EvidenceService.MAX_CORRECTION_ATTEMPTS)).file(filed.capture());
        assertEquals(1, filed.getAllValues().stream().map(HandoffRequest::dedupeKey).distinct().count());
    }

    @Test
    void aUseOfAClaimThatChangedSinceItWasReadIsRefused() throws Exception {
        String id = sheetWithClaim(); // v2
        service.updateClaim(OWNER, id, "c1", null, new ClaimPatch("Deficit 3.4 %", null, null, null), Actor.NONE); // v3

        var stale = service.useClaims(READER, id, List.of("c1"), 2, "Article");

        assertEquals(Status.STALE, stale.status());
        assertTrue(stored(id).getUsages().isEmpty());
        assertEquals(Status.STALE, service.useClaims(READER, id, List.of("c1"), 4, "Article").status());
        assertEquals(Status.OK, service.useClaims(READER, id, List.of("c1"), 3, "Article").status());
    }

    @Test
    void aChangeThatLeavesTheClaimsWordingAndStatusDoesNotMakeAUseStale() {
        String id = sheetWithClaim(); // v2
        service.addClaim(OWNER, id, "another", null, List.of(source()), null); // v3
        service.updateClaim(OWNER, id, "c1", null, new ClaimPatch(null, null, null, "a note"), Actor.NONE); // v4

        assertEquals(Status.OK, service.useClaims(READER, id, List.of("c1"), 2, "Article").status());
    }

    @Test
    void theOwnersOwnWorkIsNamedInTheReplyAndGetsNoTask() {
        String id = sheetWithClaim();
        for (int i = 0; i < 12; i++) {
            service.useClaims(OWNER, id, List.of("c1"), 2, "Brief " + i);
        }

        var result = service.updateClaim(OWNER, id, "c1", null, new ClaimPatch(null, "DISPUTED", null, null), Actor.NONE);

        assertEquals(10, result.ownWork().size());
        assertTrue(result.message().contains("Brief 0") && result.message().contains("and 2 more"), result.message());
        verify(handoffs, never()).file(any());
    }
}
