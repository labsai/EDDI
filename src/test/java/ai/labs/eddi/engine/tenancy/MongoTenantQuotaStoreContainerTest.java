/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.tenancy;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.tenancy.model.UsageSnapshot;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Regression tests for {@link MongoTenantQuotaStore} against a real MongoDB
 * server (Testcontainers).
 * <p>
 * These exist because {@code MongoTenantQuotaStoreTest} mocks
 * {@code MongoCollection} and is therefore structurally incapable of catching
 * the defect this class pins: {@code tenant_usage} carries a
 * {@code unique(true)} index on {@code tenantId}, and an upsert whose filter
 * also pins a rolling window ({@code dayStart} / {@code minuteStart} /
 * {@code costMonth}) misses the tenant's existing document and attempts a
 * second insert, which the server rejects with an E11000 duplicate-key error.
 * Against a mock, that interaction simply does not exist.
 *
 * @since 6.0.0
 */
class MongoTenantQuotaStoreContainerTest extends MongoTestBase {

    private static final String USAGE_COLLECTION = "tenant_usage";
    private static final String TENANT_ID = "tenant-container";

    /**
     * "Now", pinned.
     * <p>
     * The counters live in wall-clock-aligned windows, so every assertion that two
     * increments add up is really an assertion that both landed in the same window
     * — and with the real clock nothing made that true. Two calls milliseconds
     * apart straddle a minute boundary about once in six hundred runs, the counter
     * reads 1 where the test expects 2, and CI fails on a change that touched none
     * of this.
     * <p>
     * Deliberately mid-window on every axis — 12:30:30 on the 15th — so no
     * assertion here can pass by sitting exactly on a boundary either.
     */
    private static final Instant FIXED_NOW = Instant.parse("2026-06-15T12:30:30Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private MongoTenantQuotaStore sut;
    private MongoCollection<Document> usage;

    @BeforeEach
    void resetState() {
        dropCollections("tenant_quotas", USAGE_COLLECTION, MongoTenantQuotaStore.CHARGE_IDS_COLLECTION);
        // Re-created per test: the constructor is what (re)builds the unique index
        // that the dropped collection just lost.
        sut = new MongoTenantQuotaStore(getDatabase(), FIXED_CLOCK);
        usage = getDatabase().getCollection(USAGE_COLLECTION);
    }

    private long usageDocumentCount() {
        return usage.countDocuments(Filters.eq("tenantId", TENANT_ID));
    }

    // ─── Charge ids ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("charge ids")
    class ChargeIds {

        /** Far ahead: MongoDB deletes expired ids by its own clock. */
        private static final YearMonth MONTH = YearMonth.of(2100, 6);
        private static final Clock IN_MONTH = Clock.fixed(Instant.parse("2100-06-15T12:30:30Z"), ZoneOffset.UTC);

        private MongoCollection<Document> moved() {
            return getDatabase().getCollection(MongoTenantQuotaStore.CHARGE_IDS_COLLECTION);
        }

        private void post(MongoTenantQuotaStore store, String prefix, int count) {
            for (int i = 0; i < count; i++) {
                assertEquals(CostPosting.RECORDED, store.tryAddCostOnce(TENANT_ID, prefix + i, MONTH, 0.25, -1));
            }
        }

        @Test
        @DisplayName("the oldest are moved out of the usage document, which stays small, and expire after their month")
        void oldestAreMoved() {
            var store = new MongoTenantQuotaStore(getDatabase(), IN_MONTH);
            post(store, "c", 2_100);

            List<String> kept = usage.find().first().getList("chargeIds", String.class);
            assertTrue(kept.size() <= MongoTenantQuotaStore.MAX_IDS_IN_USAGE + 1, "kept " + kept.size());
            Set<String> all = new HashSet<>(kept);
            for (Document batch : moved().find()) {
                all.addAll(batch.getList("ids", String.class));
                assertEquals(Date.from(ITenantQuotaStore.chargeIdsExpireAt(MONTH)), batch.getDate("expiresAt"));
            }
            assertEquals(2_100, all.size(), "none is lost");
            List<String> indexes = moved().listIndexes().map(index -> index.getString("name")).into(new ArrayList<>());
            assertTrue(indexes.containsAll(List.of("idx_tenant_charge_ids", "idx_tenant_charge_ids_ttl")), indexes.toString());
        }

        @Test
        @DisplayName("an id moved by another node between a posting's lookup and its write is still found")
        @SuppressWarnings("unchecked")
        void anIdMovedMeanwhile() {
            var other = new MongoTenantQuotaStore(getDatabase(), IN_MONTH);
            MongoCollection<Document> hooked = mock(MongoCollection.class, delegatesTo(moved()));
            doReturn(hooked).when(hooked).withReadPreference(any());
            AtomicBoolean ran = new AtomicBoolean();
            doAnswer(call -> {
                long found = moved().countDocuments((Bson) call.getArgument(0));
                if (ran.compareAndSet(false, true)) {
                    // The charge lands from another node, and so many others that its id is moved.
                    assertEquals(CostPosting.RECORDED, other.tryAddCostOnce(TENANT_ID, "late", MONTH, 0.25, -1));
                    post(other, "o", 1_001);
                    assertEquals(0, usage.countDocuments(Filters.eq("chargeIds", "late")), "moved");
                }
                return found;
            }).when(hooked).countDocuments(any(Bson.class));
            MongoDatabase database = mock(MongoDatabase.class, delegatesTo(getDatabase()));
            doReturn(hooked).when(database).getCollection(MongoTenantQuotaStore.CHARGE_IDS_COLLECTION);
            var store = new MongoTenantQuotaStore(database, IN_MONTH);

            assertEquals(CostPosting.ALREADY_RECORDED, store.tryAddCostOnce(TENANT_ID, "late", MONTH, 0.25, -1));

            assertTrue(ran.get());
            assertEquals(1_002 * 0.25, store.getMonthlyCost(TENANT_ID), 0.0);
        }

        @Test
        @DisplayName("with two usage documents for a tenant no charge is taken; once they are one, it is, without a restart")
        void waitsForTheUniqueIndex() {
            dropCollections(USAGE_COLLECTION);
            for (int i = 0; i < 2; i++) {
                usage.insertOne(new Document("tenantId", TENANT_ID).append("monthlyCostUsd", 1.0).append("costMonth", MONTH.toString()));
            }
            AtomicReference<Instant> now = new AtomicReference<>(IN_MONTH.instant());
            Clock clock = mock(Clock.class);
            when(clock.instant()).thenAnswer(call -> now.get());
            when(clock.millis()).thenAnswer(call -> now.get().toEpochMilli());
            when(clock.withZone(any())).thenAnswer(call -> Clock.fixed(now.get(), call.getArgument(0)));
            var store = new MongoTenantQuotaStore(getDatabase(), clock);

            assertEquals(CostPosting.UNAVAILABLE, store.tryAddCostOnce(TENANT_ID, "a", MONTH, 0.5, -1));
            now.updateAndGet(at -> at.plus(MongoTenantQuotaStore.INDEX_RETRY));
            assertEquals(CostPosting.UNAVAILABLE, store.tryAddCostOnce(TENANT_ID, "a", MONTH, 0.5, -1));
            assertEquals(2, usage.countDocuments(Filters.eq("monthlyCostUsd", 1.0)), "neither was changed");

            usage.deleteOne(Filters.eq("tenantId", TENANT_ID));
            now.updateAndGet(at -> at.plus(MongoTenantQuotaStore.INDEX_RETRY));

            assertEquals(CostPosting.RECORDED, store.tryAddCostOnce(TENANT_ID, "a", MONTH, 0.5, -1));
            assertEquals(CostPosting.ALREADY_RECORDED, store.tryAddCostOnce(TENANT_ID, "a", MONTH, 0.5, -1));
            assertEquals(1.5, store.getMonthlyCost(TENANT_ID), 1e-9);
        }
    }

    // ─── Single-document accounting ────────────────────────────────────────────

    @Nested
    @DisplayName("single tenant_usage document per tenant")
    class SingleDocument {

        @Test
        @DisplayName("api-call accounting must not collide with conversation accounting")
        void conversationsThenApiCalls() {
            assertTrue(sut.tryIncrementConversations(TENANT_ID, 10).allowed());

            // Before the fix this threw MongoWriteException (E11000 duplicate key):
            // the upsert filter pinned `minuteStart`, missed the document written by
            // tryIncrementConversations, and tried to insert a second one.
            QuotaCheckResult apiResult = assertDoesNotThrow(() -> sut.tryIncrementApiCalls(TENANT_ID, 60));

            assertTrue(apiResult.allowed());
            assertEquals(1, usageDocumentCount(), "both counters must live in one document");

            UsageSnapshot snapshot = sut.getUsage(TENANT_ID);
            assertEquals(1, snapshot.conversationsToday());
            assertEquals(1, snapshot.apiCallsThisMinute());
        }

        @Test
        @DisplayName("cost accounting must not collide with conversation accounting")
        void conversationsThenCost() {
            assertTrue(sut.tryIncrementConversations(TENANT_ID, 10).allowed());

            QuotaCheckResult costResult = assertDoesNotThrow(() -> sut.tryAddCost(TENANT_ID, 5.0, 100.0));

            assertTrue(costResult.allowed());
            assertEquals(1, usageDocumentCount());
            assertEquals(5.0, sut.getMonthlyCost(TENANT_ID),
                    "cost must be readable back — it used to be lost with the failed insert");
        }

        @Test
        @DisplayName("all three counters survive interleaved accounting in one document")
        void allThreeCountersInterleaved() {
            assertDoesNotThrow((Executable) () -> {
                sut.tryAddCost(TENANT_ID, 1.0, 100.0);
                sut.tryIncrementApiCalls(TENANT_ID, 60);
                sut.tryIncrementConversations(TENANT_ID, 10);
                sut.tryIncrementApiCalls(TENANT_ID, 60);
                sut.tryAddCost(TENANT_ID, 2.5, 100.0);
                sut.tryIncrementConversations(TENANT_ID, 10);
            });

            assertEquals(1, usageDocumentCount());

            UsageSnapshot snapshot = sut.getUsage(TENANT_ID);
            assertEquals(2, snapshot.conversationsToday());
            assertEquals(2, snapshot.apiCallsThisMinute());
            assertEquals(3.5, snapshot.monthlyCostUsd(), 1e-9);
        }
    }

    // ─── Boundary enforcement ──────────────────────────────────────────────────

    @Nested
    @DisplayName("limit boundary")
    class Boundary {

        @Test
        @DisplayName("conversations: allowed up to the limit, denied at the limit")
        void conversationsAtLimit() {
            for (int i = 1; i <= 3; i++) {
                assertTrue(sut.tryIncrementConversations(TENANT_ID, 3).allowed(), "call " + i + " must be allowed");
            }

            QuotaCheckResult denied = sut.tryIncrementConversations(TENANT_ID, 3);

            assertFalse(denied.allowed());
            assertEquals(3, sut.getUsage(TENANT_ID).conversationsToday(), "a denied request must not increment");
        }

        @Test
        @DisplayName("api calls: allowed up to the limit, denied at the limit")
        void apiCallsAtLimit() {
            for (int i = 1; i <= 2; i++) {
                assertTrue(sut.tryIncrementApiCalls(TENANT_ID, 2).allowed(), "call " + i + " must be allowed");
            }

            assertFalse(sut.tryIncrementApiCalls(TENANT_ID, 2).allowed());
            assertEquals(2, sut.getUsage(TENANT_ID).apiCallsThisMinute());
        }

        @Test
        @DisplayName("a limit of zero denies the very first request")
        void zeroLimitDeniesImmediately() {
            assertFalse(sut.tryIncrementConversations(TENANT_ID, 0).allowed());
            assertFalse(sut.tryIncrementApiCalls(TENANT_ID, 0).allowed());
        }

        @Test
        @DisplayName("a negative limit means unlimited and writes nothing")
        void negativeLimitIsUnlimited() {
            assertTrue(sut.tryIncrementConversations(TENANT_ID, -1).allowed());
            assertTrue(sut.tryIncrementApiCalls(TENANT_ID, -1).allowed());
            assertEquals(0, usageDocumentCount());
        }
    }

    // ─── Window rollover ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("window rollover")
    class Rollover {

        @Test
        @DisplayName("an expired day window resets the conversation counter")
        void expiredDayWindowResets() {
            assertTrue(sut.tryIncrementConversations(TENANT_ID, 1).allowed());
            assertFalse(sut.tryIncrementConversations(TENANT_ID, 1).allowed());

            usage.updateOne(Filters.eq("tenantId", TENANT_ID), Updates.set("dayStart", 0L));

            assertTrue(sut.tryIncrementConversations(TENANT_ID, 1).allowed(), "new day, new budget");
            assertEquals(1, sut.getUsage(TENANT_ID).conversationsToday());
            assertEquals(1, usageDocumentCount());
        }

        @Test
        @DisplayName("the minute boundary itself rolls the counter — the flake, made deterministic")
        void minuteBoundaryRollsTheCounter() {
            // This is the scenario that used to arrive by luck.
            // `allThreeCountersInterleaved`
            // increments twice and expects 2, which only holds while both calls sit in one
            // wall-clock minute; when CI happened to run them either side of :00 the
            // counter
            // read 1 and a PR that touched nothing here went red.
            //
            // Advancing the clock deliberately asserts the behaviour that was previously
            // just a hazard: the same two calls, straddling the boundary on purpose, must
            // roll rather than accumulate. It also pins the wiring — with the store reading
            // Instant.now() directly instead of its clock field, the counter would reach 2
            // and this fails.
            var steppingClock = new Clock() {
                private Instant now = Instant.parse("2026-06-15T12:30:59Z");

                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return now;
                }

                void advanceTo(String iso) {
                    now = Instant.parse(iso);
                }
            };
            var stepping = new MongoTenantQuotaStore(getDatabase(), steppingClock);

            assertTrue(stepping.tryIncrementApiCalls(TENANT_ID, 5).allowed());
            assertEquals(1, stepping.getUsage(TENANT_ID).apiCallsThisMinute());

            steppingClock.advanceTo("2026-06-15T12:31:00Z");

            assertTrue(stepping.tryIncrementApiCalls(TENANT_ID, 5).allowed());
            assertEquals(1, stepping.getUsage(TENANT_ID).apiCallsThisMinute(),
                    "a new minute starts a new budget rather than continuing the old count");
            assertEquals(1, usageDocumentCount(), "and still one document for the tenant");
        }

        @Test
        @DisplayName("an expired minute window resets the api-call counter")
        void expiredMinuteWindowResets() {
            assertTrue(sut.tryIncrementApiCalls(TENANT_ID, 1).allowed());
            assertFalse(sut.tryIncrementApiCalls(TENANT_ID, 1).allowed());

            usage.updateOne(Filters.eq("tenantId", TENANT_ID), Updates.set("minuteStart", 0L));

            assertTrue(sut.tryIncrementApiCalls(TENANT_ID, 1).allowed());
            assertEquals(1, sut.getUsage(TENANT_ID).apiCallsThisMinute());
        }

        @Test
        @DisplayName("a stale cost month is reset rather than accumulated")
        void staleCostMonthResets() {
            usage.insertOne(new Document("tenantId", TENANT_ID)
                    .append("conversationsToday", 0)
                    .append("dayStart", 0L)
                    .append("apiCallsThisMinute", 0)
                    .append("minuteStart", 0L)
                    .append("monthlyCostUsd", 40.0)
                    .append("costMonth", YearMonth.now(FIXED_CLOCK).minusMonths(1).toString()));

            QuotaCheckResult result = assertDoesNotThrow(() -> sut.tryAddCost(TENANT_ID, 5.0, 100.0));

            assertTrue(result.allowed());
            assertEquals(5.0, sut.getMonthlyCost(TENANT_ID), 1e-9, "last month's spend must not carry over");
            assertEquals(1, usageDocumentCount());
        }

        @Test
        @DisplayName("a legacy document missing the counter fields is repaired, not duplicated")
        void legacyDocumentWithoutWindowFields() {
            // Shape written by the pre-fix store when only the api-call path had run:
            // no dayStart, no conversationsToday.
            usage.insertOne(new Document("tenantId", TENANT_ID)
                    .append("apiCallsThisMinute", 4)
                    .append("minuteStart", 0L));

            QuotaCheckResult result = assertDoesNotThrow(() -> sut.tryIncrementConversations(TENANT_ID, 5));

            assertTrue(result.allowed());
            assertEquals(1, usageDocumentCount());
            assertEquals(1, sut.getUsage(TENANT_ID).conversationsToday());
        }
    }

    // ─── Cost budget ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("cost budget")
    class CostBudget {

        @Test
        @DisplayName("denies at exactly the limit, matching checkCostBudget")
        void deniesAtExactlyTheLimit() {
            assertTrue(sut.tryAddCost(TENANT_ID, 60.0, 100.0).allowed());

            QuotaCheckResult atLimit = sut.tryAddCost(TENANT_ID, 40.0, 100.0);

            assertFalse(atLimit.allowed(), "$100 spent against a $100 budget is spent");
            assertNotNull(atLimit.reason());
        }

        @Test
        @DisplayName("after a reset the next cost starts from 0, in the same document")
        void costAfterReset() {
            assertTrue(sut.tryAddCost(TENANT_ID, 1.0, 100.0).allowed());
            sut.resetUsage(TENANT_ID);

            QuotaCheckResult afterReset = assertDoesNotThrow(() -> sut.tryAddCost(TENANT_ID, 1.0, 100.0));

            assertTrue(afterReset.allowed());
            assertEquals(1.0, sut.getMonthlyCost(TENANT_ID), 1e-9);
            assertEquals(1, usageDocumentCount());
        }
    }
}
