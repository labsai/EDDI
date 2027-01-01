/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.hitl.HitlToolCallPreview;
import ai.labs.eddi.engine.hitl.context.ApprovalContextViews;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionCandidate;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationStep;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationStepStack;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.secrets.sanitize.JsonArgumentRedactor;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.engine.memory.model.ContinuationWithdrawal;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import ai.labs.eddi.secrets.sanitize.UriRedactor;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.TurnError;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.util.*;
import java.util.function.Predicate;

import static ai.labs.eddi.engine.memory.MemoryKeys.*;
import static ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot.ConversationStepData;
import static ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot.SimpleConversationStep;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;

/**
 * @author ginccc
 */

@ApplicationScoped
public class ConversationMemoryUtilities {
    private static final Logger LOGGER = Logger.getLogger(ConversationMemoryUtilities.class);
    private static final String KEY_CONVERSATION_STEPS = "conversationSteps";
    private static final String KEY_CONVERSATION_OUTPUTS = "conversationOutputs";
    private static final String KEY_CONVERSATION_PROPERTIES = "conversationProperties";
    private static final String KEY_PROPERTIES = "properties";
    /** The parser's conversation-output entry for the matched expressions. */
    private static final String KEY_EXPRESSIONS_OUTPUT = "expressions";

    public static ConversationMemorySnapshot convertConversationMemory(IConversationMemory conversationMemory) {
        var snapshot = getMemorySnapshot(conversationMemory);

        for (var redoStep : conversationMemory.getRedoCache()) {
            var redoStepSnapshot = iterateConversationStep(redoStep);
            // A redo entry's output is not in snapshot.conversationOutputs — undo popped
            // it. Carry it on the step itself, or redo restores an empty turn.
            redoStepSnapshot.setConversationOutput(redoStep.getConversationOutput());
            snapshot.getRedoCache().push(redoStepSnapshot);
        }

        // getAllSteps() copies the whole step list on every call, so it is taken once:
        // calling it per iteration made each conversion quadratic in the step count.
        var allSteps = conversationMemory.getAllSteps();
        for (int i = allSteps.size() - 1; i >= 0; i--) {
            snapshot.getConversationSteps().add(iterateConversationStep(allSteps.get(i)));
        }

        snapshot.getConversationOutputs().addAll(conversationMemory.getConversationOutputs());
        snapshot.getConversationProperties().putAll(conversationMemory.getConversationProperties());
        // Deferred user-memory writes MUST round-trip: they are the only record that a
        // longTerm property in conversationProperties has not reached the user-memory
        // store yet. Dropping them here re-introduces the silent-write-loss the marker
        // exists to prevent (the next turn's baseline is taken from those very
        // properties, so an owed write would look "unchanged" forever).
        snapshot.getPendingLongTermWrites().addAll(conversationMemory.getPendingLongTermWrites());
        snapshot.getPendingLongTermWritesSince().putAll(conversationMemory.getPendingLongTermWritesSince());

        return snapshot;
    }

    private static ConversationMemorySnapshot getMemorySnapshot(IConversationMemory conversationMemory) {
        var snapshot = new ConversationMemorySnapshot();
        // The field initialiser is the LEGACY sentinel so key-less stored documents
        // read as legacy — a snapshot built from live memory is current by
        // definition and must say so explicitly.
        snapshot.setSchemaVersion(ConversationMemorySnapshot.CURRENT_SCHEMA_VERSION);
        // The revision this write is DERIVED from, not the one it will create: the
        // store filters on it and increments it, so a turn built on a snapshot that
        // another writer has already superseded is refused instead of overwriting it.
        snapshot.setRevision(conversationMemory.getRevision());
        // How many steps the document held when this memory was loaded. Lets the store
        // append the steps this turn added instead of rewriting the whole document; see
        // IConversationMemory#getPersistedStepCount.
        snapshot.setPersistedStepCount(conversationMemory.getPersistedStepCount());
        // Cluster fencing: the stored _fence is carried through so a full-document
        // write keeps it, and the running turn's token becomes the write's filter.
        // Both are null in single-node mode, which leaves the document untouched.
        snapshot.setFence(conversationMemory.getStoredFence());
        snapshot.setFenceToken(conversationMemory.getFenceToken());

        if (conversationMemory.getUserId() != null) {
            snapshot.setUserId(conversationMemory.getUserId());
        }

        // Unconditional, unlike the userId above: a null here is a meaningful value
        // (not verified) and skipping the write would let a re-store silently keep a
        // provenance the live memory no longer claims.
        snapshot.setResolutionProvenance(conversationMemory.getResolutionProvenance());
        snapshot.setOrigin(conversationMemory.getOrigin());
        snapshot.setEmailApprovalGate(conversationMemory.getEmailApprovalGate());
        snapshot.setToolCeiling(conversationMemory.getToolCeiling());
        snapshot.setA2aPeer(conversationMemory.isA2aPeer() ? Boolean.TRUE : null);

        if (conversationMemory.getConversationId() != null) {
            snapshot.setConversationId(conversationMemory.getConversationId());
        }

        snapshot.setAgentId(conversationMemory.getAgentId());
        snapshot.setAgentVersion(conversationMemory.getAgentVersion());
        snapshot.setCompatibilityGeneration(conversationMemory.getCompatibilityGeneration());
        snapshot.setStaleDescriptorAgentVersion(conversationMemory.getStaleDescriptorAgentVersion());
        snapshot.setConversationState(conversationMemory.getConversationState());
        snapshot.setHitlPausedWorkflowId(conversationMemory.getHitlPausedWorkflowId());
        snapshot.setHitlPausedAbsoluteTaskIndex(conversationMemory.getHitlPausedAbsoluteTaskIndex());
        snapshot.setHitlPausedAt(conversationMemory.getHitlPausedAt());
        snapshot.setHitlPauseReason(conversationMemory.getHitlPauseReason());
        snapshot.setHitlTimeoutPolicy(conversationMemory.getHitlTimeoutPolicy());
        snapshot.setHitlApprovalTimeout(conversationMemory.getHitlApprovalTimeout());
        snapshot.setHitlPauseType(conversationMemory.getHitlPauseType());
        snapshot.setHitlPendingToolCalls(conversationMemory.getHitlPendingToolCalls());
        snapshot.setHitlApprovalContext(conversationMemory.getHitlApprovalContext());
        snapshot.setHitlPlanHash(conversationMemory.getHitlPlanHash());
        // The continuation outbox record goes into the SAME document write as the step
        // that decided it, so a crash after the commit cannot lose the decision. It is
        // derived from the current step, never carried blindly: a later turn that did
        // not continue clears it by being written.
        snapshot.setPendingContinuation(ConversationContinuations.pendingOf(conversationMemory));
        snapshot.setContinuationWithdrawal(conversationMemory.getContinuationWithdrawal());
        return snapshot;
    }

    private static ConversationStepSnapshot iterateConversationStep(IConversationStep conversationStep) {
        var conversationStepSnapshot = new ConversationStepSnapshot();

        if (!conversationStep.isEmpty()) {
            var packageRunSnapshot = new WorkflowRunSnapshot();
            conversationStepSnapshot.getWorkflows().add(packageRunSnapshot);
            List<IData<?>> elements;
            // Under the step's monitor: what is written together under it (a delegated
            // cost and what it was charged for) is read together.
            synchronized (conversationStep) {
                elements = conversationStep.getAllElements();
            }
            for (var data : elements) {
                var resultSnapshot = new ResultSnapshot(data.getKey(), data.getResult(), data.getPossibleResults(), data.getTimestamp(),
                        data.getOriginWorkflowId(), data.isPublic(), data.isCommitted());
                resultSnapshot.setVerbatim(data.isVerbatim());
                packageRunSnapshot.getLifecycleTasks().add(resultSnapshot);
            }
        }

        return conversationStepSnapshot;
    }

    private static List<IConversationStep> iterateRedoCache(List<ConversationStepSnapshot> redoSteps) {
        List<IConversationStep> conversationSteps = new LinkedList<>();
        for (var redoStep : redoSteps) {
            // Null for documents written before the output was carried here; an empty
            // output then behaves exactly as it did before.
            var storedOutput = redoStep.getConversationOutput();
            IWritableConversationStep conversationStep = new ConversationStep(storedOutput != null ? storedOutput : new ConversationOutput());
            conversationSteps.add(conversationStep);
            for (var packageRunSnapshot : redoStep.getWorkflows()) {
                for (var resultSnapshot : packageRunSnapshot.getLifecycleTasks()) {
                    @SuppressWarnings("unchecked")
                    var data = new Data<Object>(resultSnapshot.getKey(), resultSnapshot.getResult(),
                            (List<Object>) resultSnapshot.getPossibleResults(), resultSnapshot.getTimestamp(), resultSnapshot.isPublic());
                    data.setCommitted(resultSnapshot.isCommitted());
                    data.setVerbatim(resultSnapshot.isVerbatim());
                    conversationStep.storeData(data);
                }
            }
        }

        return conversationSteps;
    }

