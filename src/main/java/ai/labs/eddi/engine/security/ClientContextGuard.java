/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.api.IConversationService.InputTooLargeException;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.lang.reflect.Array;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The trust boundary for conversation context supplied by an external client.
 * <p>
 * A handful of context keys are not ordinary template variables: EDDI itself
 * writes them when it drives a conversation on its own behalf (a group member
 * turn, a delegated sub-agent conversation), and the engine then reads them to
 * decide what a turn may do — which group's shared memories are visible, which
 * dynamic-agent policy governs the turn, which agents count as created by it,
 * how deep a delegation chain already is. A value for one of those keys that
 * arrives from a client would be read with the same authority, so it is removed
 * at every entry point where context crosses from a client into the engine.
 * Internal callers (the group orchestrator, the delegation tool, schedules)
 * reach {@code IConversationService} directly and are unaffected.
 * <p>
 * An operator with a legitimate reason to let clients set one of these keys can
 * list it in {@code eddi.conversation.client-context.permitted-reserved-keys};
 * the default permits none. See {@code docs/passing-context-information.md}.
 * <p>
 * Two more rules apply to client context here:
 * <ul>
 * <li>An {@code output*} entry of type {@code object} is the shape
 * {@code OutputGenerationTask} stores as the agent's reply
 * ({@link #isContextReply(String, Context)}). Only the engine writes that — an
 * httpcall's {@code postResponse} stores it straight into the step — so a
 * client entry of that shape is removed like a reserved key, and can be
 * permitted the same way, as {@code output}. A string-typed {@code output*}
 * entry stays: it is only a template variable.</li>
 * <li>Each entry, and all of them together, have a size limit
 * ({@link #requireWithinLimits(Map)}), refused with the {@code 413} a too-long
 * input gets.</li>
 * </ul>
 */
@Singleton
public class ClientContextGuard {

    private static final Logger LOGGER = Logger.getLogger(ClientContextGuard.class);

    /** Written by the group orchestrator; selects group-visible user memories. */
    public static final String KEY_GROUP_ID = "groupId";
    /** Written by the group orchestrator; identifies the live discussion. */
    public static final String KEY_GROUP_CONVERSATION_ID = "groupConversationId";
    /** Written by the group orchestrator; nesting depth of the discussion. */
    public static final String KEY_GROUP_DEPTH = "groupDepth";
    /** Written by the group orchestrator; the discussion transcript. */
    public static final String KEY_GROUP_TRANSCRIPT = "groupTranscript";
    /** Written by the group orchestrator; the group's dynamic-agent policy. */
    public static final String KEY_DYNAMIC_AGENT_CONFIG = "dynamicAgentConfig";
    /** Written by the group orchestrator; agents the discussion has created. */
    public static final String KEY_DYNAMIC_CREATED_AGENT_IDS = "dynamicCreatedAgentIds";
    /** Written by the delegation tool; hop count of the delegation chain. */
    public static final String KEY_DELEGATION_DEPTH = "delegationDepth";
    /**
     * Written by the continuation delivery; marks a turn the agent started itself
     * ({@code CONTINUE_CONVERSATION}) and carries its number.
     */
    public static final String KEY_SELF_CONTINUATION = "selfContinuation";
    /**
     * Written by the delegation tools; what the delegating conversation had left
     * under its cost ceiling, in USD — the callee's turn is held to it.
     */
    public static final String KEY_DELEGATION_MAX_COST = "delegationMaxCostUsd";
    /**
     * Written by the delegation tools beside {@link #KEY_DELEGATION_MAX_COST}: the
     * id of the delegation's stored allowance ({@code DelegationLedger}), by which
     * the callee's steps are recognised.
     */
    public static final String KEY_DELEGATION_ALLOWANCE = "delegationAllowanceId";
    /**
     * Written by the schedule executor; names the run a scheduled fire belongs to,
     * which {@code toolQuotas} rules with {@code window: "RUN"} count per. From a
     * client, a fresh value each turn reset every such quota.
     */
    public static final String KEY_SCHEDULE_FIRE_ID = ScheduleConfiguration.CONTEXT_FIRE_ID;
    /**
     * Written by the schedule executor; the fire's {@code maxCostPerFire}
     * allowance.
     */
    public static final String KEY_SCHEDULE_MAX_COST_PER_FIRE = ScheduleConfiguration.CONTEXT_MAX_COST_PER_FIRE;
    /**
     * Written by the email channel, a group and a scheduled check-back; the origin
     * taint of the conversation ({@link TurnOrigin}). A client could only ever
     * restrict itself with it, but only EDDI has a reason to set it.
     */
    public static final String KEY_TURN_ORIGIN = TurnOrigin.CONTEXT_KEY;
    /**
     * Written by the delegation tool when it hands files on; how many hops a file
     * has travelled to reach the conversation ({@code documents.sharing.maxDepth}).
     */
    public static final String KEY_ATTACHMENT_SHARE_DEPTH = "attachmentShareDepth";
    /**
     * Written by the email channel; the target's approval gate for a mail turn
     * ({@link EmailApprovalGate}). A client value could name its own read-only
     * tools, so only EDDI may set it.
     */
    public static final String KEY_EMAIL_APPROVAL = EmailApprovalGate.CONTEXT_KEY;
    /**
     * Written by the email channel: the tool ceiling of the sender's role
     * ({@link TurnToolCeiling}). Like the taint, a client could only restrict
     * itself with it.
     */
    public static final String KEY_TOOL_CEILING = TurnToolCeiling.CONTEXT_KEY;

    /**
     * Written by the email channel on a mail turn whose reply waits for review
     * ({@link EmailReplyReview}). Only EDDI decides which replies are reviewed.
     */
    public static final String KEY_EMAIL_REPLY_REVIEW = EmailReplyReview.CONTEXT_KEY;

    /**
     * Written by the email channel; the grant of the {@code sendMail} tool to one
     * mail turn ({@link SendOutGrant}). A client value could name its own
     * requester, so only EDDI may set it.
     */
    public static final String KEY_EMAIL_SEND_OUT = SendOutGrant.CONTEXT_KEY;

    /**
     * Written by the email inbound processor; names the integration a mail's turn
     * came from. (The {@code mail} context itself is not reserved: this guard also
     * strips every key that starts with a reserved one, and {@code mail…} is too
     * common a client key to take away. Its one trusted reader — the consultations
     * of {@code EmailConsults} — acts only for email identities, which no client
     * can own.)
     */
    public static final String KEY_EMAIL_INTEGRATION = "emailIntegration";

    /**
     * Written by the delegation tools on the conversation an agent hands work to
     * from a group discussion: the discussion whose participants read the answer
     * ({@code DiscussionAudience}). Rules that depend on who is listening follow
     * it; a client value could name a discussion with a friendlier roster.
     */
    public static final String KEY_ORIGIN_GROUP_CONVERSATION_ID = "originGroupConversationId";

    /**
     * Written by the schedule executor on the turn a fired check-back starts
     * ({@code schedule_followup}): how many check-backs in a row led to it. The
     * booking tool counts from it, so a client value would reset the chain.
     */
    public static final String KEY_FOLLOW_UP_DEPTH = "followUpDepth";

    /**
     * Every context key only EDDI itself may set. Case-sensitive names; every
     * consumer looks them up exactly ({@code IConversationStep#getData},
     * {@code IConversationStepStack#getExactDataPerStep}). A client key that merely
     * <em>starts with</em> one of them is removed as well — see
     * {@link #shadowsReserved(String)}.
     */
    public static final Set<String> RESERVED_KEYS = Set.of(KEY_GROUP_ID, KEY_GROUP_CONVERSATION_ID, KEY_GROUP_DEPTH,
            KEY_GROUP_TRANSCRIPT, KEY_DYNAMIC_AGENT_CONFIG, KEY_DYNAMIC_CREATED_AGENT_IDS, KEY_DELEGATION_DEPTH, KEY_SELF_CONTINUATION,
            KEY_DELEGATION_MAX_COST, KEY_DELEGATION_ALLOWANCE, KEY_SCHEDULE_FIRE_ID, KEY_SCHEDULE_MAX_COST_PER_FIRE, KEY_TURN_ORIGIN,
            KEY_ATTACHMENT_SHARE_DEPTH,
            KEY_EMAIL_INTEGRATION, KEY_EMAIL_APPROVAL, KEY_TOOL_CEILING, KEY_EMAIL_REPLY_REVIEW,
            KEY_EMAIL_SEND_OUT, KEY_FOLLOW_UP_DEPTH, KEY_ORIGIN_GROUP_CONVERSATION_ID);

    /**
     * Prefix of the context entries {@code OutputGenerationTask} turns into the
     * agent's output when they are of type {@code object}. Not in
     * {@link #RESERVED_KEYS}: only that shape is removed from client context, see
     * {@link #isContextReply(String, Context)}.
     */
    public static final String KEY_OUTPUT = "output";

    /** Default of {@code eddi.conversation.client-context.max-entry-chars}. */
    public static final int DEFAULT_MAX_ENTRY_CHARS = 200_000;
    /** Default of {@code eddi.conversation.client-context.max-total-chars}. */
    public static final int DEFAULT_MAX_TOTAL_CHARS = 500_000;
    /** Default of {@code eddi.conversation.client-context.max-entries}. */
    public static final int DEFAULT_MAX_ENTRIES = 100;

    private final Set<String> permittedReservedKeys;
    private final int maxEntryChars;
    private final int maxTotalChars;
    private final int maxEntries;

    /** The configured key permissions with the default size limits. */
    public ClientContextGuard(Optional<List<String>> permitted) {
        this(permitted, DEFAULT_MAX_ENTRY_CHARS, DEFAULT_MAX_TOTAL_CHARS, DEFAULT_MAX_ENTRIES);
    }

    /** The given character limits with the default entry count. */
    public ClientContextGuard(Optional<List<String>> permitted, int maxEntryChars, int maxTotalChars) {
        this(permitted, maxEntryChars, maxTotalChars, DEFAULT_MAX_ENTRIES);
    }

    @Inject
    public ClientContextGuard(
            @ConfigProperty(name = "eddi.conversation.client-context.permitted-reserved-keys") Optional<List<String>> permitted,
            @ConfigProperty(name = "eddi.conversation.client-context.max-entry-chars", defaultValue = "200000") int maxEntryChars,
            @ConfigProperty(name = "eddi.conversation.client-context.max-total-chars", defaultValue = "500000") int maxTotalChars,
            @ConfigProperty(name = "eddi.conversation.client-context.max-entries", defaultValue = "100") int maxEntries) {
        this.maxEntryChars = maxEntryChars;
        this.maxTotalChars = maxTotalChars;
        this.maxEntries = maxEntries;
        this.permittedReservedKeys = permitted.orElse(List.of()).stream()
                .map(String::trim)
                .filter(key -> RESERVED_KEYS.contains(key) || KEY_OUTPUT.equals(key))
                .collect(Collectors.toUnmodifiableSet());
        if (!permittedReservedKeys.isEmpty()) {
            LOGGER.warnf("Clients may set the engine-reserved context key(s) %s "
                    + "(eddi.conversation.client-context.permitted-reserved-keys). Values for these keys are trusted by "
                    + "the engine — only permit them when every caller is trusted.", permittedReservedKeys);
        }
    }

    private static final ClientContextGuard STRICT = new ClientContextGuard(Optional.empty());

    /**
     * The shipped default: no reserved key may come from a client. Used where the
     * bean is not injected (directly constructed classes in unit tests).
     */
    public static ClientContextGuard strict() {
        return STRICT;
    }

    /**
     * Whether {@code key} is a reserved key or starts with one — both are removed
     * from client context unless the reserved key it extends is permitted.
     * <p>
     * Defence in depth for the prefix-matching step lookups.
     * {@code IConversationStep#getLatestData} and
     * {@code IConversationStepStack#getAllLatestData} match by <em>prefix</em>, so
     * a reader that used them on {@code context:groupId} would also accept a
     * client-sent {@code groupIdSuffix}, stored as {@code context:groupIdSuffix},
     * which an exact-name check never sees as reserved. That was a live bypass
     * (CWE-863, PR #831): every reserved-key reader now reads exactly, and this
     * keeps the whole {@code <reserved>*} namespace out of client input so a future
     * reader that slips back to a prefix lookup stays safe. The cost is that a
     * client can no longer name its own key {@code groupIdLabel} or
     * {@code delegationDepthMax}; none of EDDI's own clients do.
     * <p>
     * An operator-permitted reserved key permits its extensions too: they can only
     * shadow the key the operator already trusts clients to set.
     */
    public static boolean shadowsReserved(String key) {
        return key != null && RESERVED_KEYS.stream().anyMatch(key::startsWith);
    }

    /**
     * The client's context without the reserved keys (and the keys that extend one,
     * see {@link #shadowsReserved(String)}). Returns the argument itself when there
     * is nothing to remove (including {@code null}), otherwise a new mutable map in
     * the original order.
     */
    public Map<String, Context> strip(Map<String, Context> context) {
        if (context == null || context.isEmpty()) {
            return context;
        }
        boolean anyReserved = false;
        for (var entry : context.entrySet()) {
            if (isRejected(entry.getKey(), entry.getValue())) {
                anyReserved = true;
                break;
            }
        }
        if (!anyReserved) {
            return context;
        }
        Map<String, Context> filtered = new LinkedHashMap<>();
        for (var entry : context.entrySet()) {
            if (isRejected(entry.getKey(), entry.getValue())) {
                LOGGER.debugf("Dropped client-supplied context key '%s': it is reserved for values EDDI sets itself",
                        sanitize(entry.getKey()));
                continue;
            }
            filtered.put(entry.getKey(), entry.getValue());
        }
        return filtered;
    }

    /**
     * Strips the reserved keys from {@code inputData}'s context in place and
     * returns the same instance, for call-site chaining.
     */
    public InputData strip(InputData inputData) {
        if (inputData != null) {
            var context = inputData.getContext();
            var stripped = strip(context);
            if (stripped != context) {
                inputData.setContext(stripped);
            }
        }
        return inputData;
    }

    /**
     * Whether a context entry is one {@code OutputGenerationTask} stores as the
     * agent's output: a key starting with {@value #KEY_OUTPUT} and a value of type
     * {@code object}. The task decides with this same method, so what is removed
     * from client context and what becomes a reply cannot drift apart.
     *
     * @param key
     *            the context key as the client named it, without the
     *            {@code context:} prefix of its step datum
     */
    public static boolean isContextReply(String key, Context context) {
        return key != null && key.startsWith(KEY_OUTPUT) && context != null && context.getType() == Context.ContextType.object;
    }

    private boolean isRejected(String key, Context context) {
        if (key == null) {
            return false;
        }
        for (String reserved : RESERVED_KEYS) {
            if (key.startsWith(reserved) && !permittedReservedKeys.contains(reserved)) {
                return true;
            }
        }
        return isContextReply(key, context) && !permittedReservedKeys.contains(KEY_OUTPUT);
    }

    /**
     * Refuses client context that is too large: more entries than
     * {@code eddi.conversation.client-context.max-entries}, one entry whose value
     * is longer than {@code eddi.conversation.client-context.max-entry-chars}, or
     * all entries — keys and values — together longer than
     * {@code eddi.conversation.client-context.max-total-chars} (a non-positive
     * value disables that limit). The refusal is the {@link InputTooLargeException}
     * a too-long input gets, so every surface answers it with the same {@code 413}.
     * <p>
     * Context is stored with the turn and returned with the conversation, so
     * without a bound one request could grow the conversation document by as much
     * as the HTTP body limit allows. The entry count matters as much as the
     * characters: every entry is stored as a datum of its own, twice, so 120,000
     * empty entries (432,012 characters) made a turn larger than a MongoDB document
     * may be, and it was lost. Length is counted in characters of the value as the
     * client sent it — strings, numbers and map keys, at any depth — and counting
     * stops once a limit is passed, so an oversized value is not walked to its end.
     * The inline {@code data} of an {@code attachment_*} entry does not count: it
     * is base64 bounded by the HTTP body limit and the attachment limits, and it is
     * removed before the turn is stored.
     * <p>
     * For client entry points only. EDDI's own callers (group members, schedules,
     * integrations) put large values into context on purpose — a group transcript,
     * an inbound mail — and reach {@code IConversationService} without this check.
     */
    public void requireWithinLimits(Map<String, Context> context) {
        if (context == null || context.isEmpty()) {
            return;
        }
        if (maxEntries > 0 && context.size() > maxEntries) {
            throw new InputTooLargeException("Context has " + context.size() + " entries; this deployment accepts at most " + maxEntries
                    + " per turn (eddi.conversation.client-context.max-entries).", context.size(), maxEntries);
        }
        if (maxEntryChars <= 0 && maxTotalChars <= 0) {
            return;
        }
        long total = 0;
        for (var entry : context.entrySet()) {
            String key = entry.getKey();
            Context value = entry.getValue();
            long keyLength = key != null ? key.length() : 0;
            long budget = maxEntryChars > 0 ? maxEntryChars : Long.MAX_VALUE;
            if (maxTotalChars > 0) {
                budget = Math.min(budget, maxTotalChars - total - keyLength);
            }
            long valueLength = value != null ? length(value.getValue(), isAttachment(key), Math.max(budget, 0)) : 0;
            if (maxEntryChars > 0 && valueLength > maxEntryChars) {
                throw new InputTooLargeException("Context entry '" + sanitize(key) + "' is longer than " + maxEntryChars
                        + " characters; this deployment accepts at most " + maxEntryChars
                        + " per entry (eddi.conversation.client-context.max-entry-chars).", saturated(valueLength), maxEntryChars);
            }
            total += keyLength + valueLength;
            if (maxTotalChars > 0 && total > maxTotalChars) {
                throw new InputTooLargeException("Context is longer than " + maxTotalChars
                        + " characters in all; this deployment accepts at most " + maxTotalChars
                        + " per turn (eddi.conversation.client-context.max-total-chars).", saturated(total), maxTotalChars);
            }
        }
    }

    /**
     * Whether a context entry's key, or any map key inside its value at any depth,
     * holds a NUL character (U+0000). On MongoDB such a key is a BSON field name,
     * which cannot hold one: the turn ran and its write then failed. Values are not
     * looked at; they are stored (PostgreSQL stores U+FFFD in place of the
     * character). Walked iteratively, like {@link #length}.
     */
    public static boolean containsNulKey(String key, Object value) {
        if (key != null && key.indexOf('\0') >= 0) {
            return true;
        }
        Deque<Object> pending = new ArrayDeque<>();
        if (value != null) {
            pending.push(value);
        }
        while (!pending.isEmpty()) {
            Object item = pending.pop();
            if (item instanceof Map<?, ?> map) {
                for (var entry : map.entrySet()) {
                    if (entry.getKey() != null && String.valueOf(entry.getKey()).indexOf('\0') >= 0) {
                        return true;
                    }
                    if (entry.getValue() != null) {
                        pending.push(entry.getValue());
                    }
                }
            } else if (item instanceof Collection<?> collection) {
                for (Object element : collection) {
                    if (element != null) {
                        pending.push(element);
                    }
                }
            } else if (item.getClass().isArray() && !item.getClass().getComponentType().isPrimitive()) {
                for (Object element : (Object[]) item) {
                    if (element != null) {
                        pending.push(element);
                    }
                }
            }
        }
        return false;
    }

    private static boolean isAttachment(String key) {
        return key != null && key.startsWith(AttachmentContextExtractor.ATTACHMENT_PREFIX);
    }

    private static int saturated(long value) {
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }

    /**
     * What one list element or map entry counts on top of its own characters. Every
     * element is stored with its own framing — in BSON a type byte, an index key
     * and a length; in JSON quotes and a separator — so an empty string or an empty
     * list weighs about a dozen stored bytes while spelling nothing. Counted as one
     * character, 500,000 empty elements fit the total limit and made a turn of more
     * than 12 MB (branch review B-d1); counted at this weight, a value can hold at
     * most about 31,000 of them.
     */
    static final int ELEMENT_WEIGHT = 16;

    /**
     * Characters in {@code root}, plus {@link #ELEMENT_WEIGHT} per list element and
     * map entry, counted iteratively — nesting costs heap, not stack — and only
     * until {@code budget} is passed.
     *
     * @param skipInlineData
     *            leave out the {@code data} field of a top-level map: the inline
     *            payload of an attachment entry
     */
    static long length(Object root, boolean skipInlineData, long budget) {
        long length = 0;
        Deque<Object> pending = new ArrayDeque<>();
        if (root instanceof Map<?, ?> top && skipInlineData) {
            for (var entry : top.entrySet()) {
                length += ELEMENT_WEIGHT + String.valueOf(entry.getKey()).length();
                if (!AttachmentContextExtractor.FIELD_DATA.equals(entry.getKey()) && entry.getValue() != null) {
                    pending.push(entry.getValue());
                }
            }
        } else if (root != null) {
            pending.push(root);
        }
        // Every map entry and every element also counts ELEMENT_WEIGHT, what storing it
        // costs, so a value made of a million empty strings is not free; and a
        // container
        // stops queueing its children once the budget is passed.
        while (!pending.isEmpty() && length <= budget) {
            Object item = pending.pop();
            if (item instanceof CharSequence text) {
                length += text.length();
            } else if (item instanceof Map<?, ?> map) {
                for (var entry : map.entrySet()) {
                    if (length > budget) {
                        break;
                    }
                    length += ELEMENT_WEIGHT + String.valueOf(entry.getKey()).length();
                    if (entry.getValue() != null) {
                        pending.push(entry.getValue());
                    }
                }
            } else if (item instanceof Collection<?> collection) {
                for (Object element : collection) {
                    if (length > budget) {
                        break;
                    }
                    length += ELEMENT_WEIGHT;
                    if (element != null) {
                        pending.push(element);
                    }
                }
            } else if (item.getClass().isArray()) {
                for (int i = 0, n = Array.getLength(item); i < n && length <= budget; i++) {
                    length += ELEMENT_WEIGHT;
                    Object element = Array.get(item, i);
                    if (element != null) {
                        pending.push(element);
                    }
                }
            } else {
                length += String.valueOf(item).length();
            }
        }
        return length;
    }
}
