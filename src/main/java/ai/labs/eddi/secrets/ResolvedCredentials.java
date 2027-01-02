/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.cluster.KvKeys;
import ai.labs.eddi.modules.apicalls.impl.RequestRedactor;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Scheduler;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.MDC;

import java.lang.ref.Reference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * The plaintexts of the vault secrets handed to model clients, so that an error
 * those clients raise can be scrubbed of them by value before it reaches the
 * caller.
 * <p>
 * The httpcall path carries the secrets it resolved for one request to
 * {@link RequestRedactor#redactResolvedSecrets} itself. A chat model is built
 * once and cached, and its failures surface far from the build — in the task
 * error digest of {@code LifecycleManager} and in {@code LlmFallbackHandler}'s
 * {@code llm:error:<taskId>} — so {@code ChatModelRegistry} records here what
 * it resolved, and those paths scrub with the same redactor. Pattern-only
 * redaction misses a key without a recognisable prefix, which is exactly what a
 * provider echoing a gateway's {@code customHeaders} or
 * {@code customQueryParams} value sends back.
 * <p>
 * Process-wide by design: every recorded value is a credential some model of
 * this deployment holds anyway, and scrubbing one from an unrelated error only
 * ever removes a secret.
 * <p>
 * <b>Short values.</b> A value of {@link #MIN_LENGTH} characters or more is
 * replaced wherever it occurs. Replacing a shorter one everywhere would shred
 * unrelated text, so a value of {@link #MIN_SHORT_LENGTH} to
 * {@code MIN_LENGTH - 1} characters is instead looked for anywhere in the text,
 * joined to other characters or not, and a text that carries one is withheld
 * entirely ({@link #WITHHELD}). Values under {@code MIN_SHORT_LENGTH}
 * characters <em>cannot be covered</em> here: the set is process-wide, and
 * withholding every error that contains some two- or three-character string
 * would hide the cause of nearly every failure. Use credentials of 8 characters
 * or more.
 * <p>
 * <b>The failing client's own credentials.</b> The process-wide set is a
 * backstop, not the guarantee: what guarantees that a failure is scrubbed of
 * the credentials of the client that raised it is that the client pins them to
 * the failure itself ({@link #pin}) as it propagates —
 * {@code ChatModelRegistry} builds every chat model with its captured set, and
 * the knowledge-base paths pin what their model and store clients hold. A
 * scrubber handed that failure ({@link #scrubFailure(Throwable, String)}) then
 * removes them, however long ago the client was evicted or its reference
 * rotated: the failure is the object being scrubbed, so it is reachable for
 * exactly as long as it is needed, and nothing depends on when the client is
 * collected. A pinned value is specific to the failing client, so one shorter
 * than {@link #MIN_LENGTH} withholds the text whatever its length.
 * <p>
 * <b>Log records.</b> The log filter scrubs every record with
 * {@link #outputScrubber}, which knows more values than the error digests, in
 * two scopes:
 * <ul>
 * <li><b>Process-wide</b> ({@link #rememberConfigured}): the secrets a
 * configuration references, whoever resolved them, and OAuth tokens. It does
 * not matter which thread logs.</li>
 * <li><b>Per conversation</b> ({@link #rememberForTurn}): what a caller or a
 * user supplied — a credential sent with the request, a {@code scope: "secret"}
 * property. Removed from the records of that conversation only, for a few
 * minutes. Anybody can choose such a value, so process-wide it would let one
 * user blank any text in everybody's log.</li>
 * </ul>
 * Those values are for the log and for stores only administrators read
 * ({@link #redactForAdmins}). Text that goes back to an author, a model or an
 * end user uses {@link #redactFailure}: against the wider set it would confirm
 * a guess of any secret on the node. Short values are treated differently in
 * the log: one withholds a text only when it is pinned to the failure being
 * logged, or a four-letter credential would empty unrelated lines.
 */
@ApplicationScoped
public class ResolvedCredentials {

    /** The length from which a value is replaced wherever it occurs. */
    static final int MIN_LENGTH = 8;

    /** The length from which a shorter value is looked for as a whole token. */
    static final int MIN_SHORT_LENGTH = 4;

    /** How many exceptions of a cause chain are searched for pinned values. */
    private static final int MAX_CAUSE_DEPTH = 16;

    /** What a text carrying a short credential is replaced with. */
    public static final String WITHHELD = "[the provider's message was withheld: it repeated a credential]";

    private static final int MAX_VALUES = 10_000;

    /**
     * How long after its last resolution a configured secret or an OAuth token is
     * still scrubbed from logs: longer than any call that could quote it.
     */
    static final Duration RESOLVED_VALUE_IDLE = Duration.ofHours(24);

    /**
     * From this length a resolved value is scrubbed from logs even when it reads
     * like a name.
     */
    static final int MIN_NAME_LIKE_LENGTH = 20;

    /**
     * The instance the log filter scrubs with. Static because that filter is
     * created before the CDI container; null until the bean exists, when nothing
     * was resolved yet.
     */
    private static volatile ResolvedCredentials active;

    /** Memory each process-wide set may take, per value it has room for. */
    private static final long BYTES_PER_VALUE = 3_200;

    /** How long a conversation's own values are scrubbed from its records. */
    static final Duration TURN_VALUE_IDLE = Duration.ofMinutes(10);

    /** Most values, and most memory, held for one conversation: newest first. */
    static final int MAX_TURN_VALUES = 16;
    static final int MAX_TURN_BYTES = 256 * 1024;

    /** Memory held for all conversations together. */
    private static final long MAX_ALL_TURNS_BYTES = 16L * 1024 * 1024;

    /** The MDC keys of the conversation and user a thread works for. */
    private static final String MDC_CONVERSATION = "conversationId";
    private static final String MDC_USER = "userId";

    /** A value held for a conversation, and whose erasure or deletion ends that. */
    private record Held(String value, String owner, String user, CredentialValueIndex index) {

        private boolean belongsTo(String someone) {
            return someone.equals(owner) || someone.equals(user);
        }
    }

    private record TurnValues(List<Held> held) {

        private int bytes() {
            return held.stream().mapToInt(one -> one.index().fixedBytes()).sum();
        }
    }

    private final Cache<String, TurnValues> turnValues = Caffeine.newBuilder().maximumWeight(MAX_ALL_TURNS_BYTES)
            .weigher((String conversation, TurnValues values) -> values.bytes()).executor(Runnable::run)
            .expireAfterWrite(TURN_VALUE_IDLE).scheduler(Scheduler.systemScheduler()).build();

    private final CredentialValueIndex plaintexts;
    private final CredentialValueIndex resolvedValues;
    private final Cache<String, Boolean> shortPlaintexts;

    public ResolvedCredentials() {
        this(MAX_VALUES);
    }

    /**
     * With process-wide sets that have room for about {@code maxValues} values
     * each, bounded by the memory they take, evicted on the writing thread — so a
     * test can show that a failure is scrubbed through what is pinned to it, not
     * through that set.
     */
    public ResolvedCredentials(int maxValues) {
        this.plaintexts = new CredentialValueIndex(maxValues * BYTES_PER_VALUE, null, false);
        this.resolvedValues = new CredentialValueIndex(maxValues * BYTES_PER_VALUE, RESOLVED_VALUE_IDLE, true);
        this.shortPlaintexts = Caffeine.newBuilder().maximumSize(maxValues).executor(Runnable::run).build();
    }

    /**
     * Makes this the instance log records are scrubbed with. Not done by the
     * constructor: a client proxy and a unit test run that too.
     */
    @PostConstruct
    public void activate() {
        active = this;
    }

    /** Undoes {@link #activate}, for tests. */
    public static void deactivate() {
        active = null;
    }

    /**
     * The values each client was built with, for {@link #heldBy}: read by a caller
     * that holds the client, right after acquiring it. Weak keys, compared by
     * identity.
     */
    private final Cache<Object, Set<String>> byHolder = Caffeine.newBuilder().weakKeys().build();

    /**
     * The credentials of the client that raised each failure. Weak keys, compared
     * by identity: an entry is read only by a scrubber that holds the failure.
     */
    private final Cache<Throwable, Set<String>> byFailure = Caffeine.newBuilder().weakKeys().build();

    /**
     * Remembers {@code values} as what {@code holder} — the model or store client
     * they were resolved into — holds, for {@link #heldBy}, and in the process-wide
     * set. Without a holder, as {@link #record(Collection)}.
     */
    public void record(Object holder, Collection<String> values) {
        record(values);
        recordHeld(holder, values);
    }

    /**
     * Remembers {@code values} as what {@code holder} holds, for {@link #heldBy},
     * and <em>not</em> in the process-wide set: for a value too short to scrub from
     * every agent's errors — a short member of a vaulted header map — that still
     * withholds the failures of the client that holds it, once a caller pins it to
     * them.
     */
    public void recordHeld(Object holder, Collection<String> values) {
        if (holder == null || values == null) {
            return;
        }
        Set<String> kept = nonEmpty(values);
        if (!kept.isEmpty()) {
            byHolder.asMap().merge(holder, kept, ResolvedCredentials::union);
        }
    }

    /** Remembers {@code values} — plaintexts just resolved into a model client. */
    public void record(Collection<String> values) {
        if (values == null) {
            return;
        }
        for (String value : values) {
            if (value == null) {
                continue;
            }
            if (value.length() >= MIN_LENGTH) {
                plaintexts.add(value, null);
            } else if (value.length() >= MIN_SHORT_LENGTH) {
                shortPlaintexts.put(value, Boolean.TRUE);
            }
        }
    }

    /**
     * Remembers {@code value} — a vault secret a configuration references, or a
     * token a connection obtained — for the log scrub on this node, until
     * {@link #RESOLVED_VALUE_IDLE} after the last call.
     * <p>
     * Unlike {@link #record}, this does not know what the value is for, and a vault
     * also holds user names and hosts. So a value that
     * {@linkplain CredentialValueIndex#readsLikeAName reads like a name} is left
     * out: replacing {@code postgres} in every log line would cost more than it
     * protects.
     *
     * @param owner
     *            {@link #ownerOf} the secret or {@link #ownerOfUser the user} whose
     *            deletion ends this; may be null
     */
    public void rememberConfigured(String value, String owner) {
        resolvedValues.add(value, owner);
    }

    /** {@link #rememberConfigured} for a caller built without this bean. */
    public static void rememberConfigured(ResolvedCredentials credentials, String value, String owner) {
        if (credentials != null) {
            credentials.rememberConfigured(value, owner);
        }
    }

    /**
     * Remembers {@code value}, which a caller or a user supplied, for the records
     * of the conversation this thread works for (by its MDC), until
     * {@link #TURN_VALUE_IDLE} after the last call. Without a conversation it is
     * not remembered.
     */
    public void rememberForTurn(String value, String owner) {
        Object conversation = MDC.get(MDC_CONVERSATION);
        if (conversation == null || value == null || value.length() < MIN_LENGTH || value.length() > CredentialValueIndex.MAX_VALUE_CHARS
                || CredentialValueIndex.readsLikeAName(value.strip())) {
            return;
        }
        Object userId = MDC.get(MDC_USER);
        String user = userId == null ? null : ownerOfUser(KvKeys.sha256(userId.toString()));
        turnValues.asMap().compute(conversation.toString(), (id, current) -> {
            List<Held> held = new ArrayList<>(current == null ? List.of() : current.held());
            Held known = held.stream().filter(one -> one.value().equals(value) && (owner == null || owner.equals(one.owner()))
                    && Objects.equals(one.user(), user)).findFirst().orElse(null);
            held.remove(known);
            held.addFirst(known != null ? known : new Held(value, owner, user, CredentialValueIndex.of(List.of(value))));
            return newestOf(held);
        });
    }

    /** {@link #rememberForTurn} for a caller built without this bean. */
    public static void rememberForTurn(ResolvedCredentials credentials, String value, String owner) {
        if (credentials != null) {
            credentials.rememberForTurn(value, owner);
        }
    }

    /**
     * {@link #rememberForTurn} for what {@code holder} holds and is not known
     * process-wide: users' own secrets. Called on every use of a cached client,
     * which was built with them in some earlier turn and resolves nothing now.
     */
    public void rememberHeldForTurn(Object holder) {
        for (String value : heldBy(holder)) {
            if (!plaintexts.contains(value)) {
                rememberForTurn(value, null);
            }
        }
    }

    /** As many of {@code held}, newest first, as one conversation may keep. */
    private static TurnValues newestOf(List<Held> held) {
        List<Held> kept = new ArrayList<>();
        int bytes = 0;
        for (Held one : held) {
            bytes += one.index().fixedBytes();
            if (kept.size() == MAX_TURN_VALUES || bytes > MAX_TURN_BYTES) {
                break;
            }
            kept.add(one);
        }
        return new TurnValues(List.copyOf(kept));
    }

    /**
     * Stops keeping what was remembered on {@code owner}'s account: a secret was
     * deleted, or a user erased. Not what model and store clients were built with.
     */
    public void forget(String owner) {
        if (owner == null) {
            return;
        }
        resolvedValues.forget(owner);
        for (String conversation : turnValues.asMap().keySet()) {
            turnValues.asMap().computeIfPresent(conversation, (id, current) -> {
                List<Held> kept = current.held().stream().filter(held -> !held.belongsTo(owner)).toList();
                return kept.isEmpty() ? null : new TurnValues(kept);
            });
        }
    }

    /** {@link #forget} for a caller built without this bean. */
    public static void forget(ResolvedCredentials credentials, String owner) {
        if (credentials != null) {
            credentials.forget(owner);
        }
    }

    /** The owner of a vault secret's value. */
    public static String ownerOf(SecretReference reference) {
        return reference == null ? null : "secret:" + reference.tenantId() + "/" + reference.keyName();
    }

    /**
     * {@link #ownerOf} the one secret {@code value} names; null for anything else.
     */
    public static String ownerOf(String value) {
        try {
            return value == null || !SecretReference.isVaultReference(value) ? null : ownerOf(SecretReference.parse(value.strip()));
        } catch (IllegalArgumentException notOneReference) {
            return null;
        }
    }

    /** The owner of a user's values, by {@code KvKeys.sha256(userId)}. */
    public static String ownerOfUser(String userIdHash) {
        return "user:" + userIdHash;
    }

    /**
     * What {@code holder} was built with — every length — copied, so the caller
     * keeps it for as long as it needs, independent of the client's lifetime. Call
     * it while holding the client, right after acquiring it.
     */
    public Set<String> heldBy(Object holder) {
        if (holder == null) {
            return Set.of();
        }
        try {
            Set<String> held = byHolder.getIfPresent(holder);
            return held == null ? Set.of() : held;
        } finally {
            Reference.reachabilityFence(holder);
        }
    }

    /** {@link #heldBy} for a caller built without this bean (unit tests). */
    public static Set<String> heldBy(ResolvedCredentials credentials, Object holder) {
        return credentials == null ? Set.of() : credentials.heldBy(holder);
    }

    /**
     * Ties {@code values} — the credentials of the client that raised
     * {@code failure} — to the failure, for every scrubber later handed it or an
     * exception that wraps it.
     */
    public void pin(Throwable failure, Collection<String> values) {
        if (failure == null || values == null) {
            return;
        }
        Set<String> kept = nonEmpty(values);
        if (!kept.isEmpty()) {
            byFailure.asMap().merge(failure, kept, ResolvedCredentials::union);
        }
    }

    /** {@link #pin} for a caller built without this bean (unit tests). */
    public static void pin(ResolvedCredentials credentials, Throwable failure, Collection<String> values) {
        if (credentials != null) {
            credentials.pin(failure, values);
        }
    }

    /**
     * Everything pinned to {@code failure}, its causes (up to
     * {@value #MAX_CAUSE_DEPTH}, cycle-safe) and their suppressed exceptions.
     */
    public Set<String> pinnedOn(Throwable failure) {
        Set<String> pinned = new HashSet<>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH && seen.add(current); depth++) {
            addPinned(current, pinned);
            for (Throwable suppressed : current.getSuppressed()) {
                addPinned(suppressed, pinned);
            }
            current = current.getCause();
        }
        return pinned;
    }

    /** {@link #pinnedOn} for a caller built without this bean (unit tests). */
    public static Set<String> pinnedOn(ResolvedCredentials credentials, Throwable failure) {
        return credentials == null ? Set.of() : credentials.pinnedOn(failure);
    }

    private void addPinned(Throwable failure, Set<String> pinned) {
        Set<String> values = byFailure.getIfPresent(failure);
        if (values != null) {
            pinned.addAll(values);
        }
    }

    /**
     * {@code text} with every recorded plaintext replaced — or {@link #WITHHELD}
     * when it carries a recorded short value anywhere.
     */
    public String scrub(String text) {
        return scrubFailure(null, text);
    }

    /**
     * {@link #scrub(String)}, plus the credentials pinned to {@code failure} — the
     * failure {@code text} describes — of any length.
     */
    public String scrubFailure(Throwable failure, String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        Set<String> pinned = failure == null ? Set.of() : pinnedOn(failure);
        Set<String> knownShort = new HashSet<>(shortPlaintexts.asMap().keySet());
        knownShort.addAll(shorterThanMinimum(pinned));
        return withheldIfCarrying(knownShort, CredentialValueIndex.scrub(text, plaintexts, CredentialValueIndex.of(pinned)));
    }

    /**
     * The by-value scrub for everything logged about {@code failure} by
     * {@code conversationId} (either may be null): the recorded credentials, the
     * configured secrets lately resolved, that conversation's own values and what
     * is pinned to the failure. Its pins are read once, here, so the scrubber still
     * knows them after the failure was replaced by a redacted copy.
     */
    public UnaryOperator<String> scrubberForOutput(Throwable failure, String conversationId) {
        Set<String> pinned = failure == null ? Set.of() : pinnedOn(failure);
        List<CredentialValueIndex> indexes = new ArrayList<>(List.of(plaintexts, resolvedValues));
        TurnValues own = conversationId == null ? null : turnValues.getIfPresent(conversationId);
        if (own != null) {
            own.held().forEach(one -> indexes.add(one.index()));
        }
        if (!pinned.isEmpty()) {
            indexes.add(CredentialValueIndex.of(pinned));
        }
        CredentialValueIndex[] searched = indexes.toArray(CredentialValueIndex[]::new);
        Set<String> heldShort = shorterThanMinimum(pinned);
        return text -> withheldIfCarrying(heldShort, CredentialValueIndex.scrub(text, searched));
    }

    /**
     * {@link #scrubberForOutput} of the running application's instance; a scrubber
     * that changes nothing before there is one.
     */
    public static UnaryOperator<String> outputScrubber(Throwable failure, String conversationId) {
        ResolvedCredentials current = active;
        return current == null ? UnaryOperator.identity() : current.scrubberForOutput(failure, conversationId);
    }

    /**
     * {@code text}, which describes {@code failure}, for a store only
     * administrators read: scrubbed by value as a log record is, then of credential
     * shapes. Never for text that goes back to an author, a model or an end user,
     * who could test guesses of other people's secrets with it
     * ({@link #redactFailure}). Null stays null.
     */
    public static String redactForAdmins(Throwable failure, String text) {
        return text == null ? null : SecretRedactionFilter.redact(outputScrubber(failure, null).apply(text));
    }

    /**
     * {@code text}, which describes {@code failure} (may be null), for anybody
     * else: scrubbed as the task-error digest is ({@link #scrubFailure}), then of
     * credential shapes. Null stays null.
     */
    public static String redactFailure(Throwable failure, String text) {
        return text == null ? null : SecretRedactionFilter.redact(scrubFailure(active, failure, text));
    }

    private static Set<String> shorterThanMinimum(Set<String> values) {
        Set<String> shorter = new HashSet<>(values);
        shorter.removeIf(value -> value.length() >= MIN_LENGTH);
        return shorter;
    }

    private static String withheldIfCarrying(Set<String> shortValues, String text) {
        for (String value : shortValues) {
            if (text.contains(value)) {
                return WITHHELD;
            }
        }
        return text;
    }

    /** {@link #scrub} for a caller built without this bean (unit tests). */
    public static String scrub(ResolvedCredentials credentials, String text) {
        return credentials == null ? text : credentials.scrub(text);
    }

    /**
     * {@link #scrubFailure(Throwable, String)} for a caller built without this
     * bean.
     */
    public static String scrubFailure(ResolvedCredentials credentials, Throwable failure, String text) {
        return credentials == null ? text : credentials.scrubFailure(failure, text);
    }

    private static Set<String> nonEmpty(Collection<String> values) {
        Set<String> kept = new HashSet<>();
        for (String value : values) {
            if (value != null && !value.isEmpty()) {
                kept.add(value);
            }
        }
        return Set.copyOf(kept);
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> union = new HashSet<>(a);
        union.addAll(b);
        return Set.copyOf(union);
    }
}