    public static IConversationMemory convertConversationMemorySnapshot(ConversationMemorySnapshot snapshot) {
        var conversationMemory = new ConversationMemory(snapshot.getConversationId(), snapshot.getAgentId(), snapshot.getAgentVersion(),
                snapshot.getUserId());

        conversationMemory.setConversationState(snapshot.getConversationState());
        conversationMemory.setCompatibilityGeneration(snapshot.getCompatibilityGeneration());
        conversationMemory.setStaleDescriptorAgentVersion(snapshot.getStaleDescriptorAgentVersion());
        // The revision this memory is a view of. Every write derived from this memory
        // carries it, so the store can tell "built on the current document" from
        // "built on a document someone else has since replaced".
        conversationMemory.setRevision(snapshot.getRevision());
        conversationMemory.setStoredFence(snapshot.getFence());
        conversationMemory.setResolutionProvenance(snapshot.getResolutionProvenance());
        conversationMemory.setOrigin(snapshot.getOrigin());
        conversationMemory.setEmailApprovalGate(snapshot.getEmailApprovalGate());
        conversationMemory.setToolCeiling(snapshot.getToolCeiling());
        conversationMemory.setA2aPeer(Boolean.TRUE.equals(snapshot.getA2aPeer()));
        conversationMemory.setHitlPausedWorkflowId(snapshot.getHitlPausedWorkflowId());
        conversationMemory.setHitlPausedAbsoluteTaskIndex(snapshot.getHitlPausedAbsoluteTaskIndex());
        conversationMemory.setHitlPausedAt(snapshot.getHitlPausedAt());
        conversationMemory.setHitlPauseReason(snapshot.getHitlPauseReason());
        conversationMemory.setHitlTimeoutPolicy(snapshot.getHitlTimeoutPolicy());
        conversationMemory.setHitlApprovalTimeout(snapshot.getHitlApprovalTimeout());
        conversationMemory.setHitlPauseType(snapshot.getHitlPauseType());
        conversationMemory.setHitlPendingToolCalls(snapshot.getHitlPendingToolCalls());
        conversationMemory.setHitlApprovalContext(snapshot.getHitlApprovalContext());
        conversationMemory.setHitlPlanHash(snapshot.getHitlPlanHash());
        conversationMemory.setPendingContinuation(snapshot.getPendingContinuation());
        conversationMemory.setContinuationWithdrawal(snapshot.getContinuationWithdrawal());
        conversationMemory.getConversationProperties().putAll(snapshot.getConversationProperties());
        conversationMemory.setPendingLongTermWrites(snapshot.getPendingLongTermWrites());
        conversationMemory.setPendingLongTermWritesSince(snapshot.getPendingLongTermWritesSince());

        var redoSteps = iterateRedoCache(snapshot.getRedoCache());
        for (var redoStep : redoSteps) {
            conversationMemory.getRedoCache().add(redoStep);
        }

        var conversationSteps = snapshot.getConversationSteps();
        var conversationOutputs = snapshot.getConversationOutputs();
        if (conversationSteps.size() != conversationOutputs.size()) {
            // Legacy / drifted documents exist: the steps and outputs lists are written
            // independently, so a document from an older or interrupted writer can carry
            // different counts. Indexing steps by the OUTPUT index then threw
            // IndexOutOfBoundsException and failed the whole conversation load.
            LOGGER.warnf("Conversation '%s': %d conversation step(s) for %d conversation output(s) — "
                    + "pairing by index and skipping the drift.", LogSanitizer.sanitize(snapshot.getConversationId()), conversationSteps.size(),
                    conversationOutputs.size());
        }
        // The append baseline, and ONLY when the two lists agree: on a drifted document
        // the steps this turn adds cannot be identified by a single count, and leaving
        // it unknown routes the next write through the full-document replace, which
        // also repairs the drift.
        conversationMemory.setPersistedStepCount(conversationSteps.size() == conversationOutputs.size()
                ? conversationSteps.size()
                : ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT);

        for (int i = 0; i < conversationOutputs.size(); i++) {
            var conversationOutput = conversationOutputs.get(i);
            if (i > 0) {
                conversationMemory.startNextStep(conversationOutput);
            } else {
                conversationMemory.getConversationOutputs().get(i).putAll(conversationOutput);
            }

            if (i >= conversationSteps.size()) {
                continue;
            }
            var conversationStepSnapshot = conversationSteps.get(i);
            for (var packageRunSnapshot : conversationStepSnapshot.getWorkflows()) {
                for (var resultSnapshot : packageRunSnapshot.getLifecycleTasks()) {
                    @SuppressWarnings("unchecked")
                    var data = new Data<Object>(resultSnapshot.getKey(), resultSnapshot.getResult(),
                            (List<Object>) resultSnapshot.getPossibleResults(), resultSnapshot.getTimestamp(), resultSnapshot.isPublic());
                    data.setCommitted(resultSnapshot.isCommitted());
                    data.setVerbatim(resultSnapshot.isVerbatim());
                    conversationMemory.getCurrentStep().storeData(data);
                }
            }
        }

        return conversationMemory;
    }

    /**
     * Whether everything under {@code key} is masked as a credential. The token
     * counts are exempt: the name contains "token", which would mask three numbers.
     */
    private static boolean isCredentialValueKey(String key) {
        return !MemoryKeys.AUDIT_TOKEN_USAGE.equals(key) && SecretRedactionFilter.isCredentialFieldName(key);
    }

    /**
     * Sums {@code audit:cost} over every step of the conversation. The value is per
     * step — {@code LlmTask} accumulates it on the current step, and each new step
     * starts without one — so the conversation's spend is the sum, never any single
     * step's value. {@code null} when no step carried a cost, so a consumer can
     * tell "nothing priced ran" apart from a genuine total. Non-finite and negative
     * values are skipped: one NaN would poison the total and silently disable every
     * ceiling compared against it. A step's {@code audit:discarded_cost} — the
     * spend of undone steps a later turn discarded — is spend too and is summed
     * with it. The steps still in the redo cache are added by
     * {@link #conversationCost(List, List)}, so the total never drops on an undo.
     */
    static Double conversationCost(List<ConversationStepSnapshot> steps) {
        if (steps == null) {
            return null;
        }
        if (steps instanceof LazyStepSnapshots lazy) {
            // The current-step projection must not convert every step just to price
            // the conversation: the cost comes straight from the live steps.
            return lazy.conversationCost();
        }
        double total = 0.0;
        boolean found = false;
        for (var step : steps) {
            if (step == null || step.getWorkflows() == null) {
                continue;
            }
            for (var workflow : step.getWorkflows()) {
                if (workflow == null || workflow.getLifecycleTasks() == null) {
                    continue;
                }
                for (var result : workflow.getLifecycleTasks()) {
                    if (result != null && isSpendKey(result.getKey()) && result.getResult() instanceof Number cost
                            && Double.isFinite(cost.doubleValue()) && cost.doubleValue() >= 0.0) {
                        total += cost.doubleValue();
                        found = true;
                    }
                }
            }
        }
        return found ? total : null;
    }

    /**
     * The conversation's total spend as the snapshot reports it: the steps plus the
     * steps an undo moved to the redo cache. Without the redo cache the total
     * dropped between an undo and the next say — and its readers (the group cost
     * ledger, which overwrites a member's cost with the latest total; schedule and
     * Slack cost deltas; the Manager) saw spend vanish — while the per-conversation
     * ceiling, which counts the redo cache, did not. {@code null} only when neither
     * carried a cost.
     */
    static Double conversationCost(List<ConversationStepSnapshot> steps, List<ConversationStepSnapshot> redoCache) {
        return combineCost(conversationCost(steps), conversationCost(redoCache));
    }

    /**
     * The total a snapshot of {@code snapshot} would report as its
     * {@code conversationCost} — {@code 0.0} for a snapshot that is null or carries
     * no cost.
     */
    public static double totalCost(ConversationMemorySnapshot snapshot) {
        if (snapshot == null) {
            return 0.0;
        }
        Double total = conversationCost(snapshot.getConversationSteps(), snapshot.getRedoCache());
        return total != null && Double.isFinite(total) && total > 0.0 ? total : 0.0;
    }

    /** What one step spent, by the keys {@link #totalCost} sums. */
    public static double stepCost(ConversationStepSnapshot step) {
        Double cost = conversationCost(Collections.singletonList(step));
        return cost != null && Double.isFinite(cost) ? cost : 0.0;
    }

    /** The live and the undone spend added up — {@code null} only when both are. */
    static Double combineCost(Double live, Double undone) {
        if (live == null) {
            return undone;
        }
        return undone == null ? live : live + undone;
    }

    /**
     * {@link #conversationCost(List)} over values a store already extracted from
     * the spend entries, in document order: the same filter (a finite, non-negative
     * number) and the same left-to-right summation, so the total is bit-identical
     * to the one computed from the steps themselves.
     */
    static Double sumSpend(List<?> spendValues) {
        if (spendValues == null) {
            return null;
        }
        double total = 0.0;
        boolean found = false;
        for (Object value : spendValues) {
            if (value instanceof Number cost && Double.isFinite(cost.doubleValue()) && cost.doubleValue() >= 0.0) {
                total += cost.doubleValue();
                found = true;
            }
        }
        return found ? total : null;
    }

    private static boolean isSpendKey(String key) {
        return AUDIT_COST.equals(key) || AUDIT_DISCARDED_COST.equals(key) || AUDIT_DELEGATED_COST.equals(key);
    }

    /**
     * Whether a step/output key must be withheld from the caller-controlled
     * {@code returnDetailed} projection. Covers audit records (compiled system
     * prompts), raw model traces and raw error bodies — none of which are meant for
     * a chatting user. Admin/owner debugging uses the gated raw endpoint instead.
     */
    private static boolean isSensitiveDetailedKey(String key) {
        if (key == null) {
            return false;
        }
        // The token counts are the one audit entry meant for the caller: the /v1
        // adapter builds its `usage` block from them. They hold three numbers, no
        // prompt text — unlike the rest of audit:*.
        if (MemoryKeys.AUDIT_TOKEN_USAGE.equals(key)) {
            return false;
        }
        // The kept revision candidate is the frozen request of a model answer (system
        // prompt, history, tool results) — resume machinery, like a tool pause's
        // transcript, which never reaches this view either.
        return key.startsWith("audit:") || key.contains(":trace:") || key.endsWith("Error")
                || key.equals(HitlRevisionCandidate.STEP_KEY) || key.equals(MemoryKeys.RERUN_FAILED_TASKS.key())
                || key.equals(MemoryKeys.RESTRICTED_TASK_ERRORS.key())
                // Bookkeeping of the file tools.
                || key.equals(MemoryKeys.ATTACHMENTS_NUMBERING.key());
    }

