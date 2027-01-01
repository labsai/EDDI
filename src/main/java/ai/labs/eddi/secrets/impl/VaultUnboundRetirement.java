/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Decides whether a value sealed before ciphertexts were bound to their rows
 * (no AAD) still opens, and remembers when nothing of that kind was left.
 * <p>
 * Such a value can be moved onto another row by anybody who can write the
 * database, and it still decrypts there. Accepting it is what kept data from
 * before the binding readable without a migration step; it is also the gap, for
 * as long as it is accepted. So the vault re-seals what it finds (named secrets
 * on read and at startup, sealed runtime data at startup), and once a pass over
 * everything found nothing left it records that. After
 * {@code eddi.vault.binding-settle-period} one more pass runs, and when that
 * one leaves nothing unbound either it records so. From that second record on
 * an unbound value is refused like any other ciphertext that does not
 * authenticate.
 *
 * <h3>The operator's setting wins</h3>
 * {@code eddi.vault.accept-unbound-legacy-data} is unset by default, which
 * means "follow the record". {@code true} always accepts (and keeps
 * re-sealing); {@code false} never does, whatever the database says.
 *
 * <h3>Why a settle period and a last pass</h3> During a rolling upgrade from a
 * version older than the binding, a node still running it writes unbound values
 * after a new node has already found none. Such a value is accepted for the
 * whole period, and the pass at its end re-seals the ones nobody read in the
 * meantime. The end of the period alone refuses nothing: a value written late
 * and not read since would otherwise be met for the first time after it.
 * Reading never changes the records, so an allowed read cannot fail on them.
 *
 * <h3>If a record is removed</h3> The records are signed, so they cannot be
 * moved to another time. Removing one makes this deployment look like one that
 * has not finished migrating, and unbound values are accepted again until the
 * passes have run again. Nothing stored in the database alone can prevent that;
 * setting the property to {@code false} does.
 */
final class VaultUnboundRetirement {

    private static final Logger LOGGER = Logger.getLogger(VaultUnboundRetirement.class);

    /** The vault metadata key of the "nothing unbound was left" record. */
    static final String META_KEY = "vault-unbound-data-retired";

    /** The vault metadata key of the "the last pass left none either" record. */
    static final String FINAL_META_KEY = "vault-unbound-data-retired-final";

    private final Supplier<Optional<Boolean>> explicit;
    private final Supplier<Duration> settlePeriod;
    private final Supplier<Instant> clock;
    private final VaultStateMarker marker;
    private final VaultStateMarker finalMarker;

    /** The clean record whose last pass this node has seen recorded. */
    private volatile Instant finishedFor;

    /** Told when a value was accepted while the last pass is still owed. */
    private volatile Runnable lastPassRequest = () -> {
    };

    VaultUnboundRetirement(ISecretPersistence persistence, Supplier<byte[]> key, Supplier<Optional<Boolean>> explicit,
            Supplier<Duration> settlePeriod, Supplier<Instant> clock) {
        this.explicit = explicit;
        this.settlePeriod = settlePeriod;
        this.clock = clock;
        this.marker = new VaultStateMarker(persistence, key, META_KEY);
        this.finalMarker = new VaultStateMarker(persistence, key, FINAL_META_KEY);
    }

    /** Who to tell that the last pass is owed; it must return at once. */
    void onLastPassOwed(Runnable request) {
        this.lastPassRequest = request == null ? () -> {
        } : request;
    }

    /** The operator's own choice, when one was made. */
    Optional<Boolean> explicitSetting() {
        Optional<Boolean> value = explicit.get();
        return value == null ? Optional.empty() : value;
    }

    /**
     * Whether an unbound value that was just met may be opened. Reads the record
     * from the store each time: unbound values are rare once a pass has run, and
     * another node may have written the record since this one started.
     */
    boolean accepts() {
        Optional<Boolean> chosen = explicitSetting();
        if (chosen.isPresent()) {
            return chosen.get();
        }
        VaultStateMarker.Read read;
        try {
            read = marker.read();
        } catch (RuntimeException e) {
            // The record cannot be read or checked right now (the store, or the key it
            // is signed with). Not a reason to lose data that opened yesterday.
            return true;
        }
        if (!read.present() || clock.get().isBefore(read.since().plus(settlePeriod.get()))) {
            return true;
        }
        if (finished(read.since())) {
            return false;
        }
        // The period is over and the last pass has not finished: nothing is refused
        // before it has.
        lastPassRequest.run();
        return true;
    }

    /**
     * Whether the last pass after the clean record of {@code since} is recorded. A
     * record that cannot be read does not count: for this data, not knowing means
     * accepting (see the class comment).
     */
    private boolean finished(Instant since) {
        if (since.equals(finishedFor)) {
            return true;
        }
        try {
            VaultStateMarker.Read read = finalMarker.read();
            if (read.present() && !read.since().isBefore(since)) {
                finishedFor = since;
                return true;
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("[VAULT] The record of the last pass over sealed values cannot be read: %s", e.getMessage());
        }
        return false;
    }

    /** What the records say after a pass that left nothing unbound. */
    record Clean(Instant lastPassDue, boolean retired) {
    }

    /**
     * Records that a pass over every sealed value found none unbound: the first
     * such pass starts the period, and one that runs after the period has ended is
     * the last pass and starts the refusals.
     *
     * @param passStarted
     *            when the pass began: it is the last pass only when every value it
     *            read was read after the period had ended
     * @return when the last pass is due and whether it has run; empty when the
     *         operator's setting decides instead, or the store keeps no metadata
     */
    Optional<Clean> recordClean(Instant passStarted) {
        VaultStateMarker.Read read = marker.read();
        if (!read.present()) {
            read = read.absent() ? marker.writeIfAbsent(clock.get()) : marker.overwrite(clock.get());
        }
        if (!read.present() || explicitSetting().isPresent()) {
            return Optional.empty();
        }
        Instant due = read.since().plus(settlePeriod.get());
        if (finished(read.since())) {
            return Optional.of(new Clean(due, true));
        }
        if (passStarted.isBefore(due)) {
            return Optional.of(new Clean(due, false));
        }
        VaultStateMarker.Read last = finalMarker.read();
        last = last.absent() ? finalMarker.writeIfAbsent(clock.get()) : finalMarker.overwrite(clock.get());
        if (!last.present()) {
            return Optional.of(new Clean(due, false));
        }
        LOGGER.info("[VAULT] The last pass found no value sealed without row binding. From now on such a value is not opened.");
        return Optional.of(new Clean(due, true));
    }

    /** Whether the records say unbound values are no longer accepted. */
    boolean retiredByRecord() {
        try {
            VaultStateMarker.Read read = marker.read();
            return read.present() && !clock.get().isBefore(read.since().plus(settlePeriod.get())) && finished(read.since());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * When the last pass is due, while it is still owed and a record exists.
     *
     * @throws RuntimeException
     *             when the record cannot be read: whoever runs the pass must not
     *             take that for "nothing owed"
     */
    Optional<Instant> lastPassDue() {
        if (explicitSetting().isPresent()) {
            return Optional.empty();
        }
        VaultStateMarker.Read read = marker.read();
        if (!read.present() || finished(read.since())) {
            return Optional.empty();
        }
        return Optional.of(read.since().plus(settlePeriod.get()));
    }
}
