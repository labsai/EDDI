/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.configs.groups.model.EvidenceSheet.Claim;
import ai.labs.eddi.configs.groups.model.EvidenceSheet.ClaimStatus;
import ai.labs.eddi.configs.groups.model.EvidenceSheet.CorrectionNotice;
import ai.labs.eddi.configs.groups.model.EvidenceSheet.Source;
import ai.labs.eddi.configs.groups.model.EvidenceSheet.SourceKind;
import ai.labs.eddi.configs.groups.model.EvidenceSheet.Usage;
import ai.labs.eddi.datastore.IResourceStore;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What every {@link IEvidenceSheetStore} must do, run against MongoDB,
 * PostgreSQL and the in-memory store. Ids are unique per test, so a shared
 * database needs no clearing.
 */
public abstract class EvidenceSheetStoreContract {

    protected abstract IEvidenceSheetStore store();

    private static String id(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static EvidenceSheet sheet(String owner, String createdBy, String title, Instant at) {
        var sheet = new EvidenceSheet();
        sheet.setOwnerGroupId(owner);
        sheet.setTitle(title);
        sheet.setCreatedBy(createdBy);
        sheet.setCreatedAt(at);
        sheet.setUpdatedAt(at);
        return sheet;
    }

    @Test
    void everythingRoundTrips() throws Exception {
        String owner = id("team");
        Instant at = Instant.parse("2026-12-28T09:00:00Z");
        var sheet = sheet(owner, id("user"), "Budget", at);
        var source = new Source("https://example.org/a", null, "Ministry", SourceKind.PRIMARY, "2026-12-28", null, "3.2 %", null);
        sheet.getClaims().add(new Claim("c1", "The deficit is 3.2 %.", ClaimStatus.CONFIRMED, List.of(source), null, at, at, 2));
        sheet.getUsages().add(new Usage("other", "Article", List.of("c1"), at,
                List.of(new CorrectionNotice("c1", 3, "NOT_ACCEPTED", at))));
        sheet.setNextClaimNumber(2);
        String sheetId = store().create(sheet);

        EvidenceSheet read = store().read(sheetId);

        assertEquals(sheetId, read.getId());
        assertEquals(sheet.getClaims(), read.getClaims());
        assertEquals(sheet.getUsages(), read.getUsages());
        assertEquals(2, read.getNextClaimNumber());
        assertEquals(EvidenceSheet.SheetStatus.OPEN, read.getStatus());
        assertNull(read.getClaims().getFirst().sources().getFirst().fetched(), "unknown stays unknown");
    }

    @Test
    void aStaleRevisionIsRefused() throws Exception {
        String sheetId = store().create(sheet(id("team"), "u", "t", Instant.now()));
        EvidenceSheet first = store().read(sheetId);
        EvidenceSheet second = store().read(sheetId);

        first.setRevision(2);
        first.setTitle("first");
        store().updateIfRevision(first, 1);
        second.setRevision(2);
        second.setTitle("second");

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> store().updateIfRevision(second, 1));
        assertEquals("first", store().read(sheetId).getTitle());
    }

    @Test
    void updatingADeletedSheetSaysItIsGone() throws Exception {
        String sheetId = store().create(sheet(id("team"), "u", "t", Instant.now()));
        EvidenceSheet read = store().read(sheetId);
        store().delete(sheetId);

        assertThrows(IEvidenceSheetStore.SheetGoneException.class, () -> store().updateIfRevision(read, 1));
        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store().read(sheetId));
    }

    @Test
    void listAndCascadeAreExactPerOwnerAndOldestFirst() throws Exception {
        String owner = id("team");
        store().create(sheet(owner, "u", "newer", Instant.parse("2026-02-01T00:00:00Z")));
        store().create(sheet(owner, "u", "older", Instant.parse("2026-01-01T00:00:00Z")));
        String longer = owner + "-x";
        store().create(sheet(longer, "u", "other", Instant.now()));

        assertEquals(List.of("older", "newer"), store().listByOwnerGroupId(owner).stream().map(EvidenceSheet::getTitle).toList());
        assertEquals(2, store().deleteByOwnerGroupId(owner));
        assertEquals(List.of(), store().listByOwnerGroupId(owner));
        assertEquals(1, store().listByOwnerGroupId(longer).size());
    }

    @Test
    void erasureAndExportMatchTheUserExactly() throws Exception {
        String owner = id("team");
        String user = id("user") + ".a+b";
        store().create(sheet(owner, user, "mine", Instant.now()));
        store().create(sheet(owner, user + "-not", "theirs", Instant.now()));

        assertEquals(List.of("mine"), store().listAllForUser(user, 10).stream().map(EvidenceSheet::getTitle).toList());
        assertEquals(1, store().deleteAllForUser(user));
        assertEquals(List.of("theirs"), store().listByOwnerGroupId(owner).stream().map(EvidenceSheet::getTitle).toList());
    }
}