    /**
     * Runs a step/output value through {@link SecretRedactionFilter}, recursing
     * into {@link Map} keys and values, {@link Collection} elements and
     * {@code Object[]} elements so a secret embedded in a <em>structured</em> value
     * is masked too — e.g. a deserialized httpCall response body stored as a
     * Map/List under the agent-chosen {@code responseObjectName}, which is not a
     * denylisted key and would otherwise reach the caller-controlled
     * {@code returnDetailed} view unredacted. A credential can sit in a map
     * <em>key</em> as easily as in a value (a token-keyed lookup table), so String
     * keys are redacted as well. Every String leaf is redacted; other scalar shapes
     * (including primitive arrays, which cannot hold a String) are returned
     * unchanged. The sensitive internal keys are already dropped by
     * {@link #isSensitiveDetailedKey} before this is reached.
     * <p>
     * The filter's name-bound rules ({@code apiKey}, {@code token}, {@code secret},
     * ...) only fire when the name and the value share one string, and walking a
     * Map separates them — so {@code {"apiKey": "tenantsecret123"}} carries no
     * credential <em>shape</em> the value rules would see. The key is therefore
     * judged here, BEFORE its value is recursed into: everything under a
     * credential-named key (at any depth) is masked outright via
     * {@link SecretRedactionFilter#maskCredentialValue}, with the filter's usual
     * exemptions (under 8 characters, a vault reference).
     *
     * @param underCredentialKey
     *            whether this value sits, at any depth, under a credential-named
     *            key
     */
    private static Object redactDetailedValue(Object value, boolean underCredentialKey) {
        return redactDetailedValue(value, underCredentialKey, false);
    }

    /**
     * The value of a credential-named header in a stored request record: replaced
     * outright, except for a secret reference and a value that is already the
     * redaction marker.
     */
    private static Object redactCredentialHeaderValue(Object value) {
        String text = String.valueOf(value).strip();
        if (SecretReference.compiledPattern().matcher(text).matches() || SecretRedactionFilter.REDACTED.equals(text)) {
            return value;
        }
        return SecretRedactionFilter.REDACTED;
    }

    /** The two rules RequestRedactor.redactHeaderValue replaces a value by. */
    private static boolean isCredentialHeader(Object name) {
        return name instanceof String header
                && (UriRedactor.isSensitiveHeaderName(header) || ConfigSecretRedactor.isRuntimeCredentialHeaderName(header));
    }

    /**
     * @param headerMap
     *            whether {@code value} is the map stored under a {@code headers}
     *            key (a request record): its keys are header names, judged by the
     *            runtime header rule
     *            ({@link ConfigSecretRedactor#isRuntimeCredentialHeaderName}) as
     *            well. A record stored before the request redactor applied that
     *            rule holds an {@code Ocp-Apim-Subscription-Key} value in full, and
     *            this is where it would be returned. A value under a credential
     *            header name is replaced whatever its length, as the request
     *            redactor does when it records one — the 8-character floor of
     *            {@link SecretRedactionFilter#maskCredentialValue} is for free
     *            text, and a short header credential is still a credential. Only a
     *            secret reference, which names a vault entry and holds no secret,
     *            is kept.
     */
    private static Object redactDetailedValue(Object value, boolean underCredentialKey, boolean headerMap) {
        if (underCredentialKey && (value instanceof Map<?, ?> || value instanceof Collection<?> || value instanceof Object[])) {
            // Everything beneath a credential-named key is secret material — map KEYS
            // included, and a pattern filter cannot recognise a shapeless credential used
            // as a key ({"authorization":{"mytenantcredential123":"x"}}). Masking the keys
            // one by one could also collapse distinct keys onto one placeholder, so the
            // whole container is replaced.
            return SecretRedactionFilter.REDACTED;
        }
        if (value instanceof String s) {
            return underCredentialKey
                    ? SecretRedactionFilter.redact(SecretRedactionFilter.maskCredentialValue(s))
                    : SecretRedactionFilter.redact(s);
        }
        if (underCredentialKey && value instanceof Number number) {
            String asText = number.toString();
            String masked = SecretRedactionFilter.maskCredentialValue(asText);
            return masked.equals(asText) ? value : masked;
        }
        if (value instanceof Map<?, ?> stored) {
            // A record written before the request redactor knew the configuration read's
            // names holds a configured ?key= or "pwd" literal in full.
            Map<?, ?> map = ConfigSecretRedactor.isRecordedRequest(stored) ? ConfigSecretRedactor.redactRecordedRequest(stored) : stored;
            var redacted = new LinkedHashMap<Object, Object>();
            for (var entry : map.entrySet()) {
                boolean credentialKey = underCredentialKey
                        || entry.getKey() instanceof String k && SecretRedactionFilter.isCredentialFieldName(k)
                        || headerMap && entry.getKey() instanceof String h && ConfigSecretRedactor.isRuntimeCredentialHeaderName(h);
                boolean headers = entry.getKey() instanceof String name && "headers".equalsIgnoreCase(name) && entry.getValue() instanceof Map<?, ?>;
                var key = entry.getKey() instanceof String k ? SecretRedactionFilter.redact(k) : entry.getKey();
                Object entryValue = entry.getValue();
                boolean credentialHeader = headerMap && isCredentialHeader(entry.getKey());
                if (credentialHeader && (entryValue instanceof String || entryValue instanceof Number || entryValue instanceof Boolean)) {
                    redacted.put(key, redactCredentialHeaderValue(entryValue));
                    continue;
                }
                redacted.put(key, redactDetailedValue(entryValue, credentialKey, headers));
            }
            return redacted;
        }
        if (value instanceof Collection<?> collection) {
            var redacted = new ArrayList<Object>(collection.size());
            for (var element : collection) {
                redacted.add(redactDetailedValue(element, underCredentialKey));
            }
            return redacted;
        }
        if (value instanceof Object[] array) {
            var redacted = new Object[array.length];
            for (int i = 0; i < array.length; i++) {
                redacted[i] = redactDetailedValue(array[i], underCredentialKey);
            }
            return redacted;
        }
        return value;
    }

