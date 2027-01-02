/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.time.Duration;

/**
 * What reading one file may cost: time, memory it keeps, and memory it
 * allocates at all.
 *
 * <p>
 * A parser only stops if it asks. So a loop over a file's content calls
 * {@link #check()} as it goes, and the XML readers ask between events and
 * whenever they read on ({@link OpenXmlPackage#readerFor}).
 * <ul>
 * <li><b>Time.</b> An interrupted thread is past its time too:
 * {@link ExtractionPool} interrupts when the caller gave up.</li>
 * <li><b>Kept.</b> Every string or entry that is held beyond the XML element it
 * came from is charged as it is read ({@link #keep}), whatever it is for, so
 * the sum is bounded without knowing which field a file is going to abuse.</li>
 * <li><b>Allocated.</b> The bytes this thread has allocated since the budget
 * was made, as the JVM counts them, against the bytes the file unpacked to
 * ({@link #checkAllocated}). What is live can never be more, so this holds for
 * what nobody thought of charging: a small file cannot take much, whatever is
 * in it. It counts garbage as well, so for a large file it is only the last
 * resort behind the other two.</li>
 * </ul>
 * Each limit refuses the file before the heap is in danger; an
 * {@code OutOfMemoryError} would end the server.
 */
public final class ExtractionBudget {

    /** Longer than any extraction; keeps the arithmetic from overflowing. */
    private static final Duration LONGEST = Duration.ofDays(1);

    /** Characters and entries one file may keep, see {@link #keep}. */
    static final long MAX_KEPT = 96L * 1024 * 1024;

    /** What an entry costs besides its characters: the objects around it. */
    static final int ENTRY = 64;

    /** What reading any file may allocate, however small. */
    static final long BASE_ALLOCATION = 192L * 1024 * 1024;

    /**
     * What it may allocate besides for each byte it unpacked to. Ordinary Office
     * files take 20 to 50, depending on how much of the parser the JVM has
     * compiled; this must never refuse one of them.
     */
    static final int ALLOCATION_PER_BYTE = 200;

    private static final ThreadMXBean THREADS = allocationCounter();

    private final long startedAt = System.nanoTime();
    private final long time;
    private final String what;
    private final Thread thread = Thread.currentThread();
    private final long allocatedBefore = allocated();
    private long kept;
    private long unpacked;

    private ExtractionBudget(Duration duration, String what) {
        this.time = (duration.compareTo(LONGEST) > 0 ? LONGEST : duration).toNanos();
        this.what = what;
    }

    /**
     * For the thread that calls, which must be a platform thread: the JVM does not
     * count what a virtual one allocates, and the third limit would be none.
     *
     * @param duration
     *            how long the extraction may take from now on
     * @param what
     *            what the uploader calls the file ("workbook"), for the message
     * @throws IllegalStateException
     *             on a virtual thread
     */
    public static ExtractionBudget after(Duration duration, String what) {
        if (Thread.currentThread().isVirtual()) {
            throw new IllegalStateException("The memory a virtual thread takes is not counted: read files on ExtractionPool");
        }
        return new ExtractionBudget(duration, what);
    }

    /** Whether the time is up, or nobody waits any more. */
    public boolean passed() {
        return System.nanoTime() - startedAt >= time || Thread.currentThread().isInterrupted();
    }

    /**
     * @throws UnreadableDocumentException
     *             when the time is up
     */
    public void check() {
        if (passed()) {
            throw new UnreadableDocumentException("This " + what + " took too long to read. Split it into smaller files and upload those.");
        }
    }

    /** Counts what the file was found to hold, once unpacked. */
    void unpacked(long bytes) {
        unpacked += bytes;
    }

    /**
     * {@link #check()}, and that what was allocated so far is in proportion to the
     * file.
     */
    void checkAllocated() {
        check();
        if (allocatedSoFar() > BASE_ALLOCATION + ALLOCATION_PER_BYTE * unpacked) {
            throw tooLarge();
        }
    }

    /**
     * Charges a value that is kept, and hands it on.
     *
     * @throws UnreadableDocumentException
     *             when it is longer than {@code maxLength}, which no application
     *             writes, or the file keeps too much altogether
     */
    String keep(String value, int maxLength) {
        if (value != null) {
            requireShort(value, maxLength);
            charge(ENTRY + value.length());
        }
        return value;
    }

    /** Charges what is kept: characters, or {@link #ENTRY} for each object. */
    void charge(long amount) {
        kept += amount;
        if (kept > MAX_KEPT) {
            throw tooLarge();
        }
    }

    /**
     * @throws UnreadableDocumentException
     *             when a name or address is longer than any application writes
     */
    static void requireShort(String value, int maxLength) {
        if (value != null && value.length() > maxLength) {
            throw new UnreadableDocumentException("This file is damaged: a name in it is " + value.length() + " characters long.");
        }
    }

    UnreadableDocumentException tooLarge() {
        return new UnreadableDocumentException("This " + what + " takes too much memory to read. Split it into smaller files and upload those.");
    }

    /**
     * Bytes allocated since this budget was made; 0 on another thread than its own,
     * and where the JVM does not count them.
     */
    long allocatedSoFar() {
        return Thread.currentThread() == thread ? allocated() - allocatedBefore : 0;
    }

    private static long allocated() {
        return THREADS == null ? 0 : THREADS.getCurrentThreadAllocatedBytes();
    }

    private static ThreadMXBean allocationCounter() {
        return ManagementFactory.getThreadMXBean() instanceof ThreadMXBean counter && counter.isThreadAllocatedMemorySupported()
                && counter.isThreadAllocatedMemoryEnabled() ? counter : null;
    }
}
