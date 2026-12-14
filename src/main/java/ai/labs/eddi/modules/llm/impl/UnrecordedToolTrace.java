/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The tool trace a model phase wrote before it failed, carried on the failure
 * itself.
 * <p>
 * A task stores its {@code langchain:trace:} entry once its model phase has
 * returned, from the result. A phase that throws returns nothing, so the tool
 * calls it completed before the failure — a write that really happened among
 * them — used to vanish from the step, and the next turn's {@code toolContext}
 * could not show the model that the write was already made: it might make it
 * again. The pause exit already carries its trace
 * ({@code ToolApprovalRequiredException}'s batch); this is the same thing for
 * the failure exit, built like {@link UnrecordedSpend}.
 * <p>
 * The tool loop attaches it ({@link #attach}) as a suppressed throwable, so it
 * survives being wrapped as a cause. A cascade drains a failed step's trace
 * into its run's trace and attaches the run's trace to the failure it finally
 * throws; {@code LlmTask} drains what reaches it ({@link #drain}) and stores it
 * uncommitted. A carrier is drained at most once, so nothing is stored twice.
 */
final class UnrecordedToolTrace extends RuntimeException {

    private final transient List<Map<String, Object>> trace;
    private final AtomicBoolean drained = new AtomicBoolean();

    private UnrecordedToolTrace(List<Map<String, Object>> trace) {
        super("unrecorded model-phase tool trace", null, false, false);
        this.trace = trace;
    }

    /**
     * Attaches a copy of {@code trace} to {@code failure}; nothing when it is
     * empty. Returns {@code failure}, so a throw site can read
     * {@code throw attach(new X(..), trace)}.
     */
    static <T extends Throwable> T attach(T failure, List<Map<String, Object>> trace) {
        if (failure != null && trace != null && !trace.isEmpty()) {
            failure.addSuppressed(new UnrecordedToolTrace(new ArrayList<>(trace)));
        }
        return failure;
    }

    /**
     * Takes every trace carried by {@code failure}, its causes and their suppressed
     * throwables that has not been taken yet, in that order. Never null.
     */
    static List<Map<String, Object>> drain(Throwable failure) {
        List<Map<String, Object>> taken = new ArrayList<>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = failure; t != null && seen.add(t); t = t.getCause()) {
            for (Throwable suppressed : t.getSuppressed()) {
                if (suppressed instanceof UnrecordedToolTrace carrier && carrier.drained.compareAndSet(false, true)) {
                    taken.addAll(carrier.trace);
                }
            }
        }
        return taken;
    }
}
