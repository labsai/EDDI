/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.modules.ingestion.InMemoryIngestionBudgetStore;
import ai.labs.eddi.modules.ingestion.IngestionBudgets;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.llm.impl.IProviderCooldownStore;
import ai.labs.eddi.modules.llm.impl.ProviderCooldowns;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Drive's quota counted in units per connection, and its shared cooldown. */
class DriveQuotaTest {

    private final Instant start = Instant.parse("2026-11-23T10:00:00Z");

    @Test
    @DisplayName("calls are charged in units: a download costs twice a listing, and a spent minute waits")
    void unitsAreCharged() {
        DriveQuota quota = DriveQuota.local(600);
        assertEquals(Duration.ZERO, quota.reserve("drive-sa", DriveQuota.DOWNLOAD_UNITS, start));
        assertEquals(Duration.ZERO, quota.reserve("drive-sa", DriveQuota.DOWNLOAD_UNITS, start));
        assertEquals(Duration.ZERO, quota.reserve("drive-sa", DriveQuota.LIST_UNITS, start));
        assertEquals(Duration.ZERO, quota.reserve("drive-sa", DriveQuota.LIST_UNITS, start));
        // 600 spent: the next 200 refill in 20 s at 10 units a second.
        assertEquals(Duration.ofSeconds(20), quota.reserve("drive-sa", DriveQuota.DOWNLOAD_UNITS, start));
        assertEquals(Duration.ZERO, quota.reserve("other-connection", DriveQuota.DOWNLOAD_UNITS, start),
                "each connection has its own bucket");
        assertEquals(Duration.ZERO, quota.reserve("drive-sa", DriveQuota.DOWNLOAD_UNITS, start.plusSeconds(20)));
    }

    private static SourceContext context(Long unitsPerDay, boolean preview) {
        var drive = new IngestionSource.GoogleDriveSource();
        drive.setMaxQuotaUnitsPerDay(unitsPerDay);
        var source = new IngestionSource();
        source.setName("drive");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(drive);
        return new SourceContext(source, "kb:drive", "run-1", preview);
    }

    @Test
    @DisplayName("the daily unit ceiling is kept in the shared ledger, and refuses until the day is over")
    void dailyUnitsAreCappedAcrossNodes() {
        var ledger = new InMemoryIngestionBudgetStore();
        DriveQuota nodeA = DriveQuota.local(0);
        nodeA.budgets = IngestionBudgets.local(ledger);
        DriveQuota nodeB = DriveQuota.local(0);
        nodeB.budgets = IngestionBudgets.local(ledger);
        SourceContext context = context(500L, false);

        assertTrue(nodeA.chargeDaily(context, DriveQuota.LIST_UNITS, start).isEmpty());
        assertTrue(nodeB.chargeDaily(context, DriveQuota.LIST_UNITS, start).isEmpty());
        assertTrue(nodeA.chargeDaily(context, DriveQuota.LIST_UNITS, start).isEmpty());
        assertTrue(nodeB.chargeDaily(context, DriveQuota.LIST_UNITS, start).isEmpty());
        assertTrue(nodeA.chargeDaily(context, DriveQuota.LIST_UNITS, start).isEmpty(), "exactly 500");
        assertEquals(Optional.of(Duration.ofHours(14)), nodeB.chargeDaily(context, DriveQuota.LIST_UNITS, start),
                "spent by the two nodes together: refused until midnight UTC");
        assertTrue(nodeB.chargeDaily(context, DriveQuota.LIST_UNITS, Instant.parse("2026-11-24T00:00:01Z")).isEmpty(),
                "a new day");
        assertTrue(nodeA.chargeDaily(context(500L, true), 100_000, start).isEmpty(), "a preview charges nothing");
        assertTrue(nodeA.chargeDaily(context(null, false), 100_000, start).isEmpty(), "no ceiling, no charge");
    }