    /**
     * The reason an ERROR turn failed, taken from the last digest the failing task
     * left in the latest turn's {@code taskErrors}; {@code null} when the
     * conversation is not in ERROR or nothing was reported (strict write's
     * {@code exclude_all} deliberately reports nothing).
     */
    static TurnError turnError(ConversationState state, List<ConversationOutput> outputs) {
        if (state != ConversationState.ERROR || outputs == null || outputs.isEmpty()) {
            return null;
        }
        Object errors = outputs.getLast().get(TASK_ERRORS);
        if (!(errors instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        return TurnError.fromTaskError(list.getLast());
    }

    public static SimpleConversationMemorySnapshot convertSimpleConversationMemory(ConversationMemorySnapshot conversationMemorySnapshot,
                                                                                   boolean returnDetailed, boolean returnCurrentStepOnly) {

        var allOutputs = conversationMemorySnapshot.getConversationOutputs();
        var allSteps = conversationMemorySnapshot.getConversationSteps();
        // A secret turn is masked with the forms found in its output AND its step, so
        // each side can be paired with the other — but only when the two lists agree:
        // on a drifted document an index names different turns on each side.
        boolean paired = allOutputs.size() == allSteps.size();
        // A drifted document can hold outputs and no steps (or the reverse): each side
        // is
        // taken on its own, so the one that is empty yields nothing instead of failing
        // the read.
        List<ConversationOutput> conversationOutputs = returnCurrentStepOnly ? lastOnly(allOutputs) : allOutputs;
        List<ConversationStepSnapshot> conversationSteps = returnCurrentStepOnly ? lastOnly(allSteps) : allSteps;
        return convertSimpleConversationMemory(conversationMemorySnapshot, conversationOutputs, conversationSteps, paired, allSteps.size() > 1,
                !conversationMemorySnapshot.getRedoCache().isEmpty(), conversationCost(allSteps, conversationMemorySnapshot.getRedoCache()),
                returnDetailed);
    }

    private static <T> List<T> lastOnly(List<T> list) {
        return list.isEmpty() ? List.of() : List.of(list.getLast());
    }

    /**
     * The simple projection of the current step from a
     * {@link ConversationMemoryTail} — the same result
     * {@link #convertSimpleConversationMemory(ConversationMemorySnapshot, boolean, boolean)}
     * gives with {@code returnCurrentStepOnly} for the full snapshot of the same
     * conversation, built from its last step and output plus the totals the tail
     * carries. A list that is empty (a drifted document) contributes nothing, as in
     * the full projection.
     */
    static SimpleConversationMemorySnapshot convertSimpleConversationMemory(ConversationMemoryTail tail, boolean returnDetailed) {
        var snapshot = tail.snapshot();
        var lastOutput = lastOnly(snapshot.getConversationOutputs());
        var lastStep = lastOnly(snapshot.getConversationSteps());
        return convertSimpleConversationMemory(snapshot, lastOutput, lastStep, tail.outputCount() == tail.stepCount(), tail.stepCount() > 1,
                tail.redoCount() > 0, tail.conversationCost(), returnDetailed);
    }

    /**
     * Shared body of both simple projections.
     *
     * @param conversationOutputs
     *            the outputs to render — all of them, or only the last
     * @param conversationSteps
     *            the steps to render, index-aligned with
     *            {@code conversationOutputs} whenever {@code paired}
     * @param paired
     *            whether the STORED outputs and steps have the same length, so an
     *            index names the same turn on both sides
     */
    private static SimpleConversationMemorySnapshot convertSimpleConversationMemory(ConversationMemorySnapshot conversationMemorySnapshot,
                                                                                    List<ConversationOutput> conversationOutputs,
                                                                                    List<ConversationStepSnapshot> conversationSteps,
                                                                                    boolean paired, boolean undoAvailable, boolean redoAvailable,
                                                                                    Double conversationCost, boolean returnDetailed) {

        var newSnapshot = getSimpleMemorySnapshot(conversationMemorySnapshot, undoAvailable, redoAvailable);
        newSnapshot.getConversationProperties().putAll(conversationMemorySnapshot.getConversationProperties());

        conversationOutputs = withholdRestrictedTaskErrors(newSnapshot, conversationOutputs, paired ? conversationSteps : null);

        var newConversationOutputs = newSnapshot.getConversationOutputs();
        for (int index = 0; index < conversationOutputs.size(); index++) {
            var conversationOutput = conversationOutputs.get(index);
            boolean secretTurn = isSecretTurnOutput(conversationOutput);
            List<String> needles = secretTurn
                    ? secretTurnNeedles(conversationOutput, paired ? conversationSteps.get(index) : null)
                    : List.of();
            if (returnDetailed) {
                // returnDetailed is caller-controlled and reachable by any chatting user, so
                // the detailed projection must not leak internal step data: drop denylisted
                // keys (audit:*, *:trace:*, *Error) and run every value through the current
                // SecretRedactionFilter — the same discipline the SSE path already applies.
                // Without this a plain user could read the compiled system prompt, the raw
                // model trace and raw error bodies by setting returnDetailed=true. Admin
                // debugging has the owner/admin-gated raw endpoint, which withholds less
                // (request
                // records are redacted there too, see redactRecordedRequests).
                // A secret turn is masked first, so the redaction sees the masked values.
                var source = secretTurn ? maskSecretTurnOutput(conversationOutput, needles) : conversationOutput;
                var newConversationOutput = new ConversationOutput();
                for (var key : source.keySet()) {
                    if (isSensitiveDetailedKey(key)) {
                        continue;
                    }
                    newConversationOutput.put(key, redactDetailedValue(source.get(key), isCredentialValueKey(key)));
                }
                // The same normalisation as the default projection: "empty" is dropped once
                // another task added an answer, so both modes report one completion.
                String detailedReason = TurnFinishReason.of(conversationOutput);
                if (detailedReason != null) {
                    newConversationOutput.put(TURN_FINISH_REASON, detailedReason);
                } else {
                    newConversationOutput.remove(TURN_FINISH_REASON);
                }
                newConversationOutputs.add(newConversationOutput);
                continue;
            }
            var newConversationOutput = new ConversationOutput();
            newConversationOutputs.add(newConversationOutput);
            for (var key : conversationOutput.keySet()) {
                // "input" is the masked DISPLAY copy of the user's message:
                // "<secret input>" for a turn the client flagged secretInput
                // (Conversation scrubs such a turn, input:initial included, when it
                // ends). A client rebuilding a transcript after a reload, undo or
                // rerun uses it to mask that turn.
                // TASK_ERRORS: a failed turn's reason. Left off this list, it was
                // written and then stripped from every default (non-detailed)
                // response, so the caller got ERROR with nothing to say why.
                if (key.startsWith(INPUT_INITIAL.key()) || key.equals(INPUT.key()) || key.startsWith(ACTIONS.key())
                        || key.startsWith(OUTPUT_PREFIX) || key.startsWith(QUICK_REPLIES_PREFIX) || key.equals(TASK_ERRORS)) {
                    newConversationOutput.put(key,
                            secretTurn ? maskedSecretTurnOutputValue(key, conversationOutput.get(key), needles) : conversationOutput.get(key));
                }
            }
            // Why the answer is not a plain complete one (length, content_filter, or
            // empty when the turn shows nothing) — the streamed done event reads it here.
            String finishReason = TurnFinishReason.of(conversationOutput);
            if (finishReason != null) {
                newConversationOutput.put(TURN_FINISH_REASON, finishReason);
            }
        }

        // turnError reads only the last output, which the rendered list always ends
        // with.
        newSnapshot.setError(turnError(newSnapshot.getConversationState(), conversationOutputs));
        newSnapshot.setConversationCost(conversationCost);

        for (int index = 0; index < conversationSteps.size(); index++) {
            var conversationStepSnapshot = conversationSteps.get(index);
            var simpleConversationStep = new SimpleConversationStep();
            newSnapshot.getConversationSteps().add(simpleConversationStep);
            // Judged from the step's own context datum, so a drifted document (steps
            // and outputs of different lengths) cannot mis-pair a step with the flag
            // of another turn's output.
            boolean secretTurn = isSecretTurnStep(conversationStepSnapshot);
            List<String> needles = secretTurn
                    ? secretTurnNeedles(paired ? conversationOutputs.get(index) : null, conversationStepSnapshot)
                    : List.of();
            for (var packageRunSnapshot : conversationStepSnapshot.getWorkflows()) {
                for (var resultSnapshot : packageRunSnapshot.getLifecycleTasks()) {
                    var key = resultSnapshot.getKey();
                    boolean whitelisted = key.equals(INPUT_INITIAL.key()) || key.startsWith(ACTIONS.key()) || key.startsWith(OUTPUT_PREFIX)
                            || key.startsWith(QUICK_REPLIES_PREFIX);
                    // returnDetailed exposes every step datum; denylist the sensitive
                    // internal keys and redact detailed values (see the outputs branch
                    // above). The non-detailed whitelist is returned as before, masked
                    // for a secret turn.
                    if (returnDetailed) {
                        if (isSensitiveDetailedKey(key)) {
                            continue;
                        }
                    } else if (!whitelisted) {
                        continue;
                    }

                    var result = secretTurn ? maskedSecretTurnValue(key, resultSnapshot.getResult(), needles) : resultSnapshot.getResult();
                    result = RestrictedTaskErrors.withholdDatum(key, result, conversationStepSnapshot);
                    if (returnDetailed) {
                        result = redactDetailedValue(result, isCredentialValueKey(key));
                    }
                    simpleConversationStep.getConversationStep()
                            .add(new ConversationStepData(key, result, resultSnapshot.getTimestamp(), resultSnapshot.getOriginWorkflowId()));

                    simpleConversationStep.setTimestamp(resultSnapshot.getTimestamp());
                }
            }
        }

        return newSnapshot;
    }

    /**
     * {@code outputs} with the task errors that name a vault reference made
     * generic, their full texts set aside on {@code snapshot} (see
     * {@link RestrictedTaskErrors}). The outputs given are not changed: after a
     * turn they are the live conversation's own. A secret turn's full text is not
     * kept, since it was not masked like the rest of that turn.
     */
    private static List<ConversationOutput> withholdRestrictedTaskErrors(SimpleConversationMemorySnapshot snapshot,
                                                                         List<ConversationOutput> outputs,
                                                                         List<ConversationStepSnapshot> steps) {
        List<ConversationOutput> rendered = outputs;
        List<RestrictedTaskErrors.Detail> details = new ArrayList<>();
        for (int index = 0; index < outputs.size(); index++) {
            var output = outputs.get(index);
            if (output == null || output.get(TASK_ERRORS) == null) {
                continue;
            }
            List<RestrictedTaskErrors.Detail> found = new ArrayList<>();
            Object generic = RestrictedTaskErrors.withhold(output.get(TASK_ERRORS), steps != null ? steps.get(index) : null, index,
                    index == outputs.size() - 1, found);
            if (found.isEmpty()) {
                continue;
            }
            if (rendered == outputs) {
                rendered = new ArrayList<>(outputs);
            }
            var copy = new ConversationOutput();
            copy.putAll(output);
            copy.put(TASK_ERRORS, generic);
            rendered.set(index, copy);
            if (!isSecretTurnOutput(output)) {
                details.addAll(found);
            }
        }
        if (!details.isEmpty()) {
            snapshot.setRestrictedTaskErrors(details);
        }
        return rendered;
    }

    private static final String SECRET_INPUT_CONTEXT_KEY = "secretInput";
    private static final String CONTEXT_OUTPUT_KEY = "context";
    private static final String CONTEXT_SECRET_INPUT_DATUM = CONTEXT_OUTPUT_KEY + ":" + SECRET_INPUT_CONTEXT_KEY;

    /**
     * Whether an output belongs to a secret turn. The projections use this to apply
     * read-time masking of a turn the client sent with {@code secretInput}.
     * Conversation scrubs such a turn when it ends, but turns stored before that
     * scrub existed still hold the raw {@code input:initial} and the parser's
     * normalized copy in {@code input} / {@code input:normalized}. Every secret
     * turn — old or new — carries {@code context.secretInput == "true"} in its
     * output and a {@code context:secretInput} datum in its step, so masking on
     * read closes the exposure for stored history without a data migration. The
     * input fields are replaced wholesale, and every other returned step result and
     * output value of the turn is scrubbed of the raw and normalized forms (see
     * {@link #secretTurnNeedles}), because a template may have echoed the input.
     * Conversation properties and their step mirrors are left as they are. The
     * stored document itself is not changed.
     */

    static boolean isSecretTurnOutput(Map<String, Object> conversationOutput) {
        return conversationOutput != null && conversationOutput.get(CONTEXT_OUTPUT_KEY) instanceof Map<?, ?> context
                && isTrue(context.get(SECRET_INPUT_CONTEXT_KEY));
    }

    static boolean isSecretTurnStep(ConversationStepSnapshot step) {
        for (var workflow : step.getWorkflows()) {
            for (var result : workflow.getLifecycleTasks()) {
                if (CONTEXT_SECRET_INPUT_DATUM.equals(result.getKey())) {
                    Object value = result.getResult();
                    if (value instanceof Context context) {
                        value = context.getValue();
                    } else if (value instanceof Map<?, ?> map) {
                        value = map.get("value");
                    }
                    return isTrue(value);
                }
            }
        }
        return false;
    }

    private static boolean isTrue(Object value) {
        return value != null && "true".equals(String.valueOf(value));
    }

    /**
     * The plaintext forms a stored secret turn may still carry — the raw
     * {@code input:initial} and the parser's normalized copy (in
     * {@code input:normalized}, and in the output's {@code input}, which the parser
     * overwrote) — as searchable needles: placeholders and blank forms dropped,
     * longest first. Forms of at least
     * {@link SecretValueScrubber#MIN_SEARCHED_SECRET_INPUT_LENGTH} characters are
     * searched for as substrings, shorter ones only as whole tokens in values (see
     * {@link #scrubbedSecretTurnValue}), as the turn-end scrub does. Either side
     * may be {@code null} when the turn's other half cannot be paired.
     */
    static List<String> secretTurnNeedles(Map<String, Object> conversationOutput, ConversationStepSnapshot step) {
        Set<String> forms = new LinkedHashSet<>();
        if (conversationOutput != null) {
            conversationOutput.forEach((key, value) -> {
                if (key.equals(INPUT.key()) || key.startsWith(INPUT_INITIAL.key())) {
                    addSecretForm(forms, value);
                }
            });
        }
        if (step != null) {
            for (var workflow : step.getWorkflows()) {
                for (var result : workflow.getLifecycleTasks()) {
                    if (INPUT_INITIAL.key().equals(result.getKey()) || INPUT_NORMALIZED.key().equals(result.getKey())) {
                        addSecretForm(forms, result.getResult());
                    }
                }
            }
        }
        return forms.stream()
                .filter(form -> !form.isBlank())
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
    }

    private static void addSecretForm(Set<String> forms, Object value) {
        if (value instanceof String text && !text.isEmpty() && !SECRET_INPUT_PLACEHOLDER.equals(text)) {
            forms.add(text);
            forms.add(text.trim());
        }
    }

    /**
     * A copy of a secret turn's output with the display {@code input} masked and
     * every other value scrubbed of the turn's plaintext forms — a template may
     * have echoed the input into an output item. The {@code properties} entry is
     * left as it is: a property that captured the input is the agent designer's
     * choice (see {@code docs/secrets-vault.md}).
     */
    private static ConversationOutput maskSecretTurnOutput(ConversationOutput conversationOutput, List<String> needles) {
        var masked = new ConversationOutput();
        conversationOutput.forEach((key, value) -> {
            // The parser's expressions and intents are dropped, as Conversation does at
            // turn end: they can hold the secret tokenized, which no needle matches.
            if (!KEY_EXPRESSIONS_OUTPUT.equals(key) && !INTENTS.key().equals(key)) {
                masked.put(key, maskedSecretTurnOutputValue(key, value, needles));
            }
        });
        return masked;
    }

    private static Object maskedSecretTurnOutputValue(String key, Object value, List<String> needles) {
        if (INPUT.key().equals(key) || key.startsWith(INPUT_INITIAL.key())) {
            return value == null ? null : SECRET_INPUT_PLACEHOLDER;
        }
        if (KEY_PROPERTIES.equals(key)) {
            return value;
        }
        return scrubbedSecretTurnValue(value, needles);
    }

    private static Object maskedSecretTurnValue(String key, Object value, List<String> needles) {
        if (INPUT_INITIAL.key().equals(key) || INPUT_NORMALIZED.key().equals(key)) {
            return value == null ? null : SECRET_INPUT_PLACEHOLDER;
        }
        if (EXPRESSIONS_PARSED.key().equals(key)) {
            return value == null ? null : "";
        }
        // Cleared wholesale, as Conversation does at turn end: the parser may have
        // tokenized the secret, so no stored value need contain it whole.
        if (EXPRESSIONS_MATCHES.key().equals(key) || INTENTS.key().equals(key) || PROPERTIES_EXTRACTED.key().equals(key)) {
            return value == null ? null : List.of();
        }
        // Property mirrors stay as they are, like the conversation properties they
        // copy.
        if (key.startsWith(KEY_PROPERTIES + ":")) {
            return value;
        }
        return scrubbedSecretTurnValue(value, needles);
    }

    /**
     * {@code value} with the turn's plaintext forms removed, by the same rule as
     * the turn-end scrub: forms of at least
     * {@link SecretValueScrubber#MIN_SEARCHED_SECRET_INPUT_LENGTH} characters
     * wherever they occur, shorter ones only where they stand as a whole token and
     * never in map keys.
     */
    private static Object scrubbedSecretTurnValue(Object value, List<String> needles) {
        List<String> substrings = new ArrayList<>();
        List<String> tokens = new ArrayList<>();
        for (String needle : needles) {
            (needle.length() >= SecretValueScrubber.MIN_SEARCHED_SECRET_INPUT_LENGTH ? substrings : tokens).add(needle);
        }
        Object current = value;
        if (!substrings.isEmpty()) {
            Object cleaned = SecretValueScrubber.scrubDeep(current, substrings, SECRET_INPUT_PLACEHOLDER);
            if (cleaned != null) {
                current = cleaned;
            }
        }
        if (!tokens.isEmpty()) {
            Object cleaned = SecretValueScrubber.scrubDeepTokens(current, tokens, SECRET_INPUT_PLACEHOLDER);
            if (cleaned != null) {
                current = cleaned;
            }
        }
        return current;
    }

    private static SimpleConversationMemorySnapshot getSimpleMemorySnapshot(ConversationMemorySnapshot conversationMemorySnapshot,
                                                                            boolean undoAvailable, boolean redoAvailable) {

        var simpleSnapshot = new SimpleConversationMemorySnapshot();

        if (conversationMemorySnapshot.getUserId() != null) {
            simpleSnapshot.setUserId(conversationMemorySnapshot.getUserId());
        }

        simpleSnapshot.setConversationId(conversationMemorySnapshot.getConversationId());
        simpleSnapshot.setAgentId(conversationMemorySnapshot.getAgentId());
        simpleSnapshot.setAgentVersion(conversationMemorySnapshot.getAgentVersion());
        simpleSnapshot.setConversationState(conversationMemorySnapshot.getConversationState());
        simpleSnapshot.setEndReason(conversationMemorySnapshot.getEndReason());
        simpleSnapshot.setHitlPausedAt(conversationMemorySnapshot.getHitlPausedAt());
        // Task 13: carry the HITL pause type + gated tool-call batch (names-only for
        // consumers) so delegated/MCP surfaces and the group member-turn path can
        // additively surface a TOOL_CALL pause. Additive — RULE pauses leave these
        // null.
        //
        // Fix #4 (security): the SimpleConversationMemorySnapshot is the GENERIC
        // conversation-read DTO serialized by unauthenticated-of-pause read surfaces
        // (MCP read_conversation, REST simple conversation log). It must expose ONLY
        // pauseType + gated tool NAMES (+ safe per-call metadata) — never argumentsRaw,
        // argumentsRedacted, chatTranscriptJson, traceSoFar, or fingerprint. Those stay
        // on the FULL ConversationMemorySnapshot (the persisted shape) and the
        // access-controlled approver-only detail=full surface. See
        // namesOnlyPendingToolCalls below.
        simpleSnapshot.setHitlPauseType(conversationMemorySnapshot.getHitlPauseType());
        simpleSnapshot.setHitlPendingToolCalls(namesOnlyPendingToolCalls(conversationMemorySnapshot.getHitlPendingToolCalls()));
        simpleSnapshot.setEnvironment(conversationMemorySnapshot.getEnvironment());
        simpleSnapshot.setUndoAvailable(undoAvailable);
        simpleSnapshot.setRedoAvailable(redoAvailable);
        return simpleSnapshot;
    }

    /**
     * Fix #4 (security): projects a persisted {@link PendingToolCallBatch} down to
     * a names-only view safe for the GENERIC conversation-read DTO
     * ({@link SimpleConversationMemorySnapshot}).
     * <p>
     * The persisted batch on the full {@link ConversationMemorySnapshot} carries
     * the raw tool arguments, the frozen LLM transcript, the running trace, and the
     * fingerprint — all required for the at-most-once resume/durability path. None
     * of those may leak through the generic read surfaces (MCP
     * {@code read_conversation}, REST simple conversation log), which are not gated
     * on pause-approver identity.
     * <p>
     * This copy therefore carries ONLY per-call {@code callId}/{@code toolName}/
     * {@code source}/{@code gateReason}/{@code argsTruncated} — never
     * {@code argumentsRaw}, {@code argumentsRedacted}, {@code requestFingerprint},
     * or {@code requestPreview} — and leaves {@code chatTranscriptJson},
     * {@code gatingAssistantMessageJson}, {@code traceSoFar}, and
     * {@code fingerprint} null. The gating message belongs in that list for the
     * same reason as the transcript: it is verbatim, unredacted model output, kept
     * only so a degraded resume can replay the provider-opaque fields attached to
     * it. {@code requestPreview} is excluded for the same reason as
     * {@code argumentsRedacted}: both are already redacted at persistence time, so
     * the exclusion is not about a fresh secret leak — it is that this view's whole
     * contract is "names only", and a request preview is materially more detail
     * than a name. Consumers that read tool NAMES (delegated/group/MCP parity via
     * {@code batch.getCalls().getToolName()}) keep working unchanged. Returns
     * {@code null} when there is no batch.
     */
    private static PendingToolCallBatch namesOnlyPendingToolCalls(PendingToolCallBatch source) {
        if (source == null) {
            return null;
        }

        var projected = new PendingToolCallBatch();
        // Keep the non-sensitive envelope metadata that identifies the pause.
        projected.setPauseEpoch(source.getPauseEpoch());
        projected.setLlmTaskId(source.getLlmTaskId());
        projected.setLlmTaskIndex(source.getLlmTaskIndex());
        projected.setWorkflowId(source.getWorkflowId());
        projected.setTranscriptOmitted(source.isTranscriptOmitted());
        projected.setExecutedUngatedCallNames(source.getExecutedUngatedCallNames());
        projected.setIterationIndex(source.getIterationIndex());
        projected.setActivatedToolNames(source.getActivatedToolNames());
        projected.setAutoApproveCount(source.getAutoApproveCount());
        projected.setPauseCountThisTurn(source.getPauseCountThisTurn());
        // Deliberately NOT copied (sensitive / heavy): chatTranscriptJson,
        // gatingAssistantMessageJson, traceSoFar, fingerprint. Left null so they never
        // reach the generic read surfaces. This copy is an allow-list, so a newly added
        // field is excluded by default — which is the right default, and the reason a
        // new one only needs naming here rather than actively suppressing.

        if (source.getCalls() != null) {
            var projectedCalls = new ArrayList<PendingToolCallBatch.PendingToolCall>(source.getCalls().size());
            for (var call : source.getCalls()) {
                if (call == null) {
                    continue;
                }
                var projectedCall = new PendingToolCallBatch.PendingToolCall();
                projectedCall.setCallId(call.getCallId());
                projectedCall.setToolName(call.getToolName());
                projectedCall.setSource(call.getSource());
                projectedCall.setGateReason(call.getGateReason());
                projectedCall.setArgsTruncated(HitlToolCallPreview.argsTruncated(call));
                // Why a mandatory call is asked and whose decision it needs — server-built,
                // never model text, so as safe to show as the tool name.
                projectedCall.setMandatoryReasonCode(call.getMandatoryReasonCode());
                projectedCall.setMandatoryApprover(call.getMandatoryApprover());
                projectedCall.setMandatorySummary(call.getMandatorySummary());
                // Deliberately NOT copied: argumentsRaw, argumentsRedacted.
                projectedCalls.add(projectedCall);
            }
            projected.setCalls(projectedCalls);
        }

        return projected;
    }

    /**
     * Fix (security): the one redaction point of the GENERIC raw-read surface
     * ({@code readRawConversationLog}), for the two pieces of pause machinery a
     * paused conversation carries that hold frozen model input:
     * <ol>
     * <li>a TOOL_CALL pause's {@link PendingToolCallBatch} is projected down to the
     * same names-only view the Simple projection uses — stripping
     * {@code argumentsRaw}, {@code argumentsRedacted}, {@code chatTranscriptJson},
     * {@code traceSoFar}, {@code fingerprint} and
     * {@code effectiveToolApprovals};</li>
     * <li>a RULE pause's revision candidate
     * ({@code hitlConfig.onRejection: REVISE}, step data
     * {@link HitlRevisionCandidate#STEP_KEY}) loses its {@code transcriptJson} —
     * the frozen request of the answer under review, including the compiled system
     * prompt and every tool result. The draft and the bookkeeping (ids, position,
     * output marks, {@code roundsUsed}) stay, so the owner still sees what is under
     * review.</li>
     * </ol>
     * Without this, the raw endpoint leaks unredacted tool arguments, the frozen
     * LLM transcript of a paused conversation and the system prompt to any caller
     * that may read the conversation, defeating the approver-only
     * {@code detail=full} gate (which drops both). The persisted document is
     * untouched; {@code loadConversationMemorySnapshot} returns a
     * freshly-deserialized, caller-owned snapshot per call, so mutating it here is
     * safe — resume reads the store, never this projection.
     */
    public static ConversationMemorySnapshot redactRawPendingToolCallsForRead(ConversationMemorySnapshot snapshot) {
        if (snapshot == null) {
            return null;
        }
        if (snapshot.getHitlPendingToolCalls() != null) {
            snapshot.setHitlPendingToolCalls(namesOnlyPendingToolCalls(snapshot.getHitlPendingToolCalls()));
        }
        // Approver-facing card context (draft, sources, tool arguments): served by
        // approval-status to the roles that may decide, never by the raw read.
        snapshot.setHitlApprovalContext(null);
        // Engine bookkeeping of cancels, of no use to a reader.
        snapshot.setContinuationWithdrawal(null);
        // Where the record is stored, not part of the conversation.
        snapshot.setOrgId(null);
        redactRevisionCandidateTranscripts(snapshot.getConversationSteps());
        redactRevisionCandidateTranscripts(snapshot.getRedoCache());
        stripFileNumbering(snapshot);
        redactRecordedRequests(snapshot);
        return snapshot;
    }

    /**
     * The request records of every httpcall, as the executor would record them
     * today: one stored by an earlier release can hold a configured literal the
     * configuration read hides. For every reader that hands out (or renders) the
     * document as stored. Changes {@code snapshot}, which must be the caller's own.
     */
    public static void redactRecordedRequests(ConversationMemorySnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        if (snapshot.getConversationOutputs() != null) {
            for (var output : snapshot.getConversationOutputs()) {
                if (output != null && output.get(HTTP_CALLS) instanceof Map<?, ?> calls) {
                    var shown = new LinkedHashMap<Object, Object>();
                    calls.forEach((name, value) -> shown.put(name, recordedRequestForRead(value)));
                    output.put(HTTP_CALLS, shown);
                }
            }
        }
        redactRecordedRequests(snapshot.getConversationSteps());
        redactRecordedRequests(snapshot.getRedoCache());
    }

    private static void redactRecordedRequests(Collection<ConversationStepSnapshot> steps) {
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
                for (var result : workflow.getLifecycleTasks()) {
                    if (result == null || result.getKey() == null || !result.getKey().startsWith(HTTP_CALLS + ":")) {
                        continue;
                    }
                    result.setResult(recordedRequestForRead(result.getResult()));
                    if (result.getPossibleResults() != null) {
                        var shown = new ArrayList<Object>(result.getPossibleResults().size());
                        for (Object possible : result.getPossibleResults()) {
                            shown.add(recordedRequestForRead(possible));
                        }
                        result.setPossibleResults(shown);
                    }
                }
            }
        }
    }

