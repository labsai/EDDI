/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.alerts;

import ai.labs.eddi.engine.memory.model.StepAgentVersions;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The few values of a finished turn the {@code OUTPUT_MATCH} rules of its agent
 * read, copied off the turn — never the live conversation memory.
 *
 * @param properties
 *            the conversation properties the rules name (all of them on a cache
 *            miss), as plain values
 * @param outputText
 *            the turn's output text; {@code null} when no rule reads
 *            {@code output.json}, or when it is longer than
 *            {@link #MAX_OUTPUT_CHARS}
 * @param actions
 *            the turn's actions; {@code null} when no rule reads them
 * @param userId
 *            the conversation owner, kept only to record with a stored value
 *            for GDPR erasure; never shown or sent; may be {@code null}
 * @param capturedAt
 *            when the turn was copied, compared with an erasure fence; may be
 *            {@code null}
 * @param stepVersions
 *            the agent versions of every step of the conversation, this turn's
 *            last (see {@link StepAgentVersions}) — what decides whether a
 *            value may be stored; empty when not known, and then none may
 */
public record TurnSnapshot(String conversationId, String agentId, Integer agentVersion, Map<String, Object> properties, String outputText,
        List<String> actions, String userId, Instant capturedAt, List<Set<Integer>> stepVersions) {

    /** The longest output that is copied (and parsed as JSON). */
    public static final int MAX_OUTPUT_CHARS = 64 * 1024;

    public TurnSnapshot {
        properties = properties == null ? Map.of() : properties;
        stepVersions = stepVersions == null ? List.of() : stepVersions;
    }

    /** A snapshot without the conversation owner. */
    public TurnSnapshot(String conversationId, String agentId, Integer agentVersion, Map<String, Object> properties, String outputText,
            List<String> actions) {
        this(conversationId, agentId, agentVersion, properties, outputText, actions, null, null, null);
    }

    /** A snapshot without a capture time. */
    public TurnSnapshot(String conversationId, String agentId, Integer agentVersion, Map<String, Object> properties, String outputText,
            List<String> actions, String userId) {
        this(conversationId, agentId, agentVersion, properties, outputText, actions, userId, null, null);
    }
}
