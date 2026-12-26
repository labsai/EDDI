/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.secrets.ISecretProvider.SecretProviderException;
import ai.labs.eddi.secrets.impl.VaultSecretProvider.BindingMigration;
import ai.labs.eddi.secrets.impl.VaultSecretProvider.LastPass;
import ai.labs.eddi.secrets.model.SecretReference;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Runs the vault's binding migration — once per start, and once more when the
 * settle period ends — and tells the operator what it found.
 * <p>
 * The work is {@link VaultSecretProvider#migrateBindings}; this class only
 * decides when (after the vault is available, off the startup thread, so a
 * large vault does not slow the boot) and writes the report.
 *
 * <h3>The last pass</h3> Rows from before the two bindings stop being accepted
 * only after a pass that ran when the period was over has finished (see
 * {@link VaultGrantGuard}). So when a pass reports that one is owed, this class
 * waits for the end of the period and runs it; a pass that could not finish is
 * repeated, further apart each time. While grant lists are owed, or while it
 * cannot be told whether they are (a pass that failed gives no answer, and
 * neither does a record that cannot be read), it goes on hourly: it stops only
 * on "not owed", which the records give once the pass has finished and the
 * clock one period after the deadline. When only sealed values are owed it is
 * left to the next start after the listed waits. A read that meets such a row
 * while the pass is owed asks for it too ({@link #requestLastPass}), which
 * covers a node whose wait was lost. This is a one-off per deployment, so it is
 * a waiting virtual thread and not a stored schedule. A cluster's nodes take
 * turns through {@link VaultSecretProvider#claimLastPass}: a node that finds
 * the pass claimed stands back, and walks the rows itself only if the records
 * then still say a pass is owed. Every write of the pass is guarded on what it
 * read, so a turn taken twice changes nothing.
 * <p>
 * An operator who upgrades should not have to find a secret whose grant is no
 * longer believed by an agent failing: the secrets that need a decision are
 * named here, in one line each, with the call that settles them.
 */
@ApplicationScoped
public class VaultBindingMigration {

    private static final Logger LOGGER = Logger.getLogger(VaultBindingMigration.class);

    /** More than this many names are not worth a log line each. */
    private static final int MAX_NAMED = 50;

    /** The waits between repeats of a pass that was due and did not finish. */
    static final List<Duration> RETRY_AFTER = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1),
            Duration.ofHours(1));

    /** How long to stand back when another node holds the pass. */
    static final Duration CLAIMED_ELSEWHERE = Duration.ofMinutes(2);

    private final VaultSecretProvider vault;
    private final AtomicBoolean running = new AtomicBoolean();

    /** Whether the current run of failed passes has been logged already. */
    private volatile boolean failureLogged;

    /** What the last pass reported, so that a repeat does not log it again. */
    private volatile List<String> lastReport = List.of();

    /** Before this, a read's request for the pass is not followed. */
    private volatile Instant noRequestBefore = Instant.MIN;

    /** Starts the work off the calling thread; replaced in tests. */
    Consumer<Runnable> launcher = work -> Thread.ofVirtual().name("vault-binding-migration").start(work);

    /** Waits; replaced in tests. */
    Consumer<Duration> sleeper = wait -> {
        try {
            Thread.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    };

    /** Runs work under the binding the startup job had. */
    private volatile OrgPropagation.Captured binding;

    @Inject
    public VaultBindingMigration(VaultSecretProvider vault) {
        this.vault = vault;
    }

    /**
     * Default observer priority, which runs after {@code VaultSecretProvider}
     * settles its availability.
     */
    void onStartup(@Observes StartupEvent event) {
        OrgJobs.run("startup:VaultBindingMigration.onStartup", () -> {
            if (vault.isAvailable()) {
                // The pass is deployment-wide, and it runs under the binding this startup
                // job was given: the thread it moves to carries that binding with it,
                // also when a read asks for the pass later.
                binding = OrgPropagation.capture();
                vault.onLastPassOwed(this::requestLastPass);
                start();
            }
        });
    }

    /**
     * Asks for the last pass because a row was accepted only on account of it being
     * owed. Returns at once; does nothing while a pass runs or waits, or for an
     * hour after the repeats were given up.
     */
    void requestLastPass() {
        if (!running.get() && !vault.bindingClock().isBefore(noRequestBefore)) {
            start();
        }
    }

    private void start() {
        if (running.compareAndSet(false, true)) {
            OrgPropagation.Captured captured = binding;
            Runnable work = () -> {
                try {
                    runUntilSettled();
                } finally {
                    running.set(false);
                }
            };
            try {
                launcher.accept(captured == null ? work : () -> captured.run(work));
            } catch (RuntimeException e) {
                running.set(false);
                LOGGER.warnf("[VAULT] The binding migration could not be started: %s", sanitize(e.getMessage()));
            }
        }
    }

    /**
     * Runs the pass, and again when a last pass is owed: at the end of the period,
     * and after that with growing waits until it finished or the waits are used up.
     * Never throws.
     */
    void runUntilSettled() {
        int repeats = 0;
        failureLogged = false;
        lastReport = List.of();
        BindingMigration result = runAndReport();
        while (true) {
            // A pass that did not finish says nothing about the grant lists, so the
            // records are asked; and what cannot be told is not "nothing owed".
            LastPass grantLists = result != null ? result.grantLists() : grantLists();
            if (result != null && result.nextPassDue() == null && grantLists == LastPass.NOT_OWED) {
                return;
            }
            Instant now = vault.bindingClock();
            Duration wait;
            if (result != null && result.nextPassDue() != null && result.nextPassDue().isAfter(now)) {
                wait = Duration.between(now, result.nextPassDue());
            } else if (repeats < RETRY_AFTER.size()) {
                wait = RETRY_AFTER.get(repeats++);
            } else if (grantLists != LastPass.NOT_OWED) {
                // Owed, or not known. Nothing reads a secret nobody uses, so nothing
                // else would ask for this pass before those lists are refused. It
                // stops on "not owed" only, which the records give once the pass has
                // finished, and the clock one period after the deadline.
                wait = RETRY_AFTER.getLast();
            } else {
                noRequestBefore = now.plus(Duration.ofHours(1));
                LOGGER.warn("[VAULT] The binding migration still has rows it could not finish. Nothing changes for them: they are "
                        + "accepted as before, and the pass runs again at the next start or when one of them is read.");
                return;
            }
            try {
                sleeper.accept(wait);
                if (!vault.claimLastPass()) {
                    // Another node is at it. Look again when it is likely done, and
                    // walk the rows only if the records still say a pass is owed.
                    sleeper.accept(CLAIMED_ELSEWHERE);
                    if (vault.lastPass() == LastPass.NOT_OWED) {
                        return;
                    }
                }
            } catch (RuntimeException e) {
                return; // Shutting down.
            }
            result = runAndReport();
        }
    }

    /**
     * Runs the pass and logs its result; never throws.
     *
     * @return what the pass did, or null when it did not finish
     */
    BindingMigration runAndReport() {
        try {
            BindingMigration result = vault.migrateBindings();
            List<String> lines = report(result, vault.unboundDataRetired());
            // A repeat that has nothing new to say says nothing.
            if (!lines.equals(lastReport)) {
                lastReport = lines;
                for (String line : lines) {
                    if (line.startsWith("[SECURITY]")) {
                        LOGGER.error(line);
                    } else {
                        LOGGER.info(line);
                    }
                }
            }
            failureLogged = false;
            return result;
        } catch (SecretProviderException | RuntimeException e) {
            // Once per run of failures: the repeats may go on for hours.
            if (failureLogged) {
                LOGGER.debugf("[VAULT] The binding migration did not finish again: %s", sanitize(e.getMessage()));
            } else {
                failureLogged = true;
                LOGGER.warnf("[VAULT] The binding migration did not finish and is repeated until it does: %s", sanitize(e.getMessage()));
            }
            return null;
        }
    }

    /** The records' answer for the grant lists; a missing one is "unknown". */
    private LastPass grantLists() {
        try {
            LastPass answer = vault.grantListsLastPass();
            return answer == null ? LastPass.UNKNOWN : answer;
        } catch (RuntimeException e) {
            return LastPass.UNKNOWN;
        }
    }

    /** The lines to log for one pass; nothing when it had nothing to say. */
    static List<String> report(BindingMigration result, boolean unboundRetired) {
        List<String> lines = new ArrayList<>();
        if (result.grantsTagged() > 0) {
            lines.add("[VAULT] Tagged the grant lists of " + result.grantsTagged() + " secret(s) written before grant lists were tagged"
                    + (result.grantWindowEnds() != null
                            ? "; rows without a tag are accepted until a last pass, due at " + result.grantWindowEnds()
                                    + ", has tagged what is left."
                            : "."));
        }
        if (!result.grantsRefused().isEmpty()) {
            StringBuilder names = new StringBuilder();
            List<SecretReference> refused = result.grantsRefused();
            for (int i = 0; i < Math.min(refused.size(), MAX_NAMED); i++) {
                names.append(i == 0 ? "" : ", ").append(sanitize(refused.get(i).tenantId())).append('/').append(sanitize(refused.get(i).keyName()));
            }
            if (refused.size() > MAX_NAMED) {
                names.append(", and ").append(refused.size() - MAX_NAMED).append(" more");
            }
            lines.add("[SECURITY] " + refused.size() + " secret(s) are not handed out because their allowed agents or allowed hosts were "
                    + "changed outside EDDI and cannot be verified: " + names + ". Agents that use them fail until an administrator has "
                    + "looked at each (GET /secretstore/secrets/{tenantId} marks them with grantUnverified) and confirmed it with "
                    + "POST /secretstore/secrets/{tenantId}/{keyName}/grant/accept, or all of them with "
                    + "POST /secretstore/secrets/admin/accept-stored-grants. A list with an entry that is not text is replaced instead "
                    + "(PUT …/grant), and when the vault's checksum key does not open, the line about that key says what to do first.");
        }
        if (result.unboundResealed() > 0) {
            lines.add("[VAULT] Re-sealed " + result.unboundResealed() + " value(s) that were sealed before ciphertexts were bound to their "
                    + "rows.");
        }
        if (result.unboundLeft() > 0) {
            lines.add("[VAULT] " + result.unboundLeft() + " sealed row(s) could not be confirmed as bound to their row: a value is still "
                    + "sealed without that binding, or a row could not be read or opened during this pass"
                    + (unboundRetired
                            ? ". Values sealed without the binding are not opened under the current setting. If they are yours, set "
                                    + "eddi.vault.accept-unbound-legacy-data=true and restart; the start re-seals them."
                            : ". Nothing changes for them: the vault goes on opening values sealed without the binding, and the next "
                                    + "start looks again. A row that cannot be opened at all stays in this count until it is stored "
                                    + "again (a secret) or its account is reconnected (an OAuth grant)."));
        } else if (result.unboundRetiresAt() != null && !unboundRetired) {
            lines.add("[VAULT] Every sealed value is bound to its row. A last pass is due at " + result.unboundRetiresAt()
                    + "; once it has found none either, a value sealed without that binding is no longer opened. Set "
                    + "eddi.vault.accept-unbound-legacy-data=false to make this independent of the database, or =true to keep "
                    + "opening such values.");
        }
        return lines;
    }
}