    private static Object recordedRequestForRead(Object value) {
        if (!ConfigSecretRedactor.isRecordedRequest(value)) {
            return value;
        }
        Map<String, Object> shown = ConfigSecretRedactor.redactRecordedRequest((Map<?, ?>) value);
        if (shown.get("headers") instanceof Map<?, ?> headers) {
            var shownHeaders = new LinkedHashMap<Object, Object>();
            headers.forEach((name, header) -> shownHeaders.put(name,
                    header != null && isCredentialHeader(name) ? redactCredentialHeaderValue(header) : header));
            shown.put("headers", shownHeaders);
        }
        return shown;
    }

    /** Output key and step-key prefix of what httpcalls store. */
    private static final String HTTP_CALLS = "httpCalls";

    /**
     * Fields of a persisted {@link HitlRevisionCandidate} that carry frozen model
     * input, withheld by the raw read. Every other field is bookkeeping or the
     * draft, which the step's output shows anyway.
     */
    static final Set<String> REVISION_CANDIDATE_FROZEN_INPUT_FIELDS = Set.of("transcriptJson");

    /**
     * Brings a memory loaded when its turn was queued up to the withdrawal stored
     * now that the turn starts. Without it a decision of this turn would carry the
     * epoch from before a cancel that was meant for an earlier turn, and count as
     * withdrawn by it. An older or missing stored value changes nothing.
     */
    public static void refreshContinuationWithdrawal(IConversationMemory memory, ContinuationWithdrawal stored) {
        ContinuationWithdrawal loaded = memory.getContinuationWithdrawal();
        if (stored == null || loaded != null && stored.version() <= loaded.version()) {
            return;
        }
        memory.setContinuationWithdrawal(stored);
        if (stored.covers(memory.getPendingContinuation())) {
            // Loaded before the cancel removed it; the write would now pass for current.
            memory.setPendingContinuation(null);
        }
    }

