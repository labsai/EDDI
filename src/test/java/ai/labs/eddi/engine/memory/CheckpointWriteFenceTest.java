/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("CheckpointWriteFence")
class CheckpointWriteFenceTest {

    @Test
    @DisplayName("a write runs until its conversation is sealed, and is refused after")
    void writeIsRefusedOnceSealed() {
        String id = "fence-refuse-1";
        AtomicInteger written = new AtomicInteger();

        assertTrue(CheckpointWriteFence.write(id, written::incrementAndGet));
        CheckpointWriteFence.sealAndDrain(id);
        assertFalse(CheckpointWriteFence.write(id, written::incrementAndGet));

        assertEquals(1, written.get());
        assertTrue(CheckpointWriteFence.write("fence-other-1", written::incrementAndGet), "another conversation is not affected");
    }

    @Test
    @DisplayName("sealing waits for a write already in flight, so its insert cannot commit after the purge's delete")
    void sealWaitsForTheWriteInFlight() throws Exception {
        String id = "fence-drain-1";
        CountDownLatch inWrite = new CountDownLatch(1);
        CountDownLatch finishWrite = new CountDownLatch(1);
        AtomicBoolean writeCommitted = new AtomicBoolean();
        AtomicBoolean sealedBeforeCommit = new AtomicBoolean();

        Thread writer = new Thread(() -> CheckpointWriteFence.write(id, () -> {
            inWrite.countDown();
            try {
                finishWrite.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            writeCommitted.set(true);
        }));
        writer.start();
        assertTrue(inWrite.await(5, TimeUnit.SECONDS));

        Thread purger = new Thread(() -> {
            CheckpointWriteFence.sealAndDrain(id);
            sealedBeforeCommit.set(!writeCommitted.get());
        });
        purger.start();
        Thread.sleep(200);
        assertTrue(purger.isAlive(), "the seal must wait for the write in flight");

        finishWrite.countDown();
        purger.join(5000);
        writer.join(5000);

        assertFalse(sealedBeforeCommit.get(), "the write had committed when the seal returned");
        assertTrue(writeCommitted.get());
        assertFalse(CheckpointWriteFence.write(id, () -> {
        }));
    }
}
