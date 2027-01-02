/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.files;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Lets a few uploaded files at a time be read into memory, checked and stored
 * on this node, and keeps some of that room from any one user.
 *
 * <p>
 * Whoever waits longest goes next, unless their user already has
 * {@link #PER_USER} files in hand: then the next in line does.
 */
final class UploadGate {

    /** Files handled at once; at their size limit, the most that uploads hold. */
    static final int SLOTS = 4;

    /** Of those, one user's. */
    static final int PER_USER = 2;

    /** Files that may wait; more are refused at once. */
    static final int WAITERS = 32;

    /** Of those, one user's. */
    static final int WAITERS_PER_USER = 8;

    private static final class Waiter {
        private final String user;
        private boolean admitted;

        private Waiter(String user) {
            this.user = user;
        }
    }

    private final Map<String, Integer> active = new HashMap<>();
    private final List<Waiter> waiters = new ArrayList<>();
    private int taken;

    /**
     * Takes a slot; every true is followed by one {@link #leave}.
     *
     * @param user
     *            who uploads; null when nobody is signed in, which the limits per
     *            user do not apply to
     * @return false when none came free in time, or too many wait already
     */
    synchronized boolean enter(String user, Duration wait) {
        Waiter mine = new Waiter(user);
        waiters.add(mine);
        admit();
        if (mine.admitted) {
            return true;
        }
        boolean crowded = waiters.size() > WAITERS
                || user != null && waiters.stream().filter(waiter -> user.equals(waiter.user)).count() > WAITERS_PER_USER;
        long end = System.nanoTime() + wait.toNanos();
        try {
            while (!crowded && !mine.admitted && end - System.nanoTime() > 0) {
                TimeUnit.NANOSECONDS.timedWait(this, end - System.nanoTime());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        waiters.remove(mine);
        return mine.admitted;
    }

    synchronized void leave(String user) {
        taken--;
        if (user != null) {
            active.computeIfPresent(user, (name, files) -> files == 1 ? null : files - 1);
        }
        admit();
    }

    /** Gives free slots to those who wait, in order. */
    private void admit() {
        for (Iterator<Waiter> next = waiters.iterator(); taken < SLOTS && next.hasNext();) {
            Waiter waiter = next.next();
            if (waiter.user != null && active.getOrDefault(waiter.user, 0) >= PER_USER) {
                continue;
            }
            waiter.admitted = true;
            next.remove();
            taken++;
            if (waiter.user != null) {
                active.merge(waiter.user, 1, Integer::sum);
            }
        }
        notifyAll();
    }
}
