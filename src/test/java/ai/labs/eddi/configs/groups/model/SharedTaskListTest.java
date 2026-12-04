/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.model;

import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link SharedTaskList} — status transitions, dependency
 * queries, agent filtering, and cycle detection.
 *
 * @author ginccc
 */
class SharedTaskListTest {

    private SharedTaskList list;

    @BeforeEach
    void setUp() {
        list = new SharedTaskList();
    }

    // --- 1. Basic add ---

    @Test
    void addTask_generatesId() {
        var task = list.addTask(new SharedTaskList.TaskItem("Write report", "Detailed report", 1));

        assertNotNull(task.id(), "Task ID must be generated");
        assertEquals("Write report", task.subject());
        assertEquals(SharedTaskList.TaskStatus.PENDING, task.status());
    }

    // --- 2–6. Happy-path transitions ---

    @Test
    void assignTask_pendingToAssigned() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));

        var assigned = list.assignTask(task.id(), "agent-1", "Agent One");

        assertEquals(SharedTaskList.TaskStatus.ASSIGNED, assigned.status());
        assertEquals("agent-1", assigned.assignedAgentId());
        assertEquals("Agent One", assigned.assignedDisplayName());
    }

    @Test
    void startTask_assignedToInProgress() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent One");

        var started = list.startTask(task.id());

        assertEquals(SharedTaskList.TaskStatus.IN_PROGRESS, started.status());
    }

    @Test
    void completeTask_setsResult() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent One");
        list.startTask(task.id());

        var completed = list.completeTask(task.id(), "All done successfully");

        assertEquals(SharedTaskList.TaskStatus.COMPLETED, completed.status());
        assertEquals("All done successfully", completed.result());
        assertNotNull(completed.completedAt(), "completedAt must be set");
    }

    @Test
    void verifyTask_passed() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent One");
        list.startTask(task.id());
        list.completeTask(task.id(), "result");

        var verified = list.verifyTask(task.id(), true, "Looks good");

        assertEquals(SharedTaskList.TaskStatus.VERIFIED, verified.status());
        assertTrue(verified.verified());
        assertEquals("Looks good", verified.verificationNote());
    }

    @Test
    void verifyTask_failed() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent One");
        list.startTask(task.id());
        list.completeTask(task.id(), "result");

        var failed = list.verifyTask(task.id(), false, "Insufficient quality");

        assertEquals(SharedTaskList.TaskStatus.FAILED, failed.status());
        assertFalse(failed.verified());
        assertEquals("Insufficient quality", failed.verificationNote());
    }

    // --- 7–9. failTask from various states ---

    @Test
    void failTask_fromPending() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));

        var failed = list.failTask(task.id(), "No longer needed");

        assertEquals(SharedTaskList.TaskStatus.FAILED, failed.status());
        assertEquals("No longer needed", failed.verificationNote());
    }

    @Test
    void failTask_fromAssigned() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent One");

        var failed = list.failTask(task.id(), "Agent unavailable");

        assertEquals(SharedTaskList.TaskStatus.FAILED, failed.status());
    }

    @Test
    void failTask_fromInProgress() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent One");
        list.startTask(task.id());

        var failed = list.failTask(task.id(), "Runtime error");

        assertEquals(SharedTaskList.TaskStatus.FAILED, failed.status());
    }

    // --- 10–12. Invalid transitions ---

    @Test
    void invalidTransition_completingPending() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));

        assertThrows(IllegalStateException.class,
                () -> list.completeTask(task.id(), "result"),
                "Completing a PENDING task must throw");
    }

    @Test
    void invalidTransition_startingCompleted() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent One");
        list.startTask(task.id());
        list.completeTask(task.id(), "done");

        assertThrows(IllegalStateException.class,
                () -> list.startTask(task.id()),
                "Starting a COMPLETED task must throw");
    }

    @Test
    void invalidTransition_failVerified() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent One");
        list.startTask(task.id());
        list.completeTask(task.id(), "done");
        list.verifyTask(task.id(), true, "OK");

        assertThrows(IllegalStateException.class,
                () -> list.failTask(task.id(), "too late"),
                "Failing a VERIFIED task must throw");
    }

    // --- 13–15. findExecutableTasks ---

    @Test
    void findExecutableTasks_noDeps() {
        list.addTask(new SharedTaskList.TaskItem("Task 1", "desc", 0));
        list.addTask(new SharedTaskList.TaskItem("Task 2", "desc", 1));
        var task3 = list.addTask(new SharedTaskList.TaskItem("Task 3", "desc", 2));
        list.assignTask(task3.id(), "agent-1", "Agent One");

        // Also assign task 1 to have a mix of PENDING and ASSIGNED
        var task1 = list.findById(list.all().getFirst().id());
        list.assignTask(task1.id(), "agent-2", "Agent Two");

        var executable = list.findExecutableTasks();

        assertEquals(3, executable.size(),
                "All 3 tasks (1 PENDING + 2 ASSIGNED, no deps) should be executable");
    }

    @Test
    void findExecutableTasks_withDeps_allSatisfied() {
        var taskA = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));

        // Task B depends on Task A
        var taskBItem = new SharedTaskList.TaskItem(
                UUID.randomUUID().toString(), "Task B", "desc",
                SharedTaskList.TaskStatus.PENDING, null, null,
                List.of(taskA.id()), null, null, false, 1, Instant.now(), null);
        list.addTask(taskBItem);

        // Complete Task A through the full lifecycle
        list.assignTask(taskA.id(), "agent-1", "Agent One");
        list.startTask(taskA.id());
        list.completeTask(taskA.id(), "done");

        var executable = list.findExecutableTasks();

        // Task A is COMPLETED (not executable), Task B's deps are satisfied →
        // executable
        assertEquals(1, executable.size());
        assertEquals("Task B", executable.getFirst().subject());
    }

    @Test
    void findExecutableTasks_withDeps_unsatisfied() {
        var taskA = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));

        // Task B depends on Task A, which is still PENDING
        var taskBItem = new SharedTaskList.TaskItem(
                UUID.randomUUID().toString(), "Task B", "desc",
                SharedTaskList.TaskStatus.PENDING, null, null,
                List.of(taskA.id()), null, null, false, 1, Instant.now(), null);
        list.addTask(taskBItem);

        var executable = list.findExecutableTasks();

        // Task A is executable (PENDING, no deps), Task B is blocked
        assertEquals(1, executable.size());
        assertEquals("Task A", executable.getFirst().subject());
    }

    // --- 17–18. Cycle detection ---

    @Test
    void detectCycles_noCycle() {
        var taskA = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));

        var taskBItem = new SharedTaskList.TaskItem(
                UUID.randomUUID().toString(), "Task B", "desc",
                SharedTaskList.TaskStatus.PENDING, null, null,
                List.of(taskA.id()), null, null, false, 1, Instant.now(), null);
        var taskB = list.addTask(taskBItem);

        var taskCItem = new SharedTaskList.TaskItem(
                UUID.randomUUID().toString(), "Task C", "desc",
                SharedTaskList.TaskStatus.PENDING, null, null,
                List.of(taskB.id()), null, null, false, 2, Instant.now(), null);
        list.addTask(taskCItem);

        var cycles = list.detectCycles();

        assertTrue(cycles.isEmpty(), "A→B→C (linear chain) should have no cycles");
    }

    @Test
    void detectCycles_simpleCycle() {
        String idA = UUID.randomUUID().toString();
        String idB = UUID.randomUUID().toString();

        // Task A depends on Task B
        var taskAItem = new SharedTaskList.TaskItem(
                idA, "Task A", "desc",
                SharedTaskList.TaskStatus.PENDING, null, null,
                List.of(idB), null, null, false, 0, Instant.now(), null);

        // Task B depends on Task A → cycle
        var taskBItem = new SharedTaskList.TaskItem(
                idB, "Task B", "desc",
                SharedTaskList.TaskStatus.PENDING, null, null,
                List.of(idA), null, null, false, 1, Instant.now(), null);

        list.addTask(taskAItem);
        list.addTask(taskBItem);

        var cycles = list.detectCycles();

        assertFalse(cycles.isEmpty(), "A↔B mutual dependency must be detected as a cycle");
    }

    // --- Additional edge cases (code review gap coverage) ---

    @Test
    void findById_null_returnsNull() {
        list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        assertNull(list.findById(null));
    }

    @Test
    void findById_nonexistent_returnsNull() {
        list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        assertNull(list.findById("does-not-exist"));
    }

    @Test
    void assignTask_nonexistentId_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> list.assignTask("nonexistent", "agent-1", "Agent One"));
    }

    @Test
    void startTask_nonexistentId_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> list.startTask("nonexistent"));
    }

    @Test
    void isAllComplete_allVerified_returnsTrue() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        list.assignTask(task.id(), "a1", "A1");
        list.startTask(task.id());
        list.completeTask(task.id(), "done");
        list.verifyTask(task.id(), true, "ok");

        assertTrue(list.all().stream().allMatch(
                t -> t.status() == SharedTaskList.TaskStatus.VERIFIED
                        || t.status() == SharedTaskList.TaskStatus.COMPLETED));
    }

    @Test
    void isAllComplete_mixedStates_includingFailed() {
        var t1 = list.addTask(new SharedTaskList.TaskItem("T1", "desc", 0));
        var t2 = list.addTask(new SharedTaskList.TaskItem("T2", "desc", 1));

        list.assignTask(t1.id(), "a1", "A1");
        list.startTask(t1.id());
        list.completeTask(t1.id(), "done");

        list.failTask(t2.id(), "too hard");

        assertEquals(SharedTaskList.TaskStatus.COMPLETED, list.findById(t1.id()).status());
        assertEquals(SharedTaskList.TaskStatus.FAILED, list.findById(t2.id()).status());
    }

    @Test
    void findExecutableTasks_satisfiedByVerified() {
        String idA = UUID.randomUUID().toString();
        String idB = UUID.randomUUID().toString();

        var taskA = new SharedTaskList.TaskItem(
                idA, "A", "desc", SharedTaskList.TaskStatus.PENDING,
                null, null, List.of(), null, null, false, 0, Instant.now(), null);
        var taskB = new SharedTaskList.TaskItem(
                idB, "B", "desc", SharedTaskList.TaskStatus.PENDING,
                null, null, List.of(idA), null, null, false, 1, Instant.now(), null);

        list.addTask(taskA);
        list.addTask(taskB);

        // B not executable (A not complete)
        assertEquals(1, list.findExecutableTasks().size());

        // Complete and verify A
        list.assignTask(idA, "agent-1", "Agent One");
        list.startTask(idA);
        list.completeTask(idA, "result");
        list.verifyTask(idA, true, "good");

        // B should now be executable (dependency A is VERIFIED)
        var executableIds = list.findExecutableTasks().stream().map(SharedTaskList.TaskItem::id).toList();
        assertTrue(executableIds.contains(idB), "B should be executable after A is VERIFIED");
    }

    @Test
    void multipleDependencies_allMustBeSatisfied() {
        String idA = UUID.randomUUID().toString();
        String idB = UUID.randomUUID().toString();
        String idC = UUID.randomUUID().toString();

        var taskA = new SharedTaskList.TaskItem(idA, "A", "desc",
                SharedTaskList.TaskStatus.PENDING, null, null, List.of(), null, null, false, 0, Instant.now(), null);
        var taskB = new SharedTaskList.TaskItem(idB, "B", "desc",
                SharedTaskList.TaskStatus.PENDING, null, null, List.of(), null, null, false, 0, Instant.now(), null);
        var taskC = new SharedTaskList.TaskItem(idC, "C", "desc",
                SharedTaskList.TaskStatus.PENDING, null, null, List.of(idA, idB), null, null, false, 0, Instant.now(), null);

        list.addTask(taskA);
        list.addTask(taskB);
        list.addTask(taskC);

        // Only A and B executable initially
        assertEquals(2, list.findExecutableTasks().size());

        // Complete A only — C still blocked (B not done)
        list.assignTask(idA, "a1", "A1");
        list.startTask(idA);
        list.completeTask(idA, "done");
        assertFalse(list.findExecutableTasks().stream().anyMatch(t -> t.id().equals(idC)));

        // Complete B — C now executable
        list.assignTask(idB, "a2", "A2");
        list.startTask(idB);
        list.completeTask(idB, "done");
        assertTrue(list.findExecutableTasks().stream().anyMatch(t -> t.id().equals(idC)));
    }

    @Test
    void all_returnsDefensiveCopy() {
        list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        var snapshot = list.all();
        list.addTask(new SharedTaskList.TaskItem("Task B", "desc", 1));

        // snapshot should not reflect the later addition
        assertEquals(1, snapshot.size());
        assertEquals(2, list.all().size());
    }

    @Test
    void detectCycles_selfReferencing() {
        String id = UUID.randomUUID().toString();
        var selfRef = new SharedTaskList.TaskItem(
                id, "Self", "depends on itself",
                SharedTaskList.TaskStatus.PENDING, null, null,
                List.of(id), null, null, false, 0, Instant.now(), null);
        list.addTask(selfRef);

        var cycles = list.detectCycles();
        assertFalse(cycles.isEmpty(), "Self-referencing dependency must be detected");
    }

    @Test
    void concurrentModifications_doNotCorrupt() throws Exception {
        // Add 100 tasks
        for (int i = 0; i < 100; i++) {
            list.addTask(new SharedTaskList.TaskItem("Task " + i, "desc", i));
        }

        // Concurrently assign + start + complete from multiple threads
        var tasks = list.all();
        var futures = new ArrayList<CompletableFuture<Void>>();
        for (var task : tasks) {
            futures.add(CompletableFuture.runAsync(() -> {
                try {
                    list.assignTask(task.id(), "agent-" + task.priority(), "Agent " + task.priority());
                    list.startTask(task.id());
                    list.completeTask(task.id(), "done-" + task.priority());
                } catch (Exception e) {
                    // Some concurrent attempts may get state errors — that's fine
                }
            }));
        }

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(10,
                TimeUnit.SECONDS);

        // No corruption: all tasks should still be accessible
        assertEquals(100, list.size(), "All 100 tasks should survive concurrent access");
    }

    // --- updateTask regression tests (C1 fix: addTask→updateTask for deps) ---

    @Test
    void updateTask_replacesExistingTask() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task A", "desc", 0));
        var updated = new SharedTaskList.TaskItem(
                task.id(), "Task A", "updated desc",
                SharedTaskList.TaskStatus.PENDING, null, null,
                List.of(), null, null, false, 5, Instant.now(), null);

        list.updateTask(updated);

        assertEquals(1, list.size(), "updateTask must not duplicate");
        assertEquals("updated desc", list.findById(task.id()).description());
        assertEquals(5, list.findById(task.id()).priority());
    }

    @Test
    void updateTask_nonexistentId_throws() {
        var orphan = new SharedTaskList.TaskItem(
                "nonexistent-id", "X", "desc",
                SharedTaskList.TaskStatus.PENDING, null, null,
                List.of(), null, null, false, 0, Instant.now(), null);

        assertThrows(IllegalArgumentException.class, () -> list.updateTask(orphan));
    }

    @Test
    void updateTask_addsDependencies_blocksExecution() {
        String idA = UUID.randomUUID().toString();
        String idB = UUID.randomUUID().toString();

        var taskA = new SharedTaskList.TaskItem(
                idA, "A", "desc", SharedTaskList.TaskStatus.PENDING,
                null, null, List.of(), null, null, false, 0, Instant.now(), null);
        var taskB = new SharedTaskList.TaskItem(
                idB, "B", "desc", SharedTaskList.TaskStatus.PENDING,
                null, null, List.of(), null, null, false, 1, Instant.now(), null);

        list.addTask(taskA);
        list.addTask(taskB);

        // Both executable initially (no deps)
        assertEquals(2, list.findExecutableTasks().size());

        // Update B to depend on A
        var taskBWithDep = new SharedTaskList.TaskItem(
                idB, "B", "desc", SharedTaskList.TaskStatus.PENDING,
                null, null, List.of(idA), null, null, false, 1, Instant.now(), null);
        list.updateTask(taskBWithDep);

        // Only A should be executable now
        var executable = list.findExecutableTasks();
        assertEquals(1, executable.size(), "Only A should be executable after B gains dep on A");
        assertEquals(idA, executable.getFirst().id());

        // List still has exactly 2 tasks
        assertEquals(2, list.size(), "updateTask must not change list size");
    }

    // --- Additional branch coverage ---

    @Test
    void assignTask_fromAssigned_throws() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent");

        // Trying to assign again should throw (already ASSIGNED)
        assertThrows(IllegalStateException.class,
                () -> list.assignTask(task.id(), "agent-2", "Agent2"));
    }

    @Test
    void completeTask_nonexistentId_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> list.completeTask("nonexistent", "result"));
    }

    @Test
    void verifyTask_nonexistentId_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> list.verifyTask("nonexistent", true, "note"));
    }

    @Test
    void verifyTask_fromPending_throws() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task", "desc", 0));
        assertThrows(IllegalStateException.class,
                () -> list.verifyTask(task.id(), true, "note"));
    }

    @Test
    void failTask_nonexistentId_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> list.failTask("nonexistent", "reason"));
    }

    @Test
    void failTask_fromCompleted() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent");
        list.startTask(task.id());
        list.completeTask(task.id(), "done");

        var failed = list.failTask(task.id(), "actually wrong");
        assertEquals(SharedTaskList.TaskStatus.FAILED, failed.status());
    }

    @Test
    void failTask_fromFailed_throws() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent");
        list.startTask(task.id());
        list.failTask(task.id(), "failed");

        // Already failed — can't fail again
        assertThrows(IllegalStateException.class,
                () -> list.failTask(task.id(), "fail again"));
    }

    @Test
    void setTasks_null_createsEmptyList() {
        list.addTask(new SharedTaskList.TaskItem("Task", "desc", 0));
        assertFalse(list.isEmpty());

        list.setTasks(null);
        assertTrue(list.isEmpty());
        assertEquals(0, list.size());
    }

    @Test
    void sizeAndIsEmpty_basicOperations() {
        assertTrue(list.isEmpty());
        assertEquals(0, list.size());

        list.addTask(new SharedTaskList.TaskItem("Task", "desc", 0));
        assertFalse(list.isEmpty());
        assertEquals(1, list.size());
    }

    @Test
    void findExecutableTasks_withNonexistentDep_notExecutable() {
        var id = UUID.randomUUID().toString();
        var task = new SharedTaskList.TaskItem(
                id, "Task", "desc", SharedTaskList.TaskStatus.PENDING,
                null, null, List.of("nonexistent-dep-id"), null, null, false, 0, Instant.now(), null);
        list.addTask(task);

        // Task depends on a nonexistent ID — should NOT be executable
        assertTrue(list.findExecutableTasks().isEmpty());
    }

    @Test
    void failTask_fromVerified_throws() {
        var task = list.addTask(new SharedTaskList.TaskItem("Task", "desc", 0));
        list.assignTask(task.id(), "agent-1", "Agent");
        list.startTask(task.id());
        list.completeTask(task.id(), "done");
        list.verifyTask(task.id(), true, "good");

        // VERIFIED is terminal — can't fail
        assertThrows(IllegalStateException.class,
                () -> list.failTask(task.id(), "no"));
    }

    // =========================================================================
    // Concurrency / Deadlock Tests
    // =========================================================================

    /**
     * Verifies that findExecutableTasks (which internally calls findById via
     * allDependenciesSatisfied) does not deadlock due to reentrant locking. The
     * synchronized findExecutableTasks calls allDependenciesSatisfied which calls
     * findById (also synchronized) — reentrant, but worth proving.
     */
    @Test
    void findExecutableTasks_withDependencies_noReentrantDeadlock() throws Exception {
        // Set up a dependency chain: task2 depends on task1
        var task1 = list.addTask(new SharedTaskList.TaskItem("Task 1", "desc", 0));
        var task2 = list.addTask(new SharedTaskList.TaskItem(
                UUID.randomUUID().toString(), "Task 2", "depends on task1",
                SharedTaskList.TaskStatus.PENDING, null, null,
                List.of(task1.id()), null, null, false, 0, Instant.now(), null));
        list.updateTask(task2);

        // If reentrant locking fails, this would deadlock.
        // Use a timeout to detect deadlock rather than hanging forever.
        var future = CompletableFuture.supplyAsync(() -> list.findExecutableTasks());
        var result = future.get(5, TimeUnit.SECONDS);

        // task1 has no deps → executable; task2 depends on uncompleted task1 → not
        // executable
        assertEquals(1, result.size());
        assertEquals(task1.id(), result.get(0).id());
    }

    /**
     * Verifies that detectCycles (synchronized) calling findById (also
     * synchronized) inside DFS does not deadlock.
     */
    @Test
    void detectCycles_noReentrantDeadlock() throws Exception {
        // Create tasks with dependencies that form a chain (no cycle)
        var task1 = list.addTask(new SharedTaskList.TaskItem("Task 1", "desc", 0));
        var task2Id = UUID.randomUUID().toString();
        var task2 = new SharedTaskList.TaskItem(
                task2Id, "Task 2", "depends on task1",
                SharedTaskList.TaskStatus.PENDING, null, null,
                List.of(task1.id()), null, null, false, 0, Instant.now(), null);
        list.addTask(task2);

        var future = CompletableFuture.supplyAsync(() -> list.detectCycles());
        var result = future.get(5, TimeUnit.SECONDS);
        assertTrue(result.isEmpty(), "No cycles expected");
    }

    /**
     * Stress test: multiple threads performing lifecycle transitions on different
     * tasks simultaneously. Verifies no deadlock and no data corruption.
     */
    @Test
    void parallelLifecycleTransitions_noDeadlockOrCorruption() throws Exception {
        int taskCount = 50;
        var latch = new CountDownLatch(1);
        var errors = new CopyOnWriteArrayList<Throwable>();
        var threads = new ArrayList<Thread>();

        // Pre-populate tasks
        var taskIds = new ArrayList<String>();
        for (int i = 0; i < taskCount; i++) {
            var task = list.addTask(new SharedTaskList.TaskItem("Task " + i, "desc " + i, i));
            taskIds.add(task.id());
        }

        // Each thread drives one task through the full lifecycle
        for (String taskId : taskIds) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    latch.await(); // All threads start simultaneously
                    list.assignTask(taskId, "agent-" + taskId, "Agent");
                    list.startTask(taskId);
                    list.completeTask(taskId, "result-" + taskId);
                    list.verifyTask(taskId, true, "ok");
                } catch (Throwable t) {
                    errors.add(t);
                }
            }));
        }

        // Release all threads at once for maximum contention
        latch.countDown();
        for (var thread : threads) {
            thread.join(10_000); // 10s timeout — deadlock detection
            assertFalse(thread.isAlive(), "Thread should have completed — possible deadlock");
        }

        assertTrue(errors.isEmpty(),
                "Unexpected errors during parallel transitions: " + errors);

        // All tasks should be VERIFIED
        for (String taskId : taskIds) {
            var task = list.findById(taskId);
            assertEquals(SharedTaskList.TaskStatus.VERIFIED, task.status(),
                    "Task " + taskId + " should be VERIFIED");
        }
    }

    /**
     * Stress test: interleaved read and write operations. Readers call
     * findExecutableTasks/all/size while writers add and transition tasks.
     */
    @Test
    void concurrentReadWriteInterleaving_noDeadlock() throws Exception {
        var latch = new CountDownLatch(1);
        var errors = new CopyOnWriteArrayList<Throwable>();
        int writerCount = 20;
        int readerCount = 20;
        var threads = new ArrayList<Thread>();

        // Writers: add tasks and transition them
        for (int i = 0; i < writerCount; i++) {
            final int idx = i;
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    latch.await();
                    var task = list.addTask(new SharedTaskList.TaskItem("Task " + idx, "desc", idx));
                    list.assignTask(task.id(), "agent-" + idx, "Agent " + idx);
                    list.startTask(task.id());
                    list.completeTask(task.id(), "done " + idx);
                } catch (Throwable t) {
                    errors.add(t);
                }
            }));
        }

        // Readers: continuously query the list
        for (int i = 0; i < readerCount; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    latch.await();
                    for (int j = 0; j < 100; j++) {
                        list.findExecutableTasks();
                        list.all();
                        list.size();
                        list.isEmpty();
                    }
                } catch (Throwable t) {
                    errors.add(t);
                }
            }));
        }

        latch.countDown();
        for (var thread : threads) {
            thread.join(10_000);
            assertFalse(thread.isAlive(), "Thread should have completed — possible deadlock");
        }

        assertTrue(errors.isEmpty(),
                "Unexpected errors during concurrent R/W: " + errors);
        assertEquals(writerCount, list.size());
    }

    /**
     * Two threads race to assign the same PENDING task. Exactly one should succeed
     * and one should fail (the task is no longer PENDING after the first assign).
     */
    @Test
    void raceCondition_doubleAssign_exactlyOneWins() throws Exception {
        var task = list.addTask(new SharedTaskList.TaskItem("Contested Task", "desc", 0));
        var latch = new CountDownLatch(1);
        var successes = new AtomicInteger(0);
        var expectedFailures = new AtomicInteger(0);
        var unexpectedErrors = new CopyOnWriteArrayList<Throwable>();

        var t1 = Thread.ofVirtual().start(() -> {
            try {
                latch.await();
                list.assignTask(task.id(), "agent-1", "Agent 1");
                successes.incrementAndGet();
            } catch (IllegalStateException e) {
                expectedFailures.incrementAndGet();
            } catch (Throwable t) {
                unexpectedErrors.add(t);
            }
        });

        var t2 = Thread.ofVirtual().start(() -> {
            try {
                latch.await();
                list.assignTask(task.id(), "agent-2", "Agent 2");
                successes.incrementAndGet();
            } catch (IllegalStateException e) {
                expectedFailures.incrementAndGet();
            } catch (Throwable t) {
                unexpectedErrors.add(t);
            }
        });

        latch.countDown();
        t1.join(5000);
        t2.join(5000);

        assertTrue(unexpectedErrors.isEmpty(),
                "Unexpected errors during race: " + unexpectedErrors);
        assertEquals(1, successes.get(), "Exactly one thread should win the assignment");
        assertEquals(1, expectedFailures.get(), "Exactly one thread should fail with IllegalStateException");

        var updated = list.findById(task.id());
        assertEquals(SharedTaskList.TaskStatus.ASSIGNED, updated.status());
    }

    /**
     * Verifies that getTasks() returns a defensive copy, so callers cannot corrupt
     * internal state by modifying the returned list.
     */
    @Test
    void getTasks_returnsDefensiveCopy_internalStateIsolated() {
        list.addTask(new SharedTaskList.TaskItem("Task 1", "desc", 0));
        list.addTask(new SharedTaskList.TaskItem("Task 2", "desc", 1));

        var copy = list.getTasks();
        assertEquals(2, copy.size());

        // Modifying the returned list must NOT affect internal state
        int sizeBefore = list.size();
        copy.add(new SharedTaskList.TaskItem("Sneaky Task", "injected", 99));
        assertEquals(sizeBefore, list.size(),
                "getTasks() should return a defensive copy — internal state must be unchanged");
    }

    /**
     * Stress test: concurrent lifecycle transitions mixed with findExecutableTasks
     * calls that trigger allDependenciesSatisfied → findById reentrant path. This
     * is the most realistic contention scenario from GroupConversationService.
     */
    @Test
    void realisticContention_lifecycleWithDependencyQueries() throws Exception {
        // Create a realistic task graph: 5 root tasks, 5 dependent tasks
        var rootIds = new ArrayList<String>();
        for (int i = 0; i < 5; i++) {
            var task = list.addTask(new SharedTaskList.TaskItem("Root " + i, "desc", 0));
            rootIds.add(task.id());
        }
        for (int i = 0; i < 5; i++) {
            var depTask = new SharedTaskList.TaskItem(
                    UUID.randomUUID().toString(), "Dep " + i, "depends on root " + i,
                    SharedTaskList.TaskStatus.PENDING, null, null,
                    List.of(rootIds.get(i)), null, null, false, 1, Instant.now(), null);
            list.addTask(depTask);
        }

        var latch = new CountDownLatch(1);
        var errors = new CopyOnWriteArrayList<Throwable>();
        var threads = new ArrayList<Thread>();

        // 5 threads drive root tasks through lifecycle
        for (String rootId : rootIds) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    latch.await();
                    list.assignTask(rootId, "agent-root", "Root Agent");
                    list.startTask(rootId);
                    // Interleave queries between transitions
                    list.findExecutableTasks();
                    list.completeTask(rootId, "done");
                    list.findExecutableTasks(); // Should now unlock dependent tasks
                } catch (Throwable t) {
                    errors.add(t);
                }
            }));
        }

        // 5 query threads hammering findExecutableTasks and detectCycles
        for (int i = 0; i < 5; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    latch.await();
                    for (int j = 0; j < 200; j++) {
                        list.findExecutableTasks();
                        if (j % 20 == 0) {
                            list.detectCycles();
                        }
                    }
                } catch (Throwable t) {
                    errors.add(t);
                }
            }));
        }

        latch.countDown();
        for (var thread : threads) {
            thread.join(15_000);
            assertFalse(thread.isAlive(), "Thread should have completed — possible deadlock");
        }

        assertTrue(errors.isEmpty(),
                "Unexpected errors during realistic contention: " + errors);

        // All root tasks should be COMPLETED
        for (String rootId : rootIds) {
            var task = list.findById(rootId);
            assertEquals(SharedTaskList.TaskStatus.COMPLETED, task.status());
        }
    }

    @Test
    void aReworkedTaskForgetsTheReviewerEditOfItsSupersededResult() {
        var item = new SharedTaskList.TaskItem("t1", "Do it", 0);
        list.addTask(item);
        String id = item.id();
        list.assignTask(id, "agent-a", "Agent A");
        list.startTask(id);
        list.submitForApproval(id, "first result");
        list.approveTaskWithEditedResult(id, "edited", new SharedTaskList.ReviewerEdit("bob", "2026-11-03T00:00:00Z", "abc", 12));
        assertEquals(1, list.getReviewerEdits().size());
        list.failTask(id, "verification failed");

        list.reworkTask(id, "try again");

        assertEquals(0, list.getReviewerEdits().size(), "an edit recorded against the superseded result no longer describes the task");
    }

    /**
     * The per-discussion cap bounds what members file with their task tools. A task
     * the run was seeded with keeps the agent that wrote it as its creator, for
     * peer verification, but no member of this discussion filed it.
     */
    @Test
    void theAgentFiledCapCountsOnlyTasksFiledThroughTheTaskTool() {
        for (int i = 0; i < 3; i++) {
            list.addTask(new SharedTaskList.TaskItem("handed off " + i, "from another team", 0).filedBy("source-agent"));
        }

        for (int i = 0; i < 3; i++) {
            var filed = list.addAgentTask("member task " + i, "", List.of(), 0, "member", "member", "Member", 3);
            assertTrue(filed.accepted(), "a seeded task used up the members' budget: " + filed.rejectionReason());
        }
        var overCap = list.addAgentTask("one too many", "", List.of(), 0, "member", "member", "Member", 3);

        assertFalse(overCap.accepted(), "the cap still holds for what members file");
        assertEquals(3, list.getAgentFiledTaskCount());
    }

    /** A filing the list refuses is not counted, and the count survives a save. */
    @Test
    void aRefusedFilingIsNotCountedAndTheCountIsPersisted() throws Exception {
        list.addAgentTask("same", "", List.of(), 0, "member", "member", "Member", 5);
        assertFalse(list.addAgentTask("same", "", List.of(), 0, "member", "member", "Member", 5).accepted(), "a duplicate subject");

        // As the discussion stores read it back: derived getters such as isEmpty are
        // written but not read.
        var mapper = new ObjectMapper().findAndRegisterModules().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        var restored = mapper.readValue(mapper.writeValueAsString(list), SharedTaskList.class);

        assertEquals(1, restored.getAgentFiledTaskCount(), "a resumed discussion keeps what its members filed");
    }

    // --- WP 3.1: a task's file parts survive every transition ---

    private static final AttachmentSelector PART = new AttachmentSelector("6560a1b2c3d4e5f6a7b8c9d0", "4-7", "u2", "0123456789abcdef");

    @Test
    void fileParts_surviveEveryTransition() {
        var task = list.addTask(new TaskItem("Chapter 2", "summarize", 0).withAttachments(List.of(PART)));
        String id = task.id();
        List<AttachmentSelector> parts = List.of(PART);

        assertEquals(parts, list.assignTask(id, "a", "A").attachments(), "assign");
        assertEquals(parts, list.startTask(id).attachments(), "start");
        assertEquals(parts, list.resetToAssigned(id).attachments(), "resetToAssigned");
        list.startTask(id);
        assertEquals(parts, list.submitForApproval(id, "draft").attachments(), "submitForApproval");
        assertEquals(parts, list.rejectTask(id, "no").attachments(), "reject");
        assertEquals(parts, list.reworkTask(id, "again").attachments(), "rework");
        list.startTask(id);
        assertEquals(parts, list.submitForApproval(id, "draft").attachments());
        assertEquals(parts, list.approveTaskWithEditedResult(id, "edited", null).attachments(), "approveWithEdit");
        assertEquals(parts, list.verifyTask(id, false, "wrong").attachments(), "verify");
        assertEquals(parts, list.resetFromAnyToAssigned(id, "retry").attachments(), "resetFromAny");
        list.startTask(id);
        assertEquals(parts, list.completeTask(id, "done").attachments(), "complete");

        var other = list.addTask(new TaskItem("Other", "x", 0).withAttachments(List.of(PART)));
        list.assignTask(other.id(), "a", "A");
        list.startTask(other.id());
        list.submitForApproval(other.id(), "r");
        assertEquals(parts, list.approveTask(other.id()).attachments(), "approve");
        var third = list.addTask(new TaskItem("Third", "x", 0).withAttachments(List.of(PART)));
        assertEquals(parts, list.failTask(third.id(), "boom").attachments(), "fail");
        assertEquals(parts, third.filedBy("a").attachments(), "filedBy");
        assertEquals(parts, third.withBet(null).attachments(), "withBet");
    }

    @Test
    void aTaskWithoutFileParts_hasAnEmptyList_neverNull() {
        assertEquals(List.of(), new TaskItem("s", "d", 0).attachments());
        assertEquals(List.of(), new TaskItem("id", "s", "d", SharedTaskList.TaskStatus.PENDING, null, null, List.of(), null, null, false, 0,
                Instant.now(), null, null, null, null).attachments());
    }

    @Test
    void configuredTasksMaterialized_survivesARoundTrip() throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        list.setConfiguredTasksMaterialized(true);

        var restored = mapper.readValue(mapper.writeValueAsString(list), SharedTaskList.class);

        assertTrue(restored.isConfiguredTasksMaterialized());
        assertFalse(mapper.readValue("{\"tasks\":[]}", SharedTaskList.class).isConfiguredTasksMaterialized(),
                "a document written before the flag reads false");
    }
}
