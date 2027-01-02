/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.files;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How uploads share the room a node has for them. */
@DisplayName("UploadGate")
@Timeout(60)
class UploadGateTest {

    private static final Duration LONG = Duration.ofSeconds(30);

    private final UploadGate gate = new UploadGate();

    @Test
    @DisplayName("one user's many uploads leave room for another's, in the slots and in the queue")
    void oneUserCannotTakeAll() throws Exception {
        try (ExecutorService uploads = Executors.newCachedThreadPool()) {
            List<Future<Boolean>> ann = new ArrayList<>();
            for (int i = 0; i < 36; i++) {
                ann.add(uploads.submit(() -> gate.enter("ann", LONG)));
            }
            // All but the two that are in and the eight that wait are turned away at once.
            while (ann.stream().filter(Future::isDone).count() < 36 - UploadGate.WAITERS_PER_USER) {
                Thread.sleep(10);
            }
            assertEquals(UploadGate.PER_USER, ann.stream().filter(Future::isDone).filter(upload -> upload.resultNow()).count());

            assertTrue(gate.enter("bob", Duration.ZERO));
            assertTrue(gate.enter("bob", Duration.ZERO));
            assertFalse(gate.enter("cat", Duration.ZERO), "now the node is full");

            Future<Boolean> cat = uploads.submit(() -> gate.enter("cat", LONG));
            gate.leave("bob");
            assertTrue(cat.get(20, TimeUnit.SECONDS), "ann's earlier uploads do not hold up the queue");

            for (int served = 0; served < UploadGate.PER_USER + UploadGate.WAITERS_PER_USER; served++) {
                gate.leave("ann");
            }
            long entered = 0;
            for (Future<Boolean> upload : ann) {
                entered += upload.get(20, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertEquals(UploadGate.PER_USER + UploadGate.WAITERS_PER_USER, entered, "those that waited were served");
        }
    }

    @Test
    @DisplayName("without users, only the node's limits apply")
    void nobodySignedIn() {
        for (int i = 0; i < UploadGate.SLOTS; i++) {
            assertTrue(gate.enter(null, Duration.ZERO));
        }
        assertFalse(gate.enter(null, Duration.ofMillis(20)));
        gate.leave(null);
        assertTrue(gate.enter(null, Duration.ZERO));
    }
}
