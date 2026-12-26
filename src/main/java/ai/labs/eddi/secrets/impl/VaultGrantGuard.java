/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.ISecretProvider.GrantIntegrityException;
import ai.labs.eddi.secrets.crypto.VaultGrantBinding;
import ai.labs.eddi.secrets.crypto.VaultGrantBinding.Field;
import ai.labs.eddi.secrets.crypto.VaultGrantBinding.State;
import ai.labs.eddi.secrets.model.EncryptedDek;
import ai.labs.eddi.secrets.impl.VaultSecretProvider.LastPass;
import ai.labs.eddi.secrets.model.EncryptedSecret;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Decides whether a secret's two grant lists may be believed, and brings rows
 * from before the check onto it.
 * <p>
 * Every write of {@code allowedAgents} or {@code allowedHosts} stores a keyed
 * tag next to the list ({@link VaultGrantBinding}). Before a secret is handed
 * out, or its grant is used for a decision, both tags are checked here. A list
 * whose tag is missing or wrong is one of three things: a row written before
 * tags existed, a row an older EDDI node edited during a rolling upgrade, or a
 * row somebody changed in the database. The first two must keep working; the
 * third must not.
 *
 * <h3>The upgrade window</h3> The first node that starts with this check
 * records when it did (a signed record in the vault metadata). For
 * {@code eddi.vault.binding-settle-period} from then — a day by default, far
 * longer than a rolling upgrade — a list without a valid tag is accepted as it
 * stands, given its tag and logged. That is no weaker than before the upgrade,
 * when no list was checked at all, and it is what lets nodes of the previous
 * version keep editing grants while the cluster is mixed.
 *
 * <h3>The last pass</h3> A grant an older node edited late in the window, on a
 * secret nobody read before the period ended, would be met for the first time
 * after it. So the end of the period does not start the refusals by itself: one
 * more pass over every row ({@link #sweep}) runs then, tags what is left, and
 * records that it finished (a second signed record). Refusal starts with that
 * record: from then on a list without a valid tag is refused, and the secret is
 * not handed out until an administrator has looked at the grant and confirmed
 * it. The pass is owed for one more period at most. A deployment that reaches
 * twice the period without the record (it was down, or the record was taken
 * away) refuses as well, so that removing the record, or putting an earlier
 * copy of the metadata back, never buys more than that one extra period.
 *
 * <h3>Order of writes</h3> The record is written before the first tag is. So
 * "rows carry a tag but there is no record" cannot come from an upgrade: the
 * record was removed, or a newer copy of the secrets was put over an older
 * database. That state does not open a new window, whether or not the tags
 * verify under the key this node holds (the key is one more metadata value). It
 * is treated as closed and reported, because otherwise removing metadata would
 * switch the check off for a day.
 *
 * <h3>When nothing can be checked</h3> Without the tag key (it does not open,
 * or the store keeps no metadata) a list cannot be checked at all. Under
 * {@code enforce} such a secret is refused. Otherwise only a row that carries
 * no tag passes: a store that never held a key never tagged a row, so a tagged
 * row without a key is refused, with the way back in the message.
 *
 * <h3>What this cannot detect</h3> Somebody who can write the database can
 * remove the record <em>and</em> every tag, which looks exactly like a
 * deployment that has not been upgraded yet, and the lists are then tagged as
 * they stand. Nothing kept in the database alone can tell the two apart. It is
 * loud — the migration is logged with the number of rows it tagged — and
 * {@code eddi.vault.grant-binding=enforce} closes it for good: under that
 * setting no window is ever opened, whatever the database says.
 */
final class VaultGrantGuard {

    private static final Logger LOGGER = Logger.getLogger(VaultGrantGuard.class);

    /** The vault metadata key of the "since when" record. */
    static final String META_KEY = "vault-grant-binding";

    /** A record with this instant means the window is closed. */
    private static final Instant CLOSED = Instant.EPOCH;

    /** The vault metadata key of the "the last pass finished" record. */
    static final String FINAL_META_KEY = "vault-grant-binding-final";

    /** How often a refusal may re-read the record, in case the store changed. */
    private static final Duration REFRESH_INTERVAL = Duration.ofMinutes(1);

    /** {@code eddi.vault.grant-binding}. */
    enum Mode {
        /** Check, with the upgrade window described on the class. */
        AUTO,
        /** Check, and never accept a list without a valid tag. */
        ENFORCE,
        /** Write tags, check nothing. */
        OFF;

        static Mode parse(String value) {
            if (value == null || value.isBlank()) {
                return AUTO;
            }
            try {
                return valueOf(value.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                LOGGER.warnf("[VAULT] eddi.vault.grant-binding=%s is not one of auto, enforce, off; using auto.", sanitize(value));
                return AUTO;
            }
        }
    }

    /** The refusal when the key the tags are checked with cannot be used. */
    static final class TagKeyUnavailableException extends GrantIntegrityException {
        TagKeyUnavailableException(String message) {
            super(message);
        }
    }

    /** A row whose grant is not believed, and why. */
    record Unverified(String tenantId, String keyName, State agents, State hosts, List<String> allowedAgents, List<String> allowedHosts) {

        SecretReference reference() {
            return new SecretReference(tenantId, keyName);
        }
    }

    /**
     * What one pass over every row found.
     *
     * @param windowEnds
     *            when the period ends and the last pass is due; null once refusals
     *            have started, or when no window is used
     * @param lastPass
     *            whether the last pass has still to run (or to be repeated), as
     *            {@link #lastPass()} answers it after this pass
     */
    record Sweep(int rows, int tagged, List<Unverified> refused, Instant windowEnds, LastPass lastPass) {
    }

    /**
     * @param since
     *            when the window opened; {@link #CLOSED} for "never open"; null
     *            when the store keeps no metadata, so nothing can be remembered
     */
    private record Window(Instant since) {

        boolean supported() {
            return since != null;
        }
    }

    private final ISecretPersistence persistence;
    private final Supplier<byte[]> key;
    private final Supplier<Mode> mode;
    private final Supplier<Duration> settlePeriod;
    private final Supplier<Instant> clock;
    private final VaultStateMarker marker;
    private final VaultStateMarker finalMarker;
    private final Counter taggedCounter;
    private final Counter refusedCounter;

    private volatile Window window;
    private volatile Instant lastRefresh = Instant.MIN;

    /** The window whose last pass this node has seen recorded. */
    private volatile Instant finishedFor;

    /** Told when a row was accepted while the last pass is still owed. */
    private volatile Runnable lastPassRequest = () -> {
    };

    /** Rows already reported, as {@code tenant/key}, so each is logged once. */
    private final Set<String> reported = ConcurrentHashMap.newKeySet();

    VaultGrantGuard(ISecretPersistence persistence, Supplier<byte[]> key, Supplier<Mode> mode, Supplier<Duration> settlePeriod,
            Supplier<Instant> clock, MeterRegistry meterRegistry) {
        this.persistence = persistence;
        this.key = key;
        this.mode = mode;
        this.settlePeriod = settlePeriod;
        this.clock = clock;
        this.marker = new VaultStateMarker(persistence, key, META_KEY);
        this.finalMarker = new VaultStateMarker(persistence, key, FINAL_META_KEY);
        this.taggedCounter = meterRegistry.counter("eddi.vault.grant.binding.tagged.count");
        this.refusedCounter = meterRegistry.counter("eddi.vault.grant.binding.refused.count");
    }

    /** Who to tell that the last pass is owed; it must return at once. */
    void onLastPassOwed(Runnable request) {
        this.lastPassRequest = request == null ? () -> {
        } : request;
    }

    /**
     * Whether the last pass has still to run: the question of whoever runs it, kept
     * apart from the decision about a row that is being read.
     * <p>
     * A read must have an answer at once, so when the records cannot be read it
     * refuses ({@link #finished}). The pass has no such need, and for it "cannot
     * tell" must not become "nothing left to do": it would stop, and a list on a
     * secret nobody reads would then wait untagged until it is refused. So this
     * answers {@link LastPass#UNKNOWN} whenever a record could not be read, and
     * {@link LastPass#NOT_OWED} only from what the records or the clock say. Reads
     * the records, walks no rows, never throws.
     */
    LastPass lastPass() {
        if (mode.get() != Mode.AUTO) {
            return LastPass.NOT_OWED;
        }
        try {
            Window known = window();
            if (!known.supported() || !known.since().isAfter(CLOSED)) {
                return LastPass.NOT_OWED;
            }
            Instant now = clock.get();
            Instant periodEnds = known.since().plus(settlePeriod.get());
            if (now.isBefore(periodEnds)) {
                return LastPass.OWED;
            }
            if (!now.isBefore(periodEnds.plus(settlePeriod.get())) || known.since().equals(finishedFor)) {
                return LastPass.NOT_OWED;
            }
            VaultStateMarker.Read read = finalMarker.read();
            if (read.unreadable() || read.present() && !read.since().isBefore(known.since())) {
                finishedFor = known.since();
                return LastPass.NOT_OWED;
            }
            return LastPass.OWED;
        } catch (RuntimeException e) {
            LOGGER.debugf("[VAULT] Whether a last pass over the grant lists is owed cannot be told right now: %s", sanitize(e.getMessage()));
            return LastPass.UNKNOWN;
        }
    }

    // ─── Tags for writers ───

    /**
     * The tag to store with {@code allowedAgents}. Loads the record first: a tag
     * must never be written before the record exists (see the class comment).
     */
    String agentsTag(String tenantId, String keyName, List<String> allowedAgents) {
        window();
        return VaultGrantBinding.agentsTag(key.get(), tenantId, keyName, allowedAgents);
    }

    /** The tag to store with {@code allowedHosts}; as {@link #agentsTag}. */
    String hostsTag(String tenantId, String keyName, List<String> allowedHosts) {
        window();
        return VaultGrantBinding.hostsTag(key.get(), tenantId, keyName, allowedHosts);
    }

    // ─── The check ───

    /** A usable state: the window, and the key tags are checked with. */
    private record Checker(Window window, byte[] key) {
    }

    /**
     * The window and the tag key, or null when either cannot be had: the store
     * keeps no metadata, or the key does not open. Never throws; what "cannot
     * check" means for a row is decided by {@link #uncheckable}.
     */
    private Checker checker() {
        try {
            Window known = window();
            return known.supported() ? new Checker(known, key.get()) : null;
        } catch (RuntimeException e) {
            LOGGER.debugf("[VAULT] Grant lists cannot be checked right now: %s", sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * Whether a row is refused when nothing can be checked. Under {@code enforce}
     * always: that mode never hands a secret out without a verified tag. Otherwise
     * only a row that carries a tag — a store that never held a tag key has no
     * tagged rows, so a tag here means the key or the record went missing.
     */
    private static boolean uncheckable(Mode current, EncryptedSecret row) {
        return current == Mode.ENFORCE || hasTag(row);
    }

    private static boolean hasTag(EncryptedSecret row) {
        return notEmpty(row.getAllowedAgentsTag()) || notEmpty(row.getAllowedHostsTag());
    }

    private static boolean notEmpty(String value) {
        return value != null && !value.isEmpty();
    }

    /**
     * Returns when both lists of {@code row} may be believed; inside the upgrade
     * window that includes giving a list its missing tag.
     *
     * @throws GrantIntegrityException
     *             when a list has no valid tag and the window is closed, or nothing
     *             can be checked and the row may not pass unchecked
     */
    void requireVerified(EncryptedSecret row) throws GrantIntegrityException {
        Mode current = mode.get();
        if (current == Mode.OFF) {
            return;
        }
        Checker checker = checker();
        if (checker == null) {
            requireMayPassUnchecked(current, row);
            return;
        }
        State agents = check(checker.key(), Field.AGENTS, row);
        State hosts = check(checker.key(), Field.HOSTS, row);
        if (agents == State.VALID && hosts == State.VALID) {
            return;
        }
        if (open(current, checker.window())) {
            tag(checker.key(), row, agents, hosts, false);
            return;
        }
        if (current == Mode.AUTO && refreshIfDue()) {
            // The store may have been replaced under this node (a restore): the record
            // it holds now is the one that counts.
            Checker refreshed = checker();
            if (refreshed == null) {
                requireMayPassUnchecked(current, row);
                return;
            }
            if (open(current, refreshed.window())) {
                tag(refreshed.key(), row, agents, hosts, false);
                return;
            }
        }
        refusedCounter.increment();
        String id = row.getTenantId() + "/" + row.getKeyName();
        if (reported.add("refused:" + id)) {
            LOGGER.errorf("[SECURITY] %s", sanitize(refusal(row, agents, hosts)));
        }
        throw new GrantIntegrityException(refusal(row, agents, hosts));
    }

    private void requireMayPassUnchecked(Mode current, EncryptedSecret row) throws TagKeyUnavailableException {
        if (uncheckable(current, row)) {
            // Letting it through would make removing or damaging one metadata value a
            // way around the check, so it is refused, with the way back.
            refusedCounter.increment();
            throw new TagKeyUnavailableException(
                    "Secret '" + row.getTenantId() + "/" + row.getKeyName() + "' is not handed out: its grant cannot be verified. " + NO_KEY);
        }
    }

    private static final String NO_KEY = "The vault's keyed-checksum key (vault metadata 'vault-checksum-key') does not open with this "
            + "node's master key, is damaged, or cannot be kept by this store. If this node runs on the right master key, "
            + "POST /secretstore/secrets/admin/adopt-master-key?confirm=true replaces that key and tags every grant as it is stored; "
            + "review the grants afterwards.";

    /**
     * Whether {@code row} would be refused now. Never changes anything and never
     * throws.
     */
    boolean wouldRefuse(EncryptedSecret row) {
        Mode current = mode.get();
        if (current == Mode.OFF) {
            return false;
        }
        Checker checker = checker();
        if (checker == null) {
            return uncheckable(current, row);
        }
        if (check(checker.key(), Field.AGENTS, row) == State.VALID && check(checker.key(), Field.HOSTS, row) == State.VALID) {
            return false;
        }
        return !open(current, checker.window());
    }

    /**
     * One pass over every secret: inside the window, lists without a valid tag are
     * tagged; outside it they are collected for the administrator.
     */
    Sweep sweep() {
        Mode current = mode.get();
        int rows = 0;
        int tagged = 0;
        List<Unverified> refused = new ArrayList<>();
        if (current == Mode.OFF) {
            return new Sweep(0, 0, refused, null, LastPass.NOT_OWED);
        }
        Checker checker = checker();
        // Decided before the first row: a pass counts as the last one only when
        // every row it read was read after the period had ended.
        boolean lastPass = checker != null && phase(current, checker.window()) == Phase.LAST_PASS_OWED;
        boolean complete = true;
        for (String tenant : tenants()) {
            for (EncryptedSecret row : persistence.listSecretsByTenant(tenant)) {
                rows++;
                if (checker == null) {
                    if (uncheckable(current, row)) {
                        refused.add(new Unverified(row.getTenantId(), row.getKeyName(), State.MISMATCH, State.MISMATCH, row.getAllowedAgents(),
                                row.getAllowedHosts()));
                    }
                    continue;
                }
                State agents = check(checker.key(), Field.AGENTS, row);
                State hosts = check(checker.key(), Field.HOSTS, row);
                if (agents == State.VALID && hosts == State.VALID) {
                    continue;
                }
                // Asked for each row: a pass that runs past the end of the window must
                // not tag what it reads after it.
                if (!open(current, checker.window())) {
                    refused.add(new Unverified(row.getTenantId(), row.getKeyName(), agents, hosts, row.getAllowedAgents(), row.getAllowedHosts()));
                    // Refused because the record of the last pass is there (or twice
                    // the period has passed) is final. Refused only because that record
                    // could not be read just now is not: the read stays closed, but this
                    // pass has not finished, or it would end the window over a row it
                    // never tagged.
                    if (lastPass && lastPass() != LastPass.NOT_OWED) {
                        complete = false;
                    }
                } else if (tag(checker.key(), row, agents, hosts, false)) {
                    // Counted only when the tags are really on the row: a list that
                    // changed under the pass was not tagged, and the next read sees it.
                    tagged++;
                } else {
                    complete = false;
                }
            }
        }
        if (lastPass && complete) {
            recordLastPass(checker.window());
        }
        // Asked the worker's way, not the read's: a record that cannot be read just
        // now leaves the pass owed-or-unknown instead of calling it done.
        LastPass after = lastPass();
        Instant windowEnds = after == LastPass.NOT_OWED || checker == null ? null : checker.window().since().plus(settlePeriod.get());
        return new Sweep(rows, tagged, refused, windowEnds, after);
    }

    /**
     * Records that the last pass of {@code known} finished. Never throws: a record
     * that could not be written leaves the pass owed, and it is repeated.
     */
    private void recordLastPass(Window known) {
        try {
            VaultStateMarker.Read read = finalMarker.read();
            if (read.unreadable()) {
                return; // Counts as recorded already; see finished().
            }
            Instant at = clock.get();
            if (read.absent()) {
                finalMarker.writeIfAbsent(at);
            } else if (read.since().isBefore(known.since())) {
                finalMarker.overwrite(at); // Left over from an earlier window.
            }
            LOGGER.info("[VAULT] The last pass over the grant lists finished. From now on a secret whose allowed agents or allowed "
                    + "hosts carry no valid tag is not handed out until an administrator confirms its grant.");
        } catch (RuntimeException e) {
            LOGGER.warnf("[VAULT] The last pass over the grant lists finished, but that could not be recorded; it is repeated: %s",
                    sanitize(e.getMessage()));
        }
    }

    /**
     * What a confirmation of several rows did.
     *
     * @param confirmed
     *            the rows whose tags this call wrote, each with the lists the tags
     *            were written for: captured at the write, not read again, so they
     *            are what was confirmed even if a list has changed since
     * @param unresolved
     *            the rows that needed confirming and were not, as stored now
     * @param interruptedBy
     *            the failure that ended the call before every row was looked at;
     *            null when it went through
     */
    record Confirmed(List<EncryptedSecret> confirmed, List<EncryptedSecret> unresolved, RuntimeException interruptedBy) {
    }

    /**
     * An administrator's decision that the grants as stored are the intended ones:
     * every secret whose lists have no valid tag gets both tags, window or not.
     *
     * @param tenantId
     *            the tenant, or null for every tenant
     * @param keyName
     *            one key of {@code tenantId}, or null for all of them
     * @return the rows that were confirmed, and the rows that needed it and were
     *         not because a list changed under this call
     * @throws GrantIntegrityException
     *             when there is no key to tag anything with
     */
    Confirmed acceptStored(String tenantId, String keyName) throws GrantIntegrityException {
        Checker checker = requireChecker();
        List<EncryptedSecret> confirmed = new ArrayList<>();
        List<EncryptedSecret> unresolved = new ArrayList<>();
        try {
            confirmInto(checker, tenantId, keyName, confirmed, unresolved);
        } catch (RuntimeException e) {
            if (confirmed.isEmpty()) {
                throw e;
            }
            // Each row is its own write, so some are confirmed already. The caller
            // has to learn which: a repeat would skip them as verified.
            return new Confirmed(confirmed, unresolved, e);
        }
        return new Confirmed(confirmed, unresolved, null);
    }

    private void confirmInto(Checker checker, String tenantId, String keyName, List<EncryptedSecret> confirmed,
                             List<EncryptedSecret> unresolved) {
        for (String tenant : tenantId == null ? tenants() : List.of(tenantId)) {
            List<EncryptedSecret> rows = tenantId != null && keyName != null
                    ? persistence.findSecret(tenant, keyName).map(List::of).orElseGet(List::of)
                    : persistence.listSecretsByTenant(tenant);
            for (EncryptedSecret row : rows) {
                State agents = check(checker.key(), Field.AGENTS, row);
                State hosts = check(checker.key(), Field.HOSTS, row);
                if (agents == State.VALID && hosts == State.VALID) {
                    continue;
                }
                if (confirm(checker.key(), row)) {
                    // The row as it was read: the guarded write landed only because
                    // the stored lists were still these.
                    confirmed.add(row);
                } else {
                    // Lost to a change. If that change left the row verified (a grant edit
                    // of this version), there is nothing left to do; otherwise it is said.
                    EncryptedSecret now = persistence.findSecret(row.getTenantId(), row.getKeyName()).orElse(null);
                    if (now != null && !(check(checker.key(), Field.AGENTS, now) == State.VALID
                            && check(checker.key(), Field.HOSTS, now) == State.VALID)) {
                        unresolved.add(now);
                    }
                }
            }
        }
    }

    /**
     * Writes both tags of {@code row} in one guarded statement: the stored pair of
     * lists must still be the pair that was read, and so must both tags.
     */
    private boolean confirm(byte[] tagKey, EncryptedSecret row) {
        String tenant = row.getTenantId();
        String name = row.getKeyName();
        boolean written = persistence.confirmSecretGrantTags(tenant, name, row.getAllowedAgents(), row.getAllowedAgentsTag(),
                VaultGrantBinding.agentsTag(tagKey, tenant, name, row.getAllowedAgents()), row.getAllowedHosts(), row.getAllowedHostsTag(),
                VaultGrantBinding.hostsTag(tagKey, tenant, name, row.getAllowedHosts()));
        if (written) {
            taggedCounter.increment();
            reported.remove("refused:" + tenant + "/" + name);
            LOGGER.warnf("[SECURITY] The stored grant of secret '%s' was accepted by an administrator: allowedAgents=%s, allowedHosts=%s.",
                    sanitize(tenant + "/" + name), sanitize(String.valueOf(row.getAllowedAgents())),
                    sanitize(String.valueOf(row.getAllowedHosts())));
        }
        return written;
    }

    /** What {@link #acceptOne} did. */
    enum Accepted {
        ACCEPTED, NOTHING_TO_CONFIRM, CHANGED, NOT_FOUND
    }

    /**
     * Confirms one secret's stored grant, optionally only if it is still the grant
     * the administrator was shown. One decision over both lists: either the stored
     * pair is the pair that was read here and both tags are written in one
     * statement, or nothing is written.
     *
     * @param compare
     *            whether {@code shownAgents} and {@code shownHosts} are given; the
     *            stored lists must then mean the same, or nothing is confirmed
     */
    Accepted acceptOne(String tenantId, String keyName, boolean compare, List<String> shownAgents, List<String> shownHosts)
            throws GrantIntegrityException {
        Checker checker = requireChecker();
        EncryptedSecret row = persistence.findSecret(tenantId, keyName).orElse(null);
        if (row == null) {
            return Accepted.NOT_FOUND;
        }
        if (compare && !shows(row, shownAgents, shownHosts)) {
            return Accepted.CHANGED;
        }
        if (check(checker.key(), Field.AGENTS, row) == State.VALID && check(checker.key(), Field.HOSTS, row) == State.VALID) {
            return Accepted.NOTHING_TO_CONFIRM;
        }
        if (confirm(checker.key(), row)) {
            return Accepted.ACCEPTED;
        }
        // Something changed between the read and the write. "Nothing to confirm" is
        // only true if the row now verifies with the very lists that were shown.
        EncryptedSecret now = persistence.findSecret(tenantId, keyName).orElse(null);
        if (now == null) {
            return Accepted.NOT_FOUND;
        }
        boolean verified = check(checker.key(), Field.AGENTS, now) == State.VALID && check(checker.key(), Field.HOSTS, now) == State.VALID;
        return verified && (!compare || shows(now, shownAgents, shownHosts)) && shows(now, row.getAllowedAgents(), row.getAllowedHosts())
                ? Accepted.NOTHING_TO_CONFIRM
                : Accepted.CHANGED;
    }

    private static boolean shows(EncryptedSecret row, List<String> agents, List<String> hosts) {
        return SecretMetadata.sameGrant(row.getAllowedAgents(), agents) && sameHosts(row.getAllowedHosts(), hosts);
    }

    private static boolean sameHosts(List<String> left, List<String> right) {
        return new HashSet<>(left == null ? List.<String>of() : left).equals(new HashSet<>(right == null ? List.<String>of() : right));
    }

    private Checker requireChecker() throws TagKeyUnavailableException {
        Checker checker = checker();
        if (checker == null) {
            throw new TagKeyUnavailableException("No grant can be confirmed right now. " + NO_KEY);
        }
        return checker;
    }

    /**
     * After the tag key itself was replaced (the master key was lost and another
     * adopted): no existing tag can verify, and no earlier state can be told from a
     * forged one, so every list is tagged as it stands under the new key and a new
     * record is written. Only for the administrator's explicit adoption.
     *
     * @return how many rows were tagged
     * @throws IllegalStateException
     *             when not every row was tagged: the call stopped on a failure, or
     *             a list changed under it. The rows tagged until then stay tagged
     */
    int restartAfterKeyReplaced() {
        this.window = null;
        this.unsupportedAt = Instant.MIN;
        marker.overwrite(clock.get());
        // The record of an earlier window's last pass was signed with the key that is
        // gone; left in place it would read as "recorded" and the new window would
        // end without a pass of its own.
        finalMarker.remove();
        this.finishedFor = null;
        try {
            Confirmed result = acceptStored(null, null);
            int tagged = result.confirmed().size();
            if (result.interruptedBy() != null) {
                throw new IllegalStateException("Tagging the grant lists anew stopped after " + tagged + " secret(s)", result.interruptedBy());
            }
            if (!result.unresolved().isEmpty()) {
                throw new IllegalStateException(result.unresolved().size() + " secret(s) changed while the grant lists were tagged anew ("
                        + tagged + " were tagged)");
            }
            return tagged;
        } catch (GrantIntegrityException e) {
            throw new IllegalStateException(e.getMessage(), e);
        } finally {
            this.window = null;
        }
    }

    // ─── State ───

    private enum Phase {
        /** Inside the period: a list without a valid tag is accepted and tagged. */
        OPEN,
        /** The period ended and the last pass is not recorded: still accepted. */
        LAST_PASS_OWED,
        /** A list without a valid tag is refused. */
        CLOSED
    }

    /** Whether a list without a valid tag is accepted (and tagged) right now. */
    private boolean open(Mode current, Window known) {
        Phase phase = phase(current, known);
        if (phase == Phase.LAST_PASS_OWED) {
            lastPassRequest.run();
        }
        return phase != Phase.CLOSED;
    }

    private Phase phase(Mode current, Window known) {
        if (current != Mode.AUTO || !known.supported() || !known.since().isAfter(CLOSED)) {
            return Phase.CLOSED;
        }
        Instant now = clock.get();
        Instant periodEnds = known.since().plus(settlePeriod.get());
        if (now.isBefore(periodEnds)) {
            return Phase.OPEN;
        }
        // The pass is owed for one more period and no longer: both instants come
        // from the signed record, so nothing written to the store moves them.
        if (!now.isBefore(periodEnds.plus(settlePeriod.get())) || finished(known)) {
            return Phase.CLOSED;
        }
        return Phase.LAST_PASS_OWED;
    }

    /**
     * Whether the last pass of {@code known} is recorded. Read from the store each
     * time until it is: another node may have recorded it a moment ago, and a node
     * that went on tagging after that would keep the window open on its own. A
     * record that cannot be read, or does not verify, counts as recorded, so that
     * damaging it cannot keep lists accepted.
     */
    private boolean finished(Window known) {
        if (known.since().equals(finishedFor)) {
            return true;
        }
        boolean recorded;
        try {
            VaultStateMarker.Read read = finalMarker.read();
            recorded = read.unreadable() || read.present() && !read.since().isBefore(known.since());
        } catch (RuntimeException e) {
            LOGGER.debugf("[VAULT] The record of the last pass over the grant lists cannot be read: %s", sanitize(e.getMessage()));
            return true;
        }
        if (recorded) {
            finishedFor = known.since();
        }
        return recorded;
    }

    /** When the state was last found unusable; asked again after a minute. */
    private volatile Instant unsupportedAt = Instant.MIN;

    private Window window() {
        Window known = window;
        if (known != null) {
            return known;
        }
        synchronized (this) {
            if (window == null) {
                Instant now = clock.get();
                if (now.isBefore(unsupportedAt.plus(REFRESH_INTERVAL)) && !now.isBefore(unsupportedAt)) {
                    return new Window(null);
                }
                Window loaded = load();
                if (loaded == null) {
                    // Not remembered for good: asked again after a minute.
                    unsupportedAt = now;
                    return new Window(null);
                }
                window = loaded;
            }
            return window;
        }
    }

    private boolean refreshIfDue() {
        Instant now = clock.get();
        synchronized (this) {
            if (now.isBefore(lastRefresh.plus(REFRESH_INTERVAL))) {
                return false;
            }
            lastRefresh = now;
            Window loaded = load();
            if (loaded == null) {
                window = null;
                unsupportedAt = now;
                return true;
            }
            window = loaded;
            return true;
        }
    }

    /**
     * The window as the store records it, creating the record on the first start
     * with this check; null when nothing can be recorded or checked right now (the
     * store keeps no metadata, or the tag key cannot be had).
     */
    private Window load() {
        VaultStateMarker.Read read = marker.read();
        if (read.present()) {
            return new Window(read.since());
        }
        // No record this node can read: decide what that means from the rows.
        try {
            key.get();
        } catch (RuntimeException e) {
            LOGGER.debugf("[VAULT] No tag key is available (%s).", sanitize(e.getMessage()));
            return null;
        }
        int rows = 0;
        int tagged = 0;
        for (String tenant : tenants()) {
            for (EncryptedSecret row : persistence.listSecretsByTenant(tenant)) {
                rows++;
                if (hasTag(row)) {
                    tagged++;
                }
            }
        }
        Instant since;
        if (tagged == 0) {
            // No row carries a tag: this is the first start with the check (or an
            // empty vault). The window opens now.
            since = clock.get();
        } else {
            // The record is written before the first tag, so tags without a record are
            // never an upgrade - whether or not the tags verify under today's key.
            since = CLOSED;
            LOGGER.errorf("[SECURITY] The vault's record of when grant lists were first tagged (%s) is %s, although %d of %d secret(s) carry "
                    + "a tag. A record is written before the first tag, so this is not an upgrade and no upgrade window is opened: a "
                    + "secret whose grant has no valid tag is refused. If the secrets or the vault metadata were restored from another "
                    + "copy, review them and accept the stored grants with POST /secretstore/secrets/admin/accept-stored-grants.",
                    META_KEY, read.absent() ? "missing" : "not readable", tagged, rows);
        }
        VaultStateMarker.Read written = read.absent() ? marker.writeIfAbsent(since) : marker.overwrite(since);
        if (written.absent()) {
            LOGGER.debug("[VAULT] The secret store keeps no vault metadata, so there is no record to check grant lists against.");
            return null;
        }
        if (!written.present()) {
            return new Window(CLOSED);
        }
        if (written.since().isAfter(CLOSED) && mode.get() == Mode.AUTO) {
            LOGGER.infof("[VAULT] Grant lists are now tagged. Until %s a secret whose lists have no valid tag yet (written before this "
                    + "version, or edited by a node still running it) is accepted and tagged. A last pass then tags what is left, and "
                    + "after it such a secret is refused until an administrator confirms it.", written.since().plus(settlePeriod.get()));
        }
        return new Window(written.since());
    }

    private Set<String> tenants() {
        Set<String> tenants = new LinkedHashSet<>();
        tenants.add(SecretReference.DEFAULT_TENANT);
        for (EncryptedDek dek : persistence.listAllDeks()) {
            if (dek.getTenantId() != null && !dek.getTenantId().isBlank()) {
                tenants.add(dek.getTenantId());
            }
        }
        return tenants;
    }

    private static State check(byte[] tagKey, Field field, EncryptedSecret row) {
        return field == Field.AGENTS
                ? VaultGrantBinding.check(tagKey, field, row.getTenantId(), row.getKeyName(), row.getAllowedAgents(), row.getAllowedAgentsTag())
                : VaultGrantBinding.check(tagKey, field, row.getTenantId(), row.getKeyName(), row.getAllowedHosts(), row.getAllowedHostsTag());
    }

    /**
     * Tags the lists of {@code row} that have no valid tag, each guarded on the
     * list and the tag that were read: a grant edit landing in between wins, and it
     * stored its own tag.
     *
     * @return whether both lists carry a valid tag afterwards. False when a list
     *         changed under this call and was not written with a tag of its own
     */
    private boolean tag(byte[] tagKey, EncryptedSecret row, State agents, State hosts, boolean byAdministrator) {
        String tenant = row.getTenantId();
        String name = row.getKeyName();
        boolean written = true;
        if (agents != State.VALID) {
            written &= persistence.bindSecretGrantTag(tenant, name, Field.AGENTS, row.getAllowedAgents(), row.getAllowedAgentsTag(),
                    VaultGrantBinding.agentsTag(tagKey, tenant, name, row.getAllowedAgents()));
        }
        if (hosts != State.VALID) {
            written &= persistence.bindSecretGrantTag(tenant, name, Field.HOSTS, row.getAllowedHosts(), row.getAllowedHostsTag(),
                    VaultGrantBinding.hostsTag(tagKey, tenant, name, row.getAllowedHosts()));
        }
        if (!written) {
            // A guard was lost. A grant edit of this version stored its own tag and the
            // row is fine; anything else left it without one.
            EncryptedSecret now = persistence.findSecret(tenant, name).orElse(null);
            if (now == null || check(tagKey, Field.AGENTS, now) != State.VALID || check(tagKey, Field.HOSTS, now) != State.VALID) {
                return false;
            }
            row = now;
        }
        taggedCounter.increment();
        String id = tenant + "/" + name;
        boolean changedWithoutTag = agents == State.MISMATCH || hosts == State.MISMATCH;
        if (byAdministrator) {
            LOGGER.warnf("[SECURITY] The stored grant of secret '%s' was accepted by an administrator: allowedAgents=%s, allowedHosts=%s.",
                    sanitize(id), sanitize(String.valueOf(row.getAllowedAgents())), sanitize(String.valueOf(row.getAllowedHosts())));
        } else if (changedWithoutTag && reported.add("changed:" + id)) {
            // Not the same as "never tagged": this list was tagged and then changed by
            // something that does not write tags. Said with the lists, so it can be
            // checked.
            LOGGER.warnf("[SECURITY] The grant of secret '%s' was changed without its tag (an EDDI node from before this check, or a direct "
                    + "database change). Accepted because the upgrade window is open: allowedAgents=%s, allowedHosts=%s.", sanitize(id),
                    sanitize(String.valueOf(row.getAllowedAgents())), sanitize(String.valueOf(row.getAllowedHosts())));
        } else if (!changedWithoutTag) {
            LOGGER.debugf("[VAULT] Tagged the grant of secret '%s', written before grant lists were tagged.", sanitize(id));
        }
        return true;
    }

    private static String refusal(EncryptedSecret row, State agents, State hosts) {
        String what = agents != State.VALID && hosts != State.VALID
                ? "lists of allowed agents and allowed hosts"
                : agents != State.VALID ? "list of allowed agents" : "list of allowed hosts";
        String tenant = row.getTenantId();
        String name = row.getKeyName();
        return "Secret '" + tenant + "/" + name + "' is not handed out: its " + what + " cannot be verified. The list was changed outside EDDI "
                + "(directly in the database, by restoring another copy, or by an EDDI node older than this check). An administrator can "
                + "look at the secret (GET /secretstore/secrets/" + tenant + "/" + name + "), and if the allowed agents and hosts are the "
                + "intended ones, confirm them: POST /secretstore/secrets/" + tenant + "/" + name + "/grant/accept. To confirm every "
                + "secret at once: POST /secretstore/secrets/admin/accept-stored-grants.";
    }
}
