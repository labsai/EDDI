/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.guardrails;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The source texts of one turn, bounded. Built per evaluation and only for a
 * task that configures a guardrail reading them; it is not stored.
 */
public final class TurnSources {

    /** No source texts, nothing cut. */
    public static final TurnSources EMPTY = new TurnSources(List.of(), Set.of());

    private final List<SourceText> texts;
    private final Set<String> cutKinds;
    /** What a guardrail derived from these texts, kept as long as they are. */
    private final Map<Object, Object> derived = new ConcurrentHashMap<>();

    /**
     * @param cutKinds
     *            the kinds of which something was left out or shortened because a
     *            cap was reached (or a contributor failed): a check that finds
     *            nothing in such a kind has not seen all of it
     */
    public TurnSources(List<SourceText> texts, Set<String> cutKinds) {
        this.texts = texts != null ? List.copyOf(texts) : List.of();
        this.cutKinds = cutKinds != null ? Set.copyOf(cutKinds) : Set.of();
    }

    public List<SourceText> texts() {
        return texts;
    }

    public Set<String> cutKinds() {
        return cutKinds;
    }

    /**
     * A value computed once per key for these sources (e.g. their tokens), so a
     * check of several argument fields or reprompts does not compute it again.
     */
    @SuppressWarnings("unchecked")
    public <T> T derived(Object key, Supplier<T> compute) {
        return (T) derived.computeIfAbsent(key, k -> compute.get());
    }
}
