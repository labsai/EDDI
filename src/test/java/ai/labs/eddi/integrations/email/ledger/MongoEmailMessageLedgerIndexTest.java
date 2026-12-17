/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import com.mongodb.MongoException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The late indexes of the MongoDB ledger are built off the constructor: a build
 * that hangs or fails neither delays nor prevents the ledger's initialisation,
 * and the indexes are still requested.
 */
class MongoEmailMessageLedgerIndexTest {

    private static final String MAIL_LOG_INDEX = "idx_email_ledger_integration_created";
    private static final String THREAD_INDEX = "idx_email_ledger_thread";

    MongoDatabase database;
    MongoCollection<Document> rows;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        database = mock(MongoDatabase.class);
        rows = mock(MongoCollection.class);
        when(database.getCollection(MongoEmailMessageLedger.COLLECTION)).thenReturn(rows);
        when(database.getCollection(MongoEmailMessageLedger.RECIPIENTS_COLLECTION)).thenReturn(mock(MongoCollection.class));
    }

    private static IndexOptions named(String name) {
        return argThat(options -> options != null && name.equals(options.getName()));
    }

    @Test
    @DisplayName("the constructor hands the late indexes to the launcher instead of building them")
    void constructorDoesNotBuildLateIndexes() {
        AtomicReference<Runnable> launched = new AtomicReference<>();

        new MongoEmailMessageLedger(database, launched::set);

        verify(rows, never()).createIndex(any(Bson.class), named(MAIL_LOG_INDEX));
        verify(rows, never()).createIndex(any(Bson.class), named(THREAD_INDEX));
        verify(rows).createIndex(any(Bson.class), named("idx_email_ledger_idempotency"));
        assertNotNull(launched.get(), "the late index build is started");

        launched.get().run();

        verify(rows).createIndex(any(Bson.class), named(MAIL_LOG_INDEX));
        verify(rows).createIndex(any(Bson.class), named(THREAD_INDEX));
    }

    @Test
    @DisplayName("a hanging index build does not block the constructor (production launcher)")
    void hangingBuildDoesNotBlockConstructor() throws InterruptedException {
        CountDownLatch requested = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(rows.createIndex(any(Bson.class), named(THREAD_INDEX))).thenAnswer(invocation -> {
            requested.countDown();
            release.await();
            return THREAD_INDEX;
        });
        try {
            MongoEmailMessageLedger ledger = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> new MongoEmailMessageLedger(database));
            assertNotNull(ledger);
            assertTrue(requested.await(5, TimeUnit.SECONDS), "the late index is still requested");
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("a failing index build is retried with back-off, then given up, and never throws")
    void failingBuildIsRetriedAndTolerated() {
        when(rows.createIndex(any(Bson.class), named(THREAD_INDEX))).thenThrow(new MongoException("index build refused"));
        List<Long> sleeps = new ArrayList<>();

        assertDoesNotThrow(() -> MongoEmailMessageLedger.buildLateIndexesWithRetries(rows, sleeps::add));

        assertEquals(List.of(30_000L, 120_000L, 600_000L), sleeps);
        verify(rows, times(4)).createIndex(any(Bson.class), named(THREAD_INDEX));
    }

    @Test
    @DisplayName("a build that fails once succeeds on the retry")
    void transientFailureIsRetried() {
        when(rows.createIndex(any(Bson.class), named(MAIL_LOG_INDEX))).thenThrow(new MongoException("transient")).thenReturn(MAIL_LOG_INDEX);
        List<Long> sleeps = new ArrayList<>();

        MongoEmailMessageLedger.buildLateIndexesWithRetries(rows, sleeps::add);

        assertEquals(List.of(30_000L), sleeps);
        verify(rows, times(2)).createIndex(any(Bson.class), named(MAIL_LOG_INDEX));
    }

    @Test
    @DisplayName("a launcher that refuses the task does not fail the constructor")
    void launcherFailureIsTolerated() {
        assertDoesNotThrow(() -> new MongoEmailMessageLedger(database, task -> {
            throw new IllegalStateException("no threads");
        }));
        verify(rows).createIndex(any(Bson.class), named("idx_email_ledger_ttl"));
    }

    @Test
    @DisplayName("the mail-log index keys are (integrationId, createdAt desc, _id desc)")
    void mailLogIndexKeys() {
        AtomicReference<Runnable> launched = new AtomicReference<>();
        new MongoEmailMessageLedger(database, launched::set);
        launched.get().run();

        ArgumentCaptor<Bson> keys = ArgumentCaptor.forClass(Bson.class);
        verify(rows).createIndex(keys.capture(), named(MAIL_LOG_INDEX));
        assertEquals(new Document("integrationId", 1).append("createdAt", -1).append("_id", -1).toBsonDocument(),
                keys.getValue().toBsonDocument());
    }
}