    /**
     * Second half of {@link #redactRawPendingToolCallsForRead}: replaces each kept
     * revision candidate — its {@code result} and every copy in
     * {@code possibleResults}, which {@code Data} fills with the result by default
     * — with a copy that omits {@link #REVISION_CANDIDATE_FROZEN_INPUT_FIELDS}.
     */
    private static void redactRevisionCandidateTranscripts(Collection<ConversationStepSnapshot> steps) {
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
                for (var result : workflow.getLifecycleTasks()) {
                    if (result == null || !HitlRevisionCandidate.STEP_KEY.equals(result.getKey())) {
                        continue;
                    }
                    result.setResult(withoutFrozenInput(result.getResult()));
                    if (result.getPossibleResults() != null) {
                        var redacted = new ArrayList<Object>(result.getPossibleResults().size());
                        for (Object possible : result.getPossibleResults()) {
                            redacted.add(withoutFrozenInput(possible));
                        }
                        result.setPossibleResults(redacted);
                    }
                }
            }
        }
    }

    /**
     * A copy of a stored candidate map without its frozen model input; anything
     * that is not a map carries no candidate fields and is dropped to null, since a
     * candidate is only ever stored as a map.
     */
    private static Object withoutFrozenInput(Object stored) {
        if (!(stored instanceof Map<?, ?> map)) {
            return null;
        }
        var copy = new LinkedHashMap<Object, Object>();
        map.forEach((field, value) -> {
            if (!REVISION_CANDIDATE_FROZEN_INPUT_FIELDS.contains(String.valueOf(field))) {
                copy.put(field, value);
            }
        });
        return copy;
    }

    /**
     * Stands in for a stripped fingerprint. A constant, so it carries none of the
     * digest — but non-null, so {@code PendingToolCall#isRequestPinned()} (which
     * derives from the field) keeps reporting the truth.
     */
    static final String REDACTED_FINGERPRINT = "<REDACTED>";

    /**
     * Strips the request fingerprints from a snapshot about to be returned in FULL
     * to an approver.
     * <p>
     * {@code approval-status?detail=full} deliberately returns the whole snapshot —
     * an approver needs the arguments and the request preview — so
     * {@link #namesOnlyPendingToolCalls} is far too aggressive here. But
     * {@code requestFingerprint} must not ride along: it is a SHA-256 over a
     * canonical string that includes the RAW body and RAW query values, i.e.
     * precisely the credential material {@code RequestRedactor} stripped out of the
     * preview beside it. Handing an approver both the digest and everything that
     * went into it except the secret is an offline guessing exercise, which is why
     * {@code PendingToolCallBatch}, {@code ResolvedRequest} and
     * {@code docs/hitl.md} all state it is never exposed. This is what makes that
     * true on this path.
     * <p>
     * A read-time projection rather than {@code @JsonIgnore} on the getter:
     * {@code SerializationCustomizer.configureObjectMapper} is shared with
     * {@code PersistenceMapperProducer}, so ignoring the field would also drop it
     * from the PERSISTED document — silently disabling pinning everywhere, since
     * the fingerprint would no longer survive the pause it exists to guard.
     * <p>
     * Mutates the passed snapshot, matching
     * {@link #redactRawPendingToolCallsForRead}: both operate on a snapshot freshly
     * loaded for one request, never on shared state.
     * <p>
     * Private on purpose: it is one step of
     * {@link #sanitizePendingToolCallsForApprover}, never a projection on its own.
     * While it was public the MCP mirror of {@code detail=full} called it directly
     * and so served argumentsRaw and the transcript the REST surface strips — the
     * two doors drifted because there were two methods to choose from.
     */
    private static ConversationMemorySnapshot stripRequestFingerprintsForRead(ConversationMemorySnapshot snapshot) {
        if (snapshot == null || snapshot.getHitlPendingToolCalls() == null
                || snapshot.getHitlPendingToolCalls().getCalls() == null) {
            return snapshot;
        }
        for (var call : snapshot.getHitlPendingToolCalls().getCalls()) {
            if (call != null && call.getRequestFingerprint() != null) {
                // A marker, NOT null. `isRequestPinned()` is derived from this
                // field, and it is a documented contract field the approver's UI
                // renders as "verified" vs "preview only". Nulling the digest
                // therefore silently flipped every pinned call to
                // requestPinned:false on this surface — telling the approver the
                // request is NOT re-checked before execution when it is, and
                // disagreeing with detail=summary about the same conversation.
                // Replacing rather than clearing keeps the boolean honest while
                // revealing nothing: the marker is a constant, not a digest.
                call.setRequestFingerprint(REDACTED_FINGERPRINT);
            }
        }
        return snapshot;
    }

    /**
     * Sanitizes a snapshot about to be returned in FULL to an approver
     * ({@code approval-status?detail=full}, and the MCP mirror of it).
     * <p>
     * The ONE approver projection: both {@code RestAgentEngine#getApprovalStatus}
     * and {@code McpHitlTools#getApprovalStatus} must call exactly this method, so
     * a field added here is stripped on every surface at once. A new field on
     * {@code PendingToolCallBatch} that carries raw tool arguments belongs here.
     * <p>
     * The approver's contract is the redacted arguments and the redacted request
     * preview — {@link #stripRequestFingerprintsForRead} handled the digest, but
     * several other fields rode along that the approver never needs and must not
     * see:
     * <ul>
     * <li>{@code argumentsRaw} — unredacted by definition (execution needs it);
     * observed carrying a clear-text API key the model had embedded in a
     * create-agent call</li>
     * <li>{@code chatTranscriptJson} — the frozen LLM transcript for resume, which
     * contains every raw tool argument again</li>
     * <li>{@code gatingAssistantMessageJson} — the gating assistant message, kept
     * for the degraded resume; it embeds the gated calls' raw arguments too</li>
     * <li>{@code traceSoFar} — the running tool trace, same exposure</li>
     * <li>the batch-level {@code fingerprint} — an unsalted digest over the raw
     * arguments, dropped for the same reason as the per-call one</li>
     * </ul>
     * All of these are resume/execution machinery read from the PERSISTED document
     * — this method mutates only the freshly-deserialized, caller-owned snapshot
     * (same contract as the two projections above), so resume is unaffected.
     * <p>
     * The fields the approver DOES read are additionally re-redacted through the
     * CURRENT {@link SecretRedactionFilter} at serve time: {@code
     * argumentsRedacted} and the preview were redacted once, at pause time, with
     * whatever filter version existed then — a pause stored before a filter
     * improvement would otherwise keep leaking forever.
     */
    public static ConversationMemorySnapshot sanitizePendingToolCallsForApprover(ConversationMemorySnapshot snapshot) {
        stripRequestFingerprintsForRead(snapshot);
        stripRevisionCandidates(snapshot);
        stripFileNumbering(snapshot);
        if (snapshot != null) {
            // Served to the approver, but through the current filter like the arguments.
            snapshot.setHitlApprovalContext(ApprovalContextViews.reRedacted(snapshot.getHitlApprovalContext()));
            // Engine bookkeeping of cancels, of no use to a reader.
            snapshot.setContinuationWithdrawal(null);
            // Where the record is stored, not part of the conversation.
            snapshot.setOrgId(null);
        }
        if (snapshot == null || snapshot.getHitlPendingToolCalls() == null) {
            return snapshot;
        }
        var batch = snapshot.getHitlPendingToolCalls();
        batch.setChatTranscriptJson(null);
        batch.setGatingAssistantMessageJson(null);
        batch.setTraceSoFar(null);
        // The batch fingerprint is an UNSALTED SHA-256 over the tool names and RAW
        // arguments — the per-call digest above's big brother, and the same offline
        // guessing exercise when served next to the redacted arguments: guess the
        // redacted value, hash, compare. It exists only for the no-progress guard,
        // which reads the persisted document. Unlike requestFingerprint no boolean is
        // derived from it, so it is dropped rather than replaced with a marker.
        batch.setFingerprint(null);
        // The plan nonce is the secret that keeps the published plan hash from being
        // an offline guessing oracle over the raw arguments (see HitlPlanHash) —
        // served next to the hash it would undo exactly that.
        batch.setPlanNonce(null);
        if (batch.getCalls() == null) {
            return snapshot;
        }
        for (var call : batch.getCalls()) {
            if (call == null) {
                continue;
            }
            // All judged from the raw arguments, so before those are removed.
            HitlToolCallPreview.Shown shown = HitlToolCallPreview.shown(call);
            call.setArgumentsRedacted(shown.text());
            call.setArgsTruncated(shown.truncated());
            call.setArgsNotShownReason(shown.reason());
            call.setArgumentsRaw(null);
            var preview = call.getRequestPreview();
            if (preview != null) {
                preview.setUri(UriRedactor.redactUri(preview.getUri()));
                preview.setBody(JsonArgumentRedactor.redactBody(preview.getBody()));
                preview.setQueryParams(redactMapValues(preview.getQueryParams()));
                preview.setHeaders(redactMapValues(preview.getHeaders()));
            }
        }
        return snapshot;
    }

    /**
     * Removes the revision candidate a RULE pause keeps ({@code onRejection:
     * REVISE}) from every step of a snapshot served to an approver: it is the
     * frozen request of the answer under review — the compiled system prompt and
     * every tool result — which is resume machinery like
     * {@code chatTranscriptJson}. The answer itself stays visible in the step's
     * output.
     */
    private static void stripRevisionCandidates(ConversationMemorySnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        // The redo cache too: an undo moves the candidate-bearing step there, and it is
        // serialized with the rest of the snapshot.
        removeStepData(snapshot.getConversationSteps(), HitlRevisionCandidate.STEP_KEY::equals);
        removeStepData(snapshot.getRedoCache(), HitlRevisionCandidate.STEP_KEY::equals);
    }

    /**
     * Removes the {@code audit:*} step data — above all
     * {@code audit:compiled_prompt}, the agent's rendered system prompt with every
     * variable, snippet and retrieved document templated into it — from every step
     * of a snapshot, the redo cache included. {@code audit:token_usage} stays: it
     * is three numbers, no prompt text, and the one audit entry meant for the
     * caller (the detailed view keeps it for the same reason).
     * <p>
     * For the full-snapshot reads served to a caller who may use the agent but not
     * read its configuration: owning a conversation is not VIEW on the agent, and
     * the compiled prompt IS its configuration. The detailed view and MCP
     * {@code read_audit_trail} already withhold it; the raw read and the full
     * approval status did not. Mutates the freshly-deserialized, caller-owned
     * snapshot only — the same contract as the projections above.
     */
    public static ConversationMemorySnapshot stripAuditData(ConversationMemorySnapshot snapshot) {
        if (snapshot == null) {
            return null;
        }
        removeStepData(snapshot.getConversationSteps(), ConversationMemoryUtilities::isWithheldAuditKey);
        removeStepData(snapshot.getRedoCache(), ConversationMemoryUtilities::isWithheldAuditKey);
        return snapshot;
    }

    /**
     * Removes {@link MemoryKeys#ATTACHMENTS_NUMBERING}, which only the file tools
     * read, from every step of a served snapshot, the redo cache included.
     */
    private static void stripFileNumbering(ConversationMemorySnapshot snapshot) {
        if (snapshot != null) {
            removeStepData(snapshot.getConversationSteps(), MemoryKeys.ATTACHMENTS_NUMBERING.key()::equals);
            removeStepData(snapshot.getRedoCache(), MemoryKeys.ATTACHMENTS_NUMBERING.key()::equals);
        }
    }

    private static boolean isWithheldAuditKey(String key) {
        return key != null && key.startsWith("audit:") && !MemoryKeys.AUDIT_TOKEN_USAGE.equals(key);
    }

    private static void removeStepData(Collection<ConversationStepSnapshot> steps, Predicate<String> key) {
        if (steps == null) {
            return;
        }
        for (var step : steps) {
            if (step == null || step.getWorkflows() == null) {
                continue;
            }
            for (var workflow : step.getWorkflows()) {
                if (workflow != null && workflow.getLifecycleTasks() != null) {
                    workflow.getLifecycleTasks().removeIf(result -> result != null && key.test(result.getKey()));
                }
            }
        }
    }

    /**
     * Value-wise {@link SecretRedactionFilter} pass over a string map; keys are
     * structural.
     */
    private static Map<String, String> redactMapValues(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return source;
        }
        var redacted = new LinkedHashMap<String, String>(source.size());
        source.forEach((key, value) -> redacted.put(key, SecretRedactionFilter.redact(value)));
        return redacted;
    }

    public static SimpleConversationMemorySnapshot convertSimpleConversationMemorySnapshot(IConversationMemory returnConversationMemory,
                                                                                           Boolean returnDetailed, Boolean returnCurrentStepOnly,
                                                                                           List<String> returningFields) {

        var memorySnapshot = Boolean.TRUE.equals(returnCurrentStepOnly)
                ? convertConversationMemoryForCurrentStep(returnConversationMemory)
                : convertConversationMemory(returnConversationMemory);
        return convertSimpleConversationMemorySnapshot(memorySnapshot, returnDetailed, returnCurrentStepOnly, returningFields);
    }

    /**
     * A {@link ConversationMemorySnapshot} for the simple projection of the current
     * step only — the default turn response. It reads the same as
     * {@link #convertConversationMemory} to everything that projection consults:
     * the same header fields, the same outputs, properties and redo cache, and a
     * step list of the same size whose entries are converted only when read. The
     * projection with {@code returnCurrentStepOnly} reads just the last step (and
     * the list's size, for {@code undoAvailable} and output/step pairing), so a
     * turn no longer converts every step of the conversation to return one.
     * <p>
     * Package-private and only for that projection: it leaves
     * {@code pendingLongTermWrites} empty and shares the live outputs list, so it
     * must never be persisted. A future reader that walks every step still gets
     * correct values — each step converts on first access — it just loses the
     * saving.
     */
    static ConversationMemorySnapshot convertConversationMemoryForCurrentStep(IConversationMemory conversationMemory) {
        var snapshot = getMemorySnapshot(conversationMemory);
        for (var redoStep : conversationMemory.getRedoCache()) {
            var redoStepSnapshot = iterateConversationStep(redoStep);
            redoStepSnapshot.setConversationOutput(redoStep.getConversationOutput());
            snapshot.getRedoCache().push(redoStepSnapshot);
        }
        snapshot.setConversationSteps(new LazyStepSnapshots(conversationMemory.getAllSteps()));
        snapshot.setConversationOutputs(conversationMemory.getConversationOutputs());
        snapshot.setConversationProperties(conversationMemory.getConversationProperties());
        return snapshot;
    }

    /**
     * Oldest-first view of a step stack — the order
     * {@link #convertConversationMemory} builds — converting each step on first
     * access.
     */
    private static final class LazyStepSnapshots extends AbstractList<ConversationStepSnapshot> implements RandomAccess {
        private final IConversationStepStack steps;
        private final ConversationStepSnapshot[] converted;

        private LazyStepSnapshots(IConversationStepStack steps) {
            this.steps = steps;
            this.converted = new ConversationStepSnapshot[steps.size()];
        }

        /**
         * What {@link ConversationMemoryUtilities#conversationCost(List)} returns for
         * the fully converted steps, read from the live steps' {@code audit:cost} and
         * {@code audit:discarded_cost} entries alone — one stack-level read per key, no
         * step converted. A step holds at most one value per key, which is all the full
         * conversion sums per step.
         */
        Double conversationCost() {
            double total = 0.0;
            boolean found = false;
            for (String key : List.of(AUDIT_COST, AUDIT_DISCARDED_COST, AUDIT_DELEGATED_COST)) {
                for (IData<Object> data : steps.<Object>getExactDataPerStep(key)) {
                    if (data != null && data.getResult() instanceof Number cost && Double.isFinite(cost.doubleValue())
                            && cost.doubleValue() >= 0.0) {
                        total += cost.doubleValue();
                        found = true;
                    }
                }
            }
            return found ? total : null;
        }

        @Override
        public ConversationStepSnapshot get(int index) {
            Objects.checkIndex(index, converted.length);
            var snapshot = converted[index];
            if (snapshot == null) {
                // The stack is newest-first: index 0 of this view is its last entry.
                snapshot = iterateConversationStep(steps.get(converted.length - 1 - index));
                converted[index] = snapshot;
            }
            return snapshot;
        }

        @Override
        public int size() {
            return converted.length;
        }
    }

    public static SimpleConversationMemorySnapshot convertSimpleConversationMemorySnapshot(ConversationMemorySnapshot conversationMemorySnapshot,
                                                                                           Boolean returnDetailed, Boolean returnCurrentStepOnly,
                                                                                           List<String> returningFields) {

        var memorySnapshot = convertSimpleConversationMemory(conversationMemorySnapshot, returnDetailed, returnCurrentStepOnly);
        return applyReturningFields(memorySnapshot, returnCurrentStepOnly, returningFields);
    }

    /**
     * {@link #convertSimpleConversationMemorySnapshot(ConversationMemorySnapshot, Boolean, Boolean, List)}
     * with {@code returnCurrentStepOnly=true}, from a
     * {@link ConversationMemoryTail} instead of the full snapshot — same fields,
     * same values, without the history ever having been loaded.
     */
    public static SimpleConversationMemorySnapshot convertSimpleConversationMemorySnapshot(ConversationMemoryTail tail, Boolean returnDetailed,
                                                                                           List<String> returningFields) {
        var memorySnapshot = convertSimpleConversationMemory(tail, returnDetailed);
        return applyReturningFields(memorySnapshot, true, returningFields);
    }

    private static SimpleConversationMemorySnapshot applyReturningFields(SimpleConversationMemorySnapshot memorySnapshot,
                                                                         Boolean returnCurrentStepOnly, List<String> returningFields) {
        // Blank entries mean NO filter, not "select nothing". A present-but-empty
        // query parameter (?returningFields=) binds as [""], and LLM-generated
        // tools make that shape routine: every generated parameter is required,
        // so a model with no filter to express sends the empty string — and the
        // branches below would then null out steps, outputs AND properties,
        // leaving the operator's test-drive read-back with nothing to quote.
        // "" selects no field under any reading, so dropping blanks recovers the
        // caller's intent on every interpretation.
        if (returningFields != null) {
            returningFields = returningFields.stream().filter(f -> f != null && !f.isBlank()).toList();
        }

        if (returnCurrentStepOnly) {
            if (isNullOrEmpty(returningFields) || returningFields.contains(KEY_CONVERSATION_STEPS)) {
                var conversationSteps = memorySnapshot.getConversationSteps();
                if (!conversationSteps.isEmpty()) {
                    var conversationStep = conversationSteps.getLast();
                    conversationSteps.clear();
                    conversationSteps.add(conversationStep);
                }
            } else {
                memorySnapshot.setConversationSteps(null);
            }

            if (isNullOrEmpty(returningFields) || returningFields.contains(KEY_CONVERSATION_OUTPUTS)) {
                var conversationOutputs = memorySnapshot.getConversationOutputs();
                if (!conversationOutputs.isEmpty()) {
                    var conversationOutput = conversationOutputs.getLast();
                    conversationOutputs.clear();
                    conversationOutputs.add(conversationOutput);
                }
            } else {
                memorySnapshot.setConversationOutputs(null);
            }

            if (!isNullOrEmpty(returningFields) && !returningFields.contains(KEY_CONVERSATION_PROPERTIES)) {
                memorySnapshot.setConversationProperties(null);
            }
        }
        return memorySnapshot;
    }

    public static Map<String, Object> prepareContext(List<IData<Context>> contextDataList) {
        Map<String, Object> dynamicAttributesMap = new HashMap<>();
        contextDataList.forEach(contextData -> {
            Context context = contextData.getResult();
            String dataKey = contextData.getKey();
            String key = dataKey.substring(dataKey.indexOf(":") + 1);
            if (context != null) {
                var contextType = context.getType();
                if (contextType == null) {
                    // The REST surfaces refuse an untyped entry with a 400; any other
                    // producer's is skipped like an unknown type, never a crash.
                    return;
                }
                switch (contextType) {
                    case object, array, string, expressions -> dynamicAttributesMap.put(key, context.getValue());
                    default -> {
                    }
                }
            } else {
                dynamicAttributesMap.put(key, null);
            }
        });
        return dynamicAttributesMap;
    }
}
