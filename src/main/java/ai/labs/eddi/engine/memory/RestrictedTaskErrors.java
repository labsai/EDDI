/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.modules.apicalls.impl.StoredReferenceRefusedException;
import ai.labs.eddi.secrets.SecretResolver;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Task errors whose text names an agent's vault references, and who reads them.
 * <p>
 * A task a vault reference stopped (no such secret, not granted, host not
 * allowed) used to report EDDI's own refusal, {@code ${vault:name}} included,
 * in {@code taskErrors}, which every caller of the conversation can read. The
 * entry now carries a <b>generic sentence</b>, so every reader is safe without
 * knowing about this rule: the REST answers, the stream, {@code /v1}, MCP, A2A,
 * the channels and an export. The full text is kept apart, as the step datum
 * {@link MemoryKeys#RESTRICTED_TASK_ERRORS}, which no projection returns. Only
 * a surface that knows its caller may read the agent's configuration puts it
 * back, with {@link #reveal}.
 * <p>
 * An entry stored before this rule existed holds the full text itself. It is
 * recognised by the reference it quotes and made generic when it is read.
 */
public final class RestrictedTaskErrors {

    /** What the turn's caller is told instead of the refusal's own text. */
    public static final String GENERIC_MISCONFIGURED_MESSAGE = "This agent's configuration cannot run. "
            + "An administrator can see the reason in the server log.";
    public static final String GENERIC_NOT_GRANTED_MESSAGE = "This agent is not allowed to use a secret it needs. "
            + "Ask an administrator to check the agent's secret grants.";
    public static final String GENERIC_CHANGING_MESSAGE = "A secret this agent needs is being changed. Retry shortly.";

    /** Prefix of the step datum strict write keeps a failed task's digest under. */
    public static final String TASK_ERROR_DATUM_PREFIX = "taskError:";

    /** The position of the entry in the step's {@code taskErrors} list. */
    private static final String KEY_ENTRY = "entry";

    private RestrictedTaskErrors() {
    }

    /**
     * The full text of one withheld entry of a projected snapshot.
     *
     * @param output
     *            index in the snapshot's {@code conversationOutputs}
     * @param entry
     *            index in that output's {@code taskErrors}
     * @param turnError
     *            whether the snapshot's {@code error} was read from this entry
     */
    public record Detail(int output, int entry, String text, String message, boolean turnError) {
    }

    /**
     * A withheld failure on its way to a stream: the agent whose configuration it
     * describes, and the full text for a client that may read that configuration.
     */
    public record Failure(String agentId, String summary) {
    }

    /**
     * The generic sentence for a failure that a vault reference or another
     * {@link AgentConfigurationRefusal} caused, or {@code null} when the failure's
     * own text may be shown to every caller.
     * <p>
     * Judged by the exception, and by the text as well: a refusal is rewrapped on
     * its way up (an api call keeps only the message), and what must not reach the
     * caller is the reference, whichever class carried it.
     */
    public static String genericMessage(Throwable failure, String text) {
        if (StoredReferenceRefusedException.causedBy(failure)) {
            return StoredReferenceRefusedException.CHAT_MESSAGE;
        }
        Throwable current = failure;
        for (int depth = 0; current != null && depth < AgentConfigurationRefusal.MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof SecretResolver.SecretChangingException) {
                return GENERIC_CHANGING_MESSAGE;
            }
            if (current instanceof SecretResolver.SecretMissingException) {
                return GENERIC_MISCONFIGURED_MESSAGE;
            }
            if (current instanceof SecretResolver.SecretNotGrantedException) {
                return GENERIC_NOT_GRANTED_MESSAGE;
            }
            Throwable cause = current.getCause();
            current = cause == current ? null : cause;
        }
        return AgentConfigurationRefusal.find(failure) != null || namesVaultReference(text) || namesSteeredProvider(text)
                ? GENERIC_MISCONFIGURED_MESSAGE
                : null;
    }

    /** Whether {@code text} quotes the refusal of a steerable provider (#1621). */
    private static boolean namesSteeredProvider(String text) {
        return text != null && text.contains(LlmProviderAuthorPolicy.STEERED);
    }

    /**
     * Whether {@code text} quotes a vault reference. The opener is enough: a digest
     * is cut at a fixed length, which can fall inside the reference.
     */
    static boolean namesVaultReference(String text) {
        return text != null && (text.contains("${vault:") || text.contains("${eddivault:"));
    }

    /**
     * What the step keeps about an entry whose own text every caller may read: that
     * it was judged. Without it, a new entry that lost another kind of reference
     * (${caller:token}) looks like one an earlier release stored.
     */
    public static Map<String, Object> judged(int entry, Object taskId) {
        var judged = new LinkedHashMap<String, Object>();
        judged.put(KEY_ENTRY, entry);
        judged.put(TurnError.KEY_TASK_ID, String.valueOf(taskId));
        return judged;
    }

    /** What the step keeps about a withheld entry. */
    public static Map<String, Object> stored(int entry, String text, String message) {
        var stored = new LinkedHashMap<String, Object>();
        stored.put(KEY_ENTRY, entry);
        stored.put(TurnError.KEY_TEXT, text);
        stored.put(TurnError.KEY_MESSAGE, message);
        return stored;
    }

    /**
     * {@code taskErrors} of one projected output as every caller may read it. The
     * given value is never changed: it can be the live conversation's own list.
     *
     * @param details
     *            receives the full text of each entry that was withheld
     */
    static Object withhold(Object taskErrors, ConversationStepSnapshot step, int output, boolean lastOutput, List<Detail> details) {
        if (!(taskErrors instanceof List<?> entries)) {
            return taskErrors;
        }
        Map<Integer, Map<?, ?>> kept = keptIn(step);
        List<Object> rendered = new ArrayList<>(entries.size());
        for (int index = 0; index < entries.size(); index++) {
            Object entry = entries.get(index);
            boolean turnError = lastOutput && index == entries.size() - 1;
            Map<?, ?> full = kept.get(index);
            if (full != null && full.get(TurnError.KEY_TEXT) == null) {
                // Judged when it was written, and found to be for every caller.
                rendered.add(entry);
                continue;
            }
            if (full != null) {
                details.add(new Detail(output, index, text(full.get(TurnError.KEY_TEXT)), text(full.get(TurnError.KEY_MESSAGE)), turnError));
            } else if (entry instanceof Map<?, ?> map && quotesReference(map)) {
                details.add(new Detail(output, index, text(map.get(TurnError.KEY_TEXT)), text(map.get(TurnError.KEY_MESSAGE)), turnError));
                entry = genericCopy(map);
            }
            rendered.add(entry);
        }
        return rendered;
    }

    private static Map<Integer, Map<?, ?>> keptIn(ConversationStepSnapshot step) {
        Map<Integer, Map<?, ?>> kept = new LinkedHashMap<>();
        if (step == null || step.getWorkflows() == null) {
            return kept;
        }
        for (var workflow : step.getWorkflows()) {
            if (workflow == null || workflow.getLifecycleTasks() == null) {
                continue;
            }
            for (var datum : workflow.getLifecycleTasks()) {
                if (datum != null && MemoryKeys.RESTRICTED_TASK_ERRORS.key().equals(datum.getKey()) && datum.getResult() instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> map && map.get(KEY_ENTRY) instanceof Number entry) {
                            kept.put(entry.intValue(), map);
                        }
                    }
                }
            }
        }
        return kept;
    }

    /**
     * What a digest stored by an earlier release holds in place of a reference: it
     * cut everything between the braces and left the dollar sign. Which kind of
     * reference it was is no longer known, so any of them is taken for one.
     */
    private static final String CUT_REFERENCE = "$(details omitted)";

    /**
     * Whether a stored digest came from a reference, whole or cut by an earlier
     * release. Only for a digest the step does not mark as {@link #judged}.
     */
    private static boolean storedReference(String text) {
        return namesVaultReference(text) || text != null && text.contains(CUT_REFERENCE);
    }

    private static boolean quotesReference(Map<?, ?> entry) {
        return storedReference(text(entry.get(TurnError.KEY_TEXT))) || storedReference(text(entry.get(TurnError.KEY_MESSAGE)));
    }

    private static Map<String, Object> genericCopy(Map<?, ?> entry) {
        var copy = new LinkedHashMap<String, Object>();
        entry.forEach((key, value) -> copy.put(String.valueOf(key), value));
        copy.put(TurnError.KEY_TEXT, genericDigest(text(entry.get(TurnError.KEY_TASK_ID))));
        if (entry.containsKey(TurnError.KEY_MESSAGE)) {
            copy.put(TurnError.KEY_MESSAGE, GENERIC_MISCONFIGURED_MESSAGE);
        }
        return copy;
    }

    private static String genericDigest(String taskId) {
        return taskId == null ? GENERIC_MISCONFIGURED_MESSAGE : digest(taskId, GENERIC_MISCONFIGURED_MESSAGE);
    }

    /** The digest sentence of a failed task. */
    public static String digest(Object taskId, String message) {
        return String.format("Task '%s' failed: %s", taskId, message);
    }

    /**
     * The value of a step datum as every caller may read it: a digest strict write
     * stored before this rule ({@value #TASK_ERROR_DATUM_PREFIX}…) is made generic
     * when it quotes a reference.
     */
    static Object withholdDatum(String key, Object value, ConversationStepSnapshot step) {
        if (key == null || !key.startsWith(TASK_ERROR_DATUM_PREFIX) || !(value instanceof String text) || !storedReference(text)) {
            return value;
        }
        String taskId = key.substring(TASK_ERROR_DATUM_PREFIX.length());
        boolean judged = keptIn(step).values().stream().anyMatch(kept -> taskId.equals(kept.get(TurnError.KEY_TASK_ID)));
        return judged ? value : genericDigest(taskId);
    }

    /**
     * The outputs of {@code snapshot} with every {@code taskErrors} entry as every
     * caller may read it, for a reader that hands out stored outputs without the
     * simple projection.
     */
    public static List<ConversationOutput> withholdIn(ConversationMemorySnapshot snapshot) {
        List<ConversationOutput> outputs = snapshot.getConversationOutputs();
        if (outputs == null) {
            return null;
        }
        // Outputs and steps of a drifted document do not line up; none is judged then.
        List<ConversationStepSnapshot> steps = snapshot.getConversationSteps();
        boolean paired = steps != null && steps.size() == outputs.size();
        List<ConversationOutput> rendered = new ArrayList<>(outputs.size());
        for (int index = 0; index < outputs.size(); index++) {
            ConversationOutput output = outputs.get(index);
            if (output == null || !(output.get(MemoryKeys.TASK_ERRORS) instanceof List<?>)) {
                rendered.add(output);
                continue;
            }
            var copy = new ConversationOutput();
            copy.putAll(output);
            copy.put(MemoryKeys.TASK_ERRORS,
                    withhold(output.get(MemoryKeys.TASK_ERRORS), paired ? steps.get(index) : null, index, false, new ArrayList<>()));
            rendered.add(copy);
        }
        return rendered;
    }

    /**
     * Removes the withheld texts from a stored snapshot that is about to be
     * returned whole, for a caller who may not read them. Changes {@code snapshot},
     * which must not be a live conversation's.
     */
    public static void strip(ConversationMemorySnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        snapshot.setConversationOutputs(withholdIn(snapshot));
        stripSteps(snapshot.getConversationSteps());
        stripSteps(snapshot.getRedoCache());
    }

    private static void stripSteps(Collection<ConversationStepSnapshot> steps) {
        if (steps == null) {
            return;
        }
        for (var step : steps) {
            if (step == null || step.getWorkflows() == null) {
                continue;
            }
            for (var workflow : step.getWorkflows()) {
                if (workflow == null || workflow.getLifecycleTasks() == null) {
                    continue;
                }
                for (var datum : workflow.getLifecycleTasks()) {
                    if (datum != null) {
                        datum.setResult(withholdDatum(datum.getKey(), datum.getResult(), step));
                    }
                }
            }
            for (var workflow : step.getWorkflows()) {
                if (workflow != null && workflow.getLifecycleTasks() != null) {
                    workflow.getLifecycleTasks()
                            .removeIf(datum -> datum != null && MemoryKeys.RESTRICTED_TASK_ERRORS.key().equals(datum.getKey()));
                }
            }
        }
    }

    /** Whether {@code snapshot} withholds a text {@link #reveal} would put back. */
    public static boolean hasDetail(SimpleConversationMemorySnapshot snapshot) {
        return snapshot != null && snapshot.getRestrictedTaskErrors() != null && !snapshot.getRestrictedTaskErrors().isEmpty();
    }

    /**
     * A copy of {@code snapshot} carrying the full texts, for a caller who may read
     * the agent's configuration. A copy, because callers waiting on one idempotency
     * key share the snapshot and need not have the same rights.
     */
    public static SimpleConversationMemorySnapshot reveal(SimpleConversationMemorySnapshot snapshot) {
        if (!hasDetail(snapshot)) {
            return snapshot;
        }
        SimpleConversationMemorySnapshot copy = snapshot.shallowCopy();
        List<ConversationOutput> outputs = snapshot.getConversationOutputs() == null ? null : new ArrayList<>(snapshot.getConversationOutputs());
        for (Detail detail : snapshot.getRestrictedTaskErrors()) {
            if (outputs != null && detail.output() < outputs.size()) {
                outputs.set(detail.output(), revealed(outputs.get(detail.output()), detail));
            }
            TurnError error = copy.getError();
            if (detail.turnError() && error != null && isGeneric(error.message())) {
                copy.setError(new TurnError(error.code(), error.retryable(), error.retryAfterMs(),
                        detail.text() != null ? detail.text() : detail.message(), error.taskId(), error.taskType(), error.errorType()));
            }
        }
        copy.setConversationOutputs(outputs);
        copy.setRestrictedTaskErrors(null);
        return copy;
    }

    /**
     * Whether an error's message is one of ours: the turn may also have failed for
     * a later reason (its write), which is not to be replaced by the task's.
     */
    private static boolean isGeneric(String message) {
        return message != null && (message.endsWith(GENERIC_MISCONFIGURED_MESSAGE) || message.endsWith(GENERIC_NOT_GRANTED_MESSAGE)
                || message.endsWith(GENERIC_CHANGING_MESSAGE) || message.endsWith(StoredReferenceRefusedException.CHAT_MESSAGE));
    }

    private static ConversationOutput revealed(ConversationOutput output, Detail detail) {
        if (output == null || !(output.get(MemoryKeys.TASK_ERRORS) instanceof List<?> entries) || detail.entry() >= entries.size()
                || !(entries.get(detail.entry()) instanceof Map<?, ?> entry)) {
            return output;
        }
        var full = new LinkedHashMap<Object, Object>(entry);
        full.put(TurnError.KEY_TEXT, detail.text());
        if (detail.message() != null) {
            full.put(TurnError.KEY_MESSAGE, detail.message());
        }
        List<Object> replaced = new ArrayList<>(entries);
        replaced.set(detail.entry(), full);
        var copy = new ConversationOutput();
        copy.putAll(output);
        copy.put(MemoryKeys.TASK_ERRORS, replaced);
        return copy;
    }

    private static String text(Object value) {
        return value != null ? value.toString() : null;
    }
}
