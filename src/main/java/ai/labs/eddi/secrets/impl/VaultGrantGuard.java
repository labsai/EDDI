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
import ai.labs.eddi.secrets.model.EncryptedSecret;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
 * version keep editing grants while the cluster is mixed. When the window has
 * passed, a list without a valid tag is refused: the secret is not handed out
 * until an administrator has looked at the grant and confirmed it.
 *
 * <h3>Order of writes</h3> The record is written before the first tag is. So
 * "rows carry valid tags but there is no record" cannot come from an upgrade:
 * the record was removed, or a newer copy of the secrets was put over an older
 * database. That state does not open a new window. It is treated as closed and
 * reported, because otherwise removing one metadata row would switch the check
 * off for a day.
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

    /** What one pass over every row found. */
    record Sweep(int rows, int tagged, List<Unverified> refused, Instant windowEnds) {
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
    private final Counter taggedCounter;
    private final Counter refusedCounter;

    private volatile Window window;
    private volatile Instant lastRefresh = Instant.MIN;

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
        this.taggedCounter = meterRegistry.counter("eddi.vault.grant.binding.tagged.count");
        this.refusedCounter = meterRegistry.counter("eddi.vault.grant.binding.refused.count");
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

    /**
     * Returns when both lists of {@code row} may be believed; inside the upgrade
     * window that includes giving a list its missing tag.
     *
     * @throws GrantIntegrityException
     *             when a list has no valid tag and the window is closed
     */
    void requireVerified(EncryptedSecret row) throws GrantIntegrityException {
        Mode current = mode.get();
        if (current == Mode.OFF) {
            return;
        }
        Window known;
        byte[] tagKey;
        try {
            known = window();
            if (!known.supported()) {
                return;
            }
            tagKey = key.get();
        } catch (RuntimeException e) {
            // Tags exist and the key they are checked with does not open. Letting the
            // secret through would make damaging one metadata value a way around the
            // check, so it is refused, with the way back.
            refusedCounter.increment();
            throw new TagKeyUnavailableException("Secret '" + row.getTenantId() + "/" + row.getKeyName() + "' is not handed out: its grant "
                    + "cannot be verified, because the vault's keyed-checksum key (vault metadata 'vault-checksum-key') does not open "
                    + "with this node's master key or is damaged. If this node runs on the right master key, "
                    + "POST /secretstore/secrets/admin/adopt-master-key?confirm=true replaces that key and tags every grant as it is "
                    + "stored; review the grants afterwards.");
        }
        State agents = check(tagKey, Field.AGENTS, row);
        State hosts = check(tagKey, Field.HOSTS, row);
        if (agents == State.VALID && hosts == State.VALID) {
            return;
        }
        if (open(current, known)) {
            tag(tagKey, row, agents, hosts, false);
            return;
        }
        if (current == Mode.AUTO && refreshIfDue()) {
            // The store may have been replaced under this node (a restore): the record
            // it holds now is the one that counts.
            Window refreshed = window();
            if (!refreshed.supported()) {
                return;
            }
            if (open(current, refreshed)) {
                tag(tagKey, row, agents, hosts, false);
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

    /** Whether {@code row} would be refused now. Never changes anything. */
    boolean wouldRefuse(EncryptedSecret row) {
        Mode current = mode.get();
        if (current == Mode.OFF) {
            return false;
        }
        Window known = window();
        if (!known.supported() || open(current, known)) {
            return false;
        }
        byte[] tagKey = key.get();
        return check(tagKey, Field.AGENTS, row) != State.VALID || check(tagKey, Field.HOSTS, row) != State.VALID;
    }

    /**
     * One pass over every secret: inside the window, lists without a valid tag are
     * tagged; outside it they are collected for the administrator.
     */
    Sweep sweep() {
        Mode current = mode.get();
        Window known = window();
        int rows = 0;
        int tagged = 0;
        List<Unverified> refused = new ArrayList<>();
        if (current == Mode.OFF || !known.supported()) {
            return new Sweep(0, 0, refused, null);
        }
        byte[] tagKey = key.get();
        boolean open = open(current, known);
        for (String tenant : tenants()) {
            for (EncryptedSecret row : persistence.listSecretsByTenant(tenant)) {
                rows++;
                State agents = check(tagKey, Field.AGENTS, row);
                State hosts = check(tagKey, Field.HOSTS, row);
                if (agents == State.VALID && hosts == State.VALID) {
                    continue;
                }
                if (open) {
                    tag(tagKey, row, agents, hosts, false);
                    tagged++;
                } else {
                    refused.add(new Unverified(row.getTenantId(), row.getKeyName(), agents, hosts, row.getAllowedAgents(), row.getAllowedHosts()));
                }
            }
        }
        return new Sweep(rows, tagged, refused,
                current == Mode.AUTO && known.since().isAfter(CLOSED) ? known.since().plus(settlePeriod.get()) : null);
    }

    /**
     * An administrator's decision that the grants as stored are the intended ones:
     * every list without a valid tag is tagged as it stands, window or not.
     *
     * @param tenantId
     *            the tenant, or null for every tenant
     * @param keyName
     *            one key of {@code tenantId}, or null for all of them
     * @return the rows that were accepted, with the lists that now count
     */
    List<Unverified> acceptStored(String tenantId, String keyName) {
        List<Unverified> accepted = new ArrayList<>();
        if (!window().supported()) {
            // Nothing is checked here, so there is nothing to confirm.
            return accepted;
        }
        byte[] tagKey = key.get();
        for (String tenant : tenantId == null ? tenants() : List.of(tenantId)) {
            // One key is one read, not a listing: this runs after every grant save.
            List<EncryptedSecret> rows = tenantId != null && keyName != null
                    ? persistence.findSecret(tenant, keyName).map(List::of).orElseGet(List::of)
                    : persistence.listSecretsByTenant(tenant);
            for (EncryptedSecret row : rows) {
                State agents = check(tagKey, Field.AGENTS, row);
                State hosts = check(tagKey, Field.HOSTS, row);
                if (agents == State.VALID && hosts == State.VALID) {
                    continue;
                }
                tag(tagKey, row, agents, hosts, true);
                reported.remove("refused:" + row.getTenantId() + "/" + row.getKeyName());
                accepted.add(new Unverified(row.getTenantId(), row.getKeyName(), agents, hosts, row.getAllowedAgents(), row.getAllowedHosts()));
            }
        }
        return accepted;
    }

    /**
     * After the tag key itself was replaced (the master key was lost and another
     * adopted): no existing tag can verify, and no earlier state can be told from a
     * forged one, so every list is tagged as it stands under the new key and a new
     * record is written. Only for the administrator's explicit adoption.
     *
     * @return how many rows were tagged
     */
    int restartAfterKeyReplaced() {
        this.window = null;
        marker.overwrite(clock.get());
        int tagged = acceptStored(null, null).size();
        this.window = null;
        return tagged;
    }

    // ─── State ───

    private boolean open(Mode current, Window known) {
        return current == Mode.AUTO && known.supported() && known.since().isAfter(CLOSED)
                && clock.get().isBefore(known.since().plus(settlePeriod.get()));
    }

    private Window window() {
        Window known = window;
        if (known != null) {
            return known;
        }
        synchronized (this) {
            if (window == null) {
                Window loaded = load();
                if (loaded == null) {
                    // Not remembered: the next call tries again.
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
            if (loaded != null) {
                window = loaded;
            }
            return loaded != null;
        }
    }

    /**
     * The window as the store records it, creating the record on the first start
     * with this check; null when nothing can be recorded or checked right now.
     */
    private Window load() {
        VaultStateMarker.Read read = marker.read();
        if (read.present()) {
            return new Window(read.since());
        }
        // No record this node can read: decide what that means from the rows.
        byte[] tagKey;
        try {
            tagKey = key.get();
        } catch (RuntimeException e) {
            if (read.absent()) {
                // No record and no tag key: this store has never held a tag (it may keep
                // no metadata at all), so there is nothing to check a list against.
                LOGGER.debugf("[VAULT] Grant lists are not checked: no tag key is available (%s).", sanitize(e.getMessage()));
                return null;
            }
            throw e;
        }
        int rows = 0;
        int validlyTagged = 0;
        for (String tenant : tenants()) {
            for (EncryptedSecret row : persistence.listSecretsByTenant(tenant)) {
                rows++;
                if (check(tagKey, Field.AGENTS, row) == State.VALID || check(tagKey, Field.HOSTS, row) == State.VALID) {
                    validlyTagged++;
                }
            }
        }
        Instant since;
        if ((read.absent() && validlyTagged == 0) || (read.unreadable() && rows == 0)) {
            // Nothing has been tagged yet: this is the first start with the check (or
            // an empty vault). The window opens now.
            since = clock.get();
        } else {
            since = CLOSED;
            LOGGER.errorf("[SECURITY] The vault's record of when grant lists were first tagged (%s) is %s, although %d of %d secret(s) carry "
                    + "tags. That does not happen in an upgrade, so no upgrade window is opened: a secret whose grant has no valid tag is "
                    + "refused. If the secrets were restored from another copy, review them and accept the stored grants with "
                    + "POST /secretstore/secrets/admin/accept-stored-grants.", META_KEY, read.absent() ? "missing" : "not readable",
                    validlyTagged, rows);
        }
        VaultStateMarker.Read written = read.absent() ? marker.writeIfAbsent(since) : marker.overwrite(since);
        if (written.absent()) {
            LOGGER.warn("[VAULT] The secret store keeps no vault metadata, so grant lists cannot be checked against their tags.");
            return new Window(null);
        }
        if (!written.present()) {
            return new Window(CLOSED);
        }
        if (written.since().isAfter(CLOSED) && mode.get() == Mode.AUTO) {
            LOGGER.infof("[VAULT] Grant lists are now tagged. Until %s a secret whose lists have no valid tag yet (written before this "
                    + "version, or edited by a node still running it) is accepted and tagged; after that it is refused until an "
                    + "administrator confirms it.", written.since().plus(settlePeriod.get()));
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
     */
    private void tag(byte[] tagKey, EncryptedSecret row, State agents, State hosts, boolean byAdministrator) {
        String tenant = row.getTenantId();
        String name = row.getKeyName();
        if (agents != State.VALID) {
            persistence.bindSecretGrantTag(tenant, name, Field.AGENTS, row.getAllowedAgents(), row.getAllowedAgentsTag(),
                    VaultGrantBinding.agentsTag(tagKey, tenant, name, row.getAllowedAgents()));
        }
        if (hosts != State.VALID) {
            persistence.bindSecretGrantTag(tenant, name, Field.HOSTS, row.getAllowedHosts(), row.getAllowedHostsTag(),
                    VaultGrantBinding.hostsTag(tagKey, tenant, name, row.getAllowedHosts()));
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
