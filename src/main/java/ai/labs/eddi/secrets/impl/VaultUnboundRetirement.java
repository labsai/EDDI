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
import java.util.concurrent.atomic.AtomicBoolean;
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
 * everything found nothing left it records that. From then on, after
 * {@code eddi.vault.binding-settle-period}, an unbound value is refused like
 * any other ciphertext that does not authenticate.
 *
 * <h3>The operator's setting wins</h3>
 * {@code eddi.vault.accept-unbound-legacy-data} is unset by default, which
 * means "follow the record". {@code true} always accepts (and keeps
 * re-sealing); {@code false} never does, whatever the database says.
 *
 * <h3>Why a settle period</h3> During a rolling upgrade from a version older
 * than the binding, a node still running it writes unbound values after a new
 * node has already found none. An unbound value that shows up inside the period
 * is therefore accepted, and the record is withdrawn: the next start looks
 * again.
 *
 * <h3>If the record is removed</h3> The record is signed, so it cannot be moved
 * to another time. Removing it makes this deployment look like one that has not
 * finished migrating, and unbound values are accepted again until the next
 * clean pass. Nothing stored in the database alone can prevent that; setting
 * the property to {@code false} does.
 */
final class VaultUnboundRetirement {

    private static final Logger LOGGER = Logger.getLogger(VaultUnboundRetirement.class);

    /** The vault metadata key of the "nothing unbound was left" record. */
    static final String META_KEY = "vault-unbound-data-retired";

    private final Supplier<Optional<Boolean>> explicit;
    private final Supplier<Duration> settlePeriod;
    private final Supplier<Instant> clock;
    private final VaultStateMarker marker;
    private final AtomicBoolean withdrawalLogged = new AtomicBoolean();

    VaultUnboundRetirement(ISecretPersistence persistence, Supplier<byte[]> key, Supplier<Optional<Boolean>> explicit,
            Supplier<Duration> settlePeriod, Supplier<Instant> clock) {
        this.explicit = explicit;
        this.settlePeriod = settlePeriod;
        this.clock = clock;
        this.marker = new VaultStateMarker(persistence, key, META_KEY);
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
        if (!read.present()) {
            return true;
        }
        if (!clock.get().isBefore(read.since().plus(settlePeriod.get()))) {
            return false;
        }
        // Clean a moment ago, and now this: something still writes unbound values.
        marker.clear(read);
        if (withdrawalLogged.compareAndSet(false, true)) {
            LOGGER.warn("[VAULT] A value sealed without row binding appeared after a pass had found none (an older EDDI node is "
                    + "probably still writing). It is accepted, and the vault looks again at the next start before it stops accepting "
                    + "such values.");
        }
        return true;
    }

    /**
     * Records that a pass over every sealed value found none unbound.
     *
     * @return when unbound values stop being accepted; empty when the operator's
     *         setting decides instead, or the store keeps no metadata
     */
    Optional<Instant> recordClean() {
        VaultStateMarker.Read read = marker.read();
        if (!read.present()) {
            read = read.absent() ? marker.writeIfAbsent(clock.get()) : marker.overwrite(clock.get());
        }
        if (!read.present() || explicitSetting().isPresent()) {
            return Optional.empty();
        }
        return Optional.of(read.since().plus(settlePeriod.get()));
    }

    /** Whether the record says unbound values are no longer accepted. */
    boolean retiredByRecord() {
        try {
            VaultStateMarker.Read read = marker.read();
            return read.present() && !clock.get().isBefore(read.since().plus(settlePeriod.get()));
        } catch (RuntimeException e) {
            return false;
        }
    }
}