    @Test
    @DisplayName("downloads leave a share of the day's units that a listing can still spend")
    void downloadsLeaveUnitsForTheListing() {
        DriveQuota quota = DriveQuota.local(0);
        quota.budgets = IngestionBudgets.local(new InMemoryIngestionBudgetStore());
        SourceContext context = context(10_000L, false);
        long reserve = context.source().getGoogleDrive().estimatedListingUnits();

        int downloads = 0;
        while (quota.chargeDaily(context, DriveQuota.DOWNLOAD_UNITS, start).isEmpty()) {
            downloads++;
        }
        int listings = 0;
        while (quota.chargeDaily(context, DriveQuota.LIST_UNITS, start).isEmpty()) {
            listings++;
        }

        assertTrue(downloads > 0, "downloads are not refused outright");
        assertTrue(listings * DriveQuota.LIST_UNITS >= reserve, "one listing fits: " + listings);
        assertEquals(10_000, downloads * DriveQuota.DOWNLOAD_UNITS + listings * DriveQuota.LIST_UNITS, "the ceiling is still the whole day");
    }

    @Test
    @DisplayName("the share for listings is at most a quarter, and always leaves room for a download")
    void theListingShareIsBounded() {
        assertEquals(300, DriveQuota.listingReserve(2_000_000, 300));
        assertEquals(250, DriveQuota.listingReserve(1_000, 900));
        assertEquals(40, DriveQuota.listingReserve(240, 200));
        assertEquals(0, DriveQuota.listingReserve(200, 200));
    }

    @Test
    @DisplayName("a request that is never sent takes no daily units")
    void anUnsentRequestIsNotCharged() {
        var ledger = new InMemoryIngestionBudgetStore();
        DriveQuota quota = DriveQuota.local(0);
        quota.budgets = IngestionBudgets.local(ledger);
        var drive = new IngestionSource.GoogleDriveSource();
        drive.setConnection("drive-sa");
        drive.setMaxQuotaUnitsPerDay(500L);
        var source = new IngestionSource();
        source.setName("drive");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(drive);
        var context = new SourceContext(source, "kb:drive", "run-1", false, (connection, url) -> {
            throw new SourceException(new SourceError.Auth("the grant was revoked"));
        });
        var api = new DriveApi((uri, credential, maxBytes) -> {
            throw new AssertionError("nothing may be sent");
        }, context, start.plusSeconds(600), wait -> {
        }, () -> start, quota);

        assertThrows(SourceException.class, () -> api.download("file", 10));

        assertTrue(ledger.counters().isEmpty(), "no request, no units");
    }

    @Test
    @DisplayName("no limit configured charges nothing")
    void unlimited() {
        DriveQuota quota = DriveQuota.unlimited();
        for (int i = 0; i < 10_000; i++) {
            assertEquals(Duration.ZERO, quota.reserve("drive-sa", DriveQuota.DOWNLOAD_UNITS, start));
        }
    }

    @Test
    @DisplayName("a throttle one node hears is the cooldown every node reads")
    void throttlesAreShared() {
        Map<String, IProviderCooldownStore.Cooldown> rows = new HashMap<>();
        IProviderCooldownStore store = new IProviderCooldownStore() {
            @Override
            public Optional<Cooldown> read(String throttleKey) {
                return Optional.ofNullable(rows.get(throttleKey));
            }

            @Override
            public void extend(String throttleKey, Instant until, boolean daily) {
                rows.put(throttleKey, new Cooldown(throttleKey, until, daily));
            }
        };
        Instant now = Instant.now();
        new DriveQuota(250_000, new ProviderCooldowns(store)).recordThrottle("drive-sa", now.plusSeconds(90));

        DriveQuota otherNode = new DriveQuota(250_000, new ProviderCooldowns(store));
        assertTrue(otherNode.cooldownUntil("drive-sa").isPresent());
        assertTrue(otherNode.cooldownUntil("another-connection").isEmpty());
    }
}
