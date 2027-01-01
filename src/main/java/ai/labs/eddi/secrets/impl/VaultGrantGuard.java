/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.ISecretProvider.GrantIntegrityException;
import ai.labs.eddi.secrets.crypto.EnvelopeCrypto.CryptoException;
import ai.labs.eddi.secrets.crypto.VaultGrantBinding;
import ai.labs.eddi.secrets.crypto.VaultGrantBinding.Field;
import ai.labs.eddi.secrets.crypto.VaultGrantBinding.State;
import ai.labs.eddi.secrets.model.EncryptedDek;
import ai.labs.eddi.secrets.impl.VaultSecretProvider.LastPass;
import ai.labs.eddi.secrets.model.EncryptedSecret;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.persistence.DamagedMetadataException;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import ai.labs.eddi.secrets.persistence.PersistenceException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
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
 * switch the check off for a day. A window opens in one case only: there is no
 * record, no row carries a tag, and this node has not had a record before. A
 * record that is there and cannot be read never opens one, and neither does a
 * node that sees its record disappear while it runs.
 *
 * <h3>When nothing can be checked</h3> Every secret is refused, tagged or not,
 * with what is wrong and the way back in the message ({@link Unusable}): the
 * key does not open, this node's master key is not the vault's, or the store
 * did not answer. The last one ends by itself, and a node that has loaded the
 * record and the key once needs neither again to verify a tagged row. The one
 * exception is a store that by its type keeps no metadata
 * ({@link ISecretPersistence#keepsMetadata}): it never held a key and so never
 * tagged a row, so outside {@code enforce} only a row that carries a tag is
 * refused, and the first row passed unchecked is logged.
 *
 * <h3>Whose record it is</h3> A node writes a record only while the key it
 * holds is the one the vault stores. A node that was not restarted after that
 * key was replaced would otherwise put a record of its own over the current
 * one, and the nodes would no longer agree.
 *
 * <h3>What this cannot detect</h3> Somebody who can write the database can
 * remove the record <em>and</em> every tag, which looks exactly like a
 * deployment that has not been upgraded yet, and the lists are then tagged as
 * they stand by the next node that starts. Nothing kept in the database alone
 * can tell the two apart. It is loud — a window opened on a vault that holds
 * secrets is logged as {@code [SECURITY]}, with their number — and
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

        /**
         * Blank is the default. An unknown value is rejected, never defaulted: a typo
         * in {@code enforce} must not leave the operator with a window they closed.
         */
        static Mode parseStrict(String value) {
            if (value == null || value.isBlank()) {
                return AUTO;
            }
            for (Mode mode : values()) {
                if (mode.name().equalsIgnoreCase(value.strip())) {
                    return mode;
                }
            }
            throw new IllegalArgumentException("Unknown eddi.vault.grant-binding value '" + value + "'. Valid values: auto, enforce, off");
        }
    }

    /** The refusal when the key the tags are checked with cannot be used. */
    static final class TagKeyUnavailableException extends GrantIntegrityException {
        TagKeyUnavailableException(String message) {
            super(message);
        }
    }

    /** This node's master key is not the one the vault records as its own. */
    static final class MasterKeyMismatchException extends PersistenceException {
        MasterKeyMismatchException(String message) {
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
     *            when the store by its type keeps no metadata
     */
    private record Window(Instant since) {

        boolean supported() {
            return since != null;
        }
    }

    private final ISecretPersistence persistence;
    private final Supplier<byte[]> key;
    private final BooleanSupplier keyIsStored;
    private final Supplier<Mode> mode;
    private final Supplier<Duration> settlePeriod;
    private final Supplier<Instant> clock;
    private final VaultStateMarker marker;
    private final VaultStateMarker finalMarker;
    private final Counter taggedCounter;
    private final Counter refusedCounter;

    private volatile Window window;
    private volatile Instant lastRefresh = Instant.MIN;

    /**
     * Whether this node has had a record. Guarded by this object's monitor.
     */
    private boolean hadRecord;

    /** The window whose last pass this node has seen recorded. */
    private volatile Instant finishedFor;

    /** Told when a row was accepted while the last pass is still owed. */
    private volatile Runnable lastPassRequest = () -> {
    };

    /** Rows already reported, as {@code tenant/key}, so each is logged once. */
    private final Set<String> reported = ConcurrentHashMap.newKeySet();

    /**
     * @param keyIsStored
     *            whether the key behind {@code key} is the one the vault stores now
     */
    VaultGrantGuard(ISecretPersistence persistence, Supplier<byte[]> key, BooleanSupplier keyIsStored, Supplier<Mode> mode,
            Supplier<Duration> settlePeriod, Supplier<Instant> clock, MeterRegistry meterRegistry) {
        this.persistence = persistence;
        this.key = key;
        this.keyIsStored = keyIsStored;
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

    /** The tag that allows a secret to be sent as data; as {@link #agentsTag}. */
    String sendAsDataTag(String tenantId, String keyName) {
        window();
        return VaultGrantBinding.sendAsDataTag(key.get(), tenantId, keyName);
    }

    /**
     * Whether {@code row} carries the permission to be sent as data. The stored tag
     * is the permission, so it is checked whatever {@code eddi.vault.grant-binding}
     * says and no upgrade window applies: no row had it before it existed. Never
     * throws; a tag that cannot be checked, or was written under a key the vault no
     * longer holds, is no permission.
     */
    boolean sendAsData(EncryptedSecret row) {
        if (!notEmpty(row.getSendAsDataTag())) {
            return false;
        }
        Checker checker = checker();
        return checker.usable()
                && VaultGrantBinding.permitsSendAsData(checker.key(), row.getTenantId(), row.getKeyName(), row.getSendAsDataTag());
    }

    // ─── The check ───

    /** Why no list can be checked. */
    private enum Unusable {
        /** The store by its type keeps no metadata, so it never held a key. */
        NO_METADATA,
        /** A key is stored and is damaged or does not open. */
        KEY_UNUSABLE,
        /** No key is stored, and this node may not create one. */
        MASTER_KEY,
        /** The store did not answer; says nothing about the key. */
        STORE_FAILED
    }

    /**
     * The window and the key tags are checked with, or why they cannot be had.
     */
    private record Checker(Window window, byte[] key, Unusable unusable) {

        boolean usable() {
            return unusable == null;
        }
    }

    /** Never throws; what "cannot check" means is up to {@link #uncheckable}. */
    private Checker checker() {
        try {
            Window known = window();
            if (!known.supported()) {
                return new Checker(null, null, Unusable.NO_METADATA);
            }
            Checker usable = new Checker(known, key.get(), null);
            for (Unusable reason : Unusable.values()) {
                reported.remove(reason.name());
            }
            return usable;
        } catch (CryptoException | DamagedMetadataException e) {
            return nothingHandedOut(Unusable.KEY_UNUSABLE, e);
        } catch (MasterKeyMismatchException e) {
            return nothingHandedOut(Unusable.MASTER_KEY, e);
        } catch (RuntimeException e) {
            return nothingHandedOut(Unusable.STORE_FAILED, e);
        }
    }

    /** Logged once per reason, until grants can be checked again. */
    private Checker nothingHandedOut(Unusable reason, RuntimeException cause) {
        Checker checker = new Checker(null, null, reason);
        if (reported.add(reason.name())) {
            LOGGER.errorf("[SECURITY] No secret is handed out by this node: grants cannot be verified. %s (%s)", wayBack(checker),
                    sanitize(cause.getMessage()));
        }
        return checker;
    }

    /** Whether a row is refused when nothing can be checked (class comment). */
    private static boolean uncheckable(Mode current, Checker checker, EncryptedSecret row) {
        return current == Mode.ENFORCE || checker.unusable() != Unusable.NO_METADATA || hasTag(row);
    }

    private static boolean unreadable(EncryptedSecret row) {
        return !row.getUnreadableFields().isEmpty();
    }

    /**
     * Whether the row holds a value no tag can cover: in a list, or in a field the
     * store could not read.
     */
    private static boolean malformed(EncryptedSecret row) {
        return unreadable(row) || !VaultGrantBinding.wellFormed(Field.AGENTS, row.getAllowedAgents())
                || !VaultGrantBinding.wellFormed(Field.HOSTS, row.getAllowedHosts());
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
     *             when a list has no valid tag and the window is closed, or holds
     *             an entry that is not text, or nothing can be checked and the row
     *             may not pass unchecked
     */
    void requireVerified(EncryptedSecret row) throws GrantIntegrityException {
        if (unreadable(row)) {
            throw refused(row, unreadableRefusal(row)); // Whatever the mode: it cannot be opened.
        }
        Mode current = mode.get();
        if (current == Mode.OFF) {
            passedUnchecked("eddi.vault.grant-binding is 'off'", row);
            return;
        }
        if (malformed(row)) {
            throw refused(row, malformedRefusal(row));
        }
        Checker checker = checker();
        if (!checker.usable()) {
            requireMayPassUnchecked(current, checker, row);
            return;
        }
        State agents = check(checker.key(), Field.AGENTS, row);
        State hosts = check(checker.key(), Field.HOSTS, row);
        if (agents == State.VALID && hosts == State.VALID) {
            return;
        }
        if (open(current, checker.window())) {
            tagIfPossible(checker.key(), row, agents, hosts);
            return;
        }
        if (current == Mode.AUTO && refreshIfDue()) {
            // The store may have been replaced under this node (a restore): the record
            // it holds now is the one that counts.
            Checker refreshed = checker();
            if (!refreshed.usable()) {
                requireMayPassUnchecked(current, refreshed, row);
                return;
            }
            if (open(current, refreshed.window())) {
                tagIfPossible(refreshed.key(), row, agents, hosts);
                return;
            }
        }
        throw refused(row, refusal(row, agents, hosts));
    }

    /**
     * For a read the open window allows already: a tag that cannot be written (the
     * database is failing over) must not fail it. The row stays untagged, so the
     * next read or pass tags it; a pass does not count as finished without it.
     */
    private void tagIfPossible(byte[] tagKey, EncryptedSecret row, State agents, State hosts) {
        try {
            tag(tagKey, row, agents, hosts, false);
            reported.remove(TAG_WRITE_FAILED);
        } catch (RuntimeException e) {
            if (reported.add(TAG_WRITE_FAILED)) {
                LOGGER.warnf("[VAULT] The grant of secret '%s' could not be tagged just now; it is tagged at a later read or pass: %s",
                        sanitize(row.getTenantId() + "/" + row.getKeyName()), sanitize(e.getMessage()));
            }
        }
    }

    /** {@link #reported} entry: logged once until a tag is written again. */
    private static final String TAG_WRITE_FAILED = "tag-write-failed";

    /** Counts a refusal and logs it once per row. */
    private GrantIntegrityException refused(EncryptedSecret row, String message) {
        refusedCounter.increment();
        if (reported.add("refused:" + row.getTenantId() + "/" + row.getKeyName())) {
            LOGGER.errorf("[SECURITY] %s", sanitize(message));
        }
        return new GrantIntegrityException(message);
    }

    private void requireMayPassUnchecked(Mode current, Checker checker, EncryptedSecret row) throws TagKeyUnavailableException {
        if (uncheckable(current, checker, row)) {
            // Letting it through would make removing or damaging one metadata value a
            // way around the check, so it is refused, with the way back.
            refusedCounter.increment();
            throw new TagKeyUnavailableException(
                    "Secret '" + row.getTenantId() + "/" + row.getKeyName() + "' is not handed out: its grant cannot be verified. "
                            + wayBack(checker));
        }
        passedUnchecked("the secret store keeps no vault metadata", row);
    }

    /** Says once per reason that secrets are handed out without the check. */
    private void passedUnchecked(String reason, EncryptedSecret row) {
        if (reported.add("unchecked:" + reason)) {
            LOGGER.warnf("[SECURITY] Secrets are handed out without checking who may use them and where they may be sent against their tags, "
                    + "because %s. First one: '%s'. Logged once.", reason, sanitize(row.getTenantId() + "/" + row.getKeyName()));
        }
    }

    private static String wayBack(Checker checker) {
        return switch (checker.unusable()) {
            case STORE_FAILED -> "The vault's metadata could not be read from the database just now. No key has to be replaced: check that "
                    + "the database answers, then try again.";
            case MASTER_KEY -> "This node's EDDI_VAULT_MASTER_KEY does not match the vault's record of its master key (vault metadata "
                    + "'vault-kek-check'), and no keyed-checksum key is stored. If the master key was rotated, restart this node with the new "
                    + "one. Otherwise, if this node runs on the right master key, POST /secretstore/secrets/admin/adopt-master-key?confirm=true "
                    + "records it again, and POST /secretstore/secrets/admin/accept-stored-grants then confirms the grants as they are stored; "
                    + "review them afterwards.";
            case KEY_UNUSABLE -> "The vault's keyed-checksum key (vault metadata 'vault-checksum-key') does not open with this node's master "
                    + "key, or is damaged. If a master key rotation did not finish, run it again with the same two keys. Otherwise, if this "
                    + "node runs on the right master key, POST /secretstore/secrets/admin/adopt-master-key?confirm=true replaces that key and "
                    + "tags every grant as it is stored; review the grants afterwards.";
            case NO_METADATA -> "The secret store keeps no vault metadata, so there is no key to check grants with. Use a store that keeps it "
                    + "(MongoDB or PostgreSQL).";
        };
    }

    /**
     * Whether {@code row} would be refused now. Never changes anything and never
     * throws.
     */
    boolean wouldRefuse(EncryptedSecret row) {
        if (unreadable(row)) {
            return true;
        }
        Mode current = mode.get();
        if (current == Mode.OFF) {
            return false;
        }
        if (malformed(row)) {
            return true;
        }
        Checker checker = checker();
        if (!checker.usable()) {
            return uncheckable(current, checker, row);
        }
        if (check(checker.key(), Field.AGENTS, row) == State.VALID && check(checker.key(), Field.HOSTS, row) == State.VALID) {
            return false;
        }
        return !open(current, checker.window());
    }

    /**
     * Whether any stored secret would be refused now. Changes nothing.
     */
    boolean refusesAny() {
        for (String tenant : tenants()) {
            for (EncryptedSecret row : persistence.listSecretsByTenant(tenant)) {
                if (wouldRefuse(row)) {
                    return true;
                }
            }
        }
        return false;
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
        boolean lastPass = checker.usable() && phase(current, checker.window()) == Phase.LAST_PASS_OWED;
        boolean complete = true;
        for (String tenant : tenants()) {
            for (EncryptedSecret row : persistence.listSecretsByTenant(tenant)) {
                rows++;
                if (malformed(row)) {
                    // Refused on every read until it is replaced; no pass can tag it, so it
                    // does not keep the last pass open.
                    refused.add(new Unverified(row.getTenantId(), row.getKeyName(), State.MALFORMED, State.MALFORMED, row.getAllowedAgents(),
                            row.getAllowedHosts()));
                    continue;
                }
                if (!checker.usable()) {
                    if (uncheckable(current, checker, row)) {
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
        Instant windowEnds = after == LastPass.NOT_OWED || !checker.usable() ? null : checker.window().since().plus(settlePeriod.get());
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
                if (malformed(row)) {
                    unresolved.add(row); // Cannot be confirmed, only replaced.
                    continue;
                }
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
     * lists must still be the pair that was read, and so must both tags. Nothing is
     * written once the vault holds another key than this node.
     */
    private boolean confirm(byte[] tagKey, EncryptedSecret row) {
        if (!keyIsStoredNow()) {
            return false;
        }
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
        ACCEPTED, NOTHING_TO_CONFIRM, CHANGED, MALFORMED, NOT_FOUND
    }

    /**
     * @param confirmed
     *            for {@link Accepted#ACCEPTED}, the row as it was confirmed; else
     *            null
     */
    record AcceptedOne(Accepted outcome, EncryptedSecret confirmed) {

        private static AcceptedOne not(Accepted outcome) {
            return new AcceptedOne(outcome, null);
        }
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
    AcceptedOne acceptOne(String tenantId, String keyName, boolean compare, List<String> shownAgents, List<String> shownHosts)
            throws GrantIntegrityException {
        Checker checker = requireChecker();
        EncryptedSecret row = persistence.findSecret(tenantId, keyName).orElse(null);
        if (row == null) {
            return AcceptedOne.not(Accepted.NOT_FOUND);
        }
        if (malformed(row)) {
            return AcceptedOne.not(Accepted.MALFORMED);
        }
        if (compare && !shows(row, shownAgents, shownHosts)) {
            return AcceptedOne.not(Accepted.CHANGED);
        }
        if (check(checker.key(), Field.AGENTS, row) == State.VALID && check(checker.key(), Field.HOSTS, row) == State.VALID) {
            return AcceptedOne.not(Accepted.NOTHING_TO_CONFIRM);
        }
        if (confirm(checker.key(), row)) {
            return new AcceptedOne(Accepted.ACCEPTED, row);
        }
        // Something changed between the read and the write. "Nothing to confirm" is
        // only true if the row now verifies with the very lists that were shown.
        EncryptedSecret now = persistence.findSecret(tenantId, keyName).orElse(null);
        if (now == null) {
            return AcceptedOne.not(Accepted.NOT_FOUND);
        }
        boolean verified = check(checker.key(), Field.AGENTS, now) == State.VALID && check(checker.key(), Field.HOSTS, now) == State.VALID;
        return AcceptedOne.not(
                verified && (!compare || shows(now, shownAgents, shownHosts)) && shows(now, row.getAllowedAgents(), row.getAllowedHosts())
                        ? Accepted.NOTHING_TO_CONFIRM
                        : Accepted.CHANGED);
    }

    private static boolean shows(EncryptedSecret row, List<String> agents, List<String> hosts) {
        return SecretMetadata.sameGrant(row.getAllowedAgents(), agents) && sameHosts(row.getAllowedHosts(), hosts);
    }

    private static boolean sameHosts(List<String> left, List<String> right) {
        return new HashSet<>(left == null ? List.<String>of() : left).equals(new HashSet<>(right == null ? List.<String>of() : right));
    }

    private Checker requireChecker() throws TagKeyUnavailableException {
        Checker checker = checker();
        if (checker.usable()) {
            try {
                if (!keyIsStored.getAsBoolean()) {
                    throw new TagKeyUnavailableException("No grant can be confirmed on this server: the key it checks grants with is not "
                            + "the one the vault stores now (vault metadata 'vault-checksum-key'), so the other servers would refuse what "
                            + "it confirms. Restart this server, then confirm again.");
                }
            } catch (RuntimeException e) {
                LOGGER.debugf("[VAULT] Whether this node's key is the stored one cannot be told: %s", sanitize(e.getMessage()));
                checker = new Checker(null, null, Unusable.STORE_FAILED);
            }
        }
        if (!checker.usable()) {
            throw new TagKeyUnavailableException("No grant can be confirmed right now. " + wayBack(checker));
        }
        return checker;
    }

    /**
     * Before the tag key is replaced: makes sure that a record exists. Under the
     * next key it cannot be read, and that means "closed" on every node. So if the
     * steps after the replacement fail, no node takes the vault for one that was
     * just upgraded, however often it starts.
     */
    void closeBeforeKeyReplaced() {
        try {
            persistence.setMetaValueIfAbsent(META_KEY, "key-replaced");
        } catch (DamagedMetadataException e) {
            // There is a record, though it holds no text: that is "closed" as well.
            // retagAfterKeyReplaced writes a sound one over it.
            LOGGER.debugf("[VAULT] The record of the upgrade period is damaged; it is replaced with the key.");
        }
    }

    /**
     * After the tag key itself was replaced (the master key was lost and another
     * adopted): no existing tag can verify, and no earlier state can be told from a
     * forged one, so every list is tagged as it stands under the new key, once, and
     * the caller is told which. No new window: the record says "closed", so a list
     * that changes afterwards is refused on every node. Only for the
     * administrator's explicit adoption.
     *
     * @return as {@link #acceptStored}: the rows tagged, each with the lists it was
     *         tagged with, and those that were not
     */
    Confirmed retagAfterKeyReplaced() throws GrantIntegrityException {
        this.window = null;
        marker.overwrite(CLOSED);
        // Signed with the key that is gone; nothing reads it under a closed window.
        finalMarker.remove();
        this.finishedFor = null;
        try {
            return acceptStored(null, null);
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

    private Window window() {
        if (!persistence.keepsMetadata()) {
            return new Window(null);
        }
        Window known = window;
        if (known != null) {
            return known;
        }
        synchronized (this) {
            if (window == null) {
                window = load(); // A failure is not remembered: the next read asks again.
            }
            return window;
        }
    }

    /**
     * Reads the record again, at most once a minute.
     *
     * @return whether it was read. When it cannot be, what this node knows stays: a
     *         short failure of the store must not take that away
     */
    private boolean refreshIfDue() {
        Instant now = clock.get();
        synchronized (this) {
            if (now.isBefore(lastRefresh.plus(REFRESH_INTERVAL))) {
                return false;
            }
            lastRefresh = now;
            try {
                window = load();
                return true;
            } catch (RuntimeException e) {
                LOGGER.debugf("[VAULT] The record of when grant lists were tagged cannot be read again: %s", sanitize(e.getMessage()));
                return false;
            }
        }
    }

    /**
     * The window as the store records it, creating the record on the first start
     * with this check. A key that does not open and a store that does not answer
     * are thrown. Called with this object's monitor held.
     */
    private Window load() {
        VaultStateMarker.Read read = marker.read();
        if (read.present()) {
            hadRecord = true;
            return new Window(read.since());
        }
        // No record this node can read: decide what that means from the rows.
        key.get();
        if (!keyIsStored.getAsBoolean()) {
            // Not this node's record to judge or to replace.
            if (reported.add("replaced-key")) {
                LOGGER.errorf("[SECURITY] The vault's keyed-checksum key was replaced since this node started, so this node cannot read the "
                        + "record of when grant lists were tagged (%s) and refuses what it cannot verify. Restart this node.", META_KEY);
            }
            return new Window(CLOSED);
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
        if (tagged == 0 && read.absent() && !hadRecord) {
            // No row carries a tag and there never was a record: this is the first start
            // with the check (or an empty vault). The window opens now.
            since = clock.get();
        } else if (tagged == 0) {
            // A record that cannot be read was written by somebody, and one this node
            // has read does not go away by an upgrade.
            since = CLOSED;
            LOGGER.logf(rows > 0 ? Logger.Level.ERROR : Logger.Level.WARN,
                    "[SECURITY] The vault's record of when grant lists were first tagged (%s) is %s, so no upgrade window is opened: a "
                            + "secret whose grant has no valid tag is refused (%d stored). If the database was put back from a copy made before the "
                            + "upgrade, review the secrets and accept the stored grants with POST /secretstore/secrets/admin/accept-stored-grants.",
                    META_KEY, read.absent() ? "gone, although this node had read it" : "not readable", rows);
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
            throw new PersistenceException("The vault metadata entry '" + META_KEY + "' was written but is not there");
        }
        if (!written.present()) {
            return new Window(CLOSED);
        }
        hadRecord = true;
        if (written.since().isAfter(CLOSED) && mode.get() == Mode.AUTO) {
            // An upgrade is the one good reason to open a window over stored secrets.
            LOGGER.logf(rows > 0 ? Logger.Level.WARN : Logger.Level.INFO, "%s Grant lists are now tagged. Until %s a secret whose lists have "
                    + "no valid tag yet (written before this version, or edited by a node still running it) is accepted and tagged. A last "
                    + "pass then tags what is left, and after it such a secret is refused until an administrator confirms it.%s",
                    rows > 0 ? "[SECURITY]" : "[VAULT]", written.since().plus(settlePeriod.get()),
                    rows > 0
                            ? " The vault holds " + rows + " secret(s) and none is tagged: expected once, at the first start of this version. "
                                    + "At any other time review every secret's grant."
                            : "");
        }
        return new Window(written.since());
    }

    /** As {@link #keyIsStored}; false when that cannot be told. Never throws. */
    private boolean keyIsStoredNow() {
        try {
            return keyIsStored.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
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
        if ((agents == State.MISMATCH || hosts == State.MISMATCH) && !keyIsStoredNow()) {
            // The tag may well be right under the key the vault holds now.
            return false;
        }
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

    private static String unreadableRefusal(EncryptedSecret row) {
        String id = row.getTenantId() + "/" + row.getKeyName();
        return "Secret '" + id + "' is not handed out: its database record holds a value that is not text in " + row.getUnreadableFields()
                + ". Other secrets are not affected. Store it again with its value, description, allowed agents and allowed hosts: PUT "
                + "/secretstore/secrets/" + id + ".";
    }

    private static String malformedRefusal(EncryptedSecret row) {
        String id = row.getTenantId() + "/" + row.getKeyName();
        return "Secret '" + id + "' is not handed out: its list of allowed agents or allowed hosts holds an entry that is not text, so it "
                + "cannot be verified or confirmed. An administrator can replace the lists: PUT /secretstore/secrets/" + id + "/grant.";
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